"""ingest-service —— ClickHouse 明细写入（检索用 ES + 聚合用 CH 的组合形态）。

为什么需要这条链路：
    云上最终形态是「ES 存明细做检索、ClickHouse 存明细做聚合」，两者都要有数据。
    原来 CH 只由 Flink 作业写，集群内不跑 Flink 时（apps-only 形态）CH 是空的，
    看板的趋势/分布就只能退化成扫 ES。这里让 ingest 在 AGG_ENGINE=ch 时直写 CH，
    把「无 Flink 也能出聚合」这条路径补齐。

实现选择：
    - 不用 clickhouse-driver（需要原生 9000 端口），走 HTTP 8123 + JSONEachRow，
      和 dashboard-service 的读路径同一套协议，云上安全组只放一个端口就够。
    - 幂等：event_id 与 ES/Kafka 一致，repr(ReplacingMergeTree) 按 (tenant, ts, event_id)
      去重，重复上报不会让聚合翻倍。
"""

import hashlib
import json
import os
from datetime import datetime, timezone
from typing import Any, Dict, List, Optional

import httpx

CH_HOST = os.getenv("CLICKHOUSE_HOST", "")
CH_PORT = os.getenv("CLICKHOUSE_PORT", "8123")
CH_DB = os.getenv("CLICKHOUSE_DB", "ruilog")
CH_USER = os.getenv("CLICKHOUSE_USER", "ruilog")
CH_PASSWORD = os.getenv("CLICKHOUSE_PASSWORD", "")
CH_TABLE = "logs"


def enabled() -> bool:
    """只有显式配了 CH 地址、且聚合引擎指向 CH 时才写。"""
    return bool(CH_HOST) and os.getenv("AGG_ENGINE", "os").strip().lower() == "ch"


def _base_url() -> str:
    url = os.getenv("CLICKHOUSE_HTTP_URL", "").strip()
    if url:
        return url.rstrip("/")
    return f"http://{CH_HOST}:{CH_PORT}"


def _event_id(d: Dict[str, Any], tenant: str) -> str:
    """确定性 ID：与 kafka_writer 同口径，保证 ES/CH/MQ 三处可对齐去重。"""
    raw = "|".join([
        tenant,
        str(d.get("@timestamp") or ""),
        str(d.get("trace_id") or d.get("traceId") or ""),
        str(d.get("source") or ""),
        str(d.get("host") or ""),
        str(d.get("message") or ""),
        str(d.get("seq") or ""),
    ])
    return hashlib.sha1(raw.encode("utf-8")).hexdigest()[:20]


def _ts(value: Any) -> str:
    """把 @timestamp 归一化成 CH DateTime64 能吃的 'YYYY-MM-DD HH:MM:SS.mmm'（UTC）。"""
    if isinstance(value, (int, float)):
        dt = datetime.fromtimestamp(float(value) / 1000.0, tz=timezone.utc)
    else:
        text = str(value or "").replace("Z", "+00:00")
        try:
            dt = datetime.fromisoformat(text)
        except ValueError:
            dt = datetime.now(timezone.utc)
        if dt.tzinfo is None:
            dt = dt.replace(tzinfo=timezone.utc)
        dt = dt.astimezone(timezone.utc)
    return dt.strftime("%Y-%m-%d %H:%M:%S.%f")[:-3]


def _row(d: Dict[str, Any], tenant: str) -> Dict[str, Any]:
    attrs = d.get("attrs")
    if attrs is not None and not isinstance(attrs, str):
        attrs = json.dumps(attrs, ensure_ascii=False)
    return {
        "event_id": str(d.get("event_id") or _event_id(d, tenant)),
        "tenant_id": tenant,
        "ts": _ts(d.get("@timestamp")),
        "level": str(d.get("level") or ""),
        "source": str(d.get("source") or ""),
        "host": str(d.get("host") or ""),
        "log_class": str(d.get("log_class") or ""),
        "source_type": str(d.get("source_type") or ""),
        "app": str(d.get("app") or ""),
        "instance": str(d.get("instance") or ""),
        "facility": str(d.get("facility") or ""),
        "severity": int(d.get("severity") or 0),
        "trace_id": str(d.get("trace_id") or d.get("traceId") or ""),
        "status": int(d.get("status") or 0),
        "message": str(d.get("message") or ""),
        "attrs": attrs or "{}",
        "ver": 1,
    }


def publish(docs: List[Dict[str, Any]], tenant: str, timeout: float = 5.0) -> int:
    """批量写入 CH，返回写入行数；失败抛异常由调用方决定是否降级。"""
    if not enabled() or not docs:
        return 0
    payload = "\n".join(json.dumps(_row(d, tenant), ensure_ascii=False) for d in docs)
    params = {
        "query": f"INSERT INTO {CH_DB}.{CH_TABLE} FORMAT JSONEachRow",
        "date_time_input_format": "best_effort",
    }
    auth = (CH_USER, CH_PASSWORD) if CH_USER else None
    resp = httpx.post(f"{_base_url()}/", params=params, content=payload.encode("utf-8"),
                      auth=auth, timeout=timeout)
    resp.raise_for_status()
    return len(docs)


def health() -> Dict[str, Any]:
    if not CH_HOST:
        return {"enabled": False, "reason": "未配置 CLICKHOUSE_HOST"}
    try:
        auth = (CH_USER, CH_PASSWORD) if CH_USER else None
        resp = httpx.post(f"{_base_url()}/", params={"query": "SELECT version()"},
                          auth=auth, timeout=3)
        resp.raise_for_status()
        return {"enabled": enabled(), "url": _base_url(), "version": resp.text.strip()}
    except Exception as e:  # noqa: BLE001
        return {"enabled": enabled(), "url": _base_url(), "error": f"{type(e).__name__}: {e}"}
