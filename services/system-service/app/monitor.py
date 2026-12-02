"""自监测总览：组件健康、采集链路诊断、全链路拓扑。

数据原则：全部来自真实探活、PG 台账与 Elasticsearch 聚合，不做前端假状态。
"""
import json
import os
import socket
import time
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
from typing import Any, Dict, List, Optional

import httpx
from fastapi import APIRouter, Depends, Header, HTTPException, Request
from pydantic import BaseModel

from . import db as db_mod
from .audit import write_audit
from .db import pg_query, pg_scalar, to_cst_str
from .security import client_ip, require

router = APIRouter(prefix="/monitor", tags=["monitor"])

CST = timezone(timedelta(hours=8))
STATUS_RANK = {"ok": 0, "warn": 1, "fail": 2, "unknown": 3}
STATUS_LABEL = {"ok": "正常", "warn": "警告", "fail": "异常", "unknown": "未知"}

# 检索层只对接 Elasticsearch 7 / 8：云上只配 SEARCH_URL 就够了，OPENSEARCH_URL 仅作旧配置兼容回退
SEARCH_ENGINE = "elasticsearch"
SEARCH_URL = os.getenv("SEARCH_URL") or os.getenv("OPENSEARCH_URL") or "http://elasticsearch:9200"

# 消息队列：按 MQ_TYPE 选探活目标；direct 形态下 MQ 不参与链路，标"未启用"
MQ_TYPE = (os.getenv("MQ_TYPE") or "").strip().lower()
ROCKETMQ_NAMESRV = os.getenv("ROCKETMQ_NAMESRV", "")
KAFKA_BROKER = os.getenv("KAFKA_BROKER", "kafka:9092")
ACTIVEMQ_HOST = os.getenv("ACTIVEMQ_HOST", "activemq")
ACTIVEMQ_PORT = int(os.getenv("ACTIVEMQ_PORT", "61613"))
MQ_LABEL = {"rocketmq": "RocketMQ", "kafka": "Kafka", "activemq": "ActiveMQ"}

# 元数据库形态：mysql / polardb / gaussdb / postgres
DB_FLAVOR = (
    os.getenv("DB_DIALECT")
    or os.getenv("DB_FLAVOR")
    or ("mysql" if (os.getenv("MYSQL_HOST") or os.getenv("POLARDB_MYSQL_HOST")) else ("polardb" if os.getenv("POLARDB_HOST") else "postgres"))
).strip().lower()
if DB_FLAVOR in ("mariadb", "polardb_mysql", "polardb-mysql"):
    DB_FLAVOR = "mysql"
INGEST_STORAGE_MODE = (os.getenv("INGEST_STORAGE_MODE") or "direct").strip().lower()
AGG_ENGINE = (os.getenv("AGG_ENGINE") or "os").strip().lower()
CLICKHOUSE_HTTP_URL = os.getenv("CLICKHOUSE_HTTP_URL", "http://clickhouse:8123")
# 组件是否在当前数据路径上：不能因为 compose/K8s 里习惯性写了一个默认地址就当成已部署
CH_ACTIVE = AGG_ENGINE == "ch" and bool(CLICKHOUSE_HTTP_URL)
REDIS_HOST = os.getenv("REDIS_HOST", "redis")
REDIS_PORT = int(os.getenv("REDIS_PORT", "6379"))
# 没有显式配置 JobManager 时，说明当前形态没有 Flink；不要用默认域名探活造出幽灵节点
FLINK_JOBMANAGER = (os.getenv("FLINK_JOBMANAGER") or "").strip()

SERVICES = [
    ("web", "Web 网关", "接入层", "http://web:80/", "nginx", True),
    ("auth", "认证服务", "接入层", "http://auth-service:8000/health", "service", True),
    ("system", "平台管理", "接入层", "http://system-service:8000/health", "service", True),
    ("ingest", "接入网关", "接入层", "http://ingest-service:8000/health", "service", True),
    ("agent", "Agent 管控", "接入层", "http://agent-service:8000/health", "service", True),
    ("search", "检索服务", "查询层", "http://search-service:8000/health", "service", True),
    ("dashboard", "看板服务", "查询层", "http://dashboard-service:8000/health", "service", True),
    ("alarm", "告警服务", "查询层", "http://alarm-service:8000/health", "service", True),
    ("ai", "智能服务", "查询层", "http://ai-service:8000/health", "service", False),
]


def _os_auth() -> Optional[tuple]:
    user = os.getenv("SEARCH_USER") or os.getenv("OPENSEARCH_USER", "")
    pwd = os.getenv("SEARCH_PASSWORD") or os.getenv("OPENSEARCH_PASSWORD", "")
    return (user, pwd) if user and pwd else None


def _os_headers() -> Dict[str, str]:
    return {"Content-Type": "application/json"}


def _http_json(url: str, headers: Optional[Dict[str, str]] = None,
               auth: Optional[tuple] = None, timeout: float = 2.0):
    t0 = time.perf_counter()
    try:
        r = httpx.get(url, headers=headers, auth=auth, timeout=timeout, follow_redirects=False)
        latency = round((time.perf_counter() - t0) * 1000, 1)
        payload = None
        try:
            payload = r.json()
        except Exception:  # noqa: BLE001
            payload = r.text[:120] if r.text else ""
        return {"ok": r.status_code < 500, "code": r.status_code,
                "latencyMs": latency, "payload": payload, "error": None}
    except Exception as e:  # noqa: BLE001
        return {"ok": False, "code": None,
                "latencyMs": round((time.perf_counter() - t0) * 1000, 1),
                "payload": None, "error": f"{type(e).__name__}: {e}"[:180]}


def _tcp_check(host: str, port: int) -> Dict[str, Any]:
    t0 = time.perf_counter()
    try:
        with socket.create_connection((host, port), timeout=2):
            pass
        return {"ok": True, "latencyMs": round((time.perf_counter() - t0) * 1000, 1), "error": None}
    except Exception as e:  # noqa: BLE001
        return {"ok": False, "latencyMs": round((time.perf_counter() - t0) * 1000, 1),
                "error": f"{type(e).__name__}: {e}"[:180]}


def _service_item(item) -> Dict[str, Any]:
    key, name, group, url, kind, required = item
    if key == "system":
        # 自身探活不绕一圈 HTTP，避免自监测接口被自己的请求拖住。
        if db_mod.INIT_DB_ERROR:
            return _item(key, name, group, "fail", f"数据库初始化失败：{db_mod.INIT_DB_ERROR}", 0, kind)
        return _item(key, name, group, "ok", "平台管理服务运行中", 0, kind)
    res = _http_json(url, timeout=2.0)
    if not res["ok"]:
        status = "fail" if required else "warn"
        detail = "探活失败：" + (res['error'] or ('HTTP ' + str(res['code'] or '')))
    elif res["code"] != 200:
        status = "warn"
        detail = f"HTTP {res['code']}"
    else:
        payload = res["payload"] if isinstance(res["payload"], dict) else {}
        status = "warn" if payload.get("status") == "degraded" else "ok"
        detail = payload.get("status") or "服务运行中"
        if payload.get("storageMode"):
            detail += f"；写入模式 {payload['storageMode']}"
    return _item(key, name, group, status, detail, res["latencyMs"], kind)


def _item(key, name, group, status, detail, latency, kind, reason=None, **extra) -> Dict[str, Any]:
    data = {
        "id": key, "name": name, "group": group,
        "status": status, "statusText": STATUS_LABEL.get(status, status),
        "detail": detail, "latencyMs": latency, "kind": kind,
        **extra,
    }
    if reason is None and status in ("warn", "fail"):
        reason = detail
    data["reason"] = reason or ""
    return data


def _data_item(key, name, group, status, detail, latency, **extra) -> Dict[str, Any]:
    return _item(key, name, group, status, detail, latency, "data", **extra)


DB_VENDOR = (os.getenv("DB_VENDOR") or "").strip().lower()
if DB_FLAVOR == "mysql":
    DB_LABEL = "PolarDB MySQL" if DB_VENDOR in ("polardb", "polardb_mysql", "polardb-mysql") else "MySQL"
else:
    DB_LABEL = {"polardb": "PolarDB", "gaussdb": "GaussDB", "postgres": "PostgreSQL"}.get(DB_FLAVOR, "关系库")


def _check_pg() -> Dict[str, Any]:
    t0 = time.perf_counter()
    try:
        pg_query("SELECT 1")
        return _data_item("pg", DB_LABEL, "数据层", "ok",
                          f"{DB_LABEL} 连接正常", round((time.perf_counter() - t0) * 1000, 1),
                          flavor=DB_FLAVOR)
    except Exception as e:  # noqa: BLE001
        return _data_item("pg", DB_LABEL, "数据层", "fail", f"连接失败：{str(e)[:160]}",
                          round((time.perf_counter() - t0) * 1000, 1), flavor=DB_FLAVOR)


SEARCH_LABEL = "Elasticsearch"


def _check_os() -> Dict[str, Any]:
    res = _http_json(f"{SEARCH_URL}/_cluster/health", auth=_os_auth(), timeout=2.5)
    if not res["ok"]:
        return _data_item("es", SEARCH_LABEL, "数据层", "fail",
                          f"集群探活失败：{res['error'] or res['code']}", res["latencyMs"],
                          reason=f"集群探活失败：{res['error'] or res['code']}")
    payload = res["payload"] if isinstance(res["payload"], dict) else {}
    color = str(payload.get("status") or "").lower()
    status = {"green": "ok", "yellow": "warn", "red": "fail"}.get(color, "warn")
    nodes = payload.get("number_of_nodes", "—")
    primaries = payload.get("active_primary_shards", "—")
    unassigned = int(payload.get("unassigned_shards") or 0)
    reason = ""
    if status == "warn":
        explain = []
        shards = _http_json(
            f"{SEARCH_URL}/_cat/shards?format=json&h=index,prirep,state,unassigned.reason",
            auth=_os_auth(), timeout=2.5,
        )
        if shards["ok"] and isinstance(shards["payload"], list):
            shard_reasons = {
                str(x.get("unassigned.reason"))
                for x in shards["payload"]
                if str(x.get("state") or "").upper() == "UNASSIGNED" and x.get("unassigned.reason")
            }
            mapping = {
                "CLUSTER_RECOVERED": "集群恢复后副本待重新分配",
                "REPLICA_NOT_ASSIGNED": "副本没有可用节点承载",
                "ALLOCATION_FAILED": "分片分配失败",
                "NODE_LEFT": "节点离开导致副本待分配",
            }
            explain = [mapping.get(x, x) for x in sorted(shard_reasons)]
        reason = f"{unassigned} 个副本分片未分配" if unassigned else "存在副本分片未分配"
        if explain:
            reason += f"（{'；'.join(explain)}）"
        reason += f"；当前仅 {nodes} 个节点，没有额外节点承载副本，主分片 {primaries} 个正常"
        detail = f"集群 yellow，主分片 {primaries} 个正常，读写不受影响"
    elif status == "fail":
        reason = "存在未分配的主分片，部分索引数据不完整"
        detail = f"集群 red，节点 {nodes}，主分片 {primaries}，未分配分片 {unassigned}"
    else:
        detail = f"集群 green，节点 {nodes}，主分片 {primaries}"
    return _data_item("es", SEARCH_LABEL, "数据层", status, detail, res["latencyMs"],
                      reason=reason, clusterStatus=color, engine=SEARCH_ENGINE)


def _check_mq() -> Dict[str, Any]:
    """按 MQ_TYPE 选探活目标：rocketmq 探 NameServer，kafka 探 broker。

    直写形态下 MQ 不在链路上：即使配置了地址也只报"未启用"，
    否则会把一个根本没参与写入的中间件显示成"正常"，误导排障。
    """
    label = MQ_LABEL.get(MQ_TYPE, "消息队列")
    # 真正走 MQ 的三种形态：kafka / dual（双写，MQ 分支生效）/ mq（仅 MQ）
    if INGEST_STORAGE_MODE not in ("kafka", "dual", "mq"):
        # 直写形态下 MQ 不在链路上，但它仍是可切换的缓冲能力：
        # 像 Flink / ClickHouse 一样保留灰色节点，不能直接从拓扑消失。
        return _data_item("mq", label, "数据层", "unknown",
                          f"未启用（当前直写不经 MQ）；可切换 {label} 缓冲", 0,
                          enabled=False, standby=True, deployed=False, optional=True,
                          statusText="未启用（直写）")
    if MQ_TYPE == "rocketmq":
        host, _, port = ROCKETMQ_NAMESRV.partition(":")
        if not host:
            return _data_item("mq", "RocketMQ", "数据层", "warn",
                              "已选 RocketMQ，但未配置 ROCKETMQ_NAMESRV", 0, enabled=False)
        res = _tcp_check(host, int(port or 9876))
        return _data_item("mq", "RocketMQ", "数据层", "ok" if res["ok"] else "fail",
                          f"{ROCKETMQ_NAMESRV} {'可达' if res['ok'] else '不可达'}",
                          res["latencyMs"], enabled=True)
    if MQ_TYPE == "kafka":
        host, _, port = KAFKA_BROKER.partition(":")
        res = _tcp_check(host or "kafka", int(port or 9092))
        return _data_item("mq", "Kafka", "数据层", "ok" if res["ok"] else "fail",
                          f"{KAFKA_BROKER} {'可达' if res['ok'] else '不可达'}",
                          res["latencyMs"], enabled=True)
    if MQ_TYPE == "activemq":
        res = _tcp_check(ACTIVEMQ_HOST or "activemq", ACTIVEMQ_PORT)
        addr = f"{ACTIVEMQ_HOST or 'activemq'}:{ACTIVEMQ_PORT}"
        return _data_item("mq", "ActiveMQ", "数据层", "ok" if res["ok"] else "fail",
                          f"{addr}（STOMP） {'可达' if res['ok'] else '不可达'}",
                          res["latencyMs"], enabled=True)
    return _data_item("mq", "消息队列", "数据层", "ok",
                      "未启用（直写形态不经 MQ）", 0, enabled=False)


def _check_ch() -> Dict[str, Any]:
    user = os.getenv("CLICKHOUSE_USER", "ruilog")
    pwd = os.getenv("CLICKHOUSE_PASSWORD", "")
    res = _http_json(f"{CLICKHOUSE_HTTP_URL}/ping", auth=(user, pwd) if pwd else None, timeout=2.0)
    if not CH_ACTIVE:
        # AGG_ENGINE=os 时 CH 不在读写路径。探活成功说明容器已部署，标「待机」；
        # 探不通说明现场没装，仍保留一个灰色「未部署」节点——和 Flink 一样，
        # 让排障的人看得到「这个能力存在但没接入」，而不是从拓扑里消失。
        if not res["ok"]:
            return _data_item("ch", "ClickHouse", "数据层", "unknown",
                              f"未部署（AGG_ENGINE={AGG_ENGINE}，聚合走 ES）",
                              res["latencyMs"], enabled=False, standby=True, deployed=False,
                              optional=True, statusText="未部署（未启用）")
        return _data_item("ch", "ClickHouse", "数据层", "unknown",
                          f"已部署，待机（AGG_ENGINE={AGG_ENGINE}，聚合走 ES）",
                          res["latencyMs"], enabled=False, standby=True, deployed=True,
                          optional=True, statusText="未启用（待机）")
    if not res["ok"]:
        return _data_item("ch", "ClickHouse", "数据层", "fail",
                          f"探活失败：{res['error'] or res['code']}", res["latencyMs"])
    ok = str(res["payload"]).strip().lower().startswith("ok") or res["code"] == 200
    return _data_item("ch", "ClickHouse", "数据层", "ok" if ok else "warn",
                      "HTTP 探活正常" if ok else f"返回 {res['payload']}", res["latencyMs"])


def _check_redis() -> Dict[str, Any]:
    res = _tcp_check(REDIS_HOST, REDIS_PORT)
    return _data_item("redis", "Redis", "数据层", "ok" if res["ok"] else "fail",
                      f"{REDIS_HOST}:{REDIS_PORT} {'可达' if res['ok'] else '不可达'}", res["latencyMs"])


def _check_flink() -> Dict[str, Any]:
    if not FLINK_JOBMANAGER:
        # Flink 是可选计算形态：没配 JobManager 不代表版本不支持。
        # 像 ClickHouse 待机一样保留灰色节点，明确展示「未部署、未启用」。
        return _data_item("flink", "Flink 解析", "计算层", "unknown",
                          "未部署（未启用）；当前走内置消费端，配置 FLINK_JOBMANAGER 后可切换 Flink 计算", 0,
                          enabled=False, standby=True, deployed=False, optional=True,
                          statusText="未部署（未启用）")
    res = _http_json(f"http://{FLINK_JOBMANAGER}/overview", timeout=2.5)
    if not res["ok"]:
        return _data_item("flink", "Flink JobManager", "计算层", "warn",
                          f"探活失败：{res['error'] or res['code']}", res["latencyMs"])
    payload = res["payload"] if isinstance(res["payload"], dict) else {}
    running = payload.get("jobs-running", "—")
    slots = payload.get("slots-available", "—")
    return _data_item("flink", "Flink JobManager", "计算层", "ok",
                      f"运行作业 {running}，可用 slot {slots}", res["latencyMs"],
                      deployed=True, active=True, optional=True)


def _check_consumer() -> Dict[str, Any]:
    """无 Flink 现场的计算节点：ingest-service 内置 MQ 消费端。

    读 ingest 自己的 /health（mqConsumer 段），拿到真实消费/回写/失败计数，
    不再把「未启用的 Flink」当成计算层唯一成员。
    """
    if INGEST_STORAGE_MODE not in ("kafka", "dual", "mq"):
        return _data_item("consumer", "内置消费端", "计算层", "ok",
                          "未启用（直写形态不经 MQ）", 0, enabled=False)
    res = _http_json("http://ingest-service:8000/health", timeout=3.0)
    if not res["ok"]:
        return _data_item("consumer", "内置消费端", "计算层", "warn",
                          f"健康读取失败：{res['error'] or res['code']}", res["latencyMs"])
    payload = res["payload"] if isinstance(res["payload"], dict) else {}
    mc = payload.get("mqConsumer") or {}
    if not mc.get("enabled"):
        # Flink 现场由 Flink 计算，内置消费端不启动
        return _data_item("consumer", "内置消费端", "计算层", "ok",
                          "未启用（由 Flink 作业消费）", res["latencyMs"], enabled=False)
    failed = int(mc.get("failed") or 0)
    # 失败是否仍在持续：只认「最后一次错误晚于最后一次成功」。
    # ingest 侧成功写入会清空 lastError，这里再用时间戳兜底，避免一条历史报错
    # 或一个累计 failed 计数把状态永久钉在 warn。
    last_err = mc.get("lastError")
    err_ts = int(mc.get("lastErrTs") or 0)
    ok_ts = int(mc.get("lastOkTs") or 0)
    active_err = bool(last_err) and (not ok_ts or err_ts >= ok_ts)
    status = "warn" if active_err else "ok"
    p = payload.get("pipeline") or {}
    detail = f"已消费 {mc.get('consumed', 0)} / 回写 {mc.get('written', 0)}，队列 {mc.get('queues', 0)}"
    if failed and not active_err:
        detail += f"；历史失败 {failed} 次已自愈"
    if p:
        detail += f"；解析管线 {p.get('mode', '未知')}，规则 {p.get('rules', '—')} 条"
        if p.get("processed") is not None:
            detail += f"，累计处理 {p.get('processed')} 条"
    return _data_item("consumer", "内置计算", "计算层", status, detail,
                      res["latencyMs"], topic=mc.get("topic"), consumerGroup=mc.get("group"),
                      reason=(last_err or "")[:160] if active_err else "")


def _check_compute() -> Dict[str, Any]:
    """当前版本自研计算模块：直写形态为 ingest 解析管线。

    MQ 形态下同一个 ingest 进程里还有内置消费端，拓扑将其统一命名为
    「内置计算」，避免计算列出现两个活动节点、边方向来回穿插。
    """
    if FLINK_JOBMANAGER:
        return _data_item("compute", "内置计算", "计算层", "ok",
                          "未启用（由 Flink 承担）", 0, enabled=False)
    if INGEST_STORAGE_MODE in ("kafka", "mq"):
        # MQ 形态下由同一个 ingest 进程的内置消费端承担计算，避免在计算列
        # 同时画「内置计算」和「内置消费端」两个活动节点导致布局与边反向。
        return _data_item("compute", "内置计算", "计算层", "ok",
                          "未启用（由内置 MQ 消费端承担）", 0, enabled=False)
    res = _http_json("http://ingest-service:8000/health", timeout=3.0)
    if not res["ok"]:
        return _data_item("compute", "内置计算", "计算层", "warn",
                          f"健康读取失败：{res['error'] or res['code']}", res["latencyMs"])
    payload = res["payload"] if isinstance(res["payload"], dict) else {}
    p = payload.get("pipeline") or {}
    mode = str(p.get("mode") or "未知").lower()
    if mode == "off":
        return _data_item("compute", "内置计算", "计算层", "warn",
                          "解析管线已关闭（仅做字段归一）", res["latencyMs"], mode=mode)
    rules = p.get("rules")
    processed = p.get("processed")
    matched = p.get("matched")
    errors = int(p.get("errors") or 0)
    detail = f"解析管线 {mode}"
    if rules is not None:
        detail += f"，规则 {rules} 条"
    if processed is not None:
        detail += f"，累计处理 {processed} 条"
    if matched is not None:
        detail += f"，命中 {matched} 条"
    return _data_item("compute", "内置计算", "计算层",
                      "warn" if errors else "ok", detail, res["latencyMs"],
                      mode=mode, rules=rules, processed=processed,
                      matched=matched, errors=errors)


def collect_health() -> Dict[str, Any]:
    checks = []
    with ThreadPoolExecutor(max_workers=8) as pool:
        futures = [pool.submit(_service_item, item) for item in SERVICES]
        futures += [
            pool.submit(_check_pg), pool.submit(_check_os), pool.submit(_check_mq),
            pool.submit(_check_ch), pool.submit(_check_redis), pool.submit(_check_flink),
            pool.submit(_check_consumer), pool.submit(_check_compute),
        ]
        for f in futures:
            try:
                checks.append(f.result())
            except Exception as e:  # noqa: BLE001
                checks.append(_data_item("unknown", "未知组件", "未知", "unknown", str(e)[:160], 0))
    # 待机组（如 AGG_ENGINE=os 时仍在运行的 ClickHouse）保留在组件页，
    # 但状态是 unknown/未启用，不混进「正常」统计。
    checks = [c for c in checks if c.get("enabled", True) is not False or c.get("standby")]
    order = {"接入层": 1, "数据层": 2, "计算层": 3, "查询层": 4}
    checks.sort(key=lambda x: (order.get(x["group"], 9), x["name"]))
    summary = {
        "total": len(checks),
        "ok": sum(1 for c in checks if c["status"] == "ok"),
        "warn": sum(1 for c in checks if c["status"] == "warn"),
        "fail": sum(1 for c in checks if c["status"] == "fail"),
        "unknown": sum(1 for c in checks if c["status"] == "unknown"),
    }
    return {
        "items": checks,
        "summary": summary,
        # unknown（例如已部署但未启用的待机组）不能算整体正常，否则又会出现
        # 「未启用却标正常」。有 unknown 时整体至少给 warn。
        "status": "fail" if summary["fail"] else ("warn" if (summary["warn"] or summary["unknown"]) else "ok"),
        "updatedAt": to_cst_str(datetime.now(timezone.utc)),
    }


def _scope(tenant: Optional[str], user: Dict[str, Any], *, allow_all: bool = True) -> str:
    current = user.get("tenant_code") or ""
    if not tenant:
        return current
    if tenant == "all":
        if not allow_all or user.get("role_key") != "platform_admin":
            raise HTTPException(status_code=403, detail="只有平台管理员可以查看全部租户")
        return "all"
    if user.get("role_key") != "platform_admin" and tenant != current:
        raise HTTPException(status_code=403, detail="无权查看其他租户")
    return tenant


def _os_index_stats(index: str) -> Dict[str, Any]:
    try:
        r = httpx.get(
            f"{SEARCH_URL}/_cat/indices/{index}",
            params={"format": "json", "h": "index,docs.count,store.size,health,status"},
            auth=_os_auth(), timeout=2.5,
        )
        if r.status_code == 404:
            return {"exists": False, "rows": []}
        r.raise_for_status()
        return {"exists": True, "rows": r.json()}
    except Exception as e:  # noqa: BLE001
        return {"exists": False, "error": str(e)[:160], "rows": []}


def _os_recent_counts(index: str) -> Dict[str, Any]:
    now = datetime.now(timezone.utc)
    gte = (now - timedelta(minutes=15)).strftime("%Y-%m-%dT%H:%M:%S.%f")[:-3] + "Z"
    body = {
        "size": 0,
        "query": {"range": {"@timestamp": {"gte": gte, "lte": now.strftime("%Y-%m-%dT%H:%M:%S.%f")[:-3] + "Z"}}},
        "aggs": {
            "hosts": {"terms": {"field": "host", "size": 200}},
            "tenants": {"terms": {"field": "tenant_id", "size": 100}},
        },
    }
    try:
        r = httpx.post(f"{SEARCH_URL}/{index}/_search", json=body,
                       headers=_os_headers(), auth=_os_auth(), timeout=4.0)
        r.raise_for_status()
        data = r.json()
        total = (data.get("hits", {}).get("total") or {}).get("value", 0)
        hosts = {b["key"]: b["doc_count"] for b in data.get("aggregations", {}).get("hosts", {}).get("buckets", [])}
        tenants = {b["key"]: b["doc_count"] for b in data.get("aggregations", {}).get("tenants", {}).get("buckets", [])}
        return {"total": total, "hosts": hosts, "tenants": tenants, "windowMinutes": 15}
    except Exception as e:  # noqa: BLE001
        return {"total": 0, "hosts": {}, "tenants": {}, "windowMinutes": 15, "error": str(e)[:160]}


def _agents(tenant: str) -> List[Dict[str, Any]]:
    # EXTRACT(EPOCH FROM now()-last_seen) 是 PostgreSQL 写法，MySQL 5.7 不认；
    # 这里只取原始 last_seen，在 Python 里按 UTC 计算心跳间隔，双方言一致。
    try:
        if tenant == "all":
            rows = pg_query(
                """SELECT hostname, tenant_id, version, last_seen, status_override
                     FROM agents ORDER BY tenant_id, hostname"""
            )
        else:
            rows = pg_query(
                """SELECT hostname, tenant_id, version, last_seen, status_override
                     FROM agents WHERE tenant_id=%s ORDER BY hostname""",
                (tenant,),
            )
    except Exception:  # noqa: BLE001
        return []
    out = []
    now = datetime.now(timezone.utc)
    for r in rows:
        last_seen = r.get("last_seen")
        gap = None
        # 兼容调用方直接给出 gap_sec 的场景（旧接口/测试桩）；真实查询不带该列。
        if r.get("gap_sec") is not None:
            gap = float(r["gap_sec"])
        elif last_seen:
            try:
                # MySQL/旧 PG 迁移数据统一存 UTC naive；PG 原生连接可能返回 aware。
                seen = last_seen if last_seen.tzinfo else last_seen.replace(tzinfo=timezone.utc)
                gap = max(0.0, (now - seen).total_seconds())
            except Exception:  # noqa: BLE001
                gap = None
        override = r.get("status_override")
        if override:
            status, reason = "warn", f"人工置为「{override}」"
        elif gap is None:
            status, reason = "fail", "从未收到心跳"
        elif gap > 300:
            status, reason = "fail", f"已 {round(gap / 60, 1)} 分钟无心跳"
        elif gap > 120:
            status, reason = "warn", f"{round(gap)} 秒前收到心跳"
        else:
            status, reason = "ok", f"{round(gap)} 秒前收到心跳"
        out.append({
            "hostname": r["hostname"], "tenant": r["tenant_id"],
            "version": r.get("version") or "—",
            "lastSeen": to_cst_str(r.get("last_seen")),
            "gapSec": round(gap, 1) if gap is not None else None,
            "status": status, "reason": reason,
        })
    return out


def _enabled_tenants(tenant: str) -> List[Dict[str, Any]]:
    if tenant == "all":
        rows = pg_query("SELECT code, name FROM tenants WHERE enabled ORDER BY id")
    else:
        rows = pg_query("SELECT code, name FROM tenants WHERE enabled AND code=%s", (tenant,))
    return [dict(r) for r in rows]


def _index_rows(tenant: str) -> Dict[str, Dict[str, Any]]:
    rows = _os_index_stats(f"logs-{tenant}")["rows"] if tenant != "all" else []
    return {r.get("index"): r for r in rows}


def build_topology(tenant: str) -> Dict[str, Any]:
    health = collect_health()
    health_map = {h["id"]: h for h in health["items"]}
    agents = _agents(tenant)
    tenants = _enabled_tenants(tenant)
    recent = _os_recent_counts(f"logs-{tenant}" if tenant != "all" else "logs-*")
    index_map = {t["code"]: _index_rows(t["code"]) for t in tenants}

    nodes: List[Dict[str, Any]] = []
    edges: List[Dict[str, Any]] = []

    def add_node(node_id, label, layer, category, status, status_text, meta=None):
        nodes.append({
            "id": node_id, "label": label, "layer": layer, "category": category,
            "status": status, "statusText": status_text, "meta": meta or {},
        })

    # 采集器
    for a in agents:
        node_id = f"collector:{a['tenant']}:{a['hostname']}"
        add_node(node_id, a["hostname"], "collector", "采集器", a["status"], a["reason"],
                 {"tenant": a["tenant"], "version": a["version"], "lastSeen": a["lastSeen"],
                  "recent15m": recent["hosts"].get(a["hostname"], 0)})
    # 固定组件节点
    for sid, label, layer, cat in (
        ("agent", "Agent 管控", "control", "管控"),
        ("ingest", "接入网关", "gateway", "接入"),
        ("mq", MQ_LABEL.get(MQ_TYPE, "消息队列"), "buffer", "缓冲"),
        ("redis", "Redis 心跳缓存", "storage", "缓存"),
        ("flink", "Flink 解析", "compute", "计算"),
        ("es", SEARCH_LABEL, "storage", "存储"),
        ("ch", "ClickHouse", "storage", "存储"),
        ("pg", DB_LABEL, "storage", "存储"),
        ("search", "检索服务", "query", "查询"),
        ("dashboard", "看板服务", "query", "查询"),
        ("alarm", "告警服务", "query", "查询"),
        ("ai", "智能服务", "query", "查询"),
        ("system", "平台管理", "platform", "平台"),
        ("auth", "认证服务", "platform", "平台"),
        ("web", "Web 展示", "web", "展示"),
    ):
        # 未部署/未参与链路的可选组件不能留成「未探活」空节点；
        # 但 Flink / MQ 是可选能力：像 ClickHouse 待机一样保留灰色节点，
        # 表示版本仍支持通过配置切到对应链路，而不是把能力隐藏掉。
        if sid == "flink" and not FLINK_JOBMANAGER:
            h = health_map.get("flink") or {}
            add_node("flink", "Flink（未部署）", "compute", "计算",
                     h.get("status", "unknown"), h.get("statusText") or "未部署（未启用）",
                     {"detail": h.get("detail", "未部署（未启用）；当前走内置消费端，后续可切换 Flink 计算"),
                      "active": False, "deployed": False, "optional": True})
            continue
        if sid == "mq" and INGEST_STORAGE_MODE not in ("kafka", "dual", "mq"):
            h = health_map.get("mq") or {}
            add_node("mq", f"{label}（未启用）", "buffer", "缓冲",
                     h.get("status", "unknown"), h.get("statusText") or "未启用（直写）",
                     {"detail": h.get("detail", f"当前直写形态不经 {label}；可切换 MQ 缓冲"),
                      "active": False, "deployed": False, "optional": True})
            continue
        # ClickHouse 只有在 AGG_ENGINE=ch 时才在当前读写路径上；AGG_ENGINE=os 时
        # 即使容器还跑着，也不该画出「聚合直写/聚合读取」的幽灵链路。
        h = health_map.get(sid)
        if sid == "ch" and not CH_ACTIVE and not (h and h.get("standby")):
            continue
        if h and h.get("enabled", True) is False and not h.get("standby"):
            continue
        if sid == "ch" and h and h.get("standby"):
            if not h.get("deployed"):
                # 未部署也保留灰色节点（前端会把 active=false 且无边节点置顶），
                # 与 Flink 的处理保持一致：能力可见、链路不参与。
                add_node("ch", "ClickHouse（未部署）", layer, cat, h["status"], h["statusText"],
                         {"detail": h.get("detail", ""), "reason": h.get("reason", ""),
                          "active": False, "deployed": False, "optional": True})
                continue
            add_node("ch", "ClickHouse（待机）", layer, cat, h["status"], h["statusText"],
                     {"detail": h.get("detail", ""), "reason": h.get("reason", ""),
                      "active": False, "deployed": True, "optional": True})
            continue
        if h:
            add_node(sid, h["name"], layer, cat, h["status"], h["statusText"],
                     {"detail": h["detail"], "reason": h.get("reason", "")})
        else:
            add_node(sid, label, layer, cat, "unknown", "未探活", {})

    # 租户与索引
    for t in tenants:
        code = t["code"]
        idx = index_map.get(code, {})
        row = idx.get(f"logs-{code}") or (list(idx.values())[0] if idx else {})
        docs = int(row.get("docs.count", 0) or 0) if row else 0
        idx_status = "ok" if row else "fail"
        idx_health = str(row.get("health") or "").lower()
        if idx_health == "yellow":
            idx_status = "warn"
        add_node(f"tenant:{code}", t["name"], "tenant", "租户", idx_status,
                 f"{docs} 条文档" if row else "索引不存在",
                 {"tenant": code, "index": f"logs-{code}", "docs": docs, "recent15m": recent["tenants"].get(code)})
        add_node(f"index:{code}", f"logs-{code}", "index", "索引", idx_status,
                 row.get("health", "—") if row else "未创建", {"docs": docs})

    # 边：采集器 → 接入 / 管控
    for a in agents:
        cid = f"collector:{a['tenant']}:{a['hostname']}"
        edges.append({"source": cid, "target": "ingest", "label": "日志上报",
                      "status": a["status"], "metric": f"近15分钟 {recent['hosts'].get(a['hostname'], 0)} 条"})
        edges.append({"source": cid, "target": "agent", "label": "心跳",
                      "status": a["status"], "metric": a["reason"]})

    # 数据链路：以 INGEST_STORAGE_MODE 为准（不能从 health 文案里猜，
    # 'kafkaWriter' 出现在直写形态的健康详情里，会把链路误判成走 MQ）
    # 拓扑必须照真实链路画：MQ 只在 kafka/dual/mq 形态参与写入；
    # 内置消费端（无 Flink 现场）把 MQ 直接回写 ES/CH，有 Flink 时才画 Flink 中转。
    mq_on = INGEST_STORAGE_MODE in ("kafka", "dual", "mq")
    # 配了 JobManager 就是已部署的 Flink 计算节点；探活失败应显示该节点异常，
    # 不能因为 unhealthy 就悄悄切成内置消费端，掩盖真实拓扑。
    flink_on = bool(FLINK_JOBMANAGER)
    ch_on = CH_ACTIVE and bool((health_map.get("ch") or {}).get("enabled", True))
    if mq_on and not flink_on:
        hc = health_map.get("consumer")
        add_node("consumer", "内置计算", "compute", "计算",
                 (hc or {}).get("status", "unknown"),
                 (hc or {}).get("detail", "MQ 消费 → ES/CH"),
                 {"detail": (hc or {}).get("detail", ""), "reason": (hc or {}).get("reason", "")})

    # 当前版本的“自己的计算模块”：无论直写还是 MQ 形态，解析管线都在 ingest
    # 内完成归一、grok 抽取、字段映射；必须作为计算层节点展示，不能整列消失。
    compute_on = not mq_on and not flink_on
    if compute_on:
        hc = health_map.get("compute")
        add_node("compute", "内置计算", "compute", "计算",
                 (hc or {}).get("status", "unknown"),
                 (hc or {}).get("statusText") or (hc or {}).get("detail", "解析管线运行中"),
                 {"detail": (hc or {}).get("detail", ""),
                  "mode": (hc or {}).get("mode", ""),
                  "rules": (hc or {}).get("rules"),
                  "processed": (hc or {}).get("processed"),
                  "matched": (hc or {}).get("matched")})

    node_ids = {n["id"] for n in nodes}

    def edge(s, t, label, metric=""):
        # 边只在两端节点都实际存在时生成，避免固定模板把未部署组件接进拓扑。
        if s not in node_ids or t not in node_ids:
            return
        edges.append({
            "source": s, "target": t, "label": label,
            "status": "warn" if any((health_map.get(x) or {}).get("status") in ("warn", "unknown") for x in (s, t)) else
                      ("fail" if any((health_map.get(x) or {}).get("status") == "fail" for x in (s, t)) else "ok"),
            "metric": metric,
        })
    if mq_on:
        if "compute" in node_ids:
            edge("ingest", "compute", "解析/归一", f"近15分钟 {recent['total']} 条")
            edge("compute", "mq", "写入缓冲", f"近15分钟 {recent['total']} 条")
        else:
            edge("ingest", "mq", "写入缓冲", f"近15分钟 {recent['total']} 条")
        if flink_on:
            edge("mq", "flink", "流式解析")
            edge("flink", "es", "写入索引", f"近15分钟 {recent['total']} 条")
            if ch_on:
                edge("flink", "ch", "聚合写入", f"近15分钟 {recent['total']} 条")
        else:
            # 无 Flink 现场：ingest 内置消费端是真实计算节点，画成 MQ → 消费端 → ES/CH
            consumed = (health_map.get("consumer") or {}).get("detail") or ""
            edge("mq", "consumer", "消息拉取/解析", consumed)
            edge("consumer", "es", "明细回写", f"近15分钟 {recent['total']} 条")
            if ch_on:
                edge("consumer", "ch", "聚合回写", f"近15分钟 {recent['total']} 条")
    if not mq_on or INGEST_STORAGE_MODE == "dual":
        # 直写形态（或 dual 双写）：ES 存明细、CH 存聚合，两条边都要画出来。
        # 直写形态先经过内置解析管线，再落 ES；把计算步骤画成真实节点。
        if "compute" in node_ids:
            edge("ingest", "compute", "解析/归一", f"近15分钟 {recent['total']} 条")
            edge("compute", "es", "明细直写", f"近15分钟 {recent['total']} 条")
            if ch_on:
                edge("compute", "ch", "聚合直写", f"近15分钟 {recent['total']} 条")
        else:
            edge("ingest", "es", "明细直写", f"近15分钟 {recent['total']} 条")
            if ch_on:
                edge("ingest", "ch", "聚合直写", f"近15分钟 {recent['total']} 条")
    # Redis 在当前版本只承担 Agent 心跳缓存：agent-service 写入后回读（列表/详情），
    # 不参与日志检索主链路，所以画成 Agent 的双向依赖，而不是主数据流节点。
    edge("agent", "redis", "心跳写入", "采集器在线状态/最近心跳")
    edge("redis", "agent", "心跳回读", "Agent 列表/详情的在线判定")
    edge("ingest", "pg", "台账/审计")
    edge("agent", "pg", "采集器台账")
    edge("es", "search", "索引查询")
    edge("es", "dashboard", "聚合查询")
    edge("es", "alarm", "规则判定")
    if ch_on:
        edge("ch", "dashboard", "聚合读取")
    edge("pg", "system", "元数据")
    edge("pg", "auth", "账号数据")
    edge("search", "web", "API")
    edge("dashboard", "web", "API")
    edge("alarm", "web", "API")
    edge("ai", "web", "API")
    edge("system", "web", "API")
    edge("auth", "web", "API")
    edge("agent", "web", "API")
    edge("ingest", "web", "API")

    for t in tenants:
        code = t["code"]
        # 采集器到租户：按心跳租户归属；多 namespace 场景后续可用映射表细化
        for a in agents:
            if a["tenant"] == code:
                edges.append({"source": f"collector:{code}:{a['hostname']}", "target": f"tenant:{code}",
                              "label": "归属", "status": a["status"],
                              "metric": "心跳租户"})
        edges.append({"source": f"tenant:{code}", "target": f"index:{code}", "label": "写入索引",
                      "status": (health_map.get("es") or {}).get("status", "unknown"),
                      "metric": f"近15分钟 {recent['tenants'].get(code, 0)} 条"})
        edges.append({"source": "es", "target": f"index:{code}", "label": "存储",
                      "status": (health_map.get("es") or {}).get("status", "unknown"), "metric": ""})

    summary = {
        "collectors": len(agents),
        "online": sum(1 for a in agents if a["status"] == "ok"),
        "offline": sum(1 for a in agents if a["status"] == "fail"),
        "tenants": len(tenants),
        "recent15m": recent["total"],
        "nodes": len(nodes),
        "edges": len(edges),
    }
    return {
        "nodes": nodes, "edges": edges, "summary": summary,
        "health": health["summary"], "tenant": tenant,
        "updatedAt": to_cst_str(datetime.now(timezone.utc)),
    }


class DiagnoseIn(BaseModel):
    tenant: Optional[str] = None
    hostname: Optional[str] = None


def _check(key: str, title: str, status: str, detail: str,
           evidence: Optional[Dict[str, Any]] = None, action: str = "") -> Dict[str, Any]:
    return {"key": key, "title": title, "status": status,
            "statusText": STATUS_LABEL.get(status, status),
            "detail": detail, "evidence": evidence or {}, "action": action}


def _recent_iso(minutes: int = 15):
    now = datetime.now(timezone.utc)
    return now, (now - timedelta(minutes=minutes))


def run_diagnose(tenant: str, hostname: Optional[str], authorization: Optional[str]) -> Dict[str, Any]:
    started = time.perf_counter()
    health = collect_health()
    health_map = {h["id"]: h for h in health["items"]}
    agents = _agents(tenant)
    selected = next((a for a in agents if a["hostname"] == hostname), None) if hostname else (agents[0] if agents else None)
    checks: List[Dict[str, Any]] = []

    if not agents:
        checks.append(_check("collector_registered", "采集器注册", "fail",
                             "当前租户没有任何采集器心跳记录",
                             {"tenant": tenant}, "先部署采集器/主机 Agent，并确认心跳地址可达"))
    else:
        checks.append(_check("collector_registered", "采集器注册", "ok",
                             f"发现 {len(agents)} 个采集器心跳", {"collectors": [a["hostname"] for a in agents]}))
    if selected:
        checks.append(_check("collector_heartbeat", "采集器心跳", selected["status"],
                             f"{selected['hostname']}：{selected['reason']}",
                             {"lastSeen": selected["lastSeen"], "version": selected["version"],
                              "gapSec": selected["gapSec"]},
                             "检查采集器 Pod/进程与到 agent-service 的网络"))
    else:
        checks.append(_check("collector_heartbeat", "采集器心跳", "skip",
                             "没有可用的采集器，跳过心跳检查"))

    # 凭证：log_collectors.tenant_allow 是 JSONB 数组
    try:
        cred_count = pg_scalar(
            "SELECT COUNT(*) FROM log_collectors WHERE tenant_allow @> %s::jsonb",
            (json.dumps([tenant], ensure_ascii=False),),
        )
    except Exception:  # noqa: BLE001
        cred_count = None
    checks.append(_check("collector_credential", "采集凭证", "ok" if cred_count else "warn",
                         f"租户可用凭证 {cred_count if cred_count is not None else '查询失败'} 个",
                         {"tenantAllow": tenant},
                         "在 Agent 管理中重新签发接入包"))

    ns_rows = pg_query("SELECT namespace FROM namespace_tenant WHERE tenant=%s ORDER BY namespace", (tenant,))
    ns_list = [r["namespace"] for r in ns_rows]
    checks.append(_check("namespace_mapping", "Namespace 归属映射", "ok" if ns_list else "warn",
                         "已映射：" + "、".join(ns_list) if ns_list else "未配置 Namespace 映射；容器日志会被拒收，主机日志不受影响",
                         {"namespaces": ns_list},
                         "平台管理 → 租户管理 → Namespace 映射"))

    host_count = pg_scalar("SELECT COUNT(*) FROM hosts WHERE tenant=%s", (tenant,))
    checks.append(_check("host_ledger", "主机台账", "ok" if host_count else "warn",
                         f"台账主机 {host_count or 0} 台", {"tenant": tenant},
                         "数据接入 → 主机台账（host-agent 场景必须登记）"))

    ingest = health_map.get("ingest", {})
    checks.append(_check("ingest_gateway", "接入网关", ingest.get("status", "unknown"),
                         ingest.get("detail", "无探活结果"), {"latencyMs": ingest.get("latencyMs")},
                         "检查 ingest-service 与 /ingest/collector"))
    mq = health_map.get("mq", {})
    es_health = health_map.get("es", {})
    ch_health = health_map.get("ch", {})
    # 写入模式以 INGEST_STORAGE_MODE 为准；直写形态下 MQ/Flink 不参与链路，不能拿它们判故障
    # kafka/dual/mq 三种形态都走 MQ 主干，不能再判成「直写存储」
    mode = "mq" if INGEST_STORAGE_MODE in ("kafka", "dual", "mq") else "direct"
    # 聚合存储是否在当前路径：AGG_ENGINE=os 时不检查 CH，也不把它写进明细/判定。
    ch_ok = (not CH_ACTIVE) or ch_health.get("status") == "ok"
    ch_detail = f"；聚合 {ch_health.get('detail', '无探活结果')}" if CH_ACTIVE else ""
    if mode == "mq":
        consumer = health_map.get("consumer") or health_map.get("flink") or {}
        detail = f"明细 {es_health.get('detail', '无探活结果')}{ch_detail}"
        if consumer:
            detail = f"{consumer.get('name')}：{consumer.get('detail')}；" + detail
        both_ok = (es_health.get("status") == "ok" and ch_ok
                   and consumer.get("status") in (None, "ok"))
        advice = ("检查 MQ 消费端与 Elasticsearch/CSS 回写链路"
                  + ("、ClickHouse 回写链路" if CH_ACTIVE else ""))
        if "yellow" in str(es_health.get("detail", "")):
            advice = ("ES 集群 yellow：单节点没有副本分片可分配，读写不受影响；"
                      "将索引副本数设为 0 或扩容节点即可消警，不是写入失败")
        checks.append(_check("write_buffer", "存储回写", "ok" if both_ok else "warn",
                             detail, {"storageMode": INGEST_STORAGE_MODE, "aggEngine": AGG_ENGINE,
                                      "mq": mq.get("status"), "consumer": consumer.get("status")},
                             advice))
    else:
        detail = f"明细 {es_health.get('detail', '无探活结果')}{ch_detail}"
        both_ok = es_health.get("status") == "ok" and ch_ok
        checks.append(_check("write_buffer", "直写存储", "ok" if both_ok else "warn",
                             detail, {"storageMode": "direct", "aggEngine": AGG_ENGINE},
                             "检查 Elasticsearch/CSS 写入链路"
                             + ("与 ClickHouse 聚合写入链路" if CH_ACTIVE else "")))

    idx = _os_index_stats(f"logs-{tenant}")
    checks.append(_check("index_exists", "目标索引", "ok" if idx.get("exists") else "fail",
                         f"logs-{tenant} 已创建" if idx.get("exists") else f"logs-{tenant} 不存在或不可读",
                         {"rows": idx.get("rows", []), "error": idx.get("error")},
                         "确认租户已初始化索引，或首条日志已成功写入"))

    recent = _os_recent_counts(f"logs-{tenant}")
    if recent.get("error"):
        recent_status, recent_detail = "warn", "检索集群聚合失败：" + recent["error"]
    elif recent.get("total", 0) > 0:
        recent_status, recent_detail = "ok", f"近 15 分钟写入 {recent['total']} 条"
    else:
        recent_status, recent_detail = "fail", "近 15 分钟没有新日志写入"
    checks.append(_check("recent_write", "最近写入", recent_status, recent_detail,
                         {"total": recent.get("total", 0), "hosts": recent.get("hosts", {})},
                         "检查采集器输入路径、namespace/host 归属与 ingest 拒收审计"))

    now, frm = _recent_iso(15)
    search_ok, search_detail, search_evidence = False, "检索服务不可达", {}
    if authorization:
        try:
            r = httpx.post(
                "http://search-service:8000/query",
                json={"tenant": tenant, "page": 1, "pageSize": 1,
                      "timeRange": {"from": frm.strftime("%Y-%m-%dT%H:%M:%S.%f")[:-3] + "Z",
                                    "to": now.strftime("%Y-%m-%dT%H:%M:%S.%f")[:-3] + "Z"}},
                headers={"Authorization": authorization}, timeout=4.0,
            )
            if r.status_code == 200:
                data = r.json()
                total = data.get("total", 0)
                search_ok = True
                search_detail = f"检索回读正常，命中 {total} 条"
                search_evidence = {"total": total, "index": data.get("index")}
            else:
                search_detail = f"检索接口 HTTP {r.status_code}"
        except Exception as e:  # noqa: BLE001
            search_detail = f"检索接口异常：{str(e)[:120]}"
    checks.append(_check("query_readback", "检索回读", "ok" if search_ok else "warn",
                         search_detail, search_evidence, "检查 search-service 与索引权限"))

    web = health_map.get("web", {})
    checks.append(_check("web_access", "Web 展示", web.get("status", "unknown"),
                         web.get("detail", "无探活结果"), {"latencyMs": web.get("latencyMs")},
                         "检查 web/nginx 与后端 API 路由"))

    summary = {
        "total": len(checks),
        "ok": sum(1 for c in checks if c["status"] == "ok"),
        "warn": sum(1 for c in checks if c["status"] == "warn"),
        "fail": sum(1 for c in checks if c["status"] == "fail"),
        "skip": sum(1 for c in checks if c["status"] == "skip"),
    }
    overall = "fail" if summary["fail"] else ("warn" if summary["warn"] else "ok")
    return {
        "tenant": tenant, "hostname": selected["hostname"] if selected else (hostname or ""),
        "summary": summary, "overall": overall,
        "durationMs": round((time.perf_counter() - started) * 1000, 1),
        "checks": checks,
        "updatedAt": to_cst_str(datetime.now(timezone.utc)),
    }


@router.get("/health")
def monitor_health(user: Dict[str, Any] = Depends(require("monitor", "view"))):
    # 与 /health 一样触发启动期初始化失败的自愈，避免自监测一直挂红字
    db_mod.ensure_db_ready()
    return collect_health()


@router.get("/topology")
def monitor_topology(tenant: Optional[str] = None,
                     user: Dict[str, Any] = Depends(require("monitor", "view"))):
    effective = _scope(tenant, user)
    return build_topology(effective)


@router.get("/collectors")
def monitor_collectors(tenant: Optional[str] = None,
                       user: Dict[str, Any] = Depends(require("monitor", "view"))):
    effective = _scope(tenant, user)
    return {"tenant": effective, "items": _agents(effective),
            "updatedAt": to_cst_str(datetime.now(timezone.utc))}


@router.post("/diagnose")
def monitor_diagnose(req: DiagnoseIn, request: Request,
                     user: Dict[str, Any] = Depends(require("monitor", "diagnose"))):
    effective = _scope(req.tenant, user, allow_all=False)
    result = run_diagnose(effective, (req.hostname or "").strip() or None,
                          request.headers.get("authorization"))
    write_audit(
        user, "自监测诊断", target=effective,
        detail={"hostname": result["hostname"], "overall": result["overall"],
                "checks": {c["key"]: c["status"] for c in result["checks"]}},
        ip=client_ip(request.headers.get("x-forwarded-for"), request.client.host if request.client else ""),
    )
    return result
