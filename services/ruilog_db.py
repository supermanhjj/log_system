"""RuiLog 关系库双方言访问层（PostgreSQL/GaussDB + PolarDB MySQL 5.7）。

设计目标：
1. 业务服务只认 ``connect/query/execute/json_param``，不直接依赖 psycopg2；
2. PG 方言保持原 SQL 不动，MySQL 方言在入口处做最小改写；
3. MySQL 5.7 没有 JSONB 默认值、CTE、RETURNING、ANY(数组)，这些差异在本层兜住；
4. 连接串优先读服务自己的 MYSQL_DSN，其次 POLARDB_MYSQL_*，避免云上改 8 个服务。

注意：MySQL 5.7 的 JSON 列不能带默认值，所以 21 个 JSONB 字段按是否有默认值
落成 VARCHAR(1024/4096) 或 LONGTEXT，应用层仍按 JSON 字符串写入/读出，查询侧用
JSON_CONTAINS 处理包含判断。
"""
from __future__ import annotations

import json
import logging
import os
import random
import re
import threading
import time
from typing import Any, Dict, Iterable, List, Optional, Sequence, Tuple
from urllib.parse import parse_qsl, unquote, urlparse

try:  # PostgreSQL/GaussDB 驱动
    import psycopg2
    import psycopg2.extras
except Exception:  # pragma: no cover - MySQL-only 环境允许缺 psycopg2
    psycopg2 = None  # type: ignore

try:  # PolarDB MySQL 5.7 驱动
    import pymysql
    from pymysql.cursors import Cursor, DictCursor
except Exception:  # pragma: no cover
    pymysql = None  # type: ignore
    Cursor = None  # type: ignore
    DictCursor = None  # type: ignore


MYSQL = "mysql"
POSTGRES = "postgres"

# 21 个 JSONB 字段：MySQL 下是 LONGTEXT，读出来要还原成 dict/list。
JSON_FIELDS = {
    "payload", "host_values", "source_keys", "field_map", "config", "tags",
    "extra", "detail", "widgets", "options", "tenant_allow", "definition",
    "match", "mapping", "value",
}

_SCHEMA_LOCK = "ruilog_schema_mysql"
_schema_ready = False
_schema_lock = threading.Lock()
_SCHEMA_PATH = os.path.join(os.path.dirname(__file__), "ruilog_schema_mysql.sql")

_LOG = logging.getLogger("ruilog.db")

# 连接超时可配：经 GaussDB 认证代理时，一次连接要额外付上游 TLS + 私有认证，
# 写死 5 秒会把“认证慢一点”直接变成“服务起不来”。默认仍 5 秒，现场可调。
CONNECT_TIMEOUT = float(
    os.getenv("RUILOG_DB_CONNECT_TIMEOUT")
    or os.getenv("GAUSSDB_CONNECT_TIMEOUT")
    or "5"
)
# 云上负载均衡会静默回收空闲长连接，没有保活的话第一条查询必然失败再重连。
KEEPALIVE_KWARGS = {
    "keepalives": 1,
    "keepalives_idle": int(os.getenv("RUILOG_DB_KEEPALIVES_IDLE", "30")),
    "keepalives_interval": int(os.getenv("RUILOG_DB_KEEPALIVES_INTERVAL", "10")),
    "keepalives_count": int(os.getenv("RUILOG_DB_KEEPALIVES_COUNT", "3")),
}

# 连接失败熔断：10 个服务进程各有 1 条长连接，裸重试会让一次抖动变成
# “每秒 N 次认证”的风暴。连续失败后按 2/4/8/15 秒退避，窗口内直接快速失败。
_BREAKER: Dict[str, Dict[str, Any]] = {}
_BREAKER_LOCK = threading.Lock()
_BREAKER_MAX_WAIT = 15.0
_CONNECTED_ONCE = set()


def dialect() -> str:
    """返回 mysql | postgres。显式 DB_DIALECT 优先，其次看 MYSQL_* 是否配置。"""
    raw = os.getenv("DB_DIALECT", "").strip().lower()
    if raw in ("mysql", "mariadb", "polardb-mysql", "polardb_mysql", "polardb_mysql_5_7"):
        return MYSQL
    if raw in ("postgres", "postgresql", "pg", "gaussdb", "polardb-pg", "polardb_pg"):
        return POSTGRES
    if os.getenv("DB_FLAVOR", "").strip().lower() in ("mysql", "mariadb", "polardb-mysql", "polardb_mysql"):
        return MYSQL
    for key in ("MYSQL_HOST", "MYSQL_DSN", "POLARDB_MYSQL_HOST", "POLARDB_MYSQL_DSN"):
        if os.getenv(key, "").strip():
            return MYSQL
    return POSTGRES


def is_mysql() -> bool:
    return dialect() == MYSQL


def _env_first(*names: str, default: str = "") -> str:
    for name in names:
        value = os.getenv(name, "").strip()
        if value:
            return value
    return default


def _mysql_config(service: str) -> Dict[str, Any]:
    svc = service.upper().replace("-", "_")
    raw_dsn = _env_first(f"{svc}_MYSQL_DSN", "MYSQL_DSN", "POLARDB_MYSQL_DSN")
    if not raw_dsn:
        raw_dsn = _env_first("DATABASE_URL")
        if raw_dsn and not raw_dsn.lower().startswith(("mysql://", "mysql+pymysql://")):
            raw_dsn = ""
    if raw_dsn:
        parsed = urlparse(raw_dsn)
        if parsed.scheme.lower() not in ("mysql", "mysql+pymysql", "mariadb"):
            raise ValueError(f"{service}: MYSQL_DSN 协议必须是 mysql://，当前 {parsed.scheme!r}")
        query = dict(parse_qsl(parsed.query))
        cfg: Dict[str, Any] = {
            "host": parsed.hostname or "",
            "port": int(parsed.port or 3306),
            "user": unquote(parsed.username or ""),
            "password": unquote(parsed.password or ""),
            "database": parsed.path.lstrip("/") or "",
            "charset": query.get("charset", "utf8mb4"),
        }
        if query.get("ssl") in ("true", "1") or query.get("sslmode") in (
            "require", "required", "verify-ca", "verify_ca", "verify-full", "verify_identity"):
            ca = query.get("ssl_ca") or query.get("sslrootcert") or ""
            cfg["ssl"] = {"ca": ca} if ca else {}
        return cfg

    prefix = ""
    if os.getenv("POLARDB_MYSQL_HOST", "").strip():
        prefix = "POLARDB_MYSQL_"
    elif os.getenv("MYSQL_HOST", "").strip():
        prefix = "MYSQL_"
    else:
        # DB_FLAVOR=mysql 但只给了 POLARDB_HOST 的兼容写法
        if os.getenv("DB_FLAVOR", "").strip().lower() in ("mysql", "mariadb", "polardb-mysql", "polardb_mysql"):
            prefix = "POLARDB_"
        else:
            prefix = "MYSQL_"

    cfg = {
        "host": _env_first(f"{prefix}HOST", "MYSQL_HOST", "POLARDB_MYSQL_HOST", default="127.0.0.1"),
        "port": int(_env_first(f"{prefix}PORT", "MYSQL_PORT", "POLARDB_MYSQL_PORT", default="3306")),
        "user": _env_first(f"{prefix}USER", "MYSQL_USER", "POLARDB_MYSQL_USER", default="ruilog"),
        "password": _env_first(f"{prefix}PASSWORD", "MYSQL_PASSWORD", "POLARDB_MYSQL_PASSWORD", default=""),
        "database": _env_first(f"{prefix}DB", f"{prefix}DATABASE", "MYSQL_DB", "POLARDB_MYSQL_DB", default="ruilog"),
        "charset": _env_first(f"{prefix}CHARSET", "MYSQL_CHARSET", default="utf8mb4"),
    }
    ssl_ca = _env_first(
        f"{prefix}SSL_CA", f"{prefix}SSLROOTCERT", "MYSQL_SSL_CA", "POLARDB_MYSQL_SSL_CA",
        default="",
    )
    sslmode = _env_first(
        f"{prefix}SSLMODE", "MYSQL_SSLMODE", "POLARDB_MYSQL_SSLMODE", default="",
    ).lower()
    if ssl_ca or sslmode in ("require", "required", "verify-ca", "verify_ca", "verify-full", "verify_identity"):
        cfg["ssl"] = {"ca": ssl_ca} if ssl_ca else {}
    return cfg


def _pg_dsn(service: str, override: Optional[str] = None) -> str:
    svc = service.upper().replace("-", "_")
    for name in (override, f"{svc}_PG_DSN", "PG_DSN", "DATABASE_URL"):
        if name:
            value = os.getenv(name, "").strip()
            if value:
                return value
    # 最后兜底：本地 compose 的 POSTGRES_*，与 dbconf.py 的旧逻辑保持一致
    host = os.getenv("POSTGRES_HOST", "postgres")
    port = os.getenv("POSTGRES_PORT", "5432")
    user = os.getenv("POSTGRES_USER", "loguser")
    dbname = os.getenv("POSTGRES_DB", "logdb")
    password = os.getenv("POSTGRES_PASSWORD", "")
    return (
        f"dbname='{dbname}' user='{user}' password='{password}' "
        f"host='{host}' port={int(port or 5432)} application_name='ruilog-{service}'"
    )


class CompatCursor:
    """包装游标：MySQL 下自动改写 SQL，默认保持元组游标语义。"""

    def __init__(self, raw, flavor: str, lock=None):
        self.raw = raw
        self.flavor = flavor
        self._lock = lock
        self._closed = False

    def execute(self, sql, params=()):
        stmt, new_params = adapt_sql(sql, params) if self.flavor == MYSQL else (sql, params)
        # 无参数时必须只传 SQL：psycopg2 收到空参数元组时仍会解析语句中的
        # % 占位符，LIKE 'x:%' 这类字面量会触发 IndexError: tuple index out of range。
        if not new_params:
            return self.raw.execute(stmt)
        return self.raw.execute(stmt, new_params)

    def executemany(self, sql, params):
        if self.flavor == MYSQL:
            stmt, _ = adapt_sql(sql, ())
            return self.raw.executemany(stmt, params)
        return self.raw.executemany(sql, params)

    def fetchone(self):
        return self.raw.fetchone()

    def fetchall(self):
        return self.raw.fetchall()

    @property
    def lastrowid(self):
        return getattr(self.raw, "lastrowid", 0)

    def __getattr__(self, item):
        return getattr(self.raw, item)

    def close(self):
        if self._closed:
            return
        self._closed = True
        try:
            self.raw.close()
        finally:
            if self._lock is not None:
                self._lock.release()

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc, tb):
        self.close()
        return False


class CompatConnection:
    """统一连接包装：兼容 psycopg2 的 cursor_factory 写法。"""

    def __init__(self, raw, flavor: str):
        self.raw = raw
        self.flavor = flavor
        # 各服务为了省连接，会在模块级复用一个连接；FastAPI 的同步依赖跑在线程池，
        # PyMySQL/psycopg2 的连接都不允许跨线程并发。用 RLock 串行化同一连接上的
        # 游标生命周期，避免 “Packet sequence number wrong” / “another command is already in progress”。
        self.lock = threading.RLock()

    @property
    def closed(self) -> int:
        if self.flavor == MYSQL:
            return 0 if getattr(self.raw, "open", False) else 1
        return int(getattr(self.raw, "closed", 0))

    def cursor(self, *args, **kwargs):
        # 先拿锁再创建游标，游标 close 时释放；直接 with conn.cursor() 的调用也安全。
        self.lock.acquire()
        try:
            if self.flavor == MYSQL:
                # 不传 cursor_factory 时保持元组游标（兼容 SELECT COUNT(*) 的旧写法）；
                # 传 psycopg2 的 RealDictCursor 时换成 DictCursor。
                factory = kwargs.get("cursor_factory")
                raw = self.raw.cursor(DictCursor if factory is not None else Cursor)
            else:
                factory = kwargs.get("cursor_factory")
                if factory is not None:
                    raw = self.raw.cursor(cursor_factory=factory)
                else:
                    raw = self.raw.cursor()
            return CompatCursor(raw, self.flavor, self.lock)
        except Exception:
            self.lock.release()
            raise

    def commit(self):
        self.raw.commit()

    def rollback(self):
        self.raw.rollback()

    def close(self):
        self.raw.close()


def _is_conn_error(exc: BaseException) -> bool:
    """连接类错误才值得重建连接；SQL 写错（ProgrammingError）不该触发重连。"""
    if psycopg2 is not None and isinstance(
            exc, (psycopg2.OperationalError, psycopg2.InterfaceError)):
        return True
    if pymysql is not None and isinstance(exc, (pymysql.err.OperationalError, pymysql.err.InterfaceError)):
        return True
    return False


def _breaker_gate(service: str) -> None:
    """熔断窗口内直接失败，避免 N 个服务同频重试把代理和库一起打崩。"""
    now = time.time()
    with _BREAKER_LOCK:
        state = _BREAKER.get(service)
    if not state:
        return
    remain = state["until"] - now
    if remain <= 0:
        return
    msg = (f"{service}: 数据库连接连续失败 {state['fails']} 次，"
           f"{remain:.0f} 秒内快速失败（上次：{state['last']}）")
    if psycopg2 is not None:
        raise psycopg2.OperationalError(msg)
    raise RuntimeError(msg)


def _breaker_ok(service: str) -> None:
    with _BREAKER_LOCK:
        _BREAKER.pop(service, None)


def _breaker_fail(service: str, exc: BaseException) -> None:
    with _BREAKER_LOCK:
        state = _BREAKER.get(service) or {"fails": 0, "until": 0.0, "last": ""}
        state["fails"] += 1
        wait = min(2.0 ** state["fails"], _BREAKER_MAX_WAIT)
        wait *= 0.8 + random.random() * 0.4          # ±20% 抖动，避免多服务锁步
        state["until"] = time.time() + wait
        state["last"] = f"{type(exc).__name__}: {exc}"[:200]
        _BREAKER[service] = state
        fails = state["fails"]
    _LOG.warning("%s: 数据库连接失败（第 %d 次），%.0f 秒内不再重试：%s",
                 service, fails, wait, state["last"])


def _invalidate(conn: "CompatConnection", reason: BaseException) -> None:
    """连接已坏：主动关掉，让上层 pg_conn() 下次重建。"""
    try:
        conn.raw.close()
    except Exception:                                  # noqa: BLE001 - 关不掉也要继续抛原异常
        pass
    _LOG.warning("数据库连接已作废（%s），下次调用将重建", type(reason).__name__)


def connect(service: str = "ruilog", pg_dsn: Optional[str] = None, *, ensure_schema: bool = True) -> CompatConnection:
    """建立连接。MySQL 首次连接会幂等执行全量 schema。"""
    if is_mysql():
        if pymysql is None:
            raise RuntimeError("DB_DIALECT=mysql 但未安装 PyMySQL，请 pip install PyMySQL")
        cfg = _mysql_config(service)
        conn = pymysql.connect(
            host=cfg["host"], port=cfg["port"], user=cfg["user"],
            password=cfg["password"], database=cfg["database"],
            charset=cfg["charset"], cursorclass=Cursor,
            autocommit=True, connect_timeout=5, read_timeout=60, write_timeout=60,
            ssl=cfg.get("ssl"),
        )
        wrapped = CompatConnection(conn, MYSQL)
        if ensure_schema:
            _ensure_mysql_schema(wrapped)
        return wrapped

    if psycopg2 is None:
        raise RuntimeError("当前是 PostgreSQL 方言但未安装 psycopg2")
    _breaker_gate(service)
    # 用关键字参数注入，不拼 DSN 字符串：URI 与 key=value 两种写法都不会被破坏，
    # 也不会和 DSN 里已有的 application_name 冲突（关键字优先）。
    kwargs = {
        "connect_timeout": int(CONNECT_TIMEOUT),
        "application_name": f"ruilog-{service}",
        **KEEPALIVE_KWARGS,
    }
    started = time.time()
    try:
        raw = psycopg2.connect(pg_dsn or _pg_dsn(service), **kwargs)
    except Exception as exc:                           # noqa: BLE001 - 统一记熔断后抛出
        _breaker_fail(service, exc)
        raise
    _breaker_ok(service)
    elapsed_ms = int((time.time() - started) * 1000)
    if service not in _CONNECTED_ONCE:
        _CONNECTED_ONCE.add(service)
        _LOG.info("%s: 数据库连接建立（%d ms）", service, elapsed_ms)
    elif elapsed_ms >= 1000:
        _LOG.info("%s: 数据库重连完成（%d ms）", service, elapsed_ms)
    raw.autocommit = True
    return CompatConnection(raw, POSTGRES)


def _split_sql(text: str) -> List[str]:
    """按行尾分号切 DDL；schema 中没有存储过程/触发器。"""
    lines: List[str] = []
    for line in text.splitlines():
        stripped = line.strip()
        if stripped.startswith("--") or not stripped:
            continue
        lines.append(line)
    body = "\n".join(lines)
    stmts = [s.strip() for s in re.split(r";\s*(?:\n|$)", body) if s.strip()]
    return stmts


def _ensure_mysql_schema(conn: CompatConnection) -> None:
    global _schema_ready
    if _schema_ready:
        return
    with _schema_lock:
        if _schema_ready:
            return
        if not os.path.exists(_SCHEMA_PATH):
            raise RuntimeError(f"MySQL schema 文件不存在：{_SCHEMA_PATH}")
        with open(_SCHEMA_PATH, "r", encoding="utf-8") as fh:
            schema = fh.read()
        # 直接使用驱动原生游标，schema 不能走业务 SQL 的方言改写
        with conn.raw.cursor() as cur:
            locked = False
            try:
                cur.execute("SELECT GET_LOCK(%s, 30)", (_SCHEMA_LOCK,))
                row = cur.fetchone()
                locked = bool(list(row.values())[0]) if isinstance(row, dict) else bool(row[0])
            except Exception:
                locked = False  # 某些代理/只读实例不提供 GET_LOCK，退化为直接执行
            try:
                for stmt in _split_sql(schema):
                    cur.execute(stmt)
            finally:
                if locked:
                    try:
                        cur.execute("SELECT RELEASE_LOCK(%s)", (_SCHEMA_LOCK,))
                    except Exception:
                        pass
        _schema_ready = True


def _translate_upsert(sql: str) -> str:
    """把 PG 的 ON CONFLICT 改成 MySQL 5.7 的 INSERT IGNORE / ON DUPLICATE KEY UPDATE。"""
    s = sql
    # DO NOTHING：去掉冲突子句，改成 INSERT IGNORE
    new = re.sub(
        r"\s+ON\s+CONFLICT(?:\s*\([^)]*\))?\s+DO\s+NOTHING",
        "", s, flags=re.IGNORECASE,
    )
    if new != s:
        s = re.sub(r"^\s*INSERT\s+INTO", "INSERT IGNORE INTO", new, count=1, flags=re.IGNORECASE)

    # DO UPDATE
    m = re.search(
        r"\s+ON\s+CONFLICT\s*\([^)]*\)\s+DO\s+UPDATE\s+SET\s+(.*)$",
        s, flags=re.IGNORECASE | re.DOTALL,
    )
    if not m:
        return s
    body = m.group(1)
    body = re.sub(r"EXCLUDED\.(\w+)", r"VALUES(\1)", body, flags=re.IGNORECASE)
    # MySQL 的 ON DUPLICATE KEY UPDATE 里当前表列不要带表名（如 log_collectors.key_hash）
    table_match = re.search(r"INSERT(?:\s+IGNORE)?\s+INTO\s+(\w+)", s, flags=re.IGNORECASE)
    if table_match:
        table = table_match.group(1)
        body = re.sub(rf"\b{re.escape(table)}\.(\w+)", r"\1", body, flags=re.IGNORECASE)
    return s[:m.start()] + " ON DUPLICATE KEY UPDATE " + body


def _expand_any(sql: str, params: Sequence[Any]) -> Tuple[str, Sequence[Any]]:
    """把 ``x = ANY(%s)`` 展开为 ``x IN (%s,%s...)``；只处理当前代码里的等值写法。"""
    if not isinstance(params, (list, tuple)):
        return sql, params
    pattern = re.compile(r"=\s*ANY\(\s*%s(?:::[\w\[\] ]+)?\s*\)", re.IGNORECASE)
    matches = list(pattern.finditer(sql))
    if not matches:
        return sql, params
    new_sql = sql
    new_params: List[Any] = list(params)
    for m in reversed(matches):
        idx = sql[: m.start()].count("%s")
        if idx >= len(params):
            continue
        value = params[idx]
        if not isinstance(value, (list, tuple, set)):
            continue
        values = list(value)
        placeholders = ",".join(["%s"] * len(values)) if values else "NULL"
        new_sql = new_sql[: m.start()] + (" IN (" + placeholders + ")") + new_sql[m.end():]
        new_params[idx: idx + 1] = values
    return new_sql, tuple(new_params)


_RESERVED_IDENT = re.compile(r"\b(key|match|value|action)\b", re.IGNORECASE)


def _quote_reserved_identifiers(sql: str) -> str:
    """MySQL 5.7 下给保留字列名加反引号：roles.key / log_pipelines.match 等。

    只在字符串字面量外部替换，避免误改 'key' 这类值；ON DUPLICATE KEY 等短语先保护。
    """
    protected = {
        "ON DUPLICATE KEY UPDATE": "\x00PHRASE0\x00",
        "PRIMARY KEY": "\x00PHRASE1\x00",
        "FOREIGN KEY": "\x00PHRASE2\x00",
        "NO ACTION": "\x00PHRASE3\x00",
    }
    for phrase, marker in protected.items():
        sql = re.sub(phrase, marker, sql, flags=re.IGNORECASE)
    out = []
    i = 0
    n = len(sql)
    while i < n:
        ch = sql[i]
        if ch == "'":
            j = i + 1
            while j < n:
                if sql[j] == "\\":
                    j += 2
                    continue
                if sql[j] == "'":
                    if j + 1 < n and sql[j + 1] == "'":
                        j += 2
                        continue
                    j += 1
                    break
                j += 1
            out.append(sql[i:j]); i = j; continue
        if ch == "`":
            j = sql.find("`", i + 1)
            j = n if j == -1 else j + 1
            out.append(sql[i:j]); i = j; continue
        m = _RESERVED_IDENT.match(sql, i)
        if m and (i == 0 or not (sql[i - 1].isalnum() or sql[i - 1] == "_")):
            out.append("`" + m.group(0) + "`")
            i = m.end(); continue
        out.append(ch); i += 1
    text = "".join(out)
    for phrase, marker in protected.items():
        text = text.replace(marker, phrase)
    return text


def adapt_sql(sql: str, params: Sequence[Any] = ()) -> Tuple[str, Sequence[Any]]:
    """MySQL 方言最小改写；PG 原样返回。"""
    if not is_mysql():
        return sql, params
    s = sql
    s, params = _expand_any(s, params)
    s = re.sub(r"\bILIKE\b", "LIKE", s, flags=re.IGNORECASE)
    # JSONB 包含查询：tenant_allow @> %s::jsonb -> JSON_CONTAINS(tenant_allow, %s)
    s = re.sub(r"(\w+)\s+@>\s+%s(?:::jsonb)?", r"JSON_CONTAINS(\1, %s)", s, flags=re.IGNORECASE)
    # 参数上的 PostgreSQL 类型转换；MySQL 由驱动按列类型转换
    s = re.sub(
        r"::(?:jsonb|json|int|integer|bigint|smallint|text|date|"
        r"timestamp(?:\s+with\s+time\s+zone)?|float|double\s+precision|numeric|boolean|bool)(?:\[\])?",
        "", s, flags=re.IGNORECASE,
    )
    # interval '7 day' -> INTERVAL 7 day
    s = re.sub(r"interval\s+'(\d+)\s+(\w+)'", r"INTERVAL \1 \2", s, flags=re.IGNORECASE)
    s = _translate_upsert(s)
    s = _quote_reserved_identifiers(s)
    return s, params


BOOLEAN_FIELDS = frozenset({"enabled", "is_default", "is_builtin"})


def _decode_value(key: str, value: Any) -> Any:
    if key in BOOLEAN_FIELDS and isinstance(value, int) and not isinstance(value, bool):
        # MySQL 的 TINYINT(1) 返回 0/1，前端 el-switch 按布尔值渲染；
        # 不转换会出现“接口返回 1、开关仍显示关闭、启用后刷新又变回关闭”。
        return bool(value)
    if value is None or not isinstance(value, str):
        return value
    if key in JSON_FIELDS:
        try:
            return json.loads(value)
        except (TypeError, ValueError):
            return value
    return value


def _decode_row(row: Dict[str, Any]) -> Dict[str, Any]:
    return {k: _decode_value(k, v) for k, v in dict(row).items()}


def _dict_cursor(conn: CompatConnection):
    if conn.flavor == MYSQL:
        return conn.raw.cursor(DictCursor)
    return conn.raw.cursor(cursor_factory=psycopg2.extras.RealDictCursor)


def _fetch_all(cur) -> List[Dict[str, Any]]:
    rows = cur.fetchall() or []
    return [_decode_row(dict(r)) for r in rows]


def _returning_parts(sql: str):
    m = re.search(r"\s+RETURNING\s+([^;]+)\s*$", sql, flags=re.IGNORECASE | re.DOTALL)
    if not m:
        return None, None
    return sql[: m.start()].rstrip(), m.group(1).strip()


def _returning_select(cols: str) -> str:
    """RETURNING 列在回查时必须做保留字引用，否则 match 之类会撞 MySQL 语法。"""
    if cols.strip() == "*":
        return "*"
    return ", ".join(_quote_reserved_identifiers(part.strip()) for part in cols.split(","))


def _table_of(sql: str) -> Optional[str]:
    for pattern in (
        r"INSERT(?:\s+IGNORE)?\s+INTO\s+([`\"]?\w+[`\"]?)",
        r"UPDATE\s+([`\"]?\w+[`\"]?)",
        r"DELETE\s+FROM\s+([`\"]?\w+[`\"]?)",
    ):
        m = re.search(pattern, sql, flags=re.IGNORECASE)
        if m:
            return m.group(1).strip("`\"")
    return None


def _where_clause(sql: str) -> Optional[str]:
    m = re.search(r"\bWHERE\b(.+)$", sql, flags=re.IGNORECASE | re.DOTALL)
    return m.group(1).strip() if m else None


def _query_with_returning(conn: CompatConnection, sql: str, params: Sequence[Any]) -> List[Dict[str, Any]]:
    base, cols = _returning_parts(sql)
    if base is None:
        raise ValueError("内部错误：没有 RETURNING 子句")
    table = _table_of(base)
    if not table:
        raise ValueError(f"无法解析 RETURNING 目标表：{base[:80]}")
    stmt, new_params = adapt_sql(base, params)
    head = base.lstrip().split(None, 1)[0].upper()

    if head in ("INSERT", "REPLACE"):
        with _dict_cursor(conn) as cur:
            cur.execute(stmt, new_params)
            new_id = getattr(cur, "lastrowid", 0) or 0
        with _dict_cursor(conn) as cur:
            if new_id:
                cur.execute(f"SELECT {_returning_select(cols)} FROM {table} WHERE id=%s", (new_id,))
                return _fetch_all(cur)
            # INSERT ... SELECT / ON DUPLICATE KEY UPDATE 在 MySQL 下可能不返回
            # lastrowid（0）。此时按 INSERT 列清单的第一个业务键回查；目前用于
            # log_pipelines(code, ...) 这类「先查解析器再插入」的 upsert。
            m = re.search(r"INSERT(?:\s+IGNORE)?\s+INTO\s+[`\"]?\w+[`\"]?\s*\(([^)]+)\)",
                          base, flags=re.IGNORECASE)
            if m and params:
                key_col = m.group(1).split(",")[0].strip().strip("`\"")
                key_val = new_params[0] if new_params else params[0]
                cur.execute(
                    f"SELECT {_returning_select(cols)} FROM {table} WHERE `{key_col}`=%s LIMIT 1",
                    (key_val,),
                )
                return _fetch_all(cur)
            return []

    if head == "UPDATE":
        where = _where_clause(base)
        if not where:
            return []
        n_where = where.count("%s")
        where_params = tuple(new_params[-n_where:]) if n_where else ()
        with _dict_cursor(conn) as cur:
            cur.execute(stmt, new_params)
        with _dict_cursor(conn) as cur:
            cur.execute(f"SELECT {_returning_select(cols)} FROM {table} WHERE {where}", where_params)
            return _fetch_all(cur)

    if head == "DELETE":
        where = _where_clause(base)
        if not where:
            return []
        n_where = where.count("%s")
        where_params = tuple(new_params[-n_where:]) if n_where else ()
        with _dict_cursor(conn) as cur:
            cur.execute(f"SELECT {_returning_select(cols)} FROM {table} WHERE {where}", where_params)
            rows = _fetch_all(cur)
        if rows:
            with _dict_cursor(conn) as cur:
                cur.execute(stmt, new_params)
        return rows

    raise ValueError(f"不支持的 RETURNING 语句类型：{head}")


def query(sql: str, params: Sequence[Any] = (), *, service: str = "ruilog",
          pg_dsn: Optional[str] = None, conn: Optional[CompatConnection] = None) -> List[Dict[str, Any]]:
    """查询并返回 dict 列表；MySQL 下自动处理 RETURNING。"""
    own = conn is None
    conn = conn or connect(service, pg_dsn)
    try:
        with conn.lock:
            if is_mysql() and re.search(r"\s+RETURNING\s+", sql, flags=re.IGNORECASE):
                return _query_with_returning(conn, sql, params)
            stmt, new_params = adapt_sql(sql, params)
            with _dict_cursor(conn) as cur:
                cur.execute(stmt, new_params)
                return _fetch_all(cur)
    except Exception as exc:                           # noqa: BLE001 - 分类后原样抛出
        if _is_conn_error(exc):
            _invalidate(conn, exc)
        raise
    finally:
        if own:
            conn.close()


def execute(sql: str, params: Sequence[Any] = (), *, service: str = "ruilog",
            pg_dsn: Optional[str] = None, conn: Optional[CompatConnection] = None) -> None:
    """执行写入/DDL。MySQL 的 CREATE TABLE 交给全量 schema，避免执行 PG DDL。"""
    own = conn is None
    conn = conn or connect(service, pg_dsn)
    try:
        with conn.lock:
            if is_mysql() and re.match(r"\s*(?:CREATE|ALTER|DROP|TRUNCATE|DO)\b", sql, flags=re.IGNORECASE):
                # MySQL 全量 schema 已包含所有表、列、索引；PG 的兼容 ALTER/DO/CTE 不再执行
                return
            if is_mysql() and re.search(r"\s+RETURNING\s+", sql, flags=re.IGNORECASE):
                _query_with_returning(conn, sql, params)
                return
            stmt, new_params = adapt_sql(sql, params)
            with conn.cursor() as cur:
                cur.execute(stmt, new_params)
    except Exception as exc:                           # noqa: BLE001 - 分类后原样抛出
        if _is_conn_error(exc):
            _invalidate(conn, exc)
        raise
    finally:
        if own:
            conn.close()


def scalar(sql: str, params: Sequence[Any] = (), *, service: str = "ruilog",
           pg_dsn: Optional[str] = None, conn: Optional[CompatConnection] = None):
    rows = query(sql, params, service=service, pg_dsn=pg_dsn, conn=conn)
    return list(rows[0].values())[0] if rows else None


def is_unique_violation(exc: Exception) -> bool:
    """PG 与 MySQL 的唯一键冲突判定。"""
    if psycopg2 is not None and isinstance(exc, psycopg2.errors.UniqueViolation):
        return True
    if pymysql is not None and isinstance(exc, pymysql.err.IntegrityError):
        args = getattr(exc, "args", ())
        return bool(args) and int(args[0]) == 1062
    return False


def json_param(value: Any):
    """PG 返回 psycopg2 Json；MySQL 返回 JSON 字符串。"""
    if is_mysql():
        if isinstance(value, str):
            # 调用方已经 json.dumps 过的，不要二次编码
            try:
                json.loads(value)
                return value
            except ValueError:
                return json.dumps(value, ensure_ascii=False)
        return json.dumps(value, ensure_ascii=False)
    if psycopg2 is None:
        return json.dumps(value, ensure_ascii=False)
    return psycopg2.extras.Json(value)
