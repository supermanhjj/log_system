"""双方言数据库层的纯单元测试（不连数据库）。"""
import json
import os
import sys
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import ruilog_db as db


@pytest.fixture
def mysql_env(monkeypatch):
    monkeypatch.setenv("DB_DIALECT", "mysql")
    return db


def test_dialect_default_and_mysql(monkeypatch):
    monkeypatch.delenv("DB_DIALECT", raising=False)
    for key in ("MYSQL_HOST", "MYSQL_DSN", "POLARDB_MYSQL_HOST", "POLARDB_MYSQL_DSN"):
        monkeypatch.delenv(key, raising=False)
    assert db.dialect() == db.POSTGRES
    monkeypatch.setenv("MYSQL_HOST", "127.0.0.1")
    assert db.dialect() == db.MYSQL


def test_on_conflict_to_duplicate_key(mysql_env):
    sql, _ = db.adapt_sql(
        "INSERT INTO tenants (code,name) VALUES (%s,%s) "
        "ON CONFLICT (code) DO UPDATE SET name=EXCLUDED.name"
    )
    assert "ON DUPLICATE KEY UPDATE" in sql
    assert "VALUES(name)" in sql
    assert "ON CONFLICT" not in sql


def test_on_conflict_do_nothing_to_insert_ignore(mysql_env):
    sql, _ = db.adapt_sql(
        "INSERT INTO log_parsers (code,name) VALUES (%s,%s) ON CONFLICT (code) DO NOTHING"
    )
    assert sql.startswith("INSERT IGNORE INTO log_parsers")
    assert "ON CONFLICT" not in sql


def test_jsonb_cast_and_contains(mysql_env):
    sql, _ = db.adapt_sql(
        "SELECT code FROM log_collectors WHERE tenant_allow @> %s::jsonb",
        (json.dumps(["i6000"]),),
    )
    assert "JSON_CONTAINS(tenant_allow, %s)" in sql
    assert "::jsonb" not in sql


def test_any_expands_to_in(mysql_env):
    sql, params = db.adapt_sql(
        "DELETE FROM tenant_quotas WHERE tenant_code = ANY(%s)", (["a", "b"],)
    )
    assert "IN (%s,%s)" in sql
    assert params == ("a", "b")


def test_reserved_key_quoted_outside_strings(mysql_env):
    sql, _ = db.adapt_sql("SELECT `key`, 'key' AS v, key FROM roles WHERE key=%s", ("admin",))
    assert "`key`" in sql
    assert "'key'" in sql
    assert sql.count("`key`") >= 3


def test_upsert_case_keeps_semantics(mysql_env):
    sql, _ = db.adapt_sql(
        """INSERT INTO log_collectors (code,name,key_hash) VALUES (%s,%s,%s)
           ON CONFLICT (code) DO UPDATE SET
             key_hash=CASE WHEN EXCLUDED.key_hash='' THEN log_collectors.key_hash
                           ELSE EXCLUDED.key_hash END"""
    )
    assert "ON DUPLICATE KEY UPDATE" in sql
    assert "CASE WHEN VALUES(key_hash)=''" in sql
    assert "log_collectors.key_hash" not in sql


def test_returning_parts():
    base, cols = db._returning_parts("UPDATE t SET a=%s WHERE id=%s RETURNING *")
    assert cols == "*"
    assert base.endswith("WHERE id=%s")


def test_returning_select_quotes_reserved_columns():
    assert db._returning_select("id, match, name") == "id, `match`, name"
    assert db._returning_select("*") == "*"


def test_decode_json_fields():
    row = db._decode_row({"options": '["Asia/Shanghai","UTC"]', "name": "x", "detail": "not-json"})
    assert row["options"] == ["Asia/Shanghai", "UTC"]
    assert row["detail"] == "not-json"


def test_decode_mysql_boolean_fields():
    row = db._decode_row({"enabled": 1, "is_default": 0, "is_builtin": 1, "name": "x"})
    assert row["enabled"] is True
    assert row["is_default"] is False
    assert row["is_builtin"] is True
    assert row["name"] == "x"


def test_schema_is_mysql57_compatible():
    schema = (Path(__file__).resolve().parents[1] / "ruilog_schema_mysql.sql").read_text()
    # 29 张：新增 platform_health_events（数据源静默自监测联动告警事件）
    assert schema.count("CREATE TABLE IF NOT EXISTS") == 29
    assert "platform_health_events" in schema
    # MySQL 5.7 的 TEXT/JSON 不能带默认值；JSONB 已落成 VARCHAR/LONGTEXT
    assert "JSONB NOT NULL" not in schema
    assert "TIMESTAMPTZ" not in schema
    assert "SERIAL PRIMARY KEY" not in schema


def test_shared_connection_serializes_concurrent_queries(mysql_env):
    """FastAPI 同步依赖跑在线程池里，模块级共享连接必须串行使用。

    复现现场：两个并发请求同时拿 authz 的全局连接，PyMySQL 报
    “Packet sequence number wrong”。共享连接内部加锁后，同一连接不允许两个
    游标同时执行。
    """

    class FakeCursor:
        def __init__(self, state):
            self.state = state

        def execute(self, sql, params=()):
            with self.state["guard"]:
                self.state["active"] += 1
                if self.state["active"] > 1:
                    raise RuntimeError("concurrent cursor on one connection")
                self.state["max_active"] = max(self.state["max_active"], self.state["active"])
            time.sleep(0.01)

        def fetchall(self):
            with self.state["guard"]:
                self.state["active"] -= 1
            return [{"n": 1}]

        def close(self):
            return None

        def __enter__(self):
            return self

        def __exit__(self, exc_type, exc, tb):
            return False

    class FakeRaw:
        open = True

        def __init__(self, state):
            self.state = state

        def cursor(self, *args, **kwargs):
            return FakeCursor(self.state)

    state = {"guard": threading.Lock(), "active": 0, "max_active": 0}
    conn = db.CompatConnection(FakeRaw(state), db.MYSQL)
    errors = []

    def worker():
        try:
            assert db.query("SELECT 1 AS n", conn=conn)[0]["n"] == 1
        except Exception as exc:  # noqa: BLE001
            errors.append(exc)

    with ThreadPoolExecutor(max_workers=8) as pool:
        list(pool.map(lambda _: worker(), range(24)))

    assert errors == []
    assert state["max_active"] == 1
