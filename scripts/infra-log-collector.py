#!/usr/bin/env python3
"""系统组件日志采集：把数据库/中间件/缓存的容器日志接入平台（log-system 租户）。

为什么单独放在宿主机跑：
    ruilog-db / ruilog-redis / ruilog-activemq / ruilog-es8 / ruilog-kafka /
    ruilog-rmq* 都跑在宿主机 Docker 里，不在 K8s 节点上，集群内的 Fluent Bit
    读不到它们的 /var/log。这里用 docker logs -f 跟随输出，按组件解析后
    批量上报 /ingest/collector，由服务端按 host 台账判定为 log-system 租户。

两类日志的统一口径：
    业务日志（服务 stdout）与系统日志（本脚本）都落同一套字段：
    service / host / level / message / status / ts / log_class / source_type，
    级别统一为 DEBUG/INFO/WARN/ERROR，便于检索与「智能日志判断」消费。

用法：
    python3 scripts/infra-log-collector.py
    INGEST_URL=http://127.0.0.1:8080/ingest/collector \
    COLLECTOR_KEY=dev-collector-key \
    INFRA_CONTAINERS=ruilog-db,ruilog-redis python3 scripts/infra-log-collector.py
"""

from __future__ import annotations

import json
import os
import queue
import re
import subprocess
import sys
import threading
import time
import urllib.request
from datetime import datetime, timezone
from typing import Dict, List, Optional, Tuple

INGEST_URL = os.getenv("INGEST_URL", "http://127.0.0.1:8080/ingest/collector")
COLLECTOR_KEY = os.getenv("COLLECTOR_KEY", "dev-collector-key")
FLUSH_SEC = float(os.getenv("FLUSH_SEC", "2"))
BATCH_SIZE = int(os.getenv("BATCH_SIZE", "50"))

# 容器 -> (来源名, 日志大类, 来源类型)
CONTAINERS: Dict[str, Tuple[str, str, str]] = {
    "ruilog-db": ("postgres", "database", "database"),
    "ruilog-redis": ("redis", "middleware", "middleware"),
    "ruilog-activemq": ("activemq", "middleware", "middleware"),
    "ruilog-es8": ("elasticsearch", "middleware", "middleware"),
    "ruilog-kafka": ("kafka", "middleware", "middleware"),
    "ruilog-rmqnamesrv": ("rocketmq-namesrv", "middleware", "middleware"),
    "ruilog-rmqbroker": ("rocketmq-broker", "middleware", "middleware"),
}

LEVEL_MAP = {
    "LOG": "INFO", "INFO": "INFO", "NOTICE": "INFO", "DEBUG": "DEBUG",
    "WARNING": "WARN", "WARN": "WARN", "ERROR": "ERROR", "FATAL": "ERROR",
    "PANIC": "ERROR", "CRITICAL": "ERROR", "SEVERE": "ERROR",
}

# PostgreSQL：2026-12-04 14:02:39.079 CST [28] LOG:  checkpoint complete...
PG_RE = re.compile(r"^[^ ]+ [^ ]+ [A-Z]+ \[\d+\] (?P<lvl>[A-Z]+):\s+(?P<msg>.*)$")
# Redis：1:M 04 Dec 2026 00:48:50.646 # WARNING ...（# WARN, * INFO, - DEBUG）
REDIS_RE = re.compile(r"^\d+:[A-Z] .*? (?P<flag>[.#*-]) (?P<msg>.*)$")
# ActiveMQ： WARN | Exception occurred ...
AMQ_RE = re.compile(r"^\s*(?P<lvl>TRACE|DEBUG|INFO|WARN|ERROR)\s*\|\s*(?P<msg>.*)$")
# Kafka： [2026-...] INFO ...  /  [main] INFO ...
KAFKA_RE = re.compile(r"^.*?(?P<lvl>TRACE|DEBUG|INFO|WARN|ERROR|FATAL)\s+(?P<msg>\S.*)$")
# RocketMQ： 2026-12-04 14:02:39 INFO main - ...
RMQ_RE = re.compile(r"^\S+ \S+ (?P<lvl>DEBUG|INFO|WARN|ERROR)\s+")


def parse_line(service: str, line: str) -> Optional[Dict[str, str]]:
    """把一行原始日志拆成 level + message；拆不出来就整行进 message（INFO）。"""
    raw = line.rstrip("\n")
    if not raw.strip():
        return None
    level, msg = "INFO", raw

    if service == "elasticsearch":
        try:
            obj = json.loads(raw)
            level = LEVEL_MAP.get(str(obj.get("log.level") or "").upper(), "INFO")
            msg = str(obj.get("message") or raw)
        except ValueError:
            pass
    elif service == "postgres":
        m = PG_RE.match(raw)
        if m:
            level = LEVEL_MAP.get(m.group("lvl"), "INFO")
            msg = m.group("msg")
    elif service == "redis":
        m = REDIS_RE.match(raw)
        if m:
            level = {"#": "WARN", "*": "INFO", ".": "DEBUG", "-": "DEBUG"}[m.group("flag")]
            msg = m.group("msg")
    elif service == "activemq":
        m = AMQ_RE.match(raw)
        if m:
            level = LEVEL_MAP.get(m.group("lvl"), "INFO")
            msg = m.group("msg")
    elif service == "kafka":
        m = KAFKA_RE.match(raw)
        if m:
            level = LEVEL_MAP.get(m.group("lvl"), "INFO")
            msg = m.group("msg")
    elif service.startswith("rocketmq"):
        m = RMQ_RE.match(raw)
        if m:
            level = LEVEL_MAP.get(m.group("lvl"), "INFO")

    return {"level": level, "message": msg[:1200]}


def now_iso() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.%f")[:-3] + "Z"


def follow(container: str, out: "queue.Queue[Dict[str, str]]") -> None:
    """持续跟随一个容器的日志；容器重启/日志流中断后自动重连。"""
    service, log_class, source_type = CONTAINERS[container]
    while True:
        proc = subprocess.Popen(
            ["docker", "logs", "-f", "--since", "1m", "--timestamps=false", container],
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, bufsize=1,
        )
        try:
            assert proc.stdout is not None
            for line in proc.stdout:
                rec = parse_line(service, line)
                if not rec:
                    continue
                out.put({
                    "ts": now_iso(),
                    "host": service,
                    "service": service,
                    "src_file": f"docker://{container}",
                    "log_class": log_class,
                    "source_type": source_type,
                    "cluster_id": "ruilog-infra",
                    "stream": "stdout",
                    **rec,
                })
        except Exception as e:  # noqa: BLE001
            print(f"[{service}] 读取中断: {e}", flush=True)
        finally:
            proc.terminate()
        time.sleep(5)


def post(batch: List[Dict[str, str]]) -> None:
    data = json.dumps(batch, ensure_ascii=False).encode()
    req = urllib.request.Request(
        INGEST_URL, data=data, method="POST",
        headers={"Content-Type": "application/json", "X-Collector-Key": COLLECTOR_KEY},
    )
    try:
        with urllib.request.urlopen(req, timeout=10) as r:
            body = r.read().decode()[:200]
            print(f"[flush] {len(batch)} 条 -> HTTP {r.status} {body}", flush=True)
    except Exception as e:  # noqa: BLE001
        print(f"[flush] 上报失败，丢弃 {len(batch)} 条: {e}", flush=True)


def main() -> int:
    wanted = os.getenv("INFRA_CONTAINERS", "").strip()
    containers = [c.strip() for c in wanted.split(",") if c.strip()] or list(CONTAINERS)
    for c in containers:
        if c not in CONTAINERS:
            print(f"未知容器 {c}，可选: {','.join(CONTAINERS)}", flush=True)
            return 2

    out: "queue.Queue[Dict[str, str]]" = queue.Queue()
    for c in containers:
        threading.Thread(target=follow, args=(c, out), daemon=True).start()
    print(f"[start] 采集 {len(containers)} 个组件，上报到 {INGEST_URL}", flush=True)

    batch: List[Dict[str, str]] = []
    last = time.time()
    while True:
        try:
            batch.append(out.get(timeout=0.5))
        except queue.Empty:
            pass
        if len(batch) >= BATCH_SIZE or (time.time() - last >= FLUSH_SEC and batch):
            post(batch)
            batch = []
            last = time.time()


if __name__ == "__main__":
    sys.exit(main())
