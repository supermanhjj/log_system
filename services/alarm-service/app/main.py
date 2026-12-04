"""alarm-service —— 告警中心后端（告警规则 + 告警事件）。

对应原型 ALM-0401 / ALM-0402。设计原则与 dashboard-service / search-service 一致：
- 事件主表 / 规则主表 / 状态流转落 PostgreSQL（alarm-service 是平台中唯一约定使用 PG 的服务）；
- 告警事件分两类：日志规则事件（对 Elasticsearch logs-* 实时聚合）与平台自监测事件
  （system-service 落库的组件健康事件），由本服务统一合并返回，前端按 eventType 分型；
  不依赖任何前端硬编码或样例数据；
- 规则关闭 / 维护中等人工状态通过 Postgres 状态覆盖表（alarm_event_states）持久化，
  与 Elasticsearch 中的真实日志解耦，二者在列表接口合并返回。

真实日志字段（见 tools/log-generator 与 Fluent Bit 解析）：
  @timestamp / level(ERROR|WARN|INFO) / source(业务服务) / host(主机) /
  traceId / message / status(HTTP 码) / tenant_id / raw(原始整行)

租户隔离：tenant → logs-<tenant>（all → logs-*），与 search / dashboard 一致。
"""
import os
import logging
import json
import time
import traceback
from datetime import datetime, timezone, timedelta
from typing import Any, Dict, List, Optional

import psycopg2
import psycopg2.extras
from fastapi import Depends, FastAPI, HTTPException, Query
from fastapi.middleware.cors import CORSMiddleware
from pydantic import BaseModel, Field, field_validator

from .es_client import EsClient
from .authz import current_identity, is_admin, resolve_tenant

# ---------------------------------------------------------------------------
# 连接（惰性，模块导入不触网；首次请求才建连）
# ---------------------------------------------------------------------------
# 检索入口统一由 es_client / es_gateway 解析（SEARCH_URL 优先，OPENSEARCH_* 兼容回退）。
from .dbconf import build_dsn  # PolarDB 优先，POSTGRES_* 仅兼容
from . import dbcompat  # 双方言访问层

PG_DSN = build_dsn("alarm-service", override="ALARM_PG_DSN")


os_client = EsClient.from_env()

# 真实业务数据源（与 log-generator SOURCES 对齐，作为「关联数据源」下拉候选）
REAL_SOURCES = [
    "order-service",
    "user-service",
    "payment-gateway",
    "inventory-svc",
    "api-gateway",
]
NOTIFY_LABELS = {"sms": "短信", "email": "邮件"}
NOTIFY_VALUES = {"sms", "email"}
LEVELS = ["严重", "警告", "提示"]

# ---- 统一结构化日志（stdout JSON，供平台自采） ----
import os as _log_os
import sys as _log_sys
_LOG_SERVICES_DIR = _log_os.path.dirname(_log_os.path.dirname(_log_os.path.dirname(_log_os.path.abspath(__file__))))
if _LOG_SERVICES_DIR not in _log_sys.path:
    _log_sys.path.insert(0, _LOG_SERVICES_DIR)
from log_setup import setup_logging, install_http_logging, get_logger  # noqa: E402
setup_logging("alarm-service")
log_biz = get_logger("alarm.rule")
_ANALYSIS_LOG_TS: Dict[str, float] = {}

log = logging.getLogger(__name__)

app = FastAPI(title="alarm-service", version="0.4.0")
install_http_logging(app, "alarm-service")
app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_methods=["*"],
    allow_headers=["*"],
)

# ---------------------------------------------------------------------------
# 租户 → 索引 + 时区（与 search/dashboard 完全一致）
# ---------------------------------------------------------------------------
CST = timezone(timedelta(hours=8))


def index_for(tenant: Optional[str]) -> str:
    """索引命名是约定（logs-<租户编码>）：租户清单以 tenants 表为唯一真源。"""
    if tenant in ("all", "*", "", None):
        return "logs-*"
    return f"logs-{tenant}"


def to_local(ts):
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


def to_local_ms(ts) -> Optional[int]:
    """返回该本地墙钟时间的 epoch 毫秒，供前端计算「持续时长」。"""
    if not ts:
        return None
    if isinstance(ts, datetime):
        dt = ts if ts.tzinfo else ts.replace(tzinfo=timezone.utc)
    else:
        s = str(ts).replace("Z", "+00:00")
        try:
            dt = datetime.fromisoformat(s)
        except ValueError:
            return None
    dt = dt.astimezone(CST)
    return int(dt.timestamp() * 1000)


def now_ms() -> int:
    return int(time.time() * 1000)


# ---------------------------------------------------------------------------
# Postgres 连接 / 建表 / 种子
# ---------------------------------------------------------------------------
_pg_conn = None


def pg_conn():
    global _pg_conn
    if _pg_conn is None or getattr(_pg_conn, "closed", 1):
        _pg_conn = dbcompat.connect(PG_DSN)
    return _pg_conn


def pg_exec(sql: str, params: tuple = ()):
    dbcompat.execute(sql, params, conn=pg_conn())


def pg_query(sql: str, params: tuple = ()):
    return dbcompat.query(sql, params, conn=pg_conn())


def init_db() -> None:
    """建表 + 首次种子规则（仅当 rules 为空时）。失败不阻塞服务启动。"""
    try:
        pg_exec(
            """
            CREATE TABLE IF NOT EXISTS alarm_rules (
                id SERIAL PRIMARY KEY,
                tenant TEXT NOT NULL DEFAULT 'default',
                name TEXT NOT NULL,
                match_source TEXT,
                match_log_class TEXT,
                match_source_type TEXT,
                match_level TEXT,
                match_status_gte INT,
                keyword TEXT,
                window_minutes INT NOT NULL DEFAULT 5,
                threshold INT NOT NULL DEFAULT 1,
                level TEXT NOT NULL DEFAULT '警告',
                notify TEXT NOT NULL DEFAULT '',
                enabled BOOLEAN NOT NULL DEFAULT TRUE,
                owner TEXT NOT NULL DEFAULT 'system',
                created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
            )
            """
        )
        # 迁移：告警规则归属租户。规则表只放租户自己的规则，不再接受 tenant='all'。
        pg_exec("ALTER TABLE alarm_rules ADD COLUMN IF NOT EXISTS tenant TEXT NOT NULL DEFAULT 'default'")
        pg_exec("CREATE INDEX IF NOT EXISTS idx_alarm_rules_tenant ON alarm_rules (tenant)")
        # 平台共享配置改为「规则模板」：模板只是定义，不参与实时判定；
        # 租户需要时从模板拉取，生成自己的 alarm_rules 记录后再改阈值/通知人。
        pg_exec(
            """
            CREATE TABLE IF NOT EXISTS alarm_rule_templates (
                id SERIAL PRIMARY KEY,
                name TEXT NOT NULL,
                category TEXT NOT NULL DEFAULT '通用',
                description TEXT NOT NULL DEFAULT '',
                match_source TEXT,
                match_log_class TEXT,
                match_source_type TEXT,
                match_level TEXT,
                match_status_gte INT,
                keyword TEXT,
                window_minutes INT NOT NULL DEFAULT 5,
                threshold INT NOT NULL DEFAULT 1,
                level TEXT NOT NULL DEFAULT '警告',
                notify TEXT NOT NULL DEFAULT '',
                enabled BOOLEAN NOT NULL DEFAULT TRUE,
                owner TEXT NOT NULL DEFAULT 'system',
                sort_order INT NOT NULL DEFAULT 0,
                created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
            )
            """
        )
        pg_exec(
            "CREATE UNIQUE INDEX IF NOT EXISTS uq_alarm_rule_templates_name "
            "ON alarm_rule_templates (name)"
        )
        # 迁移：按日志类型圈定规则范围（v2.1 多类型采集）。空 = 全类型，兼容既有规则。
        pg_exec("ALTER TABLE alarm_rules ADD COLUMN IF NOT EXISTS match_log_class TEXT")
        pg_exec("ALTER TABLE alarm_rules ADD COLUMN IF NOT EXISTS match_source_type TEXT")
        # 迁移：企业微信通知渠道下线。历史规则里的 wecom 统一替换成短信，
        # 并去重、清空空值，避免老规则继续展示已下线的渠道。
        # LIKE 用参数化：pg_exec 以空 tuple 调 execute 时，SQL 里的裸 % 会被
        # psycopg2 当成占位符，抛 "tuple index out of range"。
        if not dbcompat.is_mysql():
            pg_exec(
                """
                UPDATE alarm_rules
                SET notify = COALESCE((
                    SELECT array_to_string(ARRAY(
                        SELECT DISTINCT x
                        FROM unnest(string_to_array(replace(notify, 'wecom', 'sms'), ',')) AS x
                        WHERE x <> ''
                        ORDER BY x
                    ), ',')
                ), '')
                WHERE notify LIKE %s
                """,
                ("%wecom%",),
            )
        pg_exec(
            """
            CREATE TABLE IF NOT EXISTS alarm_event_states (
                tenant TEXT NOT NULL DEFAULT 'default',
                event_id TEXT NOT NULL,
                status TEXT NOT NULL DEFAULT '告警中',
                handler TEXT,
                reason TEXT,
                updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                PRIMARY KEY (tenant, event_id)
            )
            """
        )
        existing = pg_query("SELECT COUNT(*) AS c FROM alarm_rule_templates")
        if not existing or existing[0]["c"] == 0:
            _seed_rules()
        # 四类日志规则模板独立幂等播种：老环境模板表非空也要补齐，否则系统/中间件/
        # 数据库日志纳管后没有可拉取的骨架。
        _seed_multiclass_rules()
        # 把历史 tenant='all' 的平台级规则迁成模板；已有租户各复制一份后清理，
        # 新建租户不再自动获得任何规则。
        _migrate_platform_rules_to_templates()
        _cleanup_legacy_default_rules()
    except Exception as e:  # noqa: BLE001
        # 开发期 PG 暂不可用时降级：服务仍可启动，规则/事件接口会返回明确错误
        log.warning(f"数据库初始化跳过（表可能已存在或数据库暂不可用）：{type(e).__name__}: {e}",
            extra={"event": "alarm.init_db.skipped", "status": 500})
        traceback.print_exc()


def _seed_rules() -> None:
    """首次播种只写模板库，不往租户规则表塞数据。

    租户规则应由租户从模板拉取后自行维护；新建租户默认零规则。
    """
    seeds = [
        dict(name="订单服务错误突增", category="业务日志", description="订单服务 ERROR 单条即告警",
             match_source="order-service", match_level="ERROR",
             match_status_gte=None, keyword=None, window_minutes=5, threshold=1,
             level="严重", notify="sms", enabled=True, owner="黄金金", sort_order=10),
        dict(name="支付网关 5xx 异常", category="业务日志", description="支付网关 5xx 异常",
             match_source="payment-gateway", match_level="ERROR",
             match_status_gte=500, keyword=None, window_minutes=5, threshold=1,
             level="严重", notify="sms", enabled=True, owner="黄金金", sort_order=20),
        dict(name="网关 5xx 比例超阈值", category="业务日志", description="网关 5xx 比例超阈值",
             match_source="api-gateway", match_level="ERROR",
             match_status_gte=500, keyword=None, window_minutes=10, threshold=3,
             level="警告", notify="sms", enabled=True, owner="系统", sort_order=30),
        dict(name="库存服务慢查询告警", category="业务日志", description="库存服务慢查询",
             match_source="inventory-svc", match_level="WARN",
             match_status_gte=None, keyword="slow query", window_minutes=10, threshold=1,
             level="警告", notify="email", enabled=True, owner="黄金金", sort_order=40),
        dict(name="用户服务告警", category="业务日志", description="用户服务 WARN 告警",
             match_source="user-service", match_level="WARN",
             match_status_gte=None, keyword=None, window_minutes=15, threshold=1,
             level="提示", notify="sms", enabled=True, owner="系统", sort_order=50),
        dict(name="全量 ERROR 汇聚告警", category="业务日志", description="全量 ERROR 汇聚告警",
             match_source=None, match_level="ERROR",
             match_status_gte=None, keyword=None, window_minutes=10, threshold=5,
             level="严重", notify="sms", enabled=False, owner="系统", sort_order=60),
    ]
    for s in seeds:
        pg_exec(
            """
            INSERT INTO alarm_rule_templates
                (name, category, description, match_source, match_level, match_status_gte,
                 keyword, window_minutes, threshold, level, notify, enabled, owner, sort_order)
            VALUES (%(name)s, %(category)s, %(description)s, %(match_source)s, %(match_level)s,
                    %(match_status_gte)s, %(keyword)s, %(window_minutes)s, %(threshold)s,
                    %(level)s, %(notify)s, %(enabled)s, %(owner)s, %(sort_order)s)
            ON CONFLICT (name) DO NOTHING
            """,
            s,
        )


# 四类日志（系统 / 中间件 / 数据库 / 业务）的**开箱规则模板**。
#
# 定位：alarm_rule_templates 里的平台共享定义，不参与实时判定；租户按需从模板库
#   拉取成自己的 alarm_rules 后，再按自身阈值/通知人调整。
# 为什么按 log_class + source_type 圈定而不是 match_source：
#   系统日志的 source 是 facility（daemon/authpriv/kern…），中间件/数据库的
#   source 各实例不同，用 match_source 等于逐台配规则，不可维护。
# 阈值取保守值（真实生产需按基线调），此处目的是给出可直接启用的骨架。
MULTICLASS_RULE_SEEDS = [
    dict(name="系统日志致命事件（kern/daemon CRIT+）", match_log_class="system",
         match_source_type=None, match_level="FATAL", match_status_gte=None, keyword=None,
         window_minutes=5, threshold=1, level="严重", notify="sms", enabled=True,
         owner="系统", note="内核/服务致命错误，单条即告警"),
    # 认证失败按「关键字」圈定，而不是按 source_type=auth：
    # 上 K8s 后系统日志统一由采集器打标 source_type=syslog（一个容器一种格式），
    # 认证事件只是 syslog 里 tag=sshd 的一类，按 source_type 圈会导致规则永不命中
    # （表现为「告警事件没数据」）。关键字 + 级别 + 类型三者组合才是稳定圈定。
    dict(name="系统认证失败激增（authpriv）", match_log_class="system",
         match_source_type=None, match_level="WARN", match_status_gte=None,
         keyword="Failed password",
         window_minutes=10, threshold=10, level="警告", notify="sms", enabled=True,
         owner="系统", note="疑似暴力破解或凭据失效，10 分钟内 >10 次"),
    # MySQL 两条默认关闭：本地开发不再部署 MySQL（改用平台自身的 PostgreSQL），
    # 规则保留是为了接入真实 MySQL 时能直接开箱启用，不必重新定义条件。
    dict(name="MySQL 慢查询堆积", match_log_class="database",
         match_source_type="mysql-slow", match_level=None, match_status_gte=None, keyword=None,
         window_minutes=10, threshold=5, level="警告", notify="sms", enabled=False,
         owner="系统", note="接入真实 MySQL 后启用；10 分钟内慢查询 >5 条"),
    dict(name="MySQL 错误日志", match_log_class="database",
         match_source_type="mysql-error", match_level="ERROR", match_status_gte=None, keyword=None,
         window_minutes=5, threshold=1, level="严重", notify="sms", enabled=False,
         owner="系统", note="接入真实 MySQL 后启用；实例级 ERROR（连接失败/表损坏/复制中断）"),
    # 平台自身 PG 的 log_min_duration_statement=200ms，慢查询正文固定带 "duration:"，
    # 用它圈定比按 source_type 圈全部 PG 日志更准（checkpoint/连接日志不该算慢查询）。
    dict(name="PostgreSQL 慢查询堆积", match_log_class="database",
         match_source_type="postgres", match_level=None, match_status_gte=None, keyword="duration:",
         window_minutes=10, threshold=5, level="警告", notify="sms", enabled=True,
         owner="系统", note="10 分钟内慢查询 >5 条，需结合 attrs.dbuser 定位"),
    dict(name="PostgreSQL 错误日志", match_log_class="database",
         match_source_type="postgres", match_level="ERROR", match_status_gte=None, keyword=None,
         window_minutes=5, threshold=1, level="严重", notify="sms", enabled=True,
         owner="系统", note="PG 服务端 ERROR 及以上"),
    dict(name="网关 5xx 突增（nginx access）", match_log_class="middleware",
         match_source_type="nginx-access", match_level=None, match_status_gte=500, keyword=None,
         window_minutes=5, threshold=5, level="严重", notify="sms", enabled=True,
         owner="系统", note="上游不可用或后端超时"),
    dict(name="网关错误日志（nginx error）", match_log_class="middleware",
         match_source_type="nginx-error", match_level="ERROR", match_status_gte=None, keyword=None,
         window_minutes=10, threshold=3, level="警告", notify="sms", enabled=True,
         owner="系统", note="含 upstream timeout / connect() failed"),
    dict(name="Redis 持久化或内存告警", match_log_class="middleware",
         match_source_type="redis", match_level="WARN", match_status_gte=None, keyword=None,
         window_minutes=10, threshold=1, level="警告", notify="sms", enabled=True,
         owner="系统", note="BGSAVE 失败 / 达到 maxmemory"),
]


def _seed_multiclass_rules() -> None:
    """按 name 幂等补齐四类日志模板（已存在则跳过，不覆盖运营侧改动）。"""
    for idx, s in enumerate(MULTICLASS_RULE_SEEDS):
        try:
            hit = pg_query("SELECT id FROM alarm_rule_templates WHERE name=%s", (s["name"],))
            if hit:
                continue
            params = dict(s)
            params["category"] = {
                "system": "系统日志", "middleware": "中间件日志",
                "database": "数据库日志", "business": "业务日志",
            }.get(s.get("match_log_class"), "通用")
            params["description"] = s.get("note") or ""
            params["sort_order"] = 100 + idx
            pg_exec(
                """
                INSERT INTO alarm_rule_templates
                    (name, category, description, match_source, match_log_class,
                     match_source_type, match_level, match_status_gte, keyword,
                     window_minutes, threshold, level, notify, enabled, owner, sort_order)
                VALUES (%(name)s, %(category)s, %(description)s, NULL, %(match_log_class)s,
                        %(match_source_type)s, %(match_level)s, %(match_status_gte)s, %(keyword)s,
                        %(window_minutes)s, %(threshold)s, %(level)s, %(notify)s, %(enabled)s,
                        %(owner)s, %(sort_order)s)
                ON CONFLICT (name) DO NOTHING
                """,
                params,
            )
        except Exception as e:  # noqa: BLE001
            log.warning(f"分类告警模板初始化失败（{s['name']}）：{type(e).__name__}: {e}",
            extra={"event": "alarm.seed.failed", "status": 500})
    # 定点迁移：早期「认证失败激增」把条件固定成 source_type=auth（旧采集端的
    # auth 分类）。上 K8s 后系统日志统一是 syslog，该分类不再存在，规则永不命中。
    # 只在条件仍是旧值时改，运营侧手工改过的不动。
    try:
        pg_exec("""
            UPDATE alarm_rule_templates
               SET match_source_type = NULL, keyword = 'Failed password'
             WHERE name = '系统认证失败激增（authpriv）'
               AND match_source_type = 'auth'
        """)
    except Exception as e:  # noqa: BLE001
        log.warning(f"鉴权类告警模板迁移失败：{type(e).__name__}: {e}",
            extra={"event": "alarm.migrate.auth_failed", "status": 500})


# ---------------------------------------------------------------------------
# 历史平台级规则 → 模板库
# ---------------------------------------------------------------------------
def _rekey_event_states(tenant: str, old_rule_id: int, new_rule_id: int) -> None:
    """规则 id 变化时，把 alarm_event_states 里的 rule:<id> 一起迁移。

    告警事件的人工状态（已恢复/维护中、处理人）是按规则 id 存的。平台规则
    复制成租户规则后 id 会变，不迁移就会出现「刚关闭的告警又变回告警中」。
    """
    if old_rule_id == new_rule_id:
        return
    old_event = f"rule:{old_rule_id}"
    new_event = f"rule:{new_rule_id}"
    pg_exec(
        """
        INSERT INTO alarm_event_states (tenant, event_id, status, handler, reason, updated_at)
        SELECT %(tenant)s, %(new_event)s, status, handler, reason, updated_at
          FROM alarm_event_states
         WHERE tenant=%(tenant)s AND event_id=%(old_event)s
        ON CONFLICT (tenant, event_id) DO UPDATE
            SET status=EXCLUDED.status, handler=EXCLUDED.handler,
                reason=EXCLUDED.reason, updated_at=EXCLUDED.updated_at
        """,
        {"tenant": tenant, "old_event": old_event, "new_event": new_event},
    )
    pg_exec(
        "DELETE FROM alarm_event_states WHERE tenant=%s AND event_id=%s",
        (tenant, old_event),
    )


def _migrate_platform_rules_to_templates() -> None:
    """把旧模型里 tenant='all' 的共享规则迁成模板。

    迁移策略：
    1. 先按名称幂等写入 alarm_rule_templates（模板不参与判定）；
    2. 给当前已有租户各复制一份同名租户规则，保证升级后现有告警不丢；
    3. 全部复制成功后删除 tenant='all' 旧记录。
    新建租户不会触发这段逻辑，因此默认零规则。
    """
    try:
        platform = pg_query("SELECT * FROM alarm_rules WHERE tenant='all' ORDER BY id")
    except Exception as e:  # noqa: BLE001
        log.error(f"平台告警规则迁移中止，旧规则保留待下次重试：{type(e).__name__}: {e}",
            extra={"event": "alarm.migrate.abort", "status": 500})
        return
    if not platform:
        return

    category_map = {
        "system": "系统日志", "middleware": "中间件日志",
        "database": "数据库日志", "business": "业务日志",
    }
    for r in platform:
        try:
            pg_exec(
                """
                INSERT INTO alarm_rule_templates
                    (name, category, description, match_source, match_log_class,
                     match_source_type, match_level, match_status_gte, keyword,
                     window_minutes, threshold, level, notify, enabled, owner, sort_order)
                VALUES (%(name)s, %(category)s, %(description)s, %(match_source)s,
                        %(match_log_class)s, %(match_source_type)s, %(match_level)s,
                        %(match_status_gte)s, %(keyword)s, %(window_minutes)s, %(threshold)s,
                        %(level)s, %(notify)s, %(enabled)s, %(owner)s, 1000)
                ON CONFLICT (name) DO NOTHING
                """,
                {
                    **dict(r),
                    "category": category_map.get(r.get("match_log_class"), "通用"),
                    "description": "由历史平台级规则迁移",
                },
            )
        except Exception as e:  # noqa: BLE001
            log.warning(f"平台告警规则迁移失败（id={r['id']}）：{type(e).__name__}: {e}",
            extra={"event": "alarm.migrate.rule_failed", "status": 500})

    try:
        tenants = [row["code"] for row in pg_query(
            "SELECT code FROM tenants WHERE enabled ORDER BY id"
        )]
    except Exception as e:  # noqa: BLE001
        log.warning(f"租户清单不可用，跳过平台规则复制：{type(e).__name__}: {e}",
            extra={"event": "alarm.copy.skipped", "status": 503})
        return
    if not tenants:
        log.info("没有启用的租户，跳过平台告警规则复制", extra={"event": "alarm.copy.no_tenant", "status": 200})
        return

    failed = False
    for r in platform:
        for tenant in tenants:
            try:
                inserted = pg_query(
                    """
                    INSERT INTO alarm_rules
                        (tenant, name, match_source, match_log_class, match_source_type,
                         match_level, match_status_gte, keyword, window_minutes, threshold,
                         level, notify, enabled, owner)
                    SELECT %(tenant)s, %(name)s, %(match_source)s, %(match_log_class)s,
                           %(match_source_type)s, %(match_level)s, %(match_status_gte)s,
                           %(keyword)s, %(window_minutes)s, %(threshold)s, %(level)s,
                           %(notify)s, %(enabled)s, %(owner)s
                     WHERE NOT EXISTS (
                           SELECT 1 FROM alarm_rules WHERE tenant=%(tenant)s AND name=%(name)s
                     )
                    RETURNING id
                    """,
                    {**dict(r), "tenant": tenant},
                )
                if inserted:
                    new_rule_id = inserted[0]["id"]
                else:
                    existing = pg_query(
                        "SELECT id FROM alarm_rules WHERE tenant=%s AND name=%s",
                        (tenant, r["name"]),
                    )
                    if not existing:
                        raise RuntimeError("rule copy missing after insert")
                    new_rule_id = existing[0]["id"]
                # 事件状态按 rule:<id> 存。平台规则复制成租户规则后 id 变了，
                # 必须把已关闭/维护中的状态一起搬到新 id，否则关闭状态会“丢失”。
                _rekey_event_states(tenant, r["id"], new_rule_id)
            except Exception as e:  # noqa: BLE001
                failed = True
                log.warning(
                    f"平台告警规则复制失败（租户 {tenant}，规则 id {r['id']}）：{type(e).__name__}: {e}",
                    extra={"event": "alarm.copy.rule_failed", "status": 500, "tenant": tenant},
                )
    if failed:
        # 复制不完整时保留旧记录，下一次启动继续迁移，避免静默丢告警。
        log.error("平台告警规则复制不完整，已保留旧规则待下次启动重试",
            extra={"event": "alarm.copy.incomplete", "status": 500})
        return
    pg_exec("DELETE FROM alarm_rules WHERE tenant='all'")
    _EVAL_CACHE.clear()
    log.info(f"平台告警规则迁移完成，共 {len(platform)} 条",
            extra={"event": "alarm.migrate.ok", "status": 200, "count": len(platform)})


def _cleanup_legacy_default_rules() -> None:
    """清理早期演示种子：tenant='default' 不属于任何真实租户，且已进入模板库。

    只有确认 tenants 表里没有 default 这个真实租户时才删，避免误删同名环境。
    """
    try:
        if pg_query("SELECT 1 FROM tenants WHERE code='default'"):
            return
        rows = pg_query("DELETE FROM alarm_rules WHERE tenant='default' RETURNING id")
        if rows:
            _EVAL_CACHE.clear()
            log.info(f"清理历史默认告警规则 {len(rows)} 条",
            extra={"event": "alarm.cleanup.ok", "status": 200})
    except Exception as e:  # noqa: BLE001
        log.warning(f"历史默认规则清理跳过：{type(e).__name__}: {e}",
            extra={"event": "alarm.cleanup.failed", "status": 500})


# ---------------------------------------------------------------------------
# 规则模型
# ---------------------------------------------------------------------------
class RuleIn(BaseModel):
    name: str = Field(..., min_length=1, max_length=120)
    match_source: Optional[str] = None          # 关联数据源；空 = 全部
    match_log_class: Optional[str] = None       # 日志类型：system/middleware/database/business；空 = 全类型
    match_source_type: Optional[str] = None     # 来源类型：syslog/nginx-access/mysql-slow…；空 = 全部
    match_level: Optional[str] = None           # ERROR / WARN / INFO / 空=全部
    match_status_gte: Optional[int] = None      # HTTP 状态码 ≥
    keyword: Optional[str] = None               # 关键字（message / raw 命中）
    window_minutes: int = 5
    threshold: int = 1
    level: str = "警告"                          # 告警严重级别：严重/警告/提示
    notify: List[str] = []                      # sms / email（企业微信渠道已下线）
    enabled: bool = True
    owner: str = "system"

    @field_validator("notify")
    @classmethod
    def validate_notify(cls, value: List[str]) -> List[str]:
        invalid = [item for item in value if item not in NOTIFY_VALUES]
        if invalid:
            raise ValueError(f"不支持的通知方式：{','.join(invalid)}")
        return value


class TemplateIn(RuleIn):
    """规则模板：平台维护的共享定义，租户拉取后才生成真正的 alarm_rules。"""
    category: str = Field("通用", max_length=40)
    description: str = Field("", max_length=500)
    sort_order: int = 0


def _rule_visible(rule: Dict[str, Any], tenant: str) -> bool:
    """可见性：管理员 all 巡检可见全部；否则只能看本租户规则。"""
    if tenant == "all":
        return True
    return rule.get("tenant") == tenant


def _rule_writable(rule: Dict[str, Any], tenant: str, identity: Dict[str, Any]) -> bool:
    """可写性：管理员切到 all 时可跨租户维护；租户视角只能改本租户规则。"""
    return tenant == "all" or rule.get("tenant") == tenant


def row_to_rule(r: Dict[str, Any]) -> Dict[str, Any]:
    notify = [x for x in (r.get("notify") or "").split(",") if x]
    return {
        "id": r["id"],
        "tenant": r.get("tenant"),
        "name": r["name"],
        "matchSource": r.get("match_source"),
        "matchLogClass": r.get("match_log_class"),
        "matchSourceType": r.get("match_source_type"),
        "matchLevel": r.get("match_level"),
        "matchStatusGte": r.get("match_status_gte"),
        "keyword": r.get("keyword"),
        "windowMinutes": r["window_minutes"],
        "threshold": r["threshold"],
        "level": r["level"],
        "notify": notify,
        "enabled": r["enabled"],
        "owner": r.get("owner"),
        "createdAt": to_local(r.get("created_at")),
        "updatedAt": to_local(r.get("updated_at")),
    }


def row_to_template(r: Dict[str, Any]) -> Dict[str, Any]:
    return {
        "id": r["id"],
        "name": r["name"],
        "category": r.get("category") or "通用",
        "description": r.get("description") or "",
        "matchSource": r.get("match_source"),
        "matchLogClass": r.get("match_log_class"),
        "matchSourceType": r.get("match_source_type"),
        "matchLevel": r.get("match_level"),
        "matchStatusGte": r.get("match_status_gte"),
        "keyword": r.get("keyword"),
        "windowMinutes": r["window_minutes"],
        "threshold": r["threshold"],
        "level": r["level"],
        "notify": [x for x in (r.get("notify") or "").split(",") if x],
        "enabled": r["enabled"],
        "owner": r.get("owner"),
        "sortOrder": r.get("sort_order") or 0,
        "createdAt": to_local(r.get("created_at")),
        "updatedAt": to_local(r.get("updated_at")),
    }


# ---------------------------------------------------------------------------
# Elasticsearch 取数原语（事件实时判定）
# ---------------------------------------------------------------------------
def _must_for_rule(rule: Dict[str, Any], gte: int, lte: int) -> List[Dict[str, Any]]:
    must = [{"range": {"@timestamp": {"gte": gte, "lte": lte}}}]
    # 日志类型 / 来源类型：四类采集上线后，规则可按类型圈定范围。
    # 例如「系统日志出现 OOM」只需 match_log_class='system' + keyword='Out of memory'，
    # 不必靠 match_source 猜主机名。未设置时保持全类型（向后兼容既有规则）。
    if rule.get("match_log_class"):
        must.append({"term": {"log_class": rule["match_log_class"]}})
    if rule.get("match_source_type"):
        must.append({"term": {"source_type": rule["match_source_type"]}})
    if rule.get("match_level"):
        must.append({"term": {"level": rule["match_level"]}})
    if rule.get("match_source"):
        must.append({"term": {"source": rule["match_source"]}})
    if rule.get("match_status_gte") is not None:
        must.append({"range": {"status": {"gte": rule["match_status_gte"]}}})
    if rule.get("keyword"):
        must.append({
            "multi_match": {
                "query": rule["keyword"],
                "fields": ["message", "raw"],
            }
        })
    return must


def evaluate_rule(rule: Dict[str, Any], idx: str, now: int) -> Optional[Dict[str, Any]]:
    """对单条规则做实时判定；不触发则返回 None，触发则返回事件雏形（不含人工状态）。"""
    gte = now - rule["window_minutes"] * 60 * 1000
    must = _must_for_rule(rule, gte, now)
    query = {"bool": {"must": must}}

    # 命中数
    try:
        cnt = int(os_client.count(index=idx, body={"query": query}).get("count", 0))
    except Exception as e:  # noqa: BLE001
        log.error(f"告警分析失败：规则「{rule.get('name')}」统计索引 {idx} 出错，原因 {type(e).__name__}: {e}", exc_info=e, extra={
            "event": "alarm.rule.count_failed", "rule_id": rule.get("id"),
            "index": idx, "reason": f"{type(e).__name__}: {e}"[:200]})
        raise HTTPException(status_code=502, detail=f"opensearch count error: {e}")

    if cnt < rule["threshold"]:
        return None

    # 首批命中时间 + 样例 raw + 来源/主机分布
    body = {
        "size": 0,
        "query": query,
        "aggs": {
            "first": {"min": {"field": "@timestamp"}},
            "last": {"max": {"field": "@timestamp"}},
            "sources": {"terms": {"field": "source", "size": 5}},
            "hosts": {"terms": {"field": "host", "size": 5}},
        },
    }
    # 样例：最近一条原始日志
    sample_body = {
        "size": 1,
        "query": query,
        "sort": [{"@timestamp": {"order": "desc"}}],
        "_source": ["@timestamp", "log_class", "source_type", "level", "source", "host",
                    "traceId", "message", "status", "raw", "log"],
    }
    try:
        agg = os_client.search(index=idx, body=body)
        sample = os_client.search(index=idx, body=sample_body)
    except Exception as e:  # noqa: BLE001
        log.error(f"告警分析失败：规则「{rule.get('name')}」取样例日志出错，原因 {type(e).__name__}: {e}", exc_info=e, extra={
            "event": "alarm.rule.query_failed", "rule_id": rule.get("id"),
            "index": idx, "reason": f"{type(e).__name__}: {e}"[:200]})
        raise HTTPException(status_code=502, detail=f"opensearch search error: {e}")

    aggs = agg.get("aggregations", {})
    first_ts = None
    if aggs.get("first", {}).get("value") is not None:
        first_ts = datetime.fromtimestamp(aggs["first"]["value"] / 1000, tz=timezone.utc)
    last_ts = None
    if aggs.get("last", {}).get("value") is not None:
        last_ts = datetime.fromtimestamp(aggs["last"]["value"] / 1000, tz=timezone.utc)
    src = sample["hits"]["hits"][0]["_source"] if sample["hits"]["hits"] else {}
    # 事件「关联数据源」展示：按类型圈定的规则显示类型名，否则回落到数据源名/全部
    scope = rule.get("match_source") or "全部数据源"
    if rule.get("match_log_class"):
        scope = LOG_CLASS_LABELS.get(rule["match_log_class"], rule["match_log_class"])
        if rule.get("match_source_type"):
            scope = f"{scope} · {rule['match_source_type']}"
    alert = {
        "ruleId": rule["id"],
        "name": rule["name"],
        "level": rule["level"],
        "source": scope,
        "windowMinutes": rule["window_minutes"],
        "threshold": rule["threshold"],
        # 规则判定条件（供前端「查看关联日志」组织等价 PPL，确保关联日志=触发集合）
        "matchLogClass": rule.get("match_log_class"),
        "matchSourceType": rule.get("match_source_type"),
        "matchLevel": rule.get("match_level"),
        "matchStatusGte": rule.get("match_status_gte"),
        "keyword": rule.get("keyword"),
        "count": cnt,
        "firstSeen": to_local(first_ts),
        "firstSeenTs": to_local_ms(first_ts),
        "lastSeen": to_local(last_ts),
        "lastSeenTs": to_local_ms(last_ts),
        "durationSec": max(0, int((now - (to_local_ms(first_ts) or now)) / 1000)),
        "matchedSources": [b["key"] for b in aggs.get("sources", {}).get("buckets", [])],
        "matchedHosts": [b["key"] for b in aggs.get("hosts", {}).get("buckets", [])],
        "sample": {
            "time": to_local(src.get("@timestamp")),
            "logClass": src.get("log_class"),
            "sourceType": src.get("source_type"),
            "level": src.get("level"),
            "source": src.get("source"),
            "host": src.get("host"),
            "traceId": src.get("traceId"),
            "status": src.get("status"),
            "message": src.get("message"),
            # 不同采集器的正文字段不同：syslog/文件采集写 log，业务日志写 raw。
            # 原始日志优先取 raw，其次整行 log，最后退回解析后的 message。
            "raw": src.get("raw") or src.get("log") or src.get("message") or "",
        },
    }
    log_biz.info(
        f"告警触发：按规则「{rule['name']}」在 {rule['window_minutes']} 分钟内命中 {cnt} 条"
        f"（阈值 {rule['threshold']}），级别 {rule['level']}，范围 {scope}",
        extra={"event": "alarm.fired", "rule_id": rule["id"], "count": cnt,
               "level_name": rule["level"], "target": rule["name"]},
    )
    return alert


# 事件判定结果按租户缓存（避免每次刷新都打满 Elasticsearch）
_EVAL_CACHE: Dict[str, Dict[str, Any]] = {}
EVAL_CACHE_TTL = 15 * 1000


def eval_cache_get(tenant: str):
    it = _EVAL_CACHE.get(tenant)
    if it and now_ms() - it["ts"] < EVAL_CACHE_TTL:
        return it["data"]
    return None


def eval_cache_put(tenant: str, data):
    _EVAL_CACHE[tenant] = {"ts": now_ms(), "data": data}


def source_aliases(tenant: str) -> Dict[str, str]:
    """数据源显示名：source_key → display_name；没配显示名就回落到原始标识。"""
    try:
        if tenant in ("all", "*", "", None):
            rows = pg_query(
                "SELECT source_key, display_name FROM data_sources "
                "WHERE display_name IS NOT NULL AND display_name <> ''"
            )
        else:
            rows = pg_query(
                "SELECT source_key, display_name FROM data_sources "
                "WHERE tenant IN (%s,'all') AND display_name IS NOT NULL AND display_name <> ''",
                (tenant,),
            )
        return {r["source_key"]: r["display_name"] for r in rows}
    except Exception as e:  # noqa: BLE001
        log.warning(f"数据源别名加载跳过（使用内置映射）：{type(e).__name__}: {e}",
            extra={"event": "alarm.aliases.skipped", "status": 500})
        return {}


def _closed_event_has_new_hit(state: Dict[str, Any], ev: Dict[str, Any]) -> bool:
    """已关闭事件是否出现「关闭之后」的新命中。

    关闭时间取 alarm_event_states.updated_at；最新命中取 Elasticsearch 的 max(@timestamp)。
    只要存在关闭后的日志，就说明这是一次新的告警，应自动回到「告警中」。
    """
    if state.get("status") != "已恢复":
        return False
    closed_ms = to_local_ms(state.get("updated_at"))
    last_ms = ev.get("lastSeenTs")
    return bool(closed_ms and last_ms and last_ms > closed_ms)


def build_events(tenant: str) -> List[Dict[str, Any]]:
    """按租户判定告警：只评估该租户自己的规则，平台模板不参与判定。"""
    _t0 = time.time()
    cached = eval_cache_get(tenant)
    if cached is not None:
        return cached
    idx = index_for(tenant)
    now = now_ms()
    # 规则严格按归属租户取用：避免 A 租户规则扫描 B 租户日志产生串租户告警
    if tenant == "all":
        rules = pg_query("SELECT * FROM alarm_rules WHERE enabled = TRUE ORDER BY id")
    else:
        rules = pg_query(
            "SELECT * FROM alarm_rules WHERE enabled = TRUE AND tenant=%s ORDER BY id",
            (tenant,),
        )
    events: List[Dict[str, Any]] = []
    for r in rules:
        try:
            ev = evaluate_rule(r, idx, now)
        except HTTPException:
            raise
        except Exception as e:  # noqa: BLE001
            log_biz.warning(
                f"告警分析异常：规则「{r.get('name')}」评估失败，已跳过，原因 {type(e).__name__}: {e}",
                extra={"event": "alarm.eval.failed", "rule_id": r.get("id"),
                       "status": 500, "reason": f"{type(e).__name__}: {e}"[:200]},
            )
            continue
        if not ev:
            continue
        event_id = f"rule:{r['id']}"
        ev["id"] = event_id
        ev["eventType"] = "log_rule"
        # 人工状态覆盖
        st = pg_query(
            "SELECT status, handler, reason, updated_at FROM alarm_event_states "
            "WHERE tenant=%s AND event_id=%s",
            (tenant, event_id),
        )
        if st:
            state = dict(st[0])
            if _closed_event_has_new_hit(state, ev):
                # 关闭后又出现新日志：视为一次新告警，自动回到「告警中」并清掉上一位处理人，
                # 否则列表会一直停留在「已恢复」，与正在产生的日志相矛盾。
                set_event_state(tenant, event_id, "告警中", None, None)
                state["status"] = "告警中"
                state["handler"] = None
                state["reason"] = None
            ev["status"] = state["status"]
            ev["handler"] = state["handler"]
            ev["closeReason"] = state["reason"]
        else:
            ev["status"] = "告警中"
            ev["handler"] = None
            ev["closeReason"] = None
        events.append(ev)
    # 平台自监测事件与日志规则事件合并为一个告警事件入口，前端按 eventType 分型。
    events.extend(build_platform_events(tenant))
    aliases = source_aliases(tenant)
    for e in events:
        if e.get("eventType") == "platform_health":
            e["sourceName"] = "平台自监测"
            continue
        e["sourceName"] = aliases.get(e.get("source"), e.get("source"))
        e["matchedSourceNames"] = [aliases.get(s, s) for s in (e.get("matchedSources") or [])]
        smp = e.get("sample") or {}
        smp["sourceName"] = aliases.get(smp.get("source"), smp.get("source"))
    events.sort(key=lambda e: (e["firstSeenTs"] or 0), reverse=True)
    eval_cache_put(tenant, events)
    now_s = time.time()
    if now_s - _ANALYSIS_LOG_TS.get(tenant, 0) >= 60:
        _ANALYSIS_LOG_TS[tenant] = now_s
        fired = [e for e in events if e.get("eventType") == "log_rule"]
        log_biz.info(
            f"告警分析完成：租户 {tenant}，评估 {len(rules)} 条规则，命中 {len(fired)} 条，"
            f"累计事件 {len(events)} 条，耗时 {round((time.time() - _t0) * 1000, 1)}ms",
            extra={"event": "alarm.eval", "tenant": tenant, "count": len(fired),
                   "status": 200, "rules": len(rules)},
        )
    return events


def set_event_state(tenant: str, event_id: str, status: str, handler=None, reason=None):
    pg_exec(
        """
        INSERT INTO alarm_event_states (tenant, event_id, status, handler, reason, updated_at)
        VALUES (%s,%s,%s,%s,%s, now())
        ON CONFLICT (tenant, event_id) DO UPDATE
            SET status=EXCLUDED.status, handler=EXCLUDED.handler,
                reason=EXCLUDED.reason, updated_at=now()
        """,
        (tenant, event_id, status, handler, reason),
    )
    # 状态变更立即可见：清缓存
    _EVAL_CACHE.pop(tenant, None)


def _platform_closed_covers_event(state: Dict[str, Any], first_ms: Optional[int]) -> bool:
    """平台告警的人工关闭是否覆盖本次告警。

    与日志告警不同，平台事件在故障持续期间会一直存在；用户关闭后不能因为
    下一次探针仍失败就立刻重开。用「关闭时间 >= 本次 first_seen」判断：
    关闭之后才出现的新一轮故障，会因 first_seen 更新而重新打开。
    """
    if state.get("status") != "已恢复":
        return False
    closed_ms = to_local_ms(state.get("updated_at"))
    return bool(closed_ms and first_ms and closed_ms >= first_ms)


def build_platform_events(tenant: str) -> List[Dict[str, Any]]:
    """把 system-service 落库的平台组件告警转换成统一事件结构。

    平台告警是全局的（不属于某个租户的日志），但人工处理状态沿用
    alarm_event_states 的租户维度，避免 A 租户的关闭动作影响 B 租户。
    """
    try:
        rows = pg_query(
            "SELECT event_id, name, level, source, component, group_name,"
            " health_status, detail, status, first_seen, last_seen"
            " FROM platform_health_events WHERE status='告警中'"
            " ORDER BY last_seen DESC"
        )
    except Exception as e:  # noqa: BLE001
        # 表尚未建立或 system-service 未启动时，不能拖垮日志告警列表。
        log.warning(f"平台自监测事件写入跳过：{type(e).__name__}: {e}",
            extra={"event": "alarm.platform_events.failed", "status": 500})
        return []

    events: List[Dict[str, Any]] = []
    now = now_ms()
    for r in rows:
        eid = str(r.get("event_id") or "")
        if not eid:
            continue
        first_ms = to_local_ms(r.get("first_seen"))
        last_ms = to_local_ms(r.get("last_seen"))
        status = "告警中"
        handler = None
        close_reason = None
        try:
            st = pg_query(
                "SELECT status, handler, reason, updated_at FROM alarm_event_states "
                "WHERE tenant=%s AND event_id=%s",
                (tenant, eid),
            )
        except Exception:
            st = []
        if st:
            state = dict(st[0])
            if state.get("status") == "维护中":
                status = "维护中"
                handler = state.get("handler")
                close_reason = state.get("reason")
            elif state.get("status") == "已恢复":
                if _platform_closed_covers_event(state, first_ms):
                    status = "已恢复"
                    handler = state.get("handler")
                    close_reason = state.get("reason")
                elif first_ms:
                    # 关闭后再次故障：与日志告警一致，自动回到告警中
                    set_event_state(tenant, eid, "告警中", None, None)
        events.append({
            "id": eid,
            "eventType": "platform_health",
            "ruleId": None,
            "name": r.get("name") or "平台组件异常",
            "level": r.get("level") or "警告",
            "source": r.get("source") or "平台自监测",
            "sourceName": "平台自监测",
            "windowMinutes": None,
            "threshold": None,
            "count": None,
            "firstSeen": to_local(r.get("first_seen")),
            "firstSeenTs": first_ms,
            "lastSeen": to_local(r.get("last_seen")),
            "lastSeenTs": last_ms,
            "durationSec": max(0, int((now - (first_ms or now)) / 1000)),
            "matchedSources": [],
            "matchedHosts": [],
            "sample": None,
            "status": status,
            "handler": handler,
            "closeReason": close_reason,
            "detail": r.get("detail") or "",
            "component": r.get("component"),
            "group": r.get("group_name"),
            "healthStatus": r.get("health_status"),
        })
    return events


# ---------------------------------------------------------------------------
# 关联日志检索语句（自适应生成）
#
# 业务日志字段形态各异、告警规则因人而异，因此不能用固定模板拼 PPL。这里在运行时
# 结合两方面的真实信息做分析：
#   1) 规则完整配置（PG alarm_rules）—— 决定「有哪些条件、窗口多长」；
#   2) 该租户索引的真实 mapping —— 决定「字段叫什么、是什么类型、文本列有哪些」。
# 只对「规则确实配置了」且「索引确实存在该字段」的条件生成子句，字段名与输出列均由
# mapping 推导；缺失字段自动跳过并降级（记入 skipped），保证任何日志形态都能产出可执行的 PPL。
# ---------------------------------------------------------------------------
NUMERIC_TYPES = {"integer", "long", "short", "byte", "float", "double", "scaled_float", "half_float"}
# 正文文本列（关键字匹配用，等价后端 multi_match(message, raw) 的语义）
CONTENT_TYPES = {"text", "match_only_text", "wildcard"}
# 维度/枚举列（仅当日志无 text 正文列时，才降级用于关键字匹配）
DIM_TYPES = {"keyword"}
TEXT_TYPES = CONTENT_TYPES | DIM_TYPES          # 字段角色候选（level/source 常为 keyword）
SCALAR_TYPES = NUMERIC_TYPES | DIM_TYPES | {"boolean", "ip", "date"}
# 日志类型中文名（与检索页 / 总览 / 看板同一套映射，避免三处叫法不一）
LOG_CLASS_LABELS = {
    "system": "系统日志", "middleware": "中间件日志", "database": "数据库日志",
    "business": "业务日志", "network": "网络日志", "container": "容器日志",
}

# 字段角色候选名：按优先级探测，避免把字段名写死（不同业务日志命名不同）
ROLE_CANDIDATES = {
    "time": ["@timestamp", "timestamp", "time", "ts", "event_time", "log_time"],
    "level": ["level", "severity", "log_level", "loglevel", "logLevel"],
    "source": ["source", "service", "service_name", "app", "app_name", "logger", "component"],
    "status": ["status", "status_code", "http_status", "response_code", "code"],
}


def _index_fields(idx: str) -> Dict[str, str]:
    """探测索引真实字段 → {字段名: 类型}；logs-* 通配时合并所有索引的字段。"""
    try:
        raw = os_client.indices.get_mapping(index=idx)
    except Exception as e:  # noqa: BLE001
        log.warning(f"索引字段映射获取失败（{idx}）：{type(e).__name__}: {e}",
            extra={"event": "alarm.index.mapping_failed", "status": 500})
        return {}
    fields: Dict[str, str] = {}
    for _name, body in (raw or {}).items():
        props = ((body.get("mappings") or {}).get("properties") or {})
        for f, meta in props.items():
            t = (meta or {}).get("type")
            if t:
                fields.setdefault(f, t)
            # text 的 keyword 子字段等，作为可选匹配列登记
            for sub, smeta in ((meta or {}).get("fields") or {}).items():
                st = (smeta or {}).get("type")
                if st:
                    fields.setdefault(f"{f}.{sub}", st)
    return fields


def _pick_role(fields: Dict[str, str], role: str, types=None) -> Optional[str]:
    for c in ROLE_CANDIDATES[role]:
        if c in fields and (types is None or fields[c] in types):
            return c
    # 候选名都未命中时，按「类型 + 语义」回退到任意同类型字段，避免把字段名写死：
    #   time   → 任意 date 字段；status → 唯一数值字段（如自定义命名 http_code）
    if role == "time":
        return next((f for f, t in fields.items() if t == "date" and "." not in f), None)
    if role == "status":
        nums = [f for f, t in fields.items() if t in NUMERIC_TYPES and "." not in f]
        return nums[0] if len(nums) == 1 else None   # 多个数值字段无法判定时放弃该条件
    return None


def _esc(v: Any) -> str:
    return str(v).replace("\\", "\\\\").replace("'", "\\'")


def _iso_local(ms: int) -> str:
    """关联检索 PPL 的时间字面量按服务端本地时区带偏移输出。

    @timestamp 在索引里是 UTC，但检索页时间选择器、结果表格都按浏览器本地时区展示。
    这里输出 `2026-11-23T17:11:22+08:00` 这类带偏移的 ISO 时间，PPL 里看到的钟点
    与页面时间范围一致，同时 Elasticsearch 仍按同一绝对时刻过滤。
    """
    return datetime.fromtimestamp(ms / 1000, tz=timezone.utc).astimezone().isoformat(timespec="seconds")


def build_related_pql(rule: Dict[str, Any], ev: Dict[str, Any], tenant: str) -> Dict[str, Any]:
    idx = index_for(tenant)
    fields = _index_fields(idx)
    applied: List[str] = []
    skipped: List[str] = []
    conds: List[str] = []

    time_f = _pick_role(fields, "time", {"date"})
    level_f = _pick_role(fields, "level", TEXT_TYPES)
    source_f = _pick_role(fields, "source", TEXT_TYPES)
    status_f = _pick_role(fields, "status", NUMERIC_TYPES)
    # 关键字只匹配「正文文本列」，与后端 multi_match(message, raw) 语义一致；
    # 若该日志没有 text 正文列（字段形态不同），才降级到维度列，保证语句仍可执行。
    text_fs = [f for f, t in fields.items() if t in CONTENT_TYPES and "." not in f]
    if not text_fs:
        text_fs = [f for f, t in fields.items() if t in DIM_TYPES and "." not in f]

    def add(cond, label, field):
        if field:
            conds.append(cond)
            applied.append(label)
        else:
            skipped.append(label)

    # 时间窗口：与后端判定口径（now - window_minutes ~ now）对齐，两端各留 1 分钟余量，
    # 并把事件首次发生时间纳入下界，确保覆盖触发该告警的那批日志。
    window_ms = int(rule.get("window_minutes") or 5) * 60 * 1000
    now = now_ms()
    to_ms = now + 60_000
    from_ms = min(ev.get("firstSeenTs") or (now - window_ms), now - window_ms) - 60_000
    if time_f:
        conds.append(f"{time_f} >= timestamp('{_iso_local(from_ms)}')")
        conds.append(f"{time_f} <= timestamp('{_iso_local(to_ms)}')")
        applied.append(f"时间窗口({time_f})")
    else:
        skipped.append("时间窗口(索引无 date 字段)")

    # 结构化条件：仅当规则配置了该条件才尝试，字段不存在/类型不匹配则跳过
    if rule.get("match_log_class"):
        add(f"log_class='{_esc(rule['match_log_class'])}'",
            "日志类型(log_class)", "log_class" if "log_class" in fields else None)
    if rule.get("match_source_type"):
        add(f"source_type='{_esc(rule['match_source_type'])}'",
            "来源类型(source_type)", "source_type" if "source_type" in fields else None)
    if rule.get("match_source"):
        add(f"{source_f}='{_esc(rule['match_source'])}'", f"来源({source_f or 'source'})", source_f)
    if rule.get("match_level"):
        add(f"{level_f}='{_esc(rule['match_level'])}'", f"级别({level_f or 'level'})", level_f)
    if rule.get("match_status_gte") is not None:
        add(f"{status_f} >= {int(rule['match_status_gte'])}", f"状态码≥{rule['match_status_gte']}({status_f or 'status'})", status_f)
    if rule.get("keyword"):
        kw = rule["keyword"]
        if text_fs:
            likes = [f"like({f}, '%{_esc(kw)}%')" for f in text_fs]
            conds.append(likes[0] if len(likes) == 1 else "(" + " or ".join(likes) + ")")
            applied.append(f"关键字({','.join(text_fs)})")
        else:
            skipped.append("关键字(索引无文本字段)")

    # 输出列：完全由真实 mapping 推导（date 优先 → 标量 → 文本），排除超长 raw，最多 10 列
    cols: List[str] = []
    for pred in (
        lambda f, t: t == "date",
        lambda f, t: t in SCALAR_TYPES and t != "date",
        lambda f, t: t in TEXT_TYPES,
    ):
        for f, t in fields.items():
            if f == "raw" or "." in f or f in cols:
                continue
            if pred(f, t):
                cols.append(f)
    cols = cols[:10]
    # 关键列优先：v2.1 新增 log_class/source_type/app/instance/facility 等 keyword 后，
    # 10 个槽位容易被"维度列"吃满，而排查时最需要的是「时间 + 级别 + 类型 + 来源 + 主机 + 正文」。
    # 这里把关键列钉在最前面，其余按 mapping 顺序补齐，既保住正文也不丢分类维度。
    pinned = [f for f in ("@timestamp", "level", "log_class", "source_type",
                          "source", "host", "app") if f in fields]
    if text_fs:
        pinned.append(text_fs[0])
    cols = (pinned + [f for f in cols if f not in pinned])[:10]
    if not cols:
        cols = [f for f in fields if "." not in f][:10]

    stmt = f"source={idx}"
    if conds:
        stmt += " | where " + " and ".join(conds)
    if cols:
        stmt += " | fields " + ", ".join(cols)
    stmt += " | head 100"

    return {
        "pql": stmt,
        "from": from_ms,
        "to": to_ms,
        "index": idx,
        "fields": fields,
        "columns": cols,
        "applied": applied,
        "skipped": skipped,
        "note": ("已按规则条件与索引真实字段生成" if not skipped
                 else "部分条件因索引字段缺失/类型不匹配已跳过：" + "；".join(skipped)),
    }


# ---------------------------------------------------------------------------
# 端点
# ---------------------------------------------------------------------------
@app.get("/health")
def health():
    return {"status": "ok", "service": "alarm-service"}


@app.get("/")
def root():
    return {
        "service": "alarm-service",
        "docs": "/docs",
        "endpoints": [
            "/rules (租户规则 CRUD)",
            "/templates (平台规则模板：列表/拉取)",
            "/events (规则实时判定的告警事件)",
            "/events/close (关闭/批量关闭)",
        ],
    }


@app.on_event("startup")
def _startup():
    # 延后到首次请求再建表，避免 PG 尚未就绪时阻断启动
    init_db()


# ------------------------------- 规则模板 -------------------------------
@app.get("/templates")
def list_templates(
    keyword: str = Query("", description="模板名称模糊匹配"),
    category: str = Query("", description="模板分类"),
    identity: Dict[str, Any] = Depends(current_identity),
):
    """平台共享的规则模板；所有登录用户可查看，模板本身不参与告警判定。"""
    sql = "SELECT * FROM alarm_rule_templates WHERE 1=1"
    params: List[Any] = []
    if keyword:
        sql += " AND (name ILIKE %s OR description ILIKE %s)"
        params.extend([f"%{keyword}%", f"%{keyword}%"])
    if category:
        sql += " AND category=%s"
        params.append(category)
    sql += " ORDER BY sort_order, id"
    rows = pg_query(sql, tuple(params))
    return {"items": [row_to_template(r) for r in rows], "total": len(rows)}


@app.get("/templates/{template_id}")
def get_template(
    template_id: int,
    identity: Dict[str, Any] = Depends(current_identity),
):
    rows = pg_query("SELECT * FROM alarm_rule_templates WHERE id=%s", (template_id,))
    if not rows:
        raise HTTPException(status_code=404, detail="规则模板不存在")
    return row_to_template(rows[0])


@app.post("/templates")
def create_template(
    payload: TemplateIn,
    identity: Dict[str, Any] = Depends(current_identity),
):
    if not is_admin(identity):
        raise HTTPException(status_code=403, detail="仅平台管理员可维护规则模板")
    row = pg_query(
        """
        INSERT INTO alarm_rule_templates
            (name, category, description, match_source, match_log_class, match_source_type,
             match_level, match_status_gte, keyword, window_minutes, threshold, level,
             notify, enabled, owner, sort_order)
        VALUES (%(name)s, %(category)s, %(description)s, %(match_source)s, %(match_log_class)s,
                %(match_source_type)s, %(match_level)s, %(match_status_gte)s, %(keyword)s,
                %(window_minutes)s, %(threshold)s, %(level)s, %(notify)s, %(enabled)s,
                %(owner)s, %(sort_order)s)
        RETURNING id
        """,
        {
            "name": payload.name,
            "category": payload.category or "通用",
            "description": payload.description or "",
            "match_source": payload.match_source or None,
            "match_log_class": payload.match_log_class or None,
            "match_source_type": payload.match_source_type or None,
            "match_level": payload.match_level or None,
            "match_status_gte": payload.match_status_gte,
            "keyword": payload.keyword or None,
            "window_minutes": payload.window_minutes,
            "threshold": payload.threshold,
            "level": payload.level,
            "notify": ",".join(payload.notify),
            "enabled": payload.enabled,
            "owner": payload.owner,
            "sort_order": payload.sort_order,
        },
    )
    return {"id": row[0]["id"], "ok": True}


@app.put("/templates/{template_id}")
def update_template(
    template_id: int,
    payload: TemplateIn,
    identity: Dict[str, Any] = Depends(current_identity),
):
    if not is_admin(identity):
        raise HTTPException(status_code=403, detail="仅平台管理员可维护规则模板")
    rows = pg_query("SELECT id FROM alarm_rule_templates WHERE id=%s", (template_id,))
    if not rows:
        raise HTTPException(status_code=404, detail="规则模板不存在")
    pg_exec(
        """
        UPDATE alarm_rule_templates SET
            name=%(name)s, category=%(category)s, description=%(description)s,
            match_source=%(match_source)s, match_log_class=%(match_log_class)s,
            match_source_type=%(match_source_type)s, match_level=%(match_level)s,
            match_status_gte=%(match_status_gte)s, keyword=%(keyword)s,
            window_minutes=%(window_minutes)s, threshold=%(threshold)s, level=%(level)s,
            notify=%(notify)s, enabled=%(enabled)s, owner=%(owner)s,
            sort_order=%(sort_order)s, updated_at=now()
        WHERE id=%(id)s
        """,
        {
            "id": template_id,
            "name": payload.name,
            "category": payload.category or "通用",
            "description": payload.description or "",
            "match_source": payload.match_source or None,
            "match_log_class": payload.match_log_class or None,
            "match_source_type": payload.match_source_type or None,
            "match_level": payload.match_level or None,
            "match_status_gte": payload.match_status_gte,
            "keyword": payload.keyword or None,
            "window_minutes": payload.window_minutes,
            "threshold": payload.threshold,
            "level": payload.level,
            "notify": ",".join(payload.notify),
            "enabled": payload.enabled,
            "owner": payload.owner,
            "sort_order": payload.sort_order,
        },
    )
    return {"id": template_id, "ok": True}


@app.delete("/templates/{template_id}")
def delete_template(
    template_id: int,
    identity: Dict[str, Any] = Depends(current_identity),
):
    if not is_admin(identity):
        raise HTTPException(status_code=403, detail="仅平台管理员可维护规则模板")
    rows = pg_query("SELECT id FROM alarm_rule_templates WHERE id=%s", (template_id,))
    if not rows:
        raise HTTPException(status_code=404, detail="规则模板不存在")
    pg_exec("DELETE FROM alarm_rule_templates WHERE id=%s", (template_id,))
    return {"id": template_id, "ok": True}


@app.post("/templates/{template_id}/apply")
def apply_template(
    template_id: int,
    tenant: Optional[str] = Query(None),
    identity: Dict[str, Any] = Depends(current_identity),
):
    """把模板拉取成当前租户的一条规则；模板本身保持不变，后续修改只影响本租户。"""
    tenant = resolve_tenant(identity, tenant)
    if tenant == "all":
        raise HTTPException(status_code=400, detail="请先选择具体租户，再拉取规则模板")
    rows = pg_query("SELECT * FROM alarm_rule_templates WHERE id=%s", (template_id,))
    if not rows:
        raise HTTPException(status_code=404, detail="规则模板不存在")
    tpl = rows[0]
    exists = pg_query(
        "SELECT id FROM alarm_rules WHERE tenant=%s AND name=%s",
        (tenant, tpl["name"]),
    )
    if exists:
        return {
            "id": exists[0]["id"],
            "ok": True,
            "existing": True,
            "tenant": tenant,
        }
    row = pg_query(
        """
        INSERT INTO alarm_rules
            (tenant, name, match_source, match_log_class, match_source_type,
             match_level, match_status_gte, keyword, window_minutes, threshold,
             level, notify, enabled, owner)
        VALUES (%(tenant)s, %(name)s, %(match_source)s, %(match_log_class)s,
                %(match_source_type)s, %(match_level)s, %(match_status_gte)s, %(keyword)s,
                %(window_minutes)s, %(threshold)s, %(level)s, %(notify)s, %(enabled)s,
                %(owner)s)
        RETURNING id
        """,
        {
            "tenant": tenant,
            "name": tpl["name"],
            "match_source": tpl.get("match_source"),
            "match_log_class": tpl.get("match_log_class"),
            "match_source_type": tpl.get("match_source_type"),
            "match_level": tpl.get("match_level"),
            "match_status_gte": tpl.get("match_status_gte"),
            "keyword": tpl.get("keyword"),
            "window_minutes": tpl["window_minutes"],
            "threshold": tpl["threshold"],
            "level": tpl["level"],
            "notify": tpl.get("notify") or "",
            "enabled": tpl["enabled"],
            "owner": tpl.get("owner") or "system",
        },
    )
    _EVAL_CACHE.clear()
    return {"id": row[0]["id"], "ok": True, "existing": False, "tenant": tenant}


# ------------------------------- 告警规则 -------------------------------
@app.get("/rules")
def list_rules(
    tenant: Optional[str] = Query(None),
    keyword: str = Query("", description="规则名称模糊匹配"),
    level: str = Query("", description="告警级别：严重/警告/提示"),
    enabled: str = Query("", description="启用状态：true/false/空=全部"),
    owner: str = Query("", description="更新人"),
    identity: Dict[str, Any] = Depends(current_identity),
):
    """规则为租户级资产。普通账号只看本租户，管理员可用 tenant=all 巡检全平台。"""
    tenant = resolve_tenant(identity, tenant)
    sql = "SELECT * FROM alarm_rules WHERE 1=1"
    params: List[Any] = []
    if tenant == "all":
        pass  # 管理员全平台巡检，不加租户条件
    else:
        # 只看本租户规则；平台共享配置在模板库，不在这里混入
        sql += " AND tenant=%s"
        params.append(tenant)
    if keyword:
        sql += " AND name ILIKE %s"
        params.append(f"%{keyword}%")
    if level:
        sql += " AND level=%s"
        params.append(level)
    if enabled in ("true", "false"):
        sql += " AND enabled=%s"
        params.append(enabled == "true")
    if owner:
        sql += " AND owner ILIKE %s"
        params.append(f"%{owner}%")
    sql += " ORDER BY id"
    rows = pg_query(sql, tuple(params))
    return {"items": [row_to_rule(r) for r in rows], "total": len(rows), "tenant": tenant}


@app.post("/rules")
def create_rule(
    payload: RuleIn,
    tenant: Optional[str] = Query(None),
    identity: Dict[str, Any] = Depends(current_identity),
):
    tenant = resolve_tenant(identity, tenant)
    if tenant == "all":
        raise HTTPException(
            status_code=400,
            detail="规则必须归属具体租户；平台共享配置请维护规则模板",
        )
    row = pg_query(
        """
        INSERT INTO alarm_rules
            (tenant, name, match_source, match_log_class, match_source_type,
             match_level, match_status_gte, keyword,
             window_minutes, threshold, level, notify, enabled, owner)
        VALUES (%(tenant)s,%(name)s,%(match_source)s,%(match_log_class)s,%(match_source_type)s,
                %(match_level)s,%(match_status_gte)s,%(keyword)s,
                %(window_minutes)s,%(threshold)s,%(level)s,%(notify)s,%(enabled)s,%(owner)s)
        RETURNING id
        """,
        {
            "tenant": tenant,
            "name": payload.name,
            "match_source": payload.match_source or None,
            "match_log_class": payload.match_log_class or None,
            "match_source_type": payload.match_source_type or None,
            "match_level": payload.match_level or None,
            "match_status_gte": payload.match_status_gte,
            "keyword": payload.keyword or None,
            "window_minutes": payload.window_minutes,
            "threshold": payload.threshold,
            "level": payload.level,
            "notify": ",".join(payload.notify),
            "enabled": payload.enabled,
            "owner": payload.owner,
        },
    )
    _EVAL_CACHE.clear()
    return {"id": row[0]["id"], "ok": True, "tenant": tenant}


@app.get("/rules/{rule_id}")
def get_rule(
    rule_id: int,
    tenant: Optional[str] = Query(None),
    identity: Dict[str, Any] = Depends(current_identity),
):
    tenant = resolve_tenant(identity, tenant)
    rows = pg_query("SELECT * FROM alarm_rules WHERE id=%s", (rule_id,))
    if not rows or not _rule_visible(rows[0], tenant):
        raise HTTPException(status_code=404, detail="规则不存在")
    return row_to_rule(rows[0])


@app.put("/rules/{rule_id}")
def update_rule(
    rule_id: int,
    payload: RuleIn,
    tenant: Optional[str] = Query(None),
    identity: Dict[str, Any] = Depends(current_identity),
):
    tenant = resolve_tenant(identity, tenant)
    rows = pg_query("SELECT * FROM alarm_rules WHERE id=%s", (rule_id,))
    if not rows or not _rule_visible(rows[0], tenant):
        raise HTTPException(status_code=404, detail="规则不存在")
    if not _rule_writable(rows[0], tenant, identity):
        raise HTTPException(status_code=403, detail="无权修改该租户的告警规则")
    pg_exec(
        """
        UPDATE alarm_rules SET
            name=%(name)s, match_source=%(match_source)s,
            match_log_class=%(match_log_class)s, match_source_type=%(match_source_type)s,
            match_level=%(match_level)s,
            match_status_gte=%(match_status_gte)s, keyword=%(keyword)s,
            window_minutes=%(window_minutes)s, threshold=%(threshold)s, level=%(level)s,
            notify=%(notify)s, enabled=%(enabled)s, owner=%(owner)s, updated_at=now()
        WHERE id=%(id)s
        """,
        {
            "id": rule_id,
            "name": payload.name,
            "match_source": payload.match_source or None,
            "match_log_class": payload.match_log_class or None,
            "match_source_type": payload.match_source_type or None,
            "match_level": payload.match_level or None,
            "match_status_gte": payload.match_status_gte,
            "keyword": payload.keyword or None,
            "window_minutes": payload.window_minutes,
            "threshold": payload.threshold,
            "level": payload.level,
            "notify": ",".join(payload.notify),
            "enabled": payload.enabled,
            "owner": payload.owner,
        },
    )
    _EVAL_CACHE.clear()
    return {"id": rule_id, "ok": True}


@app.delete("/rules/{rule_id}")
def delete_rule(
    rule_id: int,
    tenant: Optional[str] = Query(None),
    identity: Dict[str, Any] = Depends(current_identity),
):
    tenant = resolve_tenant(identity, tenant)
    rows = pg_query("SELECT * FROM alarm_rules WHERE id=%s", (rule_id,))
    if not rows or not _rule_visible(rows[0], tenant):
        raise HTTPException(status_code=404, detail="规则不存在")
    if not _rule_writable(rows[0], tenant, identity):
        raise HTTPException(status_code=403, detail="无权删除该租户的告警规则")
    pg_exec("DELETE FROM alarm_rules WHERE id=%s", (rule_id,))
    _EVAL_CACHE.clear()
    return {"id": rule_id, "ok": True}


@app.post("/rules/{rule_id}/toggle")
def toggle_rule(
    rule_id: int,
    payload: Dict[str, bool] = {},
    tenant: Optional[str] = Query(None),
    identity: Dict[str, Any] = Depends(current_identity),
):
    tenant = resolve_tenant(identity, tenant)
    rows = pg_query("SELECT * FROM alarm_rules WHERE id=%s", (rule_id,))
    if not rows or not _rule_visible(rows[0], tenant):
        raise HTTPException(status_code=404, detail="规则不存在")
    if not _rule_writable(rows[0], tenant, identity):
        raise HTTPException(status_code=403, detail="无权启停该租户的告警规则")
    enabled = bool(payload.get("enabled", True))
    pg_exec("UPDATE alarm_rules SET enabled=%s, updated_at=now() WHERE id=%s", (enabled, rule_id))
    _EVAL_CACHE.clear()
    return {"id": rule_id, "enabled": enabled, "ok": True}


# ------------------------------- 告警事件 -------------------------------
@app.get("/events")
def list_events(
    tenant: Optional[str] = Query(None),
    keyword: str = Query("", description="规则名称 / 来源关键字"),
    level: str = Query("", description="告警级别：严重/警告/提示"),
    status: str = Query("", description="处理状态：告警中/已恢复/维护中"),
    eventType: str = Query("", description="事件类型：log_rule/platform_health"),
    source: str = Query("", description="关联数据源"),
    date: str = Query("", description="首次发生日期 YYYY-MM-DD"),
    page: int = Query(1, ge=1),
    pageSize: int = Query(20, ge=1, le=200),
    identity: Dict[str, Any] = Depends(current_identity),
):
    tenant = resolve_tenant(identity, tenant)
    events = build_events(tenant)
    # 事件级筛选（在真实判定结果之上）
    kw = keyword.strip().lower()
    if kw:
        events = [e for e in events if kw in (e["name"] or "").lower() or kw in (e["source"] or "").lower()]
    if level:
        events = [e for e in events if e["level"] == level]
    if status:
        events = [e for e in events if e["status"] == status]
    if eventType:
        events = [e for e in events if e.get("eventType") == eventType]
    if source:
        events = [e for e in events if source in (e["source"] or "")]
    if date:
        events = [e for e in events if (e["firstSeen"] or "").startswith(date)]
    total = len(events)
    start = (page - 1) * pageSize
    return {
        "total": total,
        "page": page,
        "pageSize": pageSize,
        "items": events[start : start + pageSize],
    }


@app.get("/events/{event_id}/related-query")
def event_related_query(event_id: str, tenant: Optional[str] = Query(None),
                        identity: Dict[str, Any] = Depends(current_identity)):
    """分析「当前规则配置 + 索引真实字段」，生成可直接在日志检索页执行的 PPL。"""
    tenant = resolve_tenant(identity, tenant)
    events = build_events(tenant)
    ev = next((e for e in events if e["id"] == event_id), None)
    if not ev:
        raise HTTPException(status_code=404, detail="事件不存在或当前未触发")
    if ev.get("eventType") == "platform_health":
        raise HTTPException(status_code=400, detail="平台自监测事件没有关联日志")
    # ruleId 形如 "rule:3"
    rid = str(ev.get("ruleId") or "").split(":")[-1]
    rows = pg_query("SELECT * FROM alarm_rules WHERE id=%s", (int(rid),)) if rid.isdigit() else []
    rule = dict(rows[0]) if rows else {
        # 规则已被删除时的降级：仅使用事件中残留的条件信息
        "match_source": None if ev.get("source") == "全部数据源" else ev.get("source"),
        "match_log_class": ev.get("matchLogClass"),
        "match_source_type": ev.get("matchSourceType"),
        "match_level": ev.get("matchLevel") or ev.get("sample", {}).get("level"),
        "match_status_gte": ev.get("matchStatusGte"),
        "keyword": ev.get("keyword"),
        "window_minutes": ev.get("windowMinutes") or 5,
    }
    return build_related_pql(rule, ev, tenant)


@app.get("/events/{event_id}")
def event_detail(event_id: str, tenant: Optional[str] = Query(None),
                 identity: Dict[str, Any] = Depends(current_identity)):
    tenant = resolve_tenant(identity, tenant)
    events = build_events(tenant)
    for e in events:
        if e["id"] == event_id:
            return e
    raise HTTPException(status_code=404, detail="事件不存在或当前未触发")


class CloseReq(BaseModel):
    ids: List[str] = []
    reason: Optional[str] = None
    handler: Optional[str] = None


@app.post("/events/close")
def close_events(req: CloseReq, tenant: Optional[str] = Query(None),
                 identity: Dict[str, Any] = Depends(current_identity)):
    tenant = resolve_tenant(identity, tenant)
    if not req.ids:
        raise HTTPException(status_code=400, detail="ids 不能为空")
    skipped = 0
    closed = 0
    for eid in req.ids:
        # 已恢复的事件直接跳过（与高保真原型一致）
        st = pg_query(
            "SELECT status FROM alarm_event_states WHERE tenant=%s AND event_id=%s",
            (tenant, eid),
        )
        if st and st[0]["status"] == "已恢复":
            skipped += 1
            continue
        set_event_state(tenant, eid, "已恢复", req.handler, req.reason)
        closed += 1
    if closed:
        log_biz.info(
            f"告警消缺：用户 {req.handler or '未署名'} 关闭 {closed} 个告警事件"
            f"（{'、'.join(req.ids[:10])}{'…' if len(req.ids) > 10 else ''}），原因：{req.reason or '未填写'}",
            extra={"event": "alarm.closed", "count": closed, "user": req.handler or "-",
                   "tenant": tenant, "reason": (req.reason or "-")[:200]},
        )
    return {"ok": True, "closed": closed, "skipped": skipped}


@app.post("/events/{event_id}/close")
def close_one(event_id: str, req: Dict[str, Any] = {}, tenant: Optional[str] = Query(None),
              identity: Dict[str, Any] = Depends(current_identity)):
    tenant = resolve_tenant(identity, tenant)
    # 与批量关闭保持同一语义：已恢复的事件重复关闭直接跳过，
    # 否则会把首个处理人与关闭时间（updated_at）覆盖掉，关闭后的新命中判定也跟着漂移。
    st = pg_query(
        "SELECT status FROM alarm_event_states WHERE tenant=%s AND event_id=%s",
        (tenant, event_id),
    )
    if st and st[0]["status"] == "已恢复":
        return {"ok": True, "eventId": event_id, "status": "已恢复", "skipped": True}
    set_event_state(tenant, event_id, "已恢复", req.get("handler"), req.get("reason"))
    return {"ok": True, "eventId": event_id, "status": "已恢复"}


@app.post("/events/{event_id}/maintain")
def maintain_one(event_id: str, req: Dict[str, Any] = {}, tenant: Optional[str] = Query(None),
                 identity: Dict[str, Any] = Depends(current_identity)):
    tenant = resolve_tenant(identity, tenant)
    set_event_state(tenant, event_id, "维护中", req.get("handler"), req.get("reason"))
    return {"ok": True, "eventId": event_id, "status": "维护中"}
