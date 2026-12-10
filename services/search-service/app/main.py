"""search-service —— 检索网关：Elasticsearch 检索封装（PPL + DSL）。

对应原型 LOG-0201 / DSH-0302。
- POST /query      : 文档列表检索（DSL，支持时间范围 / 级别 / 来源 / 关键字 / 分页 / 排序；返回 _id 供详情抽屉）
- POST /pql        : 原生 PPL 分析查询（/_plugins/_ppl，供检索框 PPL 与高级分析；限定只查 logs-*，禁写操作）
- POST /histogram  : 日志分布直方图 + 级别分布（DSL date_histogram + terms）
- POST /context    : 锚点日志上下文（前/后 N 条相邻日志，供详情抽屉原始日志上下展示）
- GET  /saved-views: 保存的视图列表（PG，本切片为 stub）
- POST /saved-views: 保存视图（PG，本切片为 stub）

开发期 Elasticsearch 安全插件已关闭，连接无需账号密码。租户隔离：tenant 映射到固定索引
logs-<tenant>；tenant=all 走 logs-* 并按需附加 tenant_id 过滤（由鉴权中间件统一注入，本切片前端透传）。
"""
import json
import os
import logging
import re
import time
from datetime import datetime, timezone, timedelta
from typing import Any, Dict, List, Optional

import httpx
import psycopg2.extras
from fastapi import BackgroundTasks, Depends, FastAPI, HTTPException, Query
from fastapi.middleware.cors import CORSMiddleware
from pydantic import BaseModel

from .es_client import EsClient, resolve_url
from .authz import _conn, current_identity, resolve_tenant, tenant_directory
from . import dbcompat  # 双方言访问层

# 检索入口统一由 es_gateway 解析：SEARCH_URL 优先，OPENSEARCH_* 仅作旧配置回退。
# 现网只对接 Elasticsearch 7 / 8（自建 ES8 为 HTTP + 账号密码），不再保留 Elasticsearch 分支。
SEARCH_URL = os.getenv("SEARCH_URL", "").strip() or resolve_url()
SEARCH_USER = os.getenv("SEARCH_USER") or os.getenv("OPENSEARCH_USER", "")
SEARCH_PASSWORD = os.getenv("SEARCH_PASSWORD") or os.getenv("OPENSEARCH_PASSWORD", "")
SEARCH_VERIFY_CERTS = os.getenv("SEARCH_INSECURE", "").lower() not in ("1", "true", "yes", "on")

# 连接惰性建立，模块导入不触发网络。
client = EsClient.from_env()

# ---- 统一结构化日志（stdout JSON，供平台自采） ----
import os as _log_os
import sys as _log_sys
_LOG_SERVICES_DIR = _log_os.path.dirname(_log_os.path.dirname(_log_os.path.dirname(_log_os.path.abspath(__file__))))
if _LOG_SERVICES_DIR not in _log_sys.path:
    _log_sys.path.insert(0, _LOG_SERVICES_DIR)
from log_setup import setup_logging, install_http_logging, get_logger  # noqa: E402
setup_logging("search-service")
log_biz = get_logger("search.query")

log = logging.getLogger(__name__)

app = FastAPI(title="search-service", version="0.3.0")
install_http_logging(app, "search-service")
app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_methods=["*"],
    allow_headers=["*"],
)


# ---------------------------------------------------------------------------
# saved-views 持久化：复用 authz 的惰性 PG 连接，不再维护第二套连接逻辑
# ---------------------------------------------------------------------------
def pg_query(sql: str, params: tuple = ()) -> List[Dict[str, Any]]:
    return dbcompat.query(sql, params, conn=_conn())


def init_db() -> None:
    if dbcompat.is_mysql():
        return
    try:
        with _conn().cursor() as cur:
            cur.execute(
                """
                CREATE TABLE IF NOT EXISTS saved_views (
                    id SERIAL PRIMARY KEY,
                    tenant_id TEXT NOT NULL,
                    owner TEXT NOT NULL,
                    name TEXT NOT NULL,
                    payload JSONB NOT NULL DEFAULT '{}'::jsonb,
                    created_at TIMESTAMPTZ DEFAULT now(),
                    updated_at TIMESTAMPTZ DEFAULT now(),
                    UNIQUE (tenant_id, owner, name)
                )
                """
            )
    except Exception as e:  # noqa: BLE001
        log.warning(f"数据库初始化跳过（表可能已存在或数据库暂不可用）：{type(e).__name__}: {e}",
            extra={"event": "search.init_db.skipped", "status": 500})


@app.on_event("startup")
def _startup() -> None:
    init_db()


# ----------------------------------------------------------------------------
# 租户 → 索引 路由
#
# 索引命名是**约定**（logs-<租户编码>），不再维护硬编码租户清单：
# tenants 表是唯一真源，新增租户无需改这里。all → logs-*（仅管理员，由 authz 放行）。
# 无法归属的日志在写入入口直接拒收（不再有兜底索引），避免出现归属不明的数据。
# ----------------------------------------------------------------------------
def index_for(tenant: Optional[str]) -> str:
    if tenant in ("all", "*", "", None):
        return "logs-*"
    return f"logs-{tenant}"


# 时区：统一以东八区(Asia/Shanghai)展示时间，与本地时间对齐。
# 背景：Elasticsearch date 字段写入时归一为 UTC 存储；此处仅作用于对外展示层，
# 不影响存储。容器内已统一 TZ=Asia/Shanghai，但聚合/格式化需显式按东八区处理。
CST = timezone(timedelta(hours=8))  # Asia/Shanghai，无夏令时


# ----------------------------------------------------------------------------
# 检索耗时指标（运行总览「检索耗时分布」的数据源）
#
# 云上 ES/CSS 没有 Elasticsearch 的 query-insights 插件（top_queries-* 索引不存在），
# 因此由检索网关自己在每次检索结束后落一条耗时样本，供 dashboard 聚合 P95。
# 写入走后台任务，不占用检索响应时间；索引按天滚动，字段固定，不随日志字段变化。
# ----------------------------------------------------------------------------
METRICS_PREFIX = os.getenv("SEARCH_METRICS_INDEX_PREFIX", "ruilog-metrics-search").strip()
METRICS_ENABLED = os.getenv("SEARCH_METRICS_ENABLED", "1").strip().lower() not in ("0", "false", "no", "off")
_metrics_ready: set = set()

_METRICS_MAPPING = {
    # 单节点本地 ES 没有第二台节点承载副本；默认 1 副本会让指标索引长期 yellow。
    # 指标索引只做 P95 统计，零副本即可，云上多节点需要副本时再显式调大。
    "settings": {"number_of_shards": 1, "number_of_replicas": 0},
    "mappings": {
        "properties": {
            "timestamp": {"type": "date"},
            "latency_ms": {"type": "double"},
            "tenant": {"type": "keyword"},
            "indices": {"type": "keyword"},
            "engine": {"type": "keyword"},
            "kind": {"type": "keyword"},
            "ok": {"type": "boolean"},
        }
    }
}


def _search_headers() -> Dict[str, str]:
    if not (SEARCH_USER and SEARCH_PASSWORD):
        return {}
    import base64
    token = base64.b64encode(f"{SEARCH_USER}:{SEARCH_PASSWORD}".encode()).decode()
    return {"Authorization": f"Basic {token}"}


def _ensure_metrics_index(idx: str) -> None:
    if idx in _metrics_ready:
        return
    r = httpx.put(f"{SEARCH_URL}/{idx}", json=_METRICS_MAPPING, headers=_search_headers(),
                  timeout=5, verify=SEARCH_VERIFY_CERTS)
    # 400 = 已存在；其他错误交给写入阶段暴露，但不再重复建索引
    if r.status_code >= 400 and "already_exists" not in r.text:
        log.warning(f"检索指标索引创建失败：HTTP {r.status_code}，{r.text[:200]}",
            extra={"event": "search.metrics.index_failed", "status": r.status_code})
    _metrics_ready.add(idx)


def record_search_metric(tenant: str, indices: str, kind: str, latency_ms: float, ok: bool = True) -> None:
    """落一条检索耗时样本。失败只打日志，绝不影响检索本身。"""
    if not METRICS_ENABLED or not METRICS_PREFIX:
        return
    try:
        idx = f"{METRICS_PREFIX}-{datetime.now(CST).strftime('%Y.%m.%d')}"
        _ensure_metrics_index(idx)
        httpx.post(
            f"{SEARCH_URL}/{idx}/_doc",
            json={
                "timestamp": datetime.now(timezone.utc).isoformat(timespec="milliseconds"),
                "latency_ms": round(float(latency_ms), 1),
                "tenant": tenant,
                "indices": indices,
                "engine": "elasticsearch",
                "kind": kind,
                "ok": bool(ok),
            },
            headers=_search_headers(), timeout=5, verify=SEARCH_VERIFY_CERTS,
        )
    except Exception as e:  # noqa: BLE001
        log.warning(f"检索指标写入跳过（不影响检索结果）：{type(e).__name__}: {e}",
            extra={"event": "search.metrics.write_skipped", "status": 500})


def to_local(ts):
    """ES @timestamp (UTC ISO，如 2026-11-13T06:04:06.356Z) → 东八区 'YYYY-MM-DD HH:MM:SS'。

    供前端直接展示，避免与本地时间差 8 小时；输入为空或非预期格式时原样返回。
    """
    if not ts:
        return ts
    if isinstance(ts, datetime):
        dt = ts if ts.tzinfo else ts.replace(tzinfo=timezone.utc)
    else:
        s = str(ts).replace("Z", "+00:00")
        try:
            dt = datetime.fromisoformat(s)
        except ValueError:
            return ts
    return dt.astimezone(CST).strftime("%Y-%m-%d %H:%M:%S")


def time_range_clause(time_range: Optional[Dict[str, Any]]):
    if not time_range:
        return None
    f, t = time_range.get("from"), time_range.get("to")
    if not f and not t:
        return None
    clause: Dict[str, Any] = {}
    if f:
        clause["gte"] = f
    if t:
        clause["lte"] = t
    return {"range": {"@timestamp": clause}}


def ppl_time_filter(time_range: Optional[Dict[str, Any]]) -> Optional[str]:
    """把时间范围转成一段独立的 PPL where 条件（供 /pql 注入）。

    @timestamp 在索引里存的是 UTC 无时区字符串，PPL 比较必须用带 Z 的 ISO 字面量：
    '2026-11-16T09:12:00' 会触发 500，'2026-11-16 09:12:00' 会静默返回空结果。
    这里统一解析后转 UTC 再格式化，避免时区/格式问题。
    """
    if not time_range:
        return None
    conds: List[str] = []
    for key, op in (("from", ">="), ("to", "<=")):
        raw = time_range.get(key)
        if not raw:
            continue
        try:
            dt = datetime.fromisoformat(str(raw).replace("Z", "+00:00"))
        except ValueError:
            raise HTTPException(
                status_code=400, detail=f"timeRange.{key} 不是合法的 ISO 时间：{raw}"
            )
        if dt.tzinfo is None:
            dt = dt.replace(tzinfo=CST)
        literal = dt.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.%f")[:-3] + "Z"
        conds.append(f"@timestamp {op} '{literal}'")
    if not conds:
        return None
    return "where " + " and ".join(conds)


# ----------------------------------------------------------------------------
# 租户维度：虚拟字段 tenant ↔ 物理字段 tenant_id
#
# 检索层对外的稳定契约是「一个租户维度 tenant」，物理字段名与索引命名不外泄：
# - 请求侧：`tenant` / `tenant_code` / `tenant_name` 一律落到 `tenant_id`（接入端写入的
#   keyword，值即租户编码）；比较右侧写的是租户中文名时换成机器码（'总部生产' → 'default'），
#   否则中文名匹配机器码恒 0 条、甚至把 PPL 打成 500。
# - 结果侧：`tenant_id` 列改名 `tenant` 并换回中文名，表格里直接可读。
# 单租户范围同样适用——索引已物理隔离，这里的翻译只保证「写法能对齐」，不改变可见范围。
# ----------------------------------------------------------------------------
_TENANT_ALIAS = re.compile(
    r"(?<![A-Za-z0-9_.@])(?:tenant_id|tenant_code|tenant_name|tenant)(?![A-Za-z0-9_.@])", re.I)
_TENANT_CMP = re.compile(
    r"(?<![A-Za-z0-9_.@])tenant_id(?![A-Za-z0-9_.@])\s*"
    r"(?:=|!=|<>|\bin\b|\bnot\s+in\b|\blike\b)\s*('(?:[^'\\]|\\.)*'|\([^()]*\))", re.I)
_LITERAL_SPLIT = re.compile(r"('(?:[^'\\]|\\.)*'|\"(?:[^\"\\]|\\.)*\")")
_QUOTED = re.compile(r"'((?:[^'\\]|\\.)*)'")


def _map_outside_literals(text: str, fn) -> str:
    """只改代码段、跳过字符串字面量，避免误改 message like '%tenant%' 这类正文条件。"""
    segs = _LITERAL_SPLIT.split(text or "")
    return "".join(fn(s) if i % 2 == 0 else s for i, s in enumerate(segs))


def _strip_literals(text: str) -> str:
    """把字符串字面量替换成空串占位，只留代码段判断是否含写操作关键字。"""
    segs = _LITERAL_SPLIT.split(text or "")
    # split 带捕获组：偶数下标是代码段，奇数下标是字面量
    return "".join(s if i % 2 == 0 else "''" for i, s in enumerate(segs))


def rewrite_tenant_dimension(stmt: str, directory: List[Dict[str, str]]) -> str:
    name2code = {str(t.get("name")): str(t.get("code")) for t in directory if t.get("name")}
    # 1) 字段名归一：tenant / tenant_code / tenant_name → tenant_id
    stmt = _map_outside_literals(stmt, lambda s: _TENANT_ALIAS.sub("tenant_id", s))
    if not name2code:
        return stmt

    # 2) 值归一：只改 tenant_id 比较右侧的字面量，其余位置的字符串一律不动
    def fix(m: "re.Match") -> str:
        whole, value = m.group(0), m.group(1)
        new_value = _QUOTED.sub(
            lambda q: f"'{name2code[q.group(1)]}'" if q.group(1) in name2code else q.group(0),
            value)
        return whole[: len(whole) - len(value)] + new_value

    return _TENANT_CMP.sub(fix, stmt)


def localize_tenant_columns(data: Dict[str, Any],
                            directory: List[Dict[str, str]]) -> Dict[str, Any]:
    """结果中的 tenant_id 列 → tenant，并把租户编码换回中文名（找不到就原样返回）。"""
    schema = data.get("schema") or []
    idx = next((i for i, s in enumerate(schema) if str(s.get("name")) == "tenant_id"), None)
    if idx is None:
        return data
    code2name = {str(t.get("code")): str(t.get("name")) for t in directory if t.get("name")}
    schema[idx] = {**schema[idx], "name": "tenant"}
    for row in data.get("datarows") or []:
        if idx < len(row) and isinstance(row[idx], str) and row[idx] in code2name:
            row[idx] = code2name[row[idx]]
    data["schema"] = schema
    return data


def _terms_clause(field: str, value) -> Optional[Dict[str, Any]]:
    """统一处理单值 / 逗号串 / 数组三种入参形态。

    前端筛选控件可能传 "system"，也可能传多选数组 ["system","middleware"]，
    直接 term 会让数组变成非法 DSL（Elasticsearch 400），所以在这里收口。
    """
    if value is None or value == "":
        return None
    if isinstance(value, (list, tuple, set)):
        vals = [str(v) for v in value if v not in (None, "")]
        if not vals:
            return None
        if len(vals) == 1:
            return {"term": {field: vals[0]}}
        return {"terms": {field: vals}}
    if isinstance(value, str) and "," in value:
        vals = [v.strip() for v in value.split(",") if v.strip()]
        if not vals:
            return None
        if len(vals) == 1:
            return {"term": {field: vals[0]}}
        return {"terms": {field: vals}}
    return {"term": {field: value}}


def _multi_term_clause(field: str, value) -> Optional[Dict[str, Any]]:
    """精确匹配维度（source/host/traceId/status）：标量走 term，数组走 terms。

    与 _terms_clause 的区别：不按逗号拆分、不做字符串化，保留调用方传入的原值，
    避免来源名/主机名本身含逗号时被误切，也避免数值型 status 被转成字符串。
    """
    if value is None or value == "":
        return None
    if isinstance(value, (list, tuple, set)):
        vals = [v for v in value if v not in (None, "")]
        if not vals:
            return None
        if len(vals) == 1:
            return {"term": {field: vals[0]}}
        return {"terms": {field: vals}}
    return {"term": {field: value}}


def build_must(time_range, filters, tenant, keyword_fulltext: bool = False) -> List[Dict[str, Any]]:
    must: List[Dict[str, Any]] = []
    tr = time_range_clause(time_range)
    if tr:
        must.append(tr)
    # 租户隔离说明：固定索引 logs-<tenant> 天然隔离；all → logs-* 仅 platform_admin
    # 可用（authz.resolve_tenant 已拦截），属于管理员跨租户巡检的设计能力，
    # 因此这里不再附加 tenant_id 过滤。

    if filters:
        # 来源分类维度：log_class 先于具体 source_type 收窄，OS 侧两字段都是 keyword
        # （index template 显式声明），命中走倒排，不会退化成扫描。
        for f in ("logClass", "log_class"):
            c = _terms_clause("log_class", filters.get(f))
            if c:
                must.append(c)
                break
        for f in ("sourceType", "source_type"):
            c = _terms_clause("source_type", filters.get(f))
            if c:
                must.append(c)
                break
        c = _terms_clause("app", filters.get("app"))
        if c:
            must.append(c)
        if filters.get("level"):
            # 级别与其它维度一致：单选走 term，多选/逗号串走 terms。
            # 直接 term 吃数组会让 ES 报 "term query does not support array of values"。
            c = _terms_clause("level", filters.get("level"))
            if c:
                must.append(c)
        c = _multi_term_clause("source", filters.get("source"))
        if c:
            must.append(c)
        c = _multi_term_clause("host", filters.get("host"))
        if c:
            must.append(c)
        c = _multi_term_clause("traceId", filters.get("traceId"))
        if c:
            must.append(c)
        if filters.get("status") is not None:
            c = _multi_term_clause("status", filters.get("status"))
            if c:
                must.append(c)
        if filters.get("statusGte") is not None or filters.get("statusLte") is not None:
            rng: Dict[str, Any] = {}
            if filters.get("statusGte") is not None:
                rng["gte"] = filters["statusGte"]
            if filters.get("statusLte") is not None:
                rng["lte"] = filters["statusLte"]
            must.append({"range": {"status": rng}})
        if filters.get("keyword"):
            # 默认只检索“内容 + 定位维度”，不查 log 原始整行：
            # 整行里有时间戳、线程名（如 [http-nio-8080-exec-N]）、logger 名，
            # 搜 8080 会把几乎所有 Java 日志都命中。
            # 若默认字段 0 命中，再由调用方用 keyword_fulltext=True 回退到 log，
            # 保留异常栈/容器原文检索能力，同时不放大普通关键字。
            fields = ["message", "source", "host", "traceId"]
            if keyword_fulltext:
                fields.append("log")
            must.append(
                {
                    "multi_match": {
                        "query": filters["keyword"],
                        "fields": fields,
                        # 默认 OR 会把 ORD-20261120-9534 拆成 ord/20261120/9534
                        # 任一词命中，必须要求所有词同时出现。
                        "operator": "and",
                    }
                }
            )
    return must


# ----------------------------------------------------------------------------
# 请求模型
# ----------------------------------------------------------------------------
class QueryReq(BaseModel):
    tenant: Optional[str] = None
    timeRange: Optional[Dict[str, Any]] = None
    filters: Optional[Dict[str, Any]] = None
    page: int = 1
    pageSize: int = 20
    sort: Optional[Dict[str, Any]] = None


class PqlReq(BaseModel):
    pql: str
    tenant: Optional[str] = None
    timeRange: Optional[Dict[str, Any]] = None


class HistReq(BaseModel):
    tenant: Optional[str] = None
    timeRange: Optional[Dict[str, Any]] = None
    filters: Optional[Dict[str, Any]] = None
    interval: Optional[str] = None


class ContextReq(BaseModel):
    tenant: Optional[str] = None
    time: str  # 锚点日志的 @timestamp（ISO，UTC）
    source: Optional[str] = None  # 限定同一来源，取该服务流的相邻日志
    before: int = 2
    after: int = 2


# ----------------------------------------------------------------------------
# 工具
# ----------------------------------------------------------------------------
LOG_FIELDS = [
    "@timestamp",
    "level",
    "source",
    "host",
    "traceId",
    "message",
    "status",
    "tenant_id",
    "raw",
    # K8s 容器日志正文：详情页/上下文要看完整原始行（含异常栈）时必须带回来
    "log",
    # v2.1 多类型采集新增维度（与 index template 显式字段一一对应）
    "log_class",
    "source_type",
    "app",
    "instance",
    "facility",
    "severity",
    "attrs",
    # 日志契约新增：摘要、价值分级与事件字段（缺了这些，列表只剩事件名或空行）
    "summary",
    "signal",
    "event",
    "service",
    "logger",
    "method",
    "path",
    "duration_ms",
    "remote_addr",
    "user_agent",
    "referer",
    "request",
    "body_bytes",
    "user",
    "ip",
    "hits",
    "count",
    "backend",
    "reason",
]


def source_aliases(tenant: Optional[str]) -> Dict[str, str]:
    """数据源显示名：source_key → display_name（与「数据接入 → 数据源」同一张表）。

    规则：配置了显示名就用显示名，没配就回落到原始来源标识。
    原始字段 source 保持不变，筛选/下钻仍按真实值。
    """
    try:
        with _conn().cursor(cursor_factory=psycopg2.extras.RealDictCursor) as cur:
            if tenant in ("all", "*", "", None):
                cur.execute(
                    "SELECT source_key, display_name FROM data_sources "
                    "WHERE display_name IS NOT NULL AND display_name <> ''"
                )
            else:
                cur.execute(
                    "SELECT source_key, display_name FROM data_sources "
                    "WHERE tenant IN (%s, 'all') AND display_name IS NOT NULL AND display_name <> ''",
                    (tenant,),
                )
            return {r["source_key"]: r["display_name"] for r in cur.fetchall()}
    except Exception as e:  # noqa: BLE001
        log.warning(f"数据源别名加载跳过（使用内置映射）：{type(e).__name__}: {e}",
            extra={"event": "search.aliases.skipped", "status": 500})
        return {}


def normalize_hit(hit: Dict[str, Any], code2name: Optional[Dict[str, str]] = None,
                  aliases: Optional[Dict[str, str]] = None) -> Dict[str, Any]:
    s = hit.get("_source", {})
    code = s.get("tenant_id")
    return {
        "id": hit.get("_id"),
        "ts": s.get("@timestamp"),  # 原始 UTC 时间戳，供上下文检索锚定
        "time": to_local(s.get("@timestamp")),
        "level": s.get("level"),
        "source": s.get("source"),
        # 展示用名称：配了显示名取显示名，否则就是原始来源标识
        "sourceName": (aliases or {}).get(s.get("source"), s.get("source")),
        "host": s.get("host"),
        "traceId": s.get("traceId"),
        "message": s.get("message"),
        "status": s.get("status"),
        "tenant_id": code,  # 编码，稳定标识（导出/对账用）
        "tenant": (code2name or {}).get(code, code),  # 中文名，展示用（虚拟维度）
        "raw": s.get("raw"),  # 原始整行日志（采集端 app_log 解析器整体捕获）
        "log": s.get("log"),  # K8s 容器日志原文（CRI 拆帧后），详情/上下文展示用
        # 多类型维度：log_class 是筛选主轴，source_type 是细分来源，attrs 存各类特有字段
        "log_class": s.get("log_class"),
        "source_type": s.get("source_type"),
        "app": s.get("app"),
        "instance": s.get("instance"),
        "facility": s.get("facility"),
        "severity": s.get("severity"),
        "attrs": s.get("attrs"),
        # 日志契约字段：摘要、价值分级、事件与请求上下文（缺了就只剩事件名或空行）
        **{
            k: s.get(k)
            for k in (
                "summary", "signal", "event", "service", "logger", "method",
                "path", "duration_ms", "remote_addr", "user_agent", "referer",
                "request", "body_bytes", "user", "ip", "hits", "count",
                "backend", "reason",
            )
            if s.get(k) is not None
        },
    }


# ----------------------------------------------------------------------------
# 端点
# ----------------------------------------------------------------------------
@app.get("/health")
def health():
    return {"status": "ok", "service": "search-service"}


@app.get("/")
def root():
    return {
        "service": "search-service",
        "docs": "/docs",
        "endpoints": ["/query (DSL 列表)", "/pql (PPL 分析)", "/histogram (直方图)"],
    }


def _hit_total(resp: Dict[str, Any]) -> int:
    total = resp.get("hits", {}).get("total", 0)
    if isinstance(total, dict):
        total = total.get("value", 0)
    return int(total or 0)


@app.post("/query")
def query(req: QueryReq, background: BackgroundTasks,
          identity: Dict[str, Any] = Depends(current_identity)):
    """文档列表检索：DSL 提供 _id / 分页 / 排序，支撑表格 + 详情抽屉。

    租户由登录态强制解析（请求体里的 tenant 只作为管理员巡检意图，越权 403）。
    """
    tenant = resolve_tenant(identity, req.tenant)
    idx = index_for(tenant)
    must = build_must(req.timeRange, req.filters, tenant)
    body = {
        "from": (req.page - 1) * req.pageSize,
        "size": req.pageSize,
        "query": {"bool": {"must": must}} if must else {"match_all": {}},
        "sort": [req.sort or {"@timestamp": {"order": "desc"}}],
        "_source": LOG_FIELDS,
    }
    t0 = time.perf_counter()
    try:
        resp = client.search(index=idx, body=body)
        total = _hit_total(resp)
        # 默认字段没命中时，再回退到 log 原始整行：异常栈、容器原文往往
        # 只存在于 log，不在 message。普通关键字（如 8080）已有 message
        # 命中，不会触发回退，因此不会被线程名放大。
        if total == 0 and req.filters and req.filters.get("keyword"):
            must = build_must(req.timeRange, req.filters, tenant, keyword_fulltext=True)
            body["query"] = {"bool": {"must": must}}
            resp = client.search(index=idx, body=body)
            total = _hit_total(resp)
        cost = round((time.perf_counter() - t0) * 1000, 1)
        background.add_task(record_search_metric, tenant, idx, "query", cost, True)
        # 检索留痕：谁在什么时间、用什么条件查了哪个租户，命中多少
        q_desc = f"过滤={req.filters or '无'}，时间={req.timeRange or '默认'}"
        log_biz.info(
            f"检索成功：租户 {tenant}，条件 {q_desc}，命中 {total} 条，耗时 {round(cost, 1)}ms",
            extra={"event": "search.query", "index": idx, "tenant": tenant,
                   "status": 200, "hits": total, "duration_ms": cost},
        )
        code2name = {str(t.get("code")): str(t.get("name")) for t in tenant_directory()}
        aliases = source_aliases(tenant)
        return {
            "total": total,
            "took_ms": resp.get("took"),
            "page": req.page,
            "pageSize": req.pageSize,
            "tenant": tenant,
            "index": idx,
            "hits": [normalize_hit(h, code2name, aliases) for h in resp["hits"]["hits"]],
        }
    except Exception as e:  # noqa: BLE001
        cost = round((time.perf_counter() - t0) * 1000, 1)
        background.add_task(record_search_metric, tenant, idx, "query", cost, False)
        log_biz.error(
            f"检索失败：租户 {tenant}，条件 过滤={req.filters or '无'}，原因 {type(e).__name__}: {e}",
            exc_info=e,
            extra={"event": "search.query.failed", "index": idx, "tenant": tenant,
                   "status": 502, "duration_ms": cost, "reason": f"{type(e).__name__}: {e}"[:200]},
        )
        raise HTTPException(status_code=502, detail=f"opensearch error: {e}")


@app.post("/pql")
def pql(req: PqlReq, background: BackgroundTasks,
        identity: Dict[str, Any] = Depends(current_identity)):
    """原生 PPL 分析查询，走 /_plugins/_ppl（已验证可用）。

    安全约束：
    1. 仅允许查询 logs-*，拒绝 drop/delete/update/insert/create/alter 等写操作关键字。
    2. **source 由服务端强制指定**：用户语句里若自带 `source=...` 会被丢弃（保留其后的
       管道命令），杜绝 `source=logs-*` 绕过租户隔离。
    3. 时间范围作为独立一段 where 注入到 source 之后，不改变用户 where 的 and/or 优先级。
    """
    tenant = resolve_tenant(identity, req.tenant)
    stmt = (req.pql or "").strip()
    if not stmt:
        raise HTTPException(status_code=400, detail="pql 不能为空")
    # 写操作扫描必须在「剥掉字符串字面量」之后：检索 message = 'delete failed'
    # 这种正文含关键字的查询是正常需求，不能因为字面量里出现 delete 就 400。
    if re.search(r"\b(drop|delete|update|insert|create|alter|grant)\b",
                 _strip_literals(stmt), re.I):
        raise HTTPException(status_code=400, detail="PPL 含不允许的写操作关键字")

    directory = tenant_directory()
    # 租户虚拟维度 → 物理字段：手写 PPL 与智能检索生成结果走同一条翻译，语义一致
    stmt = rewrite_tenant_dimension(stmt, directory)

    # 丢弃用户自带 source 子句，只保留命令段；source 永远由服务端按租户写入
    m = re.match(r"source\s*=\s*\S+\s*(.*)", stmt, re.I | re.S)
    rest = (m.group(1).strip() if m else stmt).lstrip("|").strip()
    stmt = f"source={index_for(tenant)}" + (f" | {rest}" if rest else "")

    time_filter = ppl_time_filter(req.timeRange)
    if time_filter:
        head, sep, tail = stmt.partition("|")
        stmt = f"{head.strip()} | {time_filter} | {tail.strip()}" if sep else f"{stmt} | {time_filter}"

    t0 = time.perf_counter()
    idx = index_for(tenant)
    try:
        # ES 7/8 都没有 PPL 插件，统一走 PPL→DSL 转译。
        out = _pql_via_es(stmt, idx, tenant, directory)
        background.add_task(record_search_metric, tenant, idx, "pql",
                            (time.perf_counter() - t0) * 1000, True)
        return out
    except HTTPException:
        # 400（语法/能力不支持）必须原样返回，模型和前端要靠状态码区分「语句写错」与「引擎故障」
        background.add_task(record_search_metric, tenant, idx, "pql",
                            (time.perf_counter() - t0) * 1000, False)
        raise
    except Exception as e:  # noqa: BLE001
        background.add_task(record_search_metric, tenant, idx, "pql",
                            (time.perf_counter() - t0) * 1000, False)
        log.error(f"检索失败：PPL 语句 {stmt[:120]}，原因 {type(e).__name__}: {e}", exc_info=e, extra={
            "event": "search.ppl.failed", "index": idx, "status": 502,
            "duration_ms": round((time.perf_counter() - t0) * 1000, 1),
            "reason": f"{type(e).__name__}: {e}"[:200]})
        raise HTTPException(status_code=502, detail=f"ppl error: {e}")


def _pql_via_es(stmt: str, index: str, tenant: Optional[str],
                directory: List[Dict[str, str]]) -> Dict[str, Any]:
    """ES 引擎：PPL → DSL，走 _search。返回形态与 Elasticsearch PPL 一致。"""
    from .ppl_es import PPLSyntaxError, PPLUnsupported, build_es_query, to_ppl_shape

    try:
        body = build_es_query(stmt)
    except PPLUnsupported as e:
        raise HTTPException(
            status_code=400,
            detail=f"{e}（当前为 Elasticsearch 引擎，可改用关键词检索或时间分布图）",
        ) from e
    except PPLSyntaxError as e:
        raise HTTPException(status_code=400, detail=f"ppl 语法错误：{e}") from e

    headers = _search_headers()

    post_body = {k: v for k, v in body.items() if k != "meta"}
    resp = httpx.post(f"{SEARCH_URL}/{index}/_search", json=post_body,
                      headers=headers, timeout=30, verify=SEARCH_VERIFY_CERTS)
    if resp.status_code >= 400:
        raise HTTPException(status_code=502,
                            detail=f"es search error: {resp.status_code} {resp.text[:300]}")
    data = to_ppl_shape(resp.json(), body)
    return localize_tenant_columns({
        "schema": data.get("schema"),
        "datarows": data.get("datarows"),
        "total": data.get("total"),
        "tenant": tenant,
        "index": index,
        "engine": "elasticsearch",
    }, directory)


@app.post("/histogram")
def histogram(req: HistReq, identity: Dict[str, Any] = Depends(current_identity)):
    """日志分布直方图（date_histogram）+ 级别分布（terms）。"""
    tenant = resolve_tenant(identity, req.tenant)
    idx = index_for(tenant)
    must = build_must(req.timeRange, req.filters, tenant)
    # 与列表检索保持一致：默认字段 0 命中时，直方图也回退到 log 全文，
    # 否则会出现“列表能搜到异常栈、直方图为空”的口径不一致。
    if req.filters and req.filters.get("keyword"):
        probe = client.search(index=idx, body={
            "size": 0,
            "track_total_hits": True,
            "query": {"bool": {"must": must}},
        })
        if _hit_total(probe) == 0:
            must = build_must(req.timeRange, req.filters, tenant, keyword_fulltext=True)
    interval = req.interval or "1h"
    # 用 extended_bounds 把轴铺满所选时间范围：否则 date_histogram 即使 min_doc_count=0
    # 也只会返回数据实际覆盖的区间，导致"近一月"被压缩成有数据的那几天。
    # 月度聚合必须用 calendar_interval（fixed_interval 不支持"月"这种日历单位）。
    over_time = {
        "field": "@timestamp",
        "min_doc_count": 0,
        "time_zone": "+08:00",
    }
    if interval == "1M":
        over_time["calendar_interval"] = "1M"
    else:
        over_time["fixed_interval"] = interval
    if req.timeRange:
        f, t = req.timeRange.get("from"), req.timeRange.get("to")
        if f and t:
            over_time["extended_bounds"] = {"min": f, "max": t}
    body = {
        "size": 0,
        "query": {"bool": {"must": must}} if must else {"match_all": {}},
        "aggs": {
            "over_time": {"date_histogram": over_time},
            "by_level": {"terms": {"field": "level", "size": 10}},
            # 日志类型分布：检索页「按类型筛选」的候选值来源，也让占比一目了然
            "by_log_class": {"terms": {"field": "log_class", "size": 10}},
            "by_source_type": {"terms": {"field": "source_type", "size": 20}},
        },
    }
    try:
        resp = client.search(index=idx, body=body)
        aggs = resp["aggregations"]
        return {
            "interval": interval,
            "buckets": [
                {"time": b["key_as_string"], "count": b["doc_count"]}
                for b in aggs["over_time"]["buckets"]
            ],
            "by_level": [
                {"level": b["key"], "count": b["doc_count"]}
                for b in aggs["by_level"]["buckets"]
            ],
            "by_log_class": [
                {"logClass": b["key"], "count": b["doc_count"]}
                for b in aggs.get("by_log_class", {}).get("buckets", [])
            ],
            "by_source_type": [
                {"sourceType": b["key"], "count": b["doc_count"]}
                for b in aggs.get("by_source_type", {}).get("buckets", [])
            ],
        }
    except Exception as e:  # noqa: BLE001
        raise HTTPException(status_code=502, detail=f"opensearch error: {e}")


@app.post("/context")
def context(req: ContextReq, identity: Dict[str, Any] = Depends(current_identity)):
    """锚点日志的上下文：返回其前 before 条、后 after 条相邻日志（同租户、可选同来源）。

    用于详情抽屉「原始日志」上/下展示上下文日志；before 按时间倒序取后逆序为时间正序，
    after 按时间正序，二者均按时间升序呈现，符合阅读时序。
    """
    tenant = resolve_tenant(identity, req.tenant)
    idx = index_for(tenant)
    src = LOG_FIELDS
    code2name = {str(t.get("code")): str(t.get("name")) for t in tenant_directory()}
    aliases = source_aliases(tenant)
    base_must = []
    if req.source:
        base_must.append({"term": {"source": req.source}})

    def fetch(direction: str, count: int):
        rng = {"lt": req.time} if direction == "before" else {"gt": req.time}
        body = {
            "size": count,
            "query": {"bool": {"must": base_must + [{"range": {"@timestamp": rng}}]}},
            "sort": [{"@timestamp": {"order": "desc" if direction == "before" else "asc"}}],
            "_source": src,
        }
        resp = client.search(index=idx, body=body)
        hits = [normalize_hit(h, code2name, aliases) for h in resp["hits"]["hits"]]
        if direction == "before":
            hits = list(reversed(hits))  # 逆序为时间正序（早→晚）
        return hits

    try:
        return {"before": fetch("before", req.before), "after": fetch("after", req.after)}
    except Exception as e:  # noqa: BLE001
        raise HTTPException(status_code=502, detail=f"opensearch error: {e}")


# saved-views：按 (租户, 用户) 落库——视图含查询条件，跨租户可见等同配置泄露。
def public_view(row: Dict[str, Any]) -> Dict[str, Any]:
    payload = row.get("payload")
    if isinstance(payload, str):
        try:
            payload = json.loads(payload)
        except ValueError:
            payload = {}
    return {
        "id": row["id"],
        "tenant": row["tenant_id"],
        "name": row["name"],
        "payload": payload or {},
        "createdAt": str(row["created_at"]) if row.get("created_at") else None,
        "updatedAt": str(row["updated_at"]) if row.get("updated_at") else None,
    }


@app.get("/saved-views")
def list_saved_views(
    tenant: Optional[str] = Query(None),
    identity: Dict[str, Any] = Depends(current_identity),
):
    effective = resolve_tenant(identity, tenant)
    owner = identity["account"]
    if effective == "all":
        # 管理员跨租户巡检：仍只看本人的视图，避免读取他人配置
        rows = pg_query(
            "SELECT * FROM saved_views WHERE owner=%s ORDER BY updated_at DESC", (owner,)
        )
    else:
        rows = pg_query(
            "SELECT * FROM saved_views WHERE tenant_id=%s AND owner=%s ORDER BY updated_at DESC",
            (effective, owner),
        )
    return {"items": [public_view(r) for r in rows], "tenant": effective}


@app.post("/saved-views")
def save_view(
    payload: Dict[str, Any],
    tenant: Optional[str] = Query(None),
    identity: Dict[str, Any] = Depends(current_identity),
):
    effective = resolve_tenant(identity, tenant)
    if effective == "all":
        raise HTTPException(status_code=400, detail="保存视图需指定具体租户")
    name = str(payload.get("name") or "").strip()
    if not name:
        raise HTTPException(status_code=400, detail="name 不能为空")
    owner = identity["account"]
    # name 已经是独立列，不再重复塞进 payload，避免读出来出现 payload.name 与 name 两份
    body = {k: v for k, v in payload.items() if k != "name"}
    rows = pg_query(
        """
        INSERT INTO saved_views (tenant_id, owner, name, payload)
        VALUES (%s, %s, %s, %s)
        ON CONFLICT (tenant_id, owner, name) DO UPDATE
        SET payload=EXCLUDED.payload, updated_at=now()
        RETURNING *
        """,
        (effective, owner, name, dbcompat.json_param(body)),
    )
    return public_view(rows[0])


@app.delete("/saved-views/{view_id}")
def delete_saved_view(
    view_id: int,
    tenant: Optional[str] = Query(None),
    identity: Dict[str, Any] = Depends(current_identity),
):
    effective = resolve_tenant(identity, tenant)
    if effective == "all":
        raise HTTPException(status_code=400, detail="删除视图需指定具体租户")
    owner = identity["account"]
    rows = pg_query(
        "DELETE FROM saved_views WHERE id=%s AND tenant_id=%s AND owner=%s RETURNING id",
        (view_id, effective, owner),
    )
    if not rows:
        raise HTTPException(status_code=404, detail="视图不存在")
    return {"status": "deleted", "id": view_id}
