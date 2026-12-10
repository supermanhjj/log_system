"""ingest-service —— 数据接入 / 数据源管理后端。

对应原型 DAT-0501（老版内容/05-高保真原型/prototype/data-sources.html、specs/P-DAT-0501.json）。
与 dashboard / alarm 服务一致：**不做任何硬编码样例数据**，全部指标来自真实环境。

设计要点（为「上线后接入形态很复杂」而做）：
1. 事实层＝Elasticsearch 里真实出现的日志来源。按索引真实 mapping 自动发现（terms 聚合），
   新接一个业务系统会自然出现在列表里，无需先手工录入。
2. 配置层＝PostgreSQL(data_sources)。只存「日志里没有、必须人工补充」的元数据：
   接入类型、接收地址、区域、解析规则、编码、采样率、字段角色映射、标签、扩展属性、
   维护/停用状态覆盖、静默阈值。未登记的来源以「自动发现」形态展示。
3. 字段名不写死：按 mapping 探测 来源/时间/级别/主机/租户/正文 六种角色，
   允许在「接入设置」或单条数据源里覆盖（field_map），适配任意日志 schema。
4. 状态由真实数据推导：最近接收时间 / 静默阈值 / 近1h vs 近7d 健康度；
   人工状态（维护中、已停用）作为显式覆盖，并在返回里标明 evidence 便于追溯。
5. 连通性校验是真实探测：Agent 查真实日志与在线 Agent；Syslog/HTTP/Kafka 做真实
   TCP/HTTP/Kafka broker 探测，失败如实返回 errno，绝不返回假的「延迟 12ms」。

真实日志字段（tools/log-generator + fluentbit/parsers.conf）：
  @timestamp / level / source / host / traceId / tenant_id / status / message / raw
租户路由：tenant → logs-<tenant>（all → logs-*），与 search / dashboard / alarm 一致。
"""
import os
import json
import hashlib
import time
import socket
import secrets
import threading
import traceback
from datetime import datetime, timezone, timedelta
from typing import Any, Dict, List, Optional, Tuple
from urllib.parse import urlparse

import httpx
import psycopg2
import psycopg2.extras
from fastapi import Body, Depends, FastAPI, Header, HTTPException, Query, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import Response
from .es_client import EsClient, bulk as es_bulk
from pydantic import BaseModel, Field

from .authz import current_identity, is_admin, resolve_ingest_tenant, resolve_tenant
from . import api_pipelines
from . import index_manager
from . import source_health
from . import mq_health
from . import ch_writer
from . import mq_consumer
from . import mq_writer as kafka_writer  # 双协议入口：MQ_TYPE=kafka|rocketmq，接口与旧 kafka_writer 一致
from . import log_schema
from . import pipeline
from . import pipeline_store

# ---------------------------------------------------------------------------
# 连接（惰性；模块导入不触网）
# ---------------------------------------------------------------------------
# 检索入口统一由 es_client / es_gateway 解析：SEARCH_URL 优先，OPENSEARCH_* 仅作旧配置回退。
# 冷启动就绪门的等待上限：ES 冷启动通常 20~40s，留足余量。调 0 可关闭等待。
SEARCH_READY_TIMEOUT = float(
    os.getenv("SEARCH_READY_TIMEOUT") or os.getenv("OPENSEARCH_READY_TIMEOUT") or "60"
)
from .dbconf import build_dsn  # PolarDB 优先，POSTGRES_* 仅兼容
from . import dbcompat  # 双方言访问层

PG_DSN = build_dsn("ingest-service", override="INGEST_PG_DSN")
KAFKA_BROKER = os.getenv("KAFKA_BROKER", "kafka:9092")
AGENT_SERVICE = os.getenv("AGENT_SERVICE_URL", "http://agent-service:8000")

# ES 7 / ES 8 统一客户端：连接参数（URL、账号、证书）由网关从 SEARCH_* 环境变量解析。
os_client = EsClient.from_env()

CST = timezone(timedelta(hours=8))
INGEST_TYPES = ["Agent", "Syslog", "HTTP", "Kafka", "自定义"]

# ---- 统一结构化日志（stdout JSON，供平台自采） ----
import os as _log_os
import sys as _log_sys
_LOG_SERVICES_DIR = _log_os.path.dirname(_log_os.path.dirname(_log_os.path.dirname(_log_os.path.abspath(__file__))))
if _LOG_SERVICES_DIR not in _log_sys.path:
    _log_sys.path.insert(0, _LOG_SERVICES_DIR)
from log_setup import setup_logging, install_http_logging, get_logger  # noqa: E402
setup_logging("ingest-service")
log_biz = get_logger("ingest.batch")
log = get_logger("ingest.service")
_MQ_FAIL_LOG_TS = [0.0]

app = FastAPI(title="ingest-service", version="0.5.0")
install_http_logging(app, "ingest-service")
app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_methods=["*"],
    allow_headers=["*"],
)
app.include_router(api_pipelines.router)


def index_for(tenant: Optional[str], override: str = "") -> str:
    """索引命名是约定（logs-<租户编码>）；租户清单以 tenants 表为唯一真源。

    平台只保留真实业务系统租户，没有 unknown 兜底桶：无法归属的日志在写入入口
    就被拒收并计数，不会再产生归属不明的索引。空租户在这里直接报错暴露，
    避免又出现一个"谁都不认领"的数据孤岛。
    """
    if override:
        return override
    if tenant in ("all", "*"):
        return "logs-*"
    if not tenant:
        raise ValueError("索引解析需要明确租户编码；空租户已在入口拒收，不再映射兜底索引")
    return f"logs-{tenant}"


def tenant_from_index(idx: str) -> str:
    """从索引/别名反解租户编码（logs-<tenant>[-write|-YYYY.MM.DD] → <tenant>）。

    写入侧已改为按天索引 + 写别名，这里必须同时识别三种后缀，否则 Kafka key
    会变成 "acme-write"，同一租户被拆到不同分区，Flink keyBy 后状态对不上。
    """
    if not idx.startswith("logs-"):
        return ""
    tail = idx[len("logs-"):]
    if tail.endswith("-write"):
        return tail[: -len("-write")]
    # 日期后缀 YYYY.MM.DD（长度 10，形如 2026.11.19）
    # "-2026.11.19" 共 11 字符：[-11]='-'，[-6] 与 [-3] 是两个点号
    if len(tail) > 11 and tail[-11] == "-" and tail[-6] == "." and tail[-3] == ".":
        return tail[:-11]
    return tail


def now_ms() -> int:
    return int(time.time() * 1000)


def to_local(ts) -> Optional[str]:
    """UTC / epoch-ms → 东八区 'YYYY-MM-DD HH:MM:SS'。"""
    if ts is None:
        return None
    if isinstance(ts, (int, float)):
        dt = datetime.fromtimestamp(ts / 1000, tz=timezone.utc)
    elif isinstance(ts, datetime):
        dt = ts if ts.tzinfo else ts.replace(tzinfo=timezone.utc)
    else:
        s = str(ts).replace("Z", "+00:00")
        try:
            dt = datetime.fromisoformat(s)
        except ValueError:
            return str(ts)
    return dt.astimezone(CST).strftime("%Y-%m-%d %H:%M:%S")


def today_start_ms() -> int:
    n = datetime.now(tz=CST)
    return int(n.replace(hour=0, minute=0, second=0, microsecond=0).timestamp() * 1000)


# ---------------------------------------------------------------------------
# PostgreSQL：配置层
# ---------------------------------------------------------------------------
_pg_conn = None


def pg_conn():
    global _pg_conn
    if _pg_conn is None or getattr(_pg_conn, "closed", 1):
        _pg_conn = dbcompat.connect(PG_DSN)
    return _pg_conn


def pg_exec(sql: str, params: tuple = ()) -> None:
    dbcompat.execute(sql, params, conn=pg_conn())


def pg_query(sql: str, params: tuple = ()) -> List[Dict[str, Any]]:
    return dbcompat.query(sql, params, conn=pg_conn())


DEFAULT_SETTINGS: Dict[str, Any] = {
    # 空字符串＝按真实 mapping 自动探测，不写死字段名
    "source_field": "",
    "time_field": "",
    "level_field": "",
    "host_field": "",
    "tenant_field": "",
    "message_field": "",
    "silence_warn_min": 15,
    "silence_offline_min": 120,
    "discovery_enabled": True,
    "discovery_days": 30,
}

ROLE_CANDIDATES: Dict[str, List[str]] = {
    "source": ["source", "service", "service_name", "app", "app_name", "logger",
               "component", "system", "log_source", "appid", "app_id"],
    "time": ["@timestamp", "timestamp", "time", "ts", "event_time", "log_time", "datetime"],
    "level": ["level", "severity", "log_level", "loglevel", "logLevel"],
    "host": ["host", "hostname", "host_name", "node", "instance", "hostip"],
    "tenant": ["tenant_id", "tenant", "tenantId", "namespace", "org_id", "project"],
    "message": ["message", "msg", "content", "log", "body", "raw"],
}
TEXT_TYPES = {"text", "match_only_text", "wildcard", "keyword"}
NUMERIC_TYPES = {"integer", "long", "short", "byte", "float", "double", "scaled_float", "half_float"}


def init_db() -> None:
    """建配置表；失败不阻塞服务启动（列表仍可只靠自动发现运行）。"""
    try:
        pg_exec(
            """
            CREATE TABLE IF NOT EXISTS data_sources (
                id SERIAL PRIMARY KEY,
                tenant TEXT NOT NULL DEFAULT 'default',
                source_key TEXT NOT NULL,
                display_name TEXT,
                ingest_type TEXT NOT NULL DEFAULT 'Agent',
                endpoint TEXT,
                region TEXT,
                encoding TEXT DEFAULT 'UTF-8',
                parser_rule TEXT,
                sample_rate INTEGER DEFAULT 100,
                target_index TEXT,
                field_map JSONB NOT NULL DEFAULT '{}'::jsonb,
                tags JSONB NOT NULL DEFAULT '[]'::jsonb,
                extra JSONB NOT NULL DEFAULT '{}'::jsonb,
                status_override TEXT,
                silence_warn_min INTEGER,
                silence_offline_min INTEGER,
                owner TEXT DEFAULT 'system',
                note TEXT,
                created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                UNIQUE (tenant, source_key)
            )
            """
        )
        pg_exec(
            """
            CREATE TABLE IF NOT EXISTS ingest_settings (
                key TEXT PRIMARY KEY,
                value JSONB NOT NULL,
                updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
            )
            """
        )
        # ------------------------------------------------------------------
        # 主机台账：系统/中间件/数据库日志的**唯一**归属依据。
        # 这类日志正文里没有业务租户信息，只能靠"这台机器属于谁"来判定。
        # 生产环境应由 CMDB 同步写入（主机名 / 租户 / 环境 / 角色），
        # 本地开发用种子数据模拟。
        # ------------------------------------------------------------------
        pg_exec(
            """
            CREATE TABLE IF NOT EXISTS hosts (
                host       TEXT PRIMARY KEY,
                tenant     TEXT NOT NULL,
                env        TEXT NOT NULL DEFAULT 'prod',
                role       TEXT,
                note       TEXT,
                updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
            )
            """
        )
        # 平台自身组件即采集源（真实进程、真实格式），host 由采集端静态打标。
        # 租户按业务系统划分：这些是"日志平台自己"的基础设施，统一归 log-system 租户。
        # 业务系统（如 i6000）不在这里，走 namespace_tenant 映射判定。
        seed = [
            ("web",      "log-system", "dev", "web",   "平台前端/API 网关 nginx"),
            ("redis",    "log-system", "dev", "cache", "平台缓存/会话 redis"),
            ("postgres", "log-system", "dev", "db",    "平台元数据库 PostgreSQL"),
            ("kafka",    "log-system", "dev", "mq",    "日志主干 Kafka broker"),
        ]
        for host, tenant, env, role, note in seed:
            pg_exec(
                """
                INSERT INTO hosts (host, tenant, env, role, note)
                VALUES (%s, %s, %s, %s, %s)
                ON CONFLICT (host) DO NOTHING
                """,
                (host, tenant, env, role, note),
            )
        # 修正历史映射：ON CONFLICT DO NOTHING 不会更新已存在行，旧库里 host→default
        # 的映射会残留。这里把平台自身组件的归属显式纠正到 log-system，并清掉已停用的
        # 模拟主机台账。幂等，每次启动执行。
        for host in ("web", "redis", "postgres", "kafka"):
            pg_exec("UPDATE hosts SET tenant=%s WHERE host=%s", ("log-system", host))
        # 参数化 LIKE：pg_exec 会以空 tuple 调 cur.execute(sql, ())，SQL 里的裸 %
        # 会被 psycopg2 当成占位符，抛 "tuple index out of range"，
        # 导致整个 init_db 中断（下面的解析规则播种、审计表都不会执行）。
        pg_exec("DELETE FROM hosts WHERE host LIKE %s", ("%-sim",))
        # 服务端解析管线的规则表（解析器 / 管线 / 采集器凭证）
        pipeline_store.init_tables()
        pipeline_store.seed_defaults()
        # 归属冲突 / 越界审计：谁在伪造租户必须可追溯
        pg_exec(
            """
            CREATE TABLE IF NOT EXISTS ingest_security_audit (
                id             SERIAL PRIMARY KEY,
                ts             TIMESTAMPTZ NOT NULL DEFAULT now(),
                collector_code TEXT NOT NULL DEFAULT '',
                action         TEXT NOT NULL,
                injected       TEXT NOT NULL DEFAULT '',
                inferred       TEXT NOT NULL DEFAULT '',
                final_tenant   TEXT NOT NULL DEFAULT '',
                host           TEXT NOT NULL DEFAULT '',
                src_file       TEXT NOT NULL DEFAULT '',
                sample         TEXT NOT NULL DEFAULT ''
            )
            """
        )
    except Exception as e:  # noqa: BLE001
        # 建表/播种失败不能让服务起不来，但**必须留下完整堆栈**：
        # 只打印 e 的 str（如 "tuple index out of range"）会让"哪条 SQL 挂了"
        # 完全无从定位——这个坑曾导致解析规则播种静默跳过，页面全是空值。
        log.warning(f"数据库初始化跳过（表可能已存在或数据库暂不可用）：{type(e).__name__}: {e}",
            extra={"event": "ingest.init_db.skipped", "status": 500})
        traceback.print_exc()


def load_settings() -> Dict[str, Any]:
    s = dict(DEFAULT_SETTINGS)
    try:
        rows = pg_query("SELECT value FROM ingest_settings WHERE key='global'")
        if rows and isinstance(rows[0]["value"], dict):
            s.update({k: v for k, v in rows[0]["value"].items() if k in DEFAULT_SETTINGS})
    except Exception as e:  # noqa: BLE001
        log.warning(f"运行配置读取失败，使用内置默认值：{type(e).__name__}: {e}",
            extra={"event": "ingest.settings.fallback", "status": 500})
    return s


def save_settings(value: Dict[str, Any]) -> Dict[str, Any]:
    clean = {}
    for k, v in value.items():
        if k not in DEFAULT_SETTINGS:
            continue
        if k in ("silence_warn_min", "silence_offline_min", "discovery_days"):
            clean[k] = max(1, int(v))
        elif k == "discovery_enabled":
            clean[k] = bool(v)
        else:
            clean[k] = str(v or "").strip()
    merged = dict(load_settings())
    merged.update(clean)
    pg_exec(
        """
        INSERT INTO ingest_settings (key, value, updated_at) VALUES ('global', %s, now())
        ON CONFLICT (key) DO UPDATE SET value=EXCLUDED.value, updated_at=now()
        """,
        (dbcompat.json_param(merged),),
    )
    _cache.clear()
    return merged


def load_configs(tenant: str) -> Dict[str, Dict[str, Any]]:
    """读登记配置。tenant=all 时读全部租户，按 (tenant, source_key) 索引。"""
    try:
        if tenant in ("all", "*"):
            rows = pg_query("SELECT * FROM data_sources")
        else:
            rows = pg_query("SELECT * FROM data_sources WHERE tenant=%s OR tenant='all'", (tenant,))
        return {(r["tenant"], r["source_key"]): r for r in rows}
    except Exception as e:  # noqa: BLE001
        log.warning(f"采集配置读取失败：{type(e).__name__}: {e}",
            extra={"event": "ingest.configs.failed", "status": 500})
        return {}


def row_to_config(r: Dict[str, Any]) -> Dict[str, Any]:
    return {
        "id": r["id"],
        "tenant": r["tenant"],
        "sourceKey": r["source_key"],
        "displayName": r.get("display_name"),
        "ingestType": r.get("ingest_type"),
        "endpoint": r.get("endpoint"),
        "region": r.get("region"),
        "encoding": r.get("encoding"),
        "parserRule": r.get("parser_rule"),
        "sampleRate": r.get("sample_rate"),
        "targetIndex": r.get("target_index"),
        "fieldMap": r.get("field_map") or {},
        "tags": r.get("tags") or [],
        "extra": r.get("extra") or {},
        "statusOverride": r.get("status_override"),
        "silenceWarnMin": r.get("silence_warn_min"),
        "silenceOfflineMin": r.get("silence_offline_min"),
        "owner": r.get("owner"),
        "note": r.get("note"),
        "registered": True,
        "createdAt": to_local(r.get("created_at")),
        "updatedAt": to_local(r.get("updated_at")),
    }


# ---------------------------------------------------------------------------
# Elasticsearch：真实 mapping 与字段角色自适应
# ---------------------------------------------------------------------------
def index_fields(idx: str) -> Dict[str, str]:
    """探测真实索引字段 → {字段名: 类型}（含 text 的 keyword 子字段）。"""
    try:
        raw = os_client.indices.get_mapping(index=idx)
    except Exception as e:  # noqa: BLE001
        log.warning(f"索引字段映射获取失败（{idx}）：{type(e).__name__}: {e}",
            extra={"event": "ingest.index.mapping_failed", "status": 500})
        return {}
    out: Dict[str, str] = {}
    for _name, body in (raw or {}).items():
        for f, meta in (((body.get("mappings") or {}).get("properties") or {})).items():
            t = (meta or {}).get("type")
            if t:
                out.setdefault(f, t)
            for sub, smeta in ((meta or {}).get("fields") or {}).items():
                st = (smeta or {}).get("type")
                if st:
                    out.setdefault(f"{f}.{sub}", st)
    return out


def detect_roles(fields: Dict[str, str]) -> Dict[str, str]:
    """按候选名 + 类型探测字段角色；都不命中时按类型回退。"""
    roles: Dict[str, str] = {}
    for role, candidates in ROLE_CANDIDATES.items():
        want = {"date"} if role == "time" else (TEXT_TYPES if role != "host" else TEXT_TYPES)
        for c in candidates:
            if c in fields and (role != "time" or fields[c] == "date"):
                roles[role] = c
                break
        if role not in roles:
            if role == "time":
                fb = next((f for f, t in fields.items() if t == "date" and "." not in f), None)
                if fb:
                    roles[role] = fb
    return roles


def agg_field(fields: Dict[str, str], name: str) -> Optional[str]:
    """可聚合字段名：text 走 .keyword 子字段；不存在的字段返回 None。"""
    if not name:
        return None
    t = fields.get(name)
    if t is None:
        return None
    if t in TEXT_TYPES and t != "keyword":
        return f"{name}.keyword" if f"{name}.keyword" in fields else None
    return name


def resolve_roles(fields: Dict[str, str], settings: Dict[str, Any],
                  override: Optional[Dict[str, Any]] = None) -> Dict[str, Any]:
    """合并「全局设置 / 单条覆盖」与自动探测，返回实际字段名及来源标记。"""
    auto = detect_roles(fields)
    ov = override or {}
    roles: Dict[str, Any] = {}
    for role in ROLE_CANDIDATES:
        manual = (ov.get(role) or settings.get(f"{role}_field") or "").strip()
        if manual and manual in fields:
            roles[role] = {"field": manual, "from": "manual"}
        elif auto.get(role):
            roles[role] = {"field": auto[role], "from": "auto"}
        else:
            roles[role] = {"field": None, "from": "missing"}
    return roles


# ---------------------------------------------------------------------------
# 自动发现：一次聚合拿到所有来源的真实统计（避免 N+1 查询）
# ---------------------------------------------------------------------------
_cache: Dict[str, Dict[str, Any]] = {}
CACHE_TTL_MS = 15 * 1000


def cache_get(key: str):
    it = _cache.get(key)
    if it and now_ms() - it["ts"] < CACHE_TTL_MS:
        return it["data"]
    return None


def cache_put(key: str, data: Any) -> None:
    _cache[key] = {"ts": now_ms(), "data": data}


def discover(idx: str, roles: Dict[str, Any], days: int,
             fields: Dict[str, str]) -> Tuple[Dict[str, Dict[str, Any]], Dict[str, Any]]:
    """按「来源字段」terms 聚合 + 子聚合，得到每个真实来源的统计。"""
    sf = agg_field(fields, roles["source"]["field"])
    tf = roles["time"]["field"]
    if not sf or not tf:
        return {}, {"error": "索引中未探测到可用的「来源字段」或「时间字段」，请在接入设置里指定字段角色"}

    to = now_ms()
    frm = to - days * 86400 * 1000
    h1 = to - 3600 * 1000
    d1 = to - 86400 * 1000
    d7 = to - 7 * 86400 * 1000
    t0 = today_start_ms()

    def rng(gte: int) -> Dict[str, Any]:
        return {"range": {tf: {"gte": gte, "lte": to}}}

    sub: Dict[str, Any] = {
        "last": {"max": {"field": tf}},
        "h1": {"filter": rng(h1)},
        "d1": {"filter": rng(d1)},
        "d7": {"filter": rng(d7)},
        "today": {"filter": rng(t0)},
    }
    for role, key in (("level", "levels"), ("host", "hosts"), ("tenant", "tenants")):
        f = agg_field(fields, roles[role]["field"])
        if f:
            sub[key] = {"terms": {"field": f, "size": 20}}

    # 口径：数据源台账只认「采集端上报」的日志。
    # 采集器（fluent-bit）会给每条记录打 cluster_id（deploy 的 Record cluster_id ${CLUSTER_ID}），
    # 而绕过采集器手工 POST /ingest 的联调/演示数据没有该字段——这类数据会污染数据源列表
    # （出现 k8s-pod、mq-demo 之类「自动发现」且健康度 0% 的假来源），因此按 cluster_id 是否存在过滤。
    # 老索引没有 cluster_id 字段时自动放弃该过滤，避免把整页清空。
    must: List[Dict[str, Any]] = [rng(frm)]
    require_collector = os.getenv("DISCOVERY_REQUIRE_COLLECTOR", "1").strip().lower() \
        not in ("0", "false", "no", "off")
    collector_filtered = bool(require_collector and "cluster_id" in fields)
    if collector_filtered:
        must.append({"exists": {"field": "cluster_id"}})
    body = {
        "size": 0,
        "query": {"bool": {"must": must}},
        "aggs": {"sources": {"terms": {"field": sf, "size": 500}, "aggs": sub}},
    }
    try:
        resp = os_client.search(index=idx, body=body)
    except Exception as e:  # noqa: BLE001
        raise HTTPException(status_code=502, detail=f"opensearch discovery error: {e}")

    out: Dict[str, Dict[str, Any]] = {}
    for b in resp.get("aggregations", {}).get("sources", {}).get("buckets", []):
        last = b.get("last", {}).get("value")
        levels = {x["key"]: x["doc_count"] for x in b.get("levels", {}).get("buckets", [])}
        err = sum(v for k, v in levels.items() if str(k).upper() in ("ERROR", "FATAL", "CRITICAL"))
        total_d1 = int(b.get("d1", {}).get("doc_count", 0))
        out[str(b["key"])] = {
            "sourceKey": str(b["key"]),
            "docCount30d": int(b.get("doc_count", 0)),
            "lastReceiveTs": int(last) if last is not None else None,
            "lastReceive": to_local(last),
            "todayCount": int(b.get("today", {}).get("doc_count", 0)),
            "last24hCount": total_d1,
            "last1hCount": int(b.get("h1", {}).get("doc_count", 0)),
            "last7dCount": int(b.get("d7", {}).get("doc_count", 0)),
            "errorRate": round(err / total_d1 * 100, 1) if total_d1 else 0.0,
            "levels": levels,
            "hosts": {x["key"]: x["doc_count"] for x in b.get("hosts", {}).get("buckets", [])},
            "tenants": {x["key"]: x["doc_count"] for x in b.get("tenants", {}).get("buckets", [])},
        }
    meta = {
        "index": idx,
        "collectorOnly": collector_filtered,
        "sourceField": sf,
        "timeField": tf,
        "from": frm,
        "to": to,
        "todayStart": t0,
        "tookMs": resp.get("took"),
    }
    return out, meta


_FIELDS_CACHE: Dict[str, Dict[str, str]] = {}


def fields_for(idx: str) -> Dict[str, str]:
    if idx not in _FIELDS_CACHE:
        _FIELDS_CACHE[idx] = index_fields(idx)
    return _FIELDS_CACHE[idx]


def health_of(recent_1h: int, total_7d: int) -> Optional[int]:
    """近 1h 接收量 ÷ 近 7d 同时段均值（与 dashboard-service 口径一致）。"""
    if total_7d <= 0:
        return 100 if recent_1h > 0 else 0
    avg = total_7d / (7 * 24)
    if avg <= 0:
        return 100 if recent_1h > 0 else 0
    return min(100, round(recent_1h / avg * 100))


STATUS_RANK = {"异常": 0, "告警中": 1, "离线": 2, "维护中": 3, "待接入": 4, "运行中": 5}


def derive_status(stats: Optional[Dict[str, Any]], cfg: Dict[str, Any],
                  settings: Dict[str, Any]) -> Dict[str, Any]:
    """状态完全由真实数据推导，人工覆盖单独标注。"""
    override = cfg.get("statusOverride")
    if override:
        label = "维护中" if override == "维护中" else "离线"
        return {"status": label, "reason": f"人工置为「{override}」", "manual": True,
                "health": health_of((stats or {}).get("last1hCount", 0), (stats or {}).get("last7dCount", 0)),
                "gapMin": None, "warnMin": None, "offlineMin": None}
    if not stats:
        return {"status": "待接入", "reason": "已登记配置，但索引中尚未检测到该来源的日志",
                "manual": False, "health": None,
                "gapMin": None, "warnMin": None, "offlineMin": None}
    gap_min = (now_ms() - (stats.get("lastReceiveTs") or 0)) / 60000
    warn = cfg.get("silenceWarnMin") or settings["silence_warn_min"]
    offline = cfg.get("silenceOfflineMin") or settings["silence_offline_min"]
    # 静默阈值按「该来源自己的写入节奏」放大，而不是所有来源共用 15 分钟：
    # auth / ai / dashboard / system-service 这类服务只在关键动作写日志，
    # 15 分钟没日志是常态，共用阈值必然长期误报。
    # 用近 24h 实际条数推算期望间隔（7d 均值里含口径变更前的高量，会算虚高），
    # 告警阈值取 3 倍期望间隔、异常阈值取 12 倍，并分别封顶 24h / 72h。
    d1_count = stats.get("last24hCount")
    daily_7d = (stats.get("last7dCount") or 0) / 7.0
    daily = float(d1_count) if d1_count is not None else daily_7d
    low_freq = daily < 50
    expected_gap = 1440.0 / max(daily, 1.0)
    warn = int(max(warn, min(1440, expected_gap * 3)))
    offline = int(max(offline, min(4320, expected_gap * 12), warn * 3))
    health = health_of(stats.get("last1hCount", 0), stats.get("last7dCount", 0))
    if gap_min <= warn:
        label, reason = "运行中", f"{max(0, round(gap_min, 1))} 分钟前有日志写入"
        # 1h 健康度只对真有流量的来源有意义：日均不足 200 条时，1h 窗口的
        # 泊松波动会把刚写过日志的服务判成 0%，所以这里先按历史日均筛一道。
        if daily_7d >= 200 and health is not None and health < 70:
            # 再用 24h 计数二次确认：明显低于历史日均一半才算持续下降（真故障），
            # 只是 1h 抖动则保持运行中。
            sustained_drop = d1_count is not None and d1_count < daily_7d * 0.5
            if sustained_drop or d1_count is None:
                label, reason = "告警中", f"近 1h 流量健康度 {health}%（低于 70%）"
    elif gap_min <= offline:
        label, reason = "告警中", f"已静默 {round(gap_min, 1)} 分钟（告警阈值 {warn} 分钟）"
    else:
        label, reason = "异常", f"已静默 {round(gap_min, 1)} 分钟（异常阈值 {offline} 分钟）"
    if low_freq and label != "运行中":
        reason += f"；低频来源（近 24 小时 {int(daily)} 条，按自身节奏放大阈值判定）"
    return {"status": label, "reason": reason, "manual": False, "health": health,
            "gapMin": round(gap_min, 1), "warnMin": warn, "offlineMin": offline}


def merge_sources(tenant: str, settings: Dict[str, Any], use_cache: bool = True) -> Dict[str, Any]:
    """事实层（自动发现） + 配置层（PG）合并成列表项。"""
    idx = index_for(tenant)
    fields = fields_for(idx)
    roles = resolve_roles(fields, settings)
    ck = f"merge|{tenant}|{json.dumps(settings, sort_keys=True)}"
    if use_cache:
        cached = cache_get(ck)
        if cached:
            return cached

    cfg_rows = load_configs(tenant)
    discovered, meta = ({}, {"error": "自动发现已关闭"})
    if settings["discovery_enabled"]:
        discovered, meta = discover(idx, roles, settings["discovery_days"], fields)

    items: List[Dict[str, Any]] = []
    keys = set(discovered)
    for (t, k) in cfg_rows:
        keys.add(k)
    for k in keys:
        # 配置优先取当前租户，其次 tenant='all' 通用配置，最后取同名跨租户登记
        cfg_row = (cfg_rows.get((tenant, k)) or cfg_rows.get(("all", k))
                   or next((v for (t, sk), v in cfg_rows.items() if sk == k), None))
        cfg = row_to_config(cfg_row) if cfg_row else {
            "registered": False, "sourceKey": k, "tenant": tenant,
            "displayName": None, "ingestType": None, "region": None,
            "statusOverride": None, "fieldMap": {}, "tags": [], "extra": {},
        }
        stats = discovered.get(k)
        st = derive_status(stats, cfg, settings)
        item = {
            **cfg,
            "key": k,
            "sourceKey": k,
            "name": cfg.get("displayName") or k,
            "ingestType": cfg.get("ingestType") or "自动发现",
            "region": cfg.get("region") or "—",
            "discovered": k in discovered,
            "status": st["status"],
            "statusReason": st["reason"],
            "statusManual": st["manual"],
            "health": st["health"],
            "gapMin": st.get("gapMin"),
            "warnMin": st.get("warnMin"),
            "offlineMin": st.get("offlineMin"),
            "lastReceive": (stats or {}).get("lastReceive"),
            "lastReceiveTs": (stats or {}).get("lastReceiveTs"),
            "todayCount": (stats or {}).get("todayCount", 0),
            "last24hCount": (stats or {}).get("last24hCount", 0),
            "last1hCount": (stats or {}).get("last1hCount", 0),
            "docCount30d": (stats or {}).get("docCount30d", 0),
            "errorRate": (stats or {}).get("errorRate", 0.0),
            "levels": (stats or {}).get("levels", {}),
            "hosts": (stats or {}).get("hosts", {}),
            "tenants": (stats or {}).get("tenants", {}),
        }
        items.append(item)
        # 静默告警与告警中心同源：把状态落成平台自监测事件（60 秒限流，失败不影响列表）
        source_health.report(tenant, item,
                             item.get("warnMin") or settings["silence_warn_min"],
                             item.get("offlineMin") or settings["silence_offline_min"], pg_exec)

    items.sort(key=lambda x: (STATUS_RANK.get(x["status"], 9), -(x["lastReceiveTs"] or 0)))
    result = {
        "items": items,
        "total": len(items),
        "index": idx,
        "fields": fields,
        "roles": roles,
        "settings": settings,
        "discovery": meta,
        "updatedAt": to_local(now_ms()),
        "capabilities": capabilities(),
    }
    cache_put(ck, result)
    return result


def _tcp_reachable(host: str, port: int, timeout: float = 1.0) -> bool:
    try:
        with socket.create_connection((host, port), timeout=timeout):
            return True
    except Exception:  # noqa: BLE001
        return False


def _mq_capability() -> Dict[str, Any]:
    """按 MQ_TYPE 探测当前真正使用的消息中间件，而不是固定探 Kafka。

    返回的 mq.type / mq.label 会直接驱动数据源页的“组件连通”标签：
    kafka → Kafka，rocketmq → RocketMQ，activemq → ActiveMQ。
    """
    backend = kafka_writer.backend()
    label = {"kafka": "Kafka", "rocketmq": "RocketMQ", "activemq": "ActiveMQ"}.get(
        backend, backend
    )
    try:
        detail = kafka_writer.health()
    except Exception as e:  # noqa: BLE001
        return {
            "type": backend,
            "label": label,
            "endpoint": "",
            "ok": False,
            "error": str(e),
        }

    if backend == "kafka":
        broker = str(detail.get("broker") or KAFKA_BROKER)
        host, _, port = broker.partition(":")
        host = host or "kafka"
        port = int(port or 9092)
        endpoint = f"{host}:{port}"
        ok = _tcp_reachable(host, port)
    elif backend == "activemq":
        endpoint = f"{detail.get('host') or 'activemq'}:{detail.get('port') or 61613}"
        ok = bool(detail.get("ok"))
    elif backend == "rocketmq":
        endpoint = str(detail.get("namesrv") or "")
        ok = bool(detail.get("ok"))
    else:
        endpoint = ""
        ok = False

    result: Dict[str, Any] = {
        "type": backend,
        "label": label,
        "endpoint": endpoint,
        "ok": ok,
    }
    if detail.get("error"):
        result["error"] = detail["error"]
    return result


def capabilities() -> Dict[str, Any]:
    out: Dict[str, Any] = {
        "elasticsearch": False,
        "opensearch": False,   # 历史别名，前端旧版本兼容
        "postgres": False,
        "mq": _mq_capability(),
        "agentService": False,
    }
    try:
        es_ok = bool(os_client.ping())
        out["elasticsearch"] = es_ok
        out["opensearch"] = es_ok
    except Exception:  # noqa: BLE001
        pass
    try:
        pg_query("SELECT 1")
        out["postgres"] = True
    except Exception:  # noqa: BLE001
        pass
    try:
        with httpx.Client(timeout=1.0) as c:
            out["agentService"] = c.get(f"{AGENT_SERVICE}/health").status_code == 200
    except Exception:  # noqa: BLE001
        pass
    return out


# ---------------------------------------------------------------------------
# 请求模型
# ---------------------------------------------------------------------------
class SourceIn(BaseModel):
    tenant: Optional[str] = None
    source_key: str = Field(..., min_length=1, max_length=200)
    display_name: Optional[str] = None
    ingest_type: str = "Agent"
    endpoint: Optional[str] = None
    region: Optional[str] = None
    encoding: str = "UTF-8"
    parser_rule: Optional[str] = None
    sample_rate: int = Field(100, ge=0, le=100)
    target_index: Optional[str] = None
    field_map: Dict[str, Any] = {}
    tags: List[str] = []
    extra: Dict[str, Any] = {}
    status_override: Optional[str] = None
    silence_warn_min: Optional[int] = None
    silence_offline_min: Optional[int] = None
    owner: str = "黄金金"
    note: Optional[str] = None


class HostIn(BaseModel):
    """主机台账：系统/中间件日志没有业务租户字段，只能按「这台机器属于谁」判定。"""
    host: str = Field(..., min_length=1, max_length=253)
    tenant: str = Field(..., min_length=1, max_length=32)
    env: str = Field("prod", max_length=16)
    role: Optional[str] = Field(None, max_length=64)
    note: Optional[str] = None


def _upsert_sql(p: SourceIn) -> Tuple[str, Dict[str, Any]]:
    vals = {
        "tenant": p.tenant, "source_key": p.source_key.strip(),
        "display_name": p.display_name, "ingest_type": p.ingest_type,
        "endpoint": p.endpoint, "region": p.region, "encoding": p.encoding,
        "parser_rule": p.parser_rule, "sample_rate": p.sample_rate,
        "target_index": p.target_index, "field_map": dbcompat.json_param(p.field_map),
        "tags": dbcompat.json_param(p.tags), "extra": dbcompat.json_param(p.extra),
        "status_override": p.status_override,
        "silence_warn_min": p.silence_warn_min, "silence_offline_min": p.silence_offline_min,
        "owner": p.owner, "note": p.note,
    }
    sql = """
        INSERT INTO data_sources
            (tenant, source_key, display_name, ingest_type, endpoint, region, encoding,
             parser_rule, sample_rate, target_index, field_map, tags, extra,
             status_override, silence_warn_min, silence_offline_min, owner, note)
        VALUES (%(tenant)s,%(source_key)s,%(display_name)s,%(ingest_type)s,%(endpoint)s,
                %(region)s,%(encoding)s,%(parser_rule)s,%(sample_rate)s,%(target_index)s,
                %(field_map)s,%(tags)s,%(extra)s,%(status_override)s,
                %(silence_warn_min)s,%(silence_offline_min)s,%(owner)s,%(note)s)
        ON CONFLICT (tenant, source_key) DO UPDATE SET
            display_name=EXCLUDED.display_name, ingest_type=EXCLUDED.ingest_type,
            endpoint=EXCLUDED.endpoint, region=EXCLUDED.region, encoding=EXCLUDED.encoding,
            parser_rule=EXCLUDED.parser_rule, sample_rate=EXCLUDED.sample_rate,
            target_index=EXCLUDED.target_index, field_map=EXCLUDED.field_map,
            tags=EXCLUDED.tags, extra=EXCLUDED.extra,
            status_override=EXCLUDED.status_override,
            silence_warn_min=EXCLUDED.silence_warn_min,
            silence_offline_min=EXCLUDED.silence_offline_min,
            owner=EXCLUDED.owner, note=EXCLUDED.note, updated_at=now()
        RETURNING id
    """
    return sql, vals


# ---------------------------------------------------------------------------
# 端点
# ---------------------------------------------------------------------------
@app.get("/health")
def health():
    return {
        "status": "ok",
        "service": "ingest-service",
        "storageMode": kafka_writer.mode(),
        "pipeline": pipeline.health(),
        "kafkaWriter": kafka_writer.health(),
        "mqConsumer": mq_consumer.health(),
        "mq": mq_health.snapshot(),
    }


@app.get("/")
def root():
    return {
        "service": "ingest-service",
        "docs": "/docs",
        "endpoints": ["/ingest (通用日志写入)", "/meta", "/sources (自动发现 + 配置合并)",
                      "/sources/{key}", "/sources/test", "/sources/batch-status", "/export", "/settings"],
    }


# ---------------------------------------------------------------------------
# 数据面：统一日志写入（各类系统接入的唯一入口）
#
# 为什么需要它：Fluent Bit 适合主机/容器侧采集，但数据库、网络设备、第三方 SaaS、
# App 直报等无法部署采集器的系统，需要一个通用 HTTP 入口。租户归属在这里确定：
# - 机器接入：X-Api-Key → 映射到租户（租户绑在凭证上，与日志正文无关）
# - 控制台/调试：Authorization: Bearer <JWT> → 用登录身份所属租户
# - 无法归属：入口拒收 + 计数 + 给出原因，绝不静默归到某个默认租户
# ---------------------------------------------------------------------------
INGEST_API_KEYS = os.getenv("INGEST_API_KEYS", "")
MAX_BATCH = int(os.getenv("INGEST_MAX_BATCH", "1000"))
MAX_PAYLOAD = int(os.getenv("INGEST_MAX_PAYLOAD", "50000"))


def tenant_by_api_key(key: str) -> Optional[str]:
    for pair in INGEST_API_KEYS.split(","):
        k, _, t = pair.partition("=")
        if k.strip() and t.strip() and secrets.compare_digest(k.strip(), key.strip()):
            return t.strip()
    return None


def tenant_enabled(code: str) -> bool:
    try:
        return bool(pg_query("SELECT 1 FROM tenants WHERE code=%s AND enabled", (code,)))
    except Exception:  # noqa: BLE001
        return False


# 来源系统/采集器可能用各种键名与取值形态表达「事件时间」。接入层负责统一归一化，
# 而不是强求每个来源都改成同一种格式——这正是商用平台"兼容各类系统接入"的要求：
#   - @timestamp / time / timestamp / ts / event_time / date 等键名
#   - ISO8601（带 Z / 带 ±HH:MM / 带 ±HHMM）、"YYYY-MM-DD HH:MM:SS"、epoch 秒/毫秒
TIME_KEYS = ("@timestamp", "time", "timestamp", "ts", "event_time", "date")
_TIME_FORMATS = (
    "%Y-%m-%dT%H:%M:%S.%f%z",
    "%Y-%m-%dT%H:%M:%S%z",
    "%Y-%m-%dT%H:%M:%S.%f",
    "%Y-%m-%dT%H:%M:%S",
    "%Y-%m-%d %H:%M:%S.%f",
    "%Y-%m-%d %H:%M:%S",
    "%Y/%m/%d %H:%M:%S",
)


def _iso_utc(dt: datetime) -> str:
    """统一成 Elasticsearch date 类型可直接吃的 UTC ISO8601（毫秒 + Z）。"""
    if dt.tzinfo is None:
        # 无时区信息按接入侧本地时区解释（部署在 Asia/Shanghai，与来源主机一致）
        dt = dt.astimezone()
    return dt.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.%f")[:-3] + "Z"


def to_iso_utc(value: Any) -> Optional[str]:
    """把来源时间值归一化为 UTC ISO8601；无法识别返回 None（调用方用采集时刻兜底）。

    epoch 启发式：> 1e12 视为毫秒，> 1e9 视为秒；小于 1e9 的多半不是时间戳。
    """
    if value is None or value == "":
        return None
    if isinstance(value, bool):
        return None
    if isinstance(value, (int, float)):
        num = float(value)
        if num > 1e12:
            num /= 1000.0
        if num > 1e9:
            try:
                return _iso_utc(datetime.fromtimestamp(num, tz=timezone.utc))
            except (OverflowError, OSError, ValueError):
                return None
        return None
    text = str(value).strip()
    if not text:
        return None
    # 纯数字字符串（epoch）
    if text.replace(".", "", 1).isdigit():
        return to_iso_utc(float(text))
    # RFC3339 的 +08:00 在 %z 下可用；再补一份无冒号形态（Python 3.7+ %z 均支持）
    normalized = text.replace("Z", "+0000") if text.endswith("Z") else text
    for fmt in _TIME_FORMATS:
        try:
            return _iso_utc(datetime.strptime(normalized, fmt))
        except ValueError:
            continue
    try:  # 兜底：交给 fromisoformat 处理少见形态
        return _iso_utc(datetime.fromisoformat(text))
    except ValueError:
        return None


def normalize_record(rec: Dict[str, Any], tenant: str) -> Dict[str, Any]:
    """统一记录形态：时间归一化 + 租户服务端强制覆盖。

    时间语义严格按「来源自带的事件时间」优先，采集时刻只作最后兜底。
    Fluent Bit 等采集器把事件时间放在 date（epoch 秒）字段，若只认 @timestamp
    就会全部退化成采集时刻——历史日志会整体挤到当天，按时间聚合失真。
    """
    doc = dict(rec or {})
    raw_ts = next((doc[k] for k in TIME_KEYS if doc.get(k) not in (None, "")), None)
    iso = to_iso_utc(raw_ts)
    if iso is None:
        iso = _iso_utc(datetime.now(timezone.utc))
    doc["@timestamp"] = iso
    # 采集器的时间键已归一化进 @timestamp，不重复落库（避免 date/time 多套时间字段并存）
    for k in TIME_KEYS:
        if k != "@timestamp":
            doc.pop(k, None)
    # 分类/级别/特有字段归一 + 敏感信息脱敏（契约见 docs/log-ingestion-model.md）。
    # 放在租户覆盖之前：这一步只改日志自身语义，不应影响归属结果。
    try:
        doc = log_schema.normalize(doc)
    except Exception as e:  # noqa: BLE001
        # 归一化失败不能丢日志：保留原始形态入库，后续按 source_type 治理
        log.warning(f"日志归一化失败，已保留原始记录：{type(e).__name__}: {e}",
            extra={"event": "ingest.normalize.failed", "status": 400})
    # 服务端强制覆盖：正文里的 tenant 字段不可信，一律以入口判定结果为准。
    # tenant 为空说明调用方漏了入口校验——不写任何兜底值，让异常尽早暴露。
    if tenant:
        doc["tenant_id"] = tenant
    return doc


@app.post("/ingest")
def ingest(
    payload: Dict[str, Any],
    request: Request,
    authorization: Optional[str] = Header(None),
    x_api_key: Optional[str] = Header(None),
):
    """通用日志写入：POST /ingest

    body: {"tenant": "acme", "records": [{...}, ...]}
      或单条 {"tenant": "acme", "message": "...", "level": "ERROR"}
    鉴权二选一：
      - X-Api-Key: <key>   （机器接入，租户由 Key 绑定，body.tenant 被忽略）
      - Authorization: Bearer <JWT>（控制台/调试，租户取登录身份）
    """
    records = payload.get("records")
    if records is None:
        records = payload.get("logs")
    if records is None:
        records = [payload] if any(k in payload for k in ("message", "msg", "raw")) else []
    if not isinstance(records, list) or not records:
        raise HTTPException(status_code=400, detail="records 不能为空（需为非空数组或单条日志对象）")
    if len(records) > MAX_BATCH:
        raise HTTPException(status_code=400, detail=f"单批最多 {MAX_BATCH} 条，请拆分后再发送")

    if x_api_key:
        key_tenant = tenant_by_api_key(x_api_key)
        if key_tenant is None:
            raise HTTPException(status_code=401, detail="API Key 无效")
        tenant = key_tenant if tenant_enabled(key_tenant) else ""
    else:
        identity = current_identity(authorization)
        tenant = resolve_ingest_tenant(identity, payload.get("tenant"))

    # 归属必须明确：没有 unknown 兜底桶，判定不出租户就当场拒收（400），
    # 让调用方立刻看到问题，而不是把日志塞进一个没人认领的索引。
    if not tenant:
        raise HTTPException(
            status_code=400,
            detail="无法判定租户：请在请求体指定 tenant，或使用绑定了有效租户的 API Key",
        )

    docs = [normalize_record(r, tenant)
            for r in log_schema.merge_continuations([r for r in records if isinstance(r, dict)])]
    if not docs:
        raise HTTPException(status_code=400, detail="records 中没有有效的日志对象")
    pipeline.process(docs, tenant)

    written = {"elasticsearch": False, "opensearch": False, "kafka": False, "clickhouse": False}
    errors = []
    # kafka 模式下不落 OS，但响应里仍需给出稳定的写入目标名（写别名），
    # 否则返回体会因 idx 未定义直接 500——切换模式时最容易踩的坑。
    idx = f"logs-{tenant}-write"
    # 双引擎写入链路（阶段2）：按 STORAGE_MODE 决定落点。
    #  - Kafka 失败不丢数据语义：dual 模式下 OS 仍写，Kafka 报错如实返回 502 让采集端重试；
    #  - kafka 模式下由 Flink 统一消费后写 OS+CH。
    if kafka_writer.use_opensearch():
        try:
            # 写别名始终指向当天索引；查询侧仍查 logs-<tenant> 读别名，代码不变。
            idx = index_manager.ensure_write_target(os_client, tenant)
            es_bulk(os_client, [{"_index": idx, "_source": d} for d in docs])
            written["elasticsearch"] = True
            written["opensearch"] = True
        except Exception as e:  # noqa: BLE001
            errors.append(f"opensearch: {e}")
    if kafka_writer.use_kafka():
        try:
            kafka_writer.publish(docs, tenant)
            written["mq"] = True
            mq_health.note_success(pg_exec)
        except Exception as e:  # noqa: BLE001
            backend = kafka_writer.backend()
            errors.append(f"{backend}: {e}")
            mq_health.note_failure(backend, f"{type(e).__name__}: {e}", pg_exec)
            # MQ 组件不可用时：记一条中文异常，并降级直写 Elasticsearch。
            # 不降级的话，连「MQ 不可用」这条日志本身都进不了库（采集端会一直 502 重试）。
            now_ts = time.time()
            if now_ts - _MQ_FAIL_LOG_TS[0] >= 30:
                _MQ_FAIL_LOG_TS[0] = now_ts
                log_biz.warning(
                    f"MQ 写入失败：{backend} 不可用，已降级直写 Elasticsearch，原因 {type(e).__name__}: {e}",
                    extra={"event": "mq.write.failed", "status": 503, "backend": backend,
                           "reason": f"{type(e).__name__}: {e}"[:200]},
                )
            try:
                idx = index_manager.ensure_write_target(os_client, tenant)
                es_bulk(os_client, [{"_index": idx, "_source": d} for d in docs])
                written["elasticsearch"] = True
                written["opensearch"] = True
            except Exception as e2:  # noqa: BLE001
                errors.append(f"opensearch: {e2}")
    # 聚合引擎是 CH 时同步写一份：ES 负责检索，CH 负责聚合。
    # 但「仅 MQ」形态下 CH 由消费端统一回写，网关再直写会重复计两次。
    if ch_writer.enabled() and kafka_writer.mode() != "kafka":
        try:
            ch_writer.publish(docs, tenant)
            written["clickhouse"] = True
        except Exception as e:  # noqa: BLE001
            errors.append(f"clickhouse: {e}")
    if errors and not any(written.values()):
        raise HTTPException(status_code=502, detail="; ".join(errors))

    return {
        "ok": any(written.values()),
        "accepted": len(docs),
        "tenant": tenant,
        "index": idx,
        "written": written,
        "storageMode": kafka_writer.mode(),
        **mq_health.status_fields(),
        "message": ("已写入 " + idx) if written["elasticsearch"] else "已写入 MQ（由内置消费端/Flink 落 Elasticsearch/ClickHouse）",
    }


def ensure_tenant_targets() -> None:
    """维护每个租户的当天索引与读/写别名。

    kafka 稳态下 ingest 不再直写 Elasticsearch，但别名仍必须由这里保证存在：
    否则 Flink 首次写「logs-<tenant>-write」时，Elasticsearch 会自动创建同名真实
    索引，查询侧读别名「logs-<tenant>」查不到数据，跨天滚动也会失效。
    启动时执行一次，之后每 10 分钟校正一次，成本是租户数量级的元数据调用。
    """
    try:
        tenants = pg_query("SELECT code FROM tenants WHERE enabled ORDER BY id")
    except Exception as e:  # noqa: BLE001
        log.warning(f"租户列表读取失败，跳过别名校正：{type(e).__name__}: {e}",
            extra={"event": "ingest.alias.skip", "status": 500})
        return
    for row in tenants:
        code = row["code"]
        try:
            index_manager.ensure_write_target(os_client, code)
        except Exception as e:  # noqa: BLE001
            log.warning(f"租户 {code} 索引别名校正失败：{type(e).__name__}: {e}",
            extra={"event": "ingest.alias.failed", "status": 500, "tenant": code})


def _alias_refresh_loop() -> None:
    while True:
        time.sleep(600)
        ensure_tenant_targets()


def wait_opensearch_ready(timeout: Optional[float] = None) -> bool:
    """等待 Elasticsearch 真正可用，再启动别名维护与内置消费端。

    Docker Desktop / 节点重启后 ES 一般要 20~40s 才监听 HTTP 端口，这段窗口里
    端口代理会「先接受连接、再立刻断开」，客户端表现就是 RemoteDisconnected。
    若此时已经开跑，首条日志会被记成消费失败并写进 lastError，自监测的
    「内置消费端」就长期停在 warn。先等就绪可以把这类冷启动噪音从源头消掉。
    """
    budget = SEARCH_READY_TIMEOUT if timeout is None else timeout
    deadline = time.time() + budget
    announced = False
    while time.time() < deadline:
        try:
            os_client.info()
            return True
        except Exception as e:  # noqa: BLE001
            # 401/403 是凭证错误，等再久也不会好，直接放弃等待并把原因打出来
            if getattr(e, "status", None) in (401, 403):
                log.error(f"Elasticsearch 认证失败（HTTP {e.status}），请检查检索账号与密码配置",
                      extra={"event": "ingest.es.auth_failed", "status": e.status})
                return False
            if not announced:
                log.warning(f"Elasticsearch 尚未就绪，继续等待（最多 {budget:g}s）：{type(e).__name__}",
                      extra={"event": "ingest.es.waiting", "status": 503})
                announced = True
            time.sleep(2)
    log.error(f"等待 Elasticsearch 就绪超时（{budget:g}s），先启动消费端，写入侧继续重试",
          extra={"event": "ingest.es.wait_timeout", "status": 503})
    return False


SOURCE_HEALTH_INTERVAL_SEC = int(os.getenv("SOURCE_HEALTH_INTERVAL_SEC", "300"))


def _source_health_loop() -> None:
    """后台巡检：按固定间隔重算数据源状态并同步告警事件。

    数据源状态与「日志静默告警」不能只靠页面请求触发，否则没人刷新就永远不动。
    这里每 5 分钟对所有租户强制重算一次（跳过缓存），结果写回缓存供页面直接读。
    """
    time.sleep(30)
    while True:
        try:
            rows = pg_query("SELECT code FROM tenants")
            tenants = [r.get("code") for r in rows if r.get("code")]
        except Exception as e:  # noqa: BLE001
            log.warning(f"数据源巡检读取租户失败，仅巡检 log-system：{type(e).__name__}: {e}",
                        extra={"event": "source.health.tenant_failed", "status": 503})
            tenants = []
        if not tenants:
            tenants = ["log-system"]
        settings = load_settings()
        for t in tenants:
            try:
                merge_sources(t, settings, use_cache=False)
            except Exception as e:  # noqa: BLE001
                log.warning(f"数据源巡检失败（租户 {t}）：{type(e).__name__}: {e}",
                            extra={"event": "source.health.sweep_failed", "status": 500,
                                   "tenant": t})
        # 巡检末尾收口陈旧事件：来源下线/改名后不会再有评估机会，
        # 不收口就会在告警页长期挂一条"告警中"的假事件。
        source_health.reconcile_stale(pg_exec)
        time.sleep(SOURCE_HEALTH_INTERVAL_SEC)


def _bootstrap_downstream() -> None:
    """就绪门之后的启动动作：别名校正 → 内置消费端。"""
    wait_opensearch_ready()
    ensure_tenant_targets()
    mq_consumer.start()


# 平台自身服务的默认数据源登记：只补缺失（ON CONFLICT DO NOTHING），
# 现场手工改过的名称/区域/阈值一律不覆盖。
# GaussDB 认证代理是新形态的组成部分：业务服务连的是它而不是真实库，
# 它不登记就会以「自动发现 / 未登记」挂在数据源页，静默也没人监测。
BUILTIN_SOURCES = (
    ("agent-service", "Agent管理服务"),
    ("ai-service", "智能管理服务"),
    ("alarm-service", "告警管理服务"),
    ("auth-service", "鉴权管理服务"),
    ("dashboard-service", "看板服务"),
    ("ingest-service", "内置计算服务"),
    ("search-service", "检索服务"),
    ("system-service", "平台管理服务"),
    ("gaussdb-proxy", "GaussDB认证代理"),
)
# 代理只在启动/失败/降级时写日志，几分钟没日志是常态，阈值给到天级，
# 免得把"安静"误报成"静默"。
_BUILTIN_SILENCE = {"gaussdb-proxy": (1440, 4320)}


def seed_builtin_sources() -> None:
    """补齐平台内置服务的数据源登记（幂等，不覆盖人工配置）。"""
    tenant = os.getenv("PLATFORM_TENANT", "log-system")
    for key, name in BUILTIN_SOURCES:
        warn, offline = _BUILTIN_SILENCE.get(key, (None, None))
        try:
            pg_exec(
                """INSERT INTO data_sources
                       (tenant, source_key, display_name, ingest_type,
                        silence_warn_min, silence_offline_min, owner, note)
                   VALUES (%s, %s, %s, 'Agent', %s, %s, '平台', %s)
                   ON CONFLICT (tenant, source_key) DO NOTHING""",
                (tenant, key, name, warn, offline,
                 "平台内置数据源，启动时自动登记" if key != "gaussdb-proxy"
                 else "GaussDB 私有认证代理；日志量低，静默阈值按天级配置"),
            )
        except Exception as e:  # noqa: BLE001
            log.warning(f"内置数据源登记失败（{key}）：{type(e).__name__}: {e}",
                        extra={"event": "ingest.seed_source.failed", "status": 500,
                               "source": key})


@app.on_event("startup")
def _startup():
    init_db()
    seed_builtin_sources()
    # 放后台线程：/health 立刻可用，就绪门不影响探针；就绪后再拉起下游。
    threading.Thread(target=_bootstrap_downstream, daemon=True,
                     name="ingest-bootstrap").start()
    threading.Thread(target=_alias_refresh_loop, daemon=True).start()
    threading.Thread(target=_source_health_loop, daemon=True,
                     name="source-health-sweep").start()


@app.get("/meta")
def meta(
    tenant: Optional[str] = Query(None),
    identity: Dict[str, Any] = Depends(current_identity),
):
    """新建/编辑表单所需的真实环境信息：索引、字段角色候选、接入类型、组件可达性。

    租户由服务端按登录身份解析，前端传入值只作管理员选择用，普通账号无法越权探测他租户索引结构。
    """
    tenant = resolve_tenant(identity, tenant)
    idx = index_for(tenant)
    fields = fields_for(idx)
    settings = load_settings()
    return {
        "index": idx,
        "fields": fields,
        "roles": resolve_roles(fields, settings),
        "roleCandidates": ROLE_CANDIDATES,
        "autoDetected": detect_roles(fields),
        "aggregatableFields": sorted([f for f in fields if agg_field(fields, f)]),
        "typeOptions": INGEST_TYPES,
        "settings": settings,
        "capabilities": capabilities(),
        "tenantOptions": (
            [r["code"] for r in pg_query(
                "SELECT code FROM tenants WHERE enabled ORDER BY id")] + ["all"]
            if is_admin(identity) else [tenant]
        ),
        "note": "字段角色按索引真实 mapping 自动探测；上线后日志字段命名不同，可在接入设置里覆盖",
        "tenant": tenant,
    }


@app.get("/settings")
def get_settings(identity: Dict[str, Any] = Depends(current_identity)):
    """平台级接入设置：需登录可读。"""
    return {"settings": load_settings(), "defaults": DEFAULT_SETTINGS}


@app.put("/settings")
def put_settings(
    payload: Dict[str, Any],
    identity: Dict[str, Any] = Depends(current_identity),
):
    """平台级接入设置：全局生效，仅平台管理员可改（避免单租户改坏他租户字段映射）。"""
    if not is_admin(identity):
        raise HTTPException(status_code=403, detail="仅平台管理员可修改接入设置")
    return {"settings": save_settings(payload.get("settings") or payload)}


@app.get("/sources")
def list_sources(
    tenant: Optional[str] = Query(None),
    keyword: str = Query("", description="名称 / 来源标识模糊匹配"),
    type: str = Query("", description="接入类型"),
    status: str = Query("", description="运行状态"),
    region: str = Query("", description="所属区域"),
    registered: str = Query("", description="true=仅已登记 / false=仅自动发现"),
    page: int = Query(1, ge=1),
    pageSize: int = Query(20, ge=1, le=200),
    force: bool = Query(False),
    identity: Dict[str, Any] = Depends(current_identity),
):
    tenant = resolve_tenant(identity, tenant)
    settings = load_settings()
    if force:
        _cache.clear()
        _FIELDS_CACHE.clear()
    data = merge_sources(tenant, settings)
    items = data["items"]
    kw = keyword.strip().lower()
    if kw:
        items = [x for x in items if kw in x["name"].lower() or kw in x["sourceKey"].lower()
                 or kw in str(x.get("tags") or []).lower()]
    if type:
        items = [x for x in items if x["ingestType"] == type]
    if status:
        items = [x for x in items if x["status"] == status]
    if region:
        items = [x for x in items if x["region"] == region]
    if registered in ("true", "false"):
        want = registered == "true"
        items = [x for x in items if x["registered"] == want]
    total = len(items)
    start = (page - 1) * pageSize
    return {
        "total": total, "page": page, "pageSize": pageSize,
        "items": items[start:start + pageSize],
        "discoveredCount": sum(1 for x in data["items"] if x["discovered"] and not x["registered"]),
        "registeredCount": sum(1 for x in data["items"] if x["registered"]),
        "index": data["index"], "fields": data["fields"], "roles": data["roles"],
        "settings": settings, "discovery": data["discovery"],
        "capabilities": data["capabilities"], "updatedAt": data["updatedAt"],
    }


@app.get("/hosts")
def list_hosts(
    tenant: Optional[str] = Query(None),
    keyword: str = Query(""),
    identity: Dict[str, Any] = Depends(current_identity),
):
    """主机台账查询。

    平台管理员看全部；普通账号只看自己租户，避免通过台账探测其他业务系统主机。
    """
    where = ["1=1"]
    params: List[Any] = []
    if tenant:
        if not is_admin(identity) and tenant != identity["tenant_code"]:
            raise HTTPException(status_code=403, detail="无权访问其他租户的主机台账")
        where.append("h.tenant=%s")
        params.append(tenant)
    elif not is_admin(identity):
        where.append("h.tenant=%s")
        params.append(identity["tenant_code"])
    if keyword.strip():
        where.append("(h.host ILIKE %s OR h.role ILIKE %s OR h.note ILIKE %s)")
        kw = f"%{keyword.strip()}%"
        params += [kw, kw, kw]
    rows = pg_query(
        f"""SELECT h.host, h.tenant, h.env, h.role, h.note, h.updated_at,
                   t.name AS tenant_name, t.enabled AS tenant_enabled
              FROM hosts h
              LEFT JOIN tenants t ON t.code = h.tenant
             WHERE {' AND '.join(where)}
             ORDER BY h.host""",
        tuple(params),
    )
    return {
        "items": [
            {
                "host": r["host"],
                "tenant": r["tenant"],
                "tenantName": r.get("tenant_name") or "",
                "tenantEnabled": bool(r.get("tenant_enabled")),
                "env": r.get("env") or "",
                "role": r.get("role") or "",
                "note": r.get("note") or "",
                "updatedAt": r.get("updated_at").isoformat() if r.get("updated_at") else "",
            }
            for r in rows
        ],
        "note": "hosts 台账只用于没有业务租户字段的系统/中间件日志；业务容器日志优先按 namespace_tenant 判定。",
    }


@app.post("/hosts")
def upsert_host(payload: HostIn, identity: Dict[str, Any] = Depends(current_identity)):
    """新增/更新主机归属（管理员）。host 是主键，重复提交即覆盖。"""
    if not is_admin(identity):
        raise HTTPException(status_code=403, detail="仅平台管理员可维护主机台账")
    host = payload.host.strip()
    tenant = payload.tenant.strip().lower()
    if not host or not tenant:
        raise HTTPException(status_code=400, detail="host 与 tenant 不能为空")
    if not tenant_enabled(tenant):
        raise HTTPException(status_code=400, detail=f"租户 {tenant} 不存在或已停用")
    pg_exec(
        """INSERT INTO hosts (host, tenant, env, role, note, updated_at)
           VALUES (%s, %s, %s, %s, %s, now())
           ON CONFLICT (host) DO UPDATE
              SET tenant=EXCLUDED.tenant, env=EXCLUDED.env,
                  role=EXCLUDED.role, note=EXCLUDED.note, updated_at=now()""",
        (host, tenant, (payload.env or "prod").strip(),
         (payload.role or "").strip() or None, (payload.note or "").strip() or None),
    )
    # hosts 台账有 30s 缓存（derive_tenant 用），立即失效避免新映射等半分钟。
    _HOST_CACHE["ts"] = 0.0
    return {"ok": True, "host": host, "tenant": tenant,
            "message": f"{host} 的系统日志将归属租户 {tenant}"}


@app.delete("/hosts/{host}")
def delete_host(host: str, identity: Dict[str, Any] = Depends(current_identity)):
    if not is_admin(identity):
        raise HTTPException(status_code=403, detail="仅平台管理员可维护主机台账")
    rows = pg_query("SELECT host, tenant FROM hosts WHERE host=%s", (host,))
    if not rows:
        raise HTTPException(status_code=404, detail="主机台账记录不存在")
    pg_exec("DELETE FROM hosts WHERE host=%s", (host,))
    _HOST_CACHE["ts"] = 0.0
    return {"ok": True, "message": f"已删除 {host} 的主机归属（租户 {rows[0]['tenant']}）"}


@app.post("/sources", status_code=201)
def create_source(payload: SourceIn, identity: Dict[str, Any] = Depends(current_identity)):
    payload.tenant = resolve_tenant(identity, payload.tenant)
    sql, vals = _upsert_sql(payload)
    try:
        rows = pg_query(sql, vals)
    except Exception as e:  # noqa: BLE001
        raise HTTPException(status_code=500, detail=f"保存数据源配置失败：{e}")
    _cache.clear()
    return {"ok": True, "id": rows[0]["id"], "sourceKey": vals["source_key"]}


@app.put("/sources/{source_key}")
def update_source(source_key: str, payload: SourceIn,
                  identity: Dict[str, Any] = Depends(current_identity)):
    payload.source_key = source_key
    payload.tenant = resolve_tenant(identity, payload.tenant)
    sql, vals = _upsert_sql(payload)
    try:
        rows = pg_query(sql, vals)
    except Exception as e:  # noqa: BLE001
        raise HTTPException(status_code=500, detail=f"更新数据源配置失败：{e}")
    _cache.clear()
    return {"ok": True, "id": rows[0]["id"], "sourceKey": source_key}


@app.delete("/sources/{source_key}")
def delete_source(source_key: str, tenant: Optional[str] = Query(None),
                  identity: Dict[str, Any] = Depends(current_identity)):
    """仅删除平台侧登记配置；不会、也不能删除已写入 Elasticsearch 的真实日志。"""
    tenant = resolve_tenant(identity, tenant)
    pg_exec("DELETE FROM data_sources WHERE tenant=%s AND source_key=%s", (tenant, source_key))
    _cache.clear()
    return {"ok": True, "sourceKey": source_key,
            "note": "仅移除登记配置；已接入的日志仍会在自动发现中显示"}


@app.post("/sources/batch-status")
def batch_status(payload: Dict[str, Any],
                 identity: Dict[str, Any] = Depends(current_identity)):
    """批量启用/停用/维护：真实写入状态覆盖。未登记的来源会自动补一条最小登记。"""
    keys = payload.get("keys") or []
    status = payload.get("status") or ""   # ""＝恢复正常，维护中，已停用
    tenant = resolve_tenant(identity, payload.get("tenant"))
    if not keys:
        raise HTTPException(status_code=400, detail="keys 不能为空")
    override = {"维护中": "维护中", "已停用": "已停用"}.get(status, None)
    changed = 0
    for k in keys:
        existing = pg_query(
            "SELECT * FROM data_sources WHERE tenant=%s AND source_key=%s", (tenant, k)
        )
        if existing:
            pg_exec("UPDATE data_sources SET status_override=%s, updated_at=now() WHERE id=%s",
                    (override, existing[0]["id"]))
        elif override:
            p = SourceIn(tenant=tenant, source_key=k, ingest_type="自定义",
                         status_override=override, note="批量操作自动生成的最小登记")
            sql, vals = _upsert_sql(p)
            pg_query(sql, vals)
        changed += 1
    _cache.clear()
    return {"ok": True, "changed": changed, "status": status or "正常"}


@app.get("/sources/{source_key}")
def source_detail(source_key: str, tenant: Optional[str] = Query(None),
                  identity: Dict[str, Any] = Depends(current_identity)):
    tenant = resolve_tenant(identity, tenant)
    """详情：登记配置 + 真实趋势 / 级别分布 / 字段覆盖率 / 样例原始日志。"""
    settings = load_settings()
    data = merge_sources(tenant, settings)
    item = next((x for x in data["items"] if x["sourceKey"] == source_key), None)
    if not item:
        raise HTTPException(status_code=404, detail="该来源在当前租户索引中未发现且无登记配置")
    fields = data["fields"]
    roles = resolve_roles(fields, settings, item.get("fieldMap"))
    sf = agg_field(fields, roles["source"]["field"])
    tf = roles["time"]["field"]
    idx = index_for(tenant, item.get("targetIndex") or "")
    detail: Dict[str, Any] = {"config": item, "roles": roles, "index": idx,
                              "trend": [], "fieldCoverage": {}, "samples": [],
                              "note": "该来源当前无日志，详情仅展示登记配置"}
    if not sf or not tf or not item["discovered"]:
        return detail

    to = now_ms()
    frm = to - 24 * 3600 * 1000
    must: List[Dict[str, Any]] = [
        {"range": {tf: {"gte": frm, "lte": to}}},
        {"term": {sf: source_key}},
    ]
    # 24h 趋势 + 抽样原始日志 + 字段覆盖率（exists 聚合，按真实 mapping 逐字段）
    aggs: Dict[str, Any] = {
        "trend": {"date_histogram": {"field": tf, "fixed_interval": "1h",
                                    "min_doc_count": 0, "time_zone": "+08:00",
                                    "extended_bounds": {"min": frm, "max": to}}}
    }
    cov_keys: Dict[str, str] = {}
    for i, f in enumerate(sorted(k for k in fields if "." not in k and k != "raw")):
        agg_key = f"cov{i}"
        cov_keys[agg_key] = f
        aggs[agg_key] = {"filter": {"exists": {"field": f}}}
    body = {"size": 5, "query": {"bool": {"must": must}},
            "sort": [{tf: {"order": "desc"}}], "aggs": aggs,
            "_source": True}
    try:
        resp = os_client.search(index=idx, body=body)
    except Exception as e:  # noqa: BLE001
        raise HTTPException(status_code=502, detail=f"opensearch detail error: {e}")
    buckets = resp.get("aggregations", {}).get("trend", {}).get("buckets", [])
    detail["trend"] = [
        {"t": to_local(b["key"]), "v": b["doc_count"]} for b in buckets
    ]
    aggr = resp.get("aggregations", {})
    total = resp.get("hits", {}).get("total", {})
    doc_total = total.get("value", 0) if isinstance(total, dict) else total or 0
    detail["fieldCoverage"] = {
        cov_keys[k]: round(aggr[k]["doc_count"] / doc_total * 100, 1) if doc_total else 0.0
        for k in cov_keys
    }
    detail["samples"] = [
        {"id": h.get("_id"), "time": to_local(h["_source"].get(tf)),
         "raw": h["_source"].get("raw") or json.dumps(h["_source"], ensure_ascii=False),
         "source": h["_source"]}
        for h in resp.get("hits", {}).get("hits", [])
    ]
    detail["note"] = "全部指标来自 Elasticsearch 真实聚合（近 24 小时）"
    return detail


class TestReq(BaseModel):
    ingest_type: str = "Agent"
    endpoint: Optional[str] = ""
    source_key: Optional[str] = ""
    tenant: Optional[str] = None
    target_index: Optional[str] = ""


@app.post("/sources/test")
def test_connectivity(req: TestReq):
    """真实连通性校验。任何失败都如实返回原因，不产生假的「正常 / 12ms」。"""
    # 本端点无登录身份上下文，租户必须由调用方显式给出；缺失就明确报错，
    # 不能靠"兜底租户"去猜（否则会拿错索引起探测结果）。
    if not req.tenant:
        raise HTTPException(status_code=400, detail="请指定租户编码后再做连通性校验")
    started = time.time()
    result: Dict[str, Any] = {
        "ok": False, "type": req.ingest_type, "endpoint": req.endpoint or "",
        "checkedAt": to_local(now_ms()), "evidence": {}, "detail": "",
    }

    def done(ok: bool, detail: str):
        result["ok"] = ok
        result["detail"] = detail
        result["latencyMs"] = round((time.time() - started) * 1000, 1)
        return result

    if req.ingest_type == "Agent":
        idx = index_for(req.tenant, req.target_index or "")
        fields = fields_for(idx)
        roles = resolve_roles(fields, load_settings())
        sf = agg_field(fields, roles["source"]["field"])
        tf = roles["time"]["field"]
        if not req.source_key:
            return done(False, "Agent 类型需要指定「来源标识」，用于匹配真实日志中的来源字段值")
        if not sf or not tf:
            return done(False, "索引缺少可用的来源/时间字段，请先在接入设置里指定字段角色")
        frm = now_ms() - 24 * 3600 * 1000
        body = {
            "size": 0,
            "query": {"bool": {"must": [
                {"range": {tf: {"gte": frm}}}, {"term": {sf: req.source_key}},
            ]}},
            "aggs": {"last": {"max": {"field": tf}}},
        }
        try:
            r = os_client.search(index=idx, body=body)
        except Exception as e:  # noqa: BLE001
            return done(False, f"Elasticsearch 查询失败：{e}")
        cnt = r.get("hits", {}).get("total", {})
        n = cnt.get("value", 0) if isinstance(cnt, dict) else cnt or 0
        result["evidence"] = {
            "index": idx, "matchField": sf, "matchValue": req.source_key,
            "last24hCount": n,
            "lastReceive": to_local(r.get("aggregations", {}).get("last", {}).get("value")),
        }
        # 附带管控面真实 Agent 概况（维护中既不算运行中也不算离线，故用「非离线」口径）
        try:
            with httpx.Client(timeout=1.5) as c:
                rr = c.get(f"{AGENT_SERVICE}/agents", params={"pageSize": 200})
                st = rr.json().get("stats", {})
                total = st.get("total", 0)
                result["evidence"]["agents"] = (
                    f"注册 {total} 台 / 运行中 {st.get('online', 0)} 台 / 离线 {st.get('offline', 0)} 台"
                )
        except Exception:  # noqa: BLE001
            result["evidence"]["agents"] = "管控服务暂不可达"
        if n > 0:
            return done(True, f"接入正常：近 24 小时在 {idx} 检测到 {n} 条 {sf}={req.source_key} 的日志")
        return done(False, f"近 24 小时未在 {idx} 检测到 {sf}={req.source_key} 的日志（可先登记，等日志写入后自动转为运行中）")

    # Syslog / HTTP / Kafka / 自定义：都需要一个可连通的地址
    ep = (req.endpoint or "").strip()
    if not ep:
        return done(False, "请填写接收地址（host:port 或完整 URL）")
    parsed = urlparse(ep if "://" in ep else f"//{ep}")
    host = parsed.hostname
    port = parsed.port or (514 if req.ingest_type == "Syslog" else
                           9092 if req.ingest_type == "Kafka" else
                           443 if parsed.scheme == "https" else 80)
    if not host:
        return done(False, f"无法从「{ep}」解析出主机名")
    try:
        with socket.create_connection((host, port), timeout=2.5):
            pass
    except Exception as e:  # noqa: BLE001
        return done(False, f"TCP 连接 {host}:{port} 失败：{e}")
    result["evidence"]["tcp"] = f"{host}:{port} 可达"

    if req.ingest_type in ("HTTP", "自定义") and parsed.scheme in ("http", "https"):
        try:
            with httpx.Client(timeout=3.0, follow_redirects=False) as c:
                r = c.get(ep)
            result["evidence"]["httpStatus"] = r.status_code
            return done(True, f"HTTP 探测成功：{ep} 返回 {r.status_code}（服务在监听即视为连通）")
        except Exception as e:  # noqa: BLE001
            # TCP 通但 HTTP 无响应 → 仍算连通，如实说明
            result["evidence"]["httpError"] = str(e)

    if req.ingest_type == "Kafka":
        try:
            from kafka import KafkaConsumer
            consumer = KafkaConsumer(
                bootstrap_servers=KAFKA_BROKER,
                request_timeout_ms=3000,
                api_version_auto_timeout_ms=3000,
            )
            topics = sorted(consumer.topics())
            consumer.close()
            result["evidence"]["broker"] = KAFKA_BROKER
            result["evidence"]["topics"] = topics
            return done(True, f"Kafka broker {KAFKA_BROKER} 可达，当前 topic：{', '.join(topics) if topics else '（无）'}")
        except Exception as e:  # noqa: BLE001
            result["evidence"]["kafkaProbe"] = str(e)[:200]

    return done(True, f"TCP 连接 {host}:{port} 成功（真实探测，未做应用层握手）")


@app.get("/export")
def export_config(tenant: Optional[str] = Query(None),
                  identity: Dict[str, Any] = Depends(current_identity)):
    tenant = resolve_tenant(identity, tenant)
    """导出真实登记配置 + 自动发现清单，供新环境导入/存档。"""
    settings = load_settings()
    data = merge_sources(tenant, settings)
    payload = {
        "exportedAt": to_local(now_ms()),
        "tenant": tenant,
        "index": data["index"],
        "settings": settings,
        "fieldRoles": data["roles"],
        "sources": [
            {k: v for k, v in x.items() if k not in ("levels", "hosts", "tenants")}
            for x in data["items"] if x["registered"]
        ],
        "discovered": [x["sourceKey"] for x in data["items"] if x["discovered"] and not x["registered"]],
        "note": "由 ingest-service 从 Elasticsearch 与 PostgreSQL 实时导出，非静态样例",
    }
    content = json.dumps(payload, ensure_ascii=False, indent=2)
    fname = f"data-sources-{tenant}-{datetime.now(tz=CST).strftime('%Y%m%d-%H%M%S')}.json"
    return Response(
        content=content.encode("utf-8"),
        media_type="application/json; charset=utf-8",
        headers={"Content-Disposition": f'attachment; filename="{fname}"'},
    )


# ---- 采集器通道：受信任的采集端按来源打标后批量上报 ----
# 鉴权用独立的 COLLECTOR_KEY（基础设施凭证），与"应用 API Key"区分开：
# 采集器是受信基础设施，允许每条记录带不同租户（一个采集器可跨多租户）；
# 应用直报则必须用绑定租户的 API Key，不允许自报租户。
COLLECTOR_KEYS = os.getenv("INGEST_COLLECTOR_KEYS", "")
# 环境变量凭证属于待迁移状态：提示只在每个进程打一次，避免采集端每秒上报时刷屏。
_legacy_warned = False
_legacy_warn_lock = threading.Lock()


def collector_authorized(key: Optional[str]) -> Optional[Dict[str, Any]]:
    """按 key_hash 查采集器台账，返回含 tenant_allow 的凭证主体。

    兼容旧环境变量：表中查不到但环境变量命中时返回 legacy 主体（不做白名单限制），
    保证现有演示链路不中断；但每次命中都打 warning，推动迁移到台账。
    """
    if not key:
        return None
    digest = hashlib.sha256(key.strip().encode("utf-8")).hexdigest()
    try:
        rows = pipeline_store.pg_query(
            "SELECT code, name, tenant_allow FROM log_collectors WHERE key_hash=%s",
            (digest,),
        )
    except Exception as e:  # noqa: BLE001
        log.warning(f"采集器凭证台账查询失败，沿用环境变量凭证：{type(e).__name__}: {e}",
            extra={"event": "ingest.collector_auth.ledger_failed", "status": 503})
        rows = []
    if rows:
        r = rows[0]
        allow = r.get("tenant_allow")
        if isinstance(allow, str):
            try:
                allow = json.loads(allow)
            except ValueError:
                allow = []
        r["tenant_allow"] = [str(x) for x in (allow or [])]
        r["legacy"] = False
        return r
    for k in COLLECTOR_KEYS.split(","):
        if k.strip() and secrets.compare_digest(k.strip(), key.strip()):
            global _legacy_warned
            if not _legacy_warned:
                with _legacy_warn_lock:
                    if not _legacy_warned:
                        _legacy_warned = True
                        log.warning(
                            "采集端仍在使用环境变量凭证（仅提示一次），请尽快迁移到采集器台账",
                            extra={"event": "ingest.collector_auth.legacy", "status": 200},
                        )
            return {"code": "env-legacy", "name": "环境变量凭证",
                    "tenant_allow": [], "legacy": True}
    return None


def require_collector(
    x_collector_key: Optional[str] = Header(None),
) -> Dict[str, Any]:
    """采集器通道鉴权依赖，返回凭证主体供归属判定使用。

    写成依赖而不是函数体内判断，是为了让鉴权先于 body 解析执行：否则未携带凭证的请求
    会先被 body schema 拦成 422，既是无效信息暴露，也不符合「未授权一律 401」的语义。
    """
    collector = collector_authorized(x_collector_key)
    if not collector:
        raise HTTPException(status_code=401, detail="采集器凭证无效")
    return collector


_HOST_CACHE: Dict[str, Any] = {"ts": 0.0, "map": {}}
_HOST_CACHE_TTL = 30.0

_NS_CACHE: Dict[str, Any] = {"ts": 0.0, "map": {}}
_NS_CACHE_TTL = 30.0


def namespace_tenant_map() -> Dict[str, str]:
    """K8s namespace → 租户(code) 映射，带 30s 缓存（与 hosts 台账同构）。

    租户按业务系统划分后，K8s 场景最可靠的归属来源是容器日志文件名里的 namespace：
    采集器不注入 tenant_id，服务端用 namespace 查这张映射表定租户。新增业务系统
    只需在 namespace_tenant 表加一行，不改采集器配置与服务端规则。
    """
    now = time.time()
    if now - _NS_CACHE["ts"] > _NS_CACHE_TTL:
        try:
            rows = pg_query("SELECT namespace, tenant FROM namespace_tenant WHERE tenant <> ''")
            _NS_CACHE["map"] = {str(r["namespace"]): str(r["tenant"]) for r in rows}
            _NS_CACHE["ts"] = now
        except Exception as e:  # noqa: BLE001
            # 查库失败不缓存空结果，避免一次抖动导致整批 K8s 日志落 unknown
            log.warning(f"租户映射台账查询失败，沿用旧缓存：{type(e).__name__}: {e}",
            extra={"event": "ingest.tenant_map.ledger_failed", "status": 503})
    return _NS_CACHE["map"]


def k8s_namespace_from_src(src: str) -> str:
    """从 K8s 容器日志路径解析 namespace。

    Docker/CRI 容器日志文件名格式：<pod>_<namespace>_<container>.log
    pod / namespace / container 名都不含下划线（K8s DNS 命名规则），所以按 '_'
    切分取倒数第二段即 namespace。非 K8s 路径返回空串，由调用方回退其他判定。
    例：/var/log/containers/order-7d9f_i6000_order-1a2b.log -> i6000
    """
    base = os.path.basename(str(src or ""))
    if not base.endswith(".log"):
        return ""
    parts = base[: -len(".log")].split("_")
    if len(parts) < 3:
        return ""
    return parts[-2]


def host_tenant_map() -> Dict[str, str]:
    """主机台账缓存（30s）：系统/中间件/数据库日志的归属依据。

    为什么缓存：采集器一次上报几百条，逐条查库会把 PostgreSQL 打满；
    而台账变更频率极低（CMDB 同步），30s 的陈旧度完全可接受。
    查库失败时**不缓存空结果**，避免一次抖动导致整批日志全落 unknown。
    """
    now = time.time()
    if now - _HOST_CACHE["ts"] > _HOST_CACHE_TTL:
        try:
            rows = pg_query("SELECT host, tenant FROM hosts WHERE tenant <> ''")
            _HOST_CACHE["map"] = {str(r["host"]): str(r["tenant"]) for r in rows}
            _HOST_CACHE["ts"] = now
        except Exception as e:  # noqa: BLE001
            log.warning(f"主机台账查询失败，沿用旧缓存：{type(e).__name__}: {e}",
            extra={"event": "ingest.hosts.ledger_failed", "status": 503})
    return _HOST_CACHE["map"]


def audit_tenant_decision(action: str, collector: Optional[Dict[str, Any]],
                          injected: str, inferred: str, final: str,
                          rec: Dict[str, Any]) -> None:
    """记录归属冲突 / 越界，便于事后追溯是谁在伪造租户。"""
    try:
        pg_exec(
            """INSERT INTO ingest_security_audit
               (collector_code, action, injected, inferred, final_tenant, host, src_file, sample)
               VALUES (%s,%s,%s,%s,%s,%s,%s,%s)""",
            (
                str((collector or {}).get("code") or ""), action,
                injected[:128], inferred[:128], final[:128],
                str(rec.get("host") or "")[:128],
                str(rec.get("src_file") or "")[:256],
                json.dumps(rec, ensure_ascii=False)[:1000],
            ),
        )
    except Exception as e:  # noqa: BLE001
        log.warning(f"安全审计写入失败：{type(e).__name__}: {e}",
            extra={"event": "ingest.audit.write_failed", "status": 500})


def derive_tenant(rec: Dict[str, Any],
                  collector: Optional[Dict[str, Any]] = None) -> Tuple[str, str]:
    """归属判定：服务端推导优先，采集端注入仅作补充，越界拒收。

    旧实现把采集端注入的 tenant_id 放第一优先级——任何持有 collector key 的人
    都能往任意租户写数据，索引隔离与行级过滤在这个口子下全部失效。现在改为：

      推导值 = K8s namespace 映射 > 主机台账(hosts) > 来源文件名
      注入值与推导值冲突 → 以推导为准 + 审计
      **推导不出归属 → 直接拒收**（注入值不参与最终归属，只用于比对留痕）
      最终值不在 collector.tenant_allow 白名单 → 拒收该条 + 审计

    租户按业务系统划分：K8s 日志最可靠的来源是容器文件名里的 namespace（部署
    元数据，非正文），查 namespace_tenant 映射表定租户；平台自身组件日志靠 host
    台账（CMDB 雏形）归到 log-system；本地构造日志走文件名兜底（兼容 demo）。
    """
    injected = str(rec.get("tenant_id") or "").strip()
    inferred = ""
    src = str(rec.get("src_file") or "").strip()

    # 1) K8s 场景：从容器日志文件名解析 namespace，查映射表（最高优先级）
    ns = k8s_namespace_from_src(src)
    if ns:
        inferred = namespace_tenant_map().get(ns, "")

    # 2) 平台自身组件日志：host → hosts 台账（如 web/redis/postgres/kafka → log-system）
    host = str(rec.get("host") or "").strip()
    if not inferred and host:
        inferred = host_tenant_map().get(host, "")

    # 3) 兜底：来源文件名（仅用于非 K8s 的单文件日志，如本地 /var/log/app/acme.log）
    #
    #    绝不能对 K8s 容器路径生效：<pod>_<namespace>_<container>.log 去掉 .log 后
    #    整串会被当成"租户名"，于是未配置映射的 namespace 会报成
    #    「租户 app-1_prod-pms_app-2 不存在」，把排查方向引到完全错误的地方。
    #    这里以「是否解析出 namespace」为准：是 K8s 路径就只认 namespace 映射结果。
    if not inferred and src and not ns:
        base = os.path.basename(src)
        if base.endswith(".log"):
            inferred = base[: -len(".log")]

    # 注入值只用于「与推导值比对」，永远不能单独决定归属：判不出来源就拒收，
    # 否则任何持有采集器 key 的人都能把数据写进任意已启用租户。
    if not inferred:
        if injected:
            audit_tenant_decision("unassigned", collector, injected, inferred, "", rec)
        return "", "unassigned"

    final = inferred
    action = "ok"
    if injected and injected != inferred:
        action = "mismatch"

    allow = set(str(x) for x in ((collector or {}).get("tenant_allow") or []))
    if allow and final and final not in allow:
        audit_tenant_decision("out_of_scope", collector, injected, inferred, "", rec)
        return "", "out_of_scope"
    if action == "mismatch":
        audit_tenant_decision("mismatch", collector, injected, inferred, final, rec)
    return final, action


def reject_reason(rec: Dict[str, Any], tenant: str, known: set) -> str:
    """给出「无法归属」的可操作原因，供采集端日志与运维直接定位。

    平台没有 logs-unknown 兜底桶，判不出租户就必须拒收，因此原因要能指向
    具体的配置缺口：namespace 未映射 / 主机未进台账 / 租户已停用。
    """
    src = str(rec.get("src_file") or "").strip()
    ns = k8s_namespace_from_src(src)
    if ns:
        # K8s 场景优先指向 namespace：这是现场唯一需要改的地方（加一行映射）
        if tenant and tenant not in known:
            return f"namespace「{ns}」映射到已停用租户「{tenant}」（请更新 namespace_tenant 表）"
        return f"namespace「{ns}」未在 namespace_tenant 表配置租户映射"
    if tenant and tenant not in known:
        return f"租户「{tenant}」不存在或已停用"
    host = str(rec.get("host") or "").strip()
    if host:
        return f"主机「{host}」不在 hosts 台账"
    if src:
        return f"来源文件「{os.path.basename(src)}」无法映射到任何租户"
    return "记录既无 host 也无 src_file，缺少判定归属所需的来源元数据"


@app.post("/ingest/collector")
def ingest_collector(
    records: List[Dict[str, Any]] = Body(...),
    collector: Dict[str, Any] = Depends(require_collector),
):
    """采集器批量上报（Fluent Bit 等）。每条记录按来源元数据判定租户。

    归属必须清晰：判定不出租户（namespace 未映射 / 主机不在台账 / 租户已停用）
    的记录**直接拒收**，并在响应里给出原因分类与样本，便于当场定位配置缺口。
    平台只保留真实业务系统租户，不存在 logs-unknown 这类兜底桶。
    鉴权由 require_collector 依赖前置完成。
    """
    t0 = time.perf_counter()
    if not isinstance(records, list) or not records:
        raise HTTPException(status_code=400, detail="records 不能为空")
    if len(records) > MAX_PAYLOAD:
        raise HTTPException(status_code=413, detail=f"单次上报超过 {MAX_PAYLOAD} 条，请减小采集批大小")

    known = {r["code"] for r in pg_query("SELECT code FROM tenants WHERE enabled")}
    buckets: Dict[str, List[Dict[str, Any]]] = {}
    raw_buckets: Dict[str, List[Dict[str, Any]]] = {}
    rejected = 0      # 越白名单，拒收且不入库（已写审计）
    mismatches = 0    # 注入值与推导冲突，已按推导纠正
    unassigned = 0    # 判定不出租户 → 拒收（没有 unknown 兜底）
    reasons: Dict[str, int] = {}
    samples: List[Dict[str, str]] = []
    for rec in records:
        if not isinstance(rec, dict):
            rejected += 1
            continue
        tenant, action = derive_tenant(rec, collector)
        if action == "out_of_scope":
            rejected += 1
            continue
        if action == "mismatch":
            mismatches += 1
        if not tenant or tenant not in known:
            # 归属不清晰就拒收：宁可少采，也不制造归属不明的数据。
            unassigned += 1
            why = reject_reason(rec, tenant, known)
            reasons[why] = reasons.get(why, 0) + 1
            if len(samples) < 5:
                samples.append({
                    "reason": why,
                    "host": str(rec.get("host") or "")[:64],
                    "srcFile": str(rec.get("src_file") or "")[:200],
                })
            continue
        # 按租户分桶而不是按索引名分桶：写入目标已改为按天索引 + 写别名，
        # 同一租户的不同日期索引不能拆成不同 Kafka key。
        # 先存原始记录，合并续行后再归一化：堆栈续行必须紧邻上一条才有意义，
        # 归一化会改写 message，按改写后的正文判断续行会漏判。
        raw_buckets.setdefault(tenant, []).append(rec)

    buckets: Dict[str, List[Dict[str, Any]]] = {
        t: [normalize_record(r, t) for r in log_schema.merge_continuations(recs)]
        for t, recs in raw_buckets.items()
    }

    # 服务端解析管线：默认 shadow 模式，只把新解析结果写进 attrs.__shadow，
    # 主字段仍走老链路。比对确认无误后再把 PIPELINE_MODE 切成 active。
    for tenant, docs in buckets.items():
        pipeline.process(docs, tenant)

    accepted = 0
    kafka_ok = 0
    os_ok = 0
    ch_ok = 0
    errors = []
    # 逐个租户写：OS 走该租户的写别名，Kafka 按租户 key 分区。
    for tenant, docs in buckets.items():
        kafka_tenant = tenant   # buckets 只含判定成功的租户，不存在空 key
        # 采集器一次 flush 可能上千条：按 MAX_BATCH 分片，避免整个 chunk 因单批过大被拒后
        # 无限重试（采集链路上最常见的数据丢失点）。
        for i in range(0, len(docs), MAX_BATCH):
            part = docs[i:i + MAX_BATCH]
            if kafka_writer.use_opensearch():
                try:
                    idx = index_manager.ensure_write_target(os_client, tenant)
                    es_bulk(os_client, [{"_index": idx, "_source": d} for d in part])
                    os_ok += len(part)
                except Exception as e:  # noqa: BLE001
                    errors.append(f"opensearch[{kafka_tenant}]: {e}")
            if kafka_writer.use_kafka():
                try:
                    kafka_ok += kafka_writer.publish(part, kafka_tenant)
                    mq_health.note_success(pg_exec)
                except Exception as e:  # noqa: BLE001
                    backend = kafka_writer.backend()
                    errors.append(f"{backend}[{kafka_tenant}]: {e}")
                    mq_health.note_failure(backend, f"{type(e).__name__}: {e}", pg_exec)
                    # MQ 组件不可用：记中文异常 + 降级直写 Elasticsearch。
                    # 否则「MQ 不可用」这条日志本身也会一直 502，永远进不了平台。
                    now_ts = time.time()
                    if now_ts - _MQ_FAIL_LOG_TS[0] >= 30:
                        _MQ_FAIL_LOG_TS[0] = now_ts
                        log_biz.warning(
                            f"MQ 写入失败：{backend} 不可用，已降级直写 Elasticsearch，"
                            f"原因 {type(e).__name__}: {e}",
                            extra={"event": "mq.write.failed", "status": 503, "backend": backend,
                                   "reason": f"{type(e).__name__}: {e}"[:200]},
                        )
                    try:
                        idx = index_manager.ensure_write_target(os_client, kafka_tenant)
                        es_bulk(os_client, [{"_index": idx, "_source": d} for d in part])
                        os_ok += len(part)
                    except Exception as e2:  # noqa: BLE001
                        errors.append(f"opensearch[{kafka_tenant}]: {e2}")
            if ch_writer.enabled():
                try:
                    ch_ok += ch_writer.publish(part, kafka_tenant)
                except Exception as e:  # noqa: BLE001
                    errors.append(f"clickhouse[{kafka_tenant}]: {e}")
            accepted += len(part)

    if errors and os_ok == 0 and kafka_ok == 0 and ch_ok == 0:
        raise HTTPException(status_code=502, detail="; ".join(errors[:5]))

    duration = round((time.perf_counter() - t0) * 1000, 1)
    # 关键位置：只在异常批次留痕。
    # 正常批次不能记——采集入口自己产生的日志会被采集器再采回来，
    # 每一批都记会形成「采集 → 产生事件 → 再采集」的自激循环。
    # 正常吞吐看指标；日志只留给「拒收、空批、明显变慢」这三种要人看的情况。
    # 正常批次记 INFO 轨迹（吞吐、去向、耗时），异常批次升级为 WARN。
    # 采集端已过滤 event 前缀 ingest.batch.，这些日志不会再被采回，因此不会自激。
    if unassigned:
        detail = "；".join(f"{k}（{v} 条）" for k, v in list(reasons.items())[:3])
        log_biz.warning(
            f"采集器上报 {unassigned} 条日志无法归属租户，已拒收，请补齐归属配置：{detail}",
            extra={"event": "ingest.batch.unassigned", "status": 400, "count": unassigned},
        )
    return {
        "ok": os_ok > 0 or kafka_ok > 0 or ch_ok > 0,
        "accepted": accepted,
        "rejected": rejected + unassigned,
        "tenantMismatches": mismatches,
        "written": {"elasticsearch": os_ok, "opensearch": os_ok,
                    "kafka": kafka_ok, "clickhouse": ch_ok},
        "storageMode": kafka_writer.mode(),
        **mq_health.status_fields(),
        "byTenant": {k: len(v) for k, v in buckets.items()},
        "unassigned": unassigned,
        "rejectReasons": reasons,
        "rejectSamples": samples,
        "message": (
            "已按服务端推导的租户写入"
            + (f"，{mismatches} 条注入租户与推导冲突已纠正" if mismatches else "")
            + (f"，{rejected} 条越出采集器租户白名单被拒收" if rejected else "")
            + (f"，{unassigned} 条无法归属已拒收（详见 rejectReasons）" if unassigned else "")
        ),
    }
