"""连接层单元测试：超时可配、DSN 关键字注入、熔断、错误分类、坏连接作废。

全部用假 psycopg2 连接，不连任何数据库。
"""
from __future__ import annotations

import sys
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import ruilog_db as db  # noqa: E402

DSN = "host=10.0.0.1 port=36543 dbname=ruilog user=test1"


class FakeRaw:
    def __init__(self):
        self.autocommit = False
        self.closed = 0
        self.close_called = False

    def close(self):
        self.closed = 1
        self.close_called = True


@pytest.fixture(autouse=True)
def clean_state():
    db._BREAKER.clear()
    db._CONNECTED_ONCE.clear()
    yield
    db._BREAKER.clear()
    db._CONNECTED_ONCE.clear()


@pytest.fixture
def captured(monkeypatch):
    calls = []

    def fake_connect(dsn, **kwargs):
        calls.append({"dsn": dsn, "kwargs": kwargs})
        return FakeRaw()

    monkeypatch.setattr(db.psycopg2, "connect", fake_connect)
    return calls


def test_connect_timeout_default_and_override(monkeypatch, captured):
    monkeypatch.setattr(db, "CONNECT_TIMEOUT", 5.0)
    db.connect("system-service", DSN)
    assert captured[-1]["kwargs"]["connect_timeout"] == 5

    monkeypatch.setattr(db, "CONNECT_TIMEOUT", 15.0)
    db.connect("system-service", DSN)
    assert captured[-1]["kwargs"]["connect_timeout"] == 15


def test_application_name_and_keepalive_injected(captured):
    db.connect("search-service", DSN)
    kwargs = captured[-1]["kwargs"]
    assert kwargs["application_name"] == "ruilog-search-service"
    assert kwargs["keepalives"] == 1
    assert kwargs["keepalives_idle"] == 30
    assert kwargs["keepalives_count"] == 3
    # 超时/应用名/keyword 都不能污染原 DSN 字符串
    assert captured[-1]["dsn"] == DSN


def test_breaker_fast_fails_without_retrying(monkeypatch):
    attempts = []

    def boom(dsn, **kwargs):
        attempts.append(kwargs)
        raise db.psycopg2.OperationalError("timeout expired")

    monkeypatch.setattr(db.psycopg2, "connect", boom)
    with pytest.raises(db.psycopg2.OperationalError):
        db.connect("system-service", DSN)
    assert len(attempts) == 1

    with pytest.raises(db.psycopg2.OperationalError) as exc:
        db.connect("system-service", DSN)
    assert "快速失败" in str(exc.value)
    assert len(attempts) == 1, "熔断窗口内不该再去连代理/数据库"


def test_breaker_recovers_on_success(captured):
    db._BREAKER["system-service"] = {"fails": 2, "until": 0.0, "last": "old"}
    db.connect("system-service", DSN)
    assert "system-service" not in db._BREAKER


def test_error_classification():
    assert db._is_conn_error(db.psycopg2.OperationalError("x")) is True
    assert db._is_conn_error(db.psycopg2.InterfaceError("x")) is True
    assert db._is_conn_error(db.psycopg2.ProgrammingError("syntax error")) is False


def _conn_with(raising):
    raw = FakeRaw()

    class Cur:
        def __enter__(self):
            return self

        def __exit__(self, *a):
            return False

        def execute(self, *a, **kw):
            raise raising

        def fetchall(self):
            return []

    raw.cursor = lambda *a, **kw: Cur()
    return raw, db.CompatConnection(raw, db.POSTGRES)


def test_query_invalidates_connection_on_conn_error():
    raw, conn = _conn_with(db.psycopg2.OperationalError("server closed the connection unexpectedly"))
    with pytest.raises(db.psycopg2.OperationalError):
        db.query("select 1", conn=conn)
    assert raw.close_called is True, "连接类错误必须作废，否则下次还会拿坏连接去用"


def test_query_keeps_connection_on_sql_error():
    raw, conn = _conn_with(db.psycopg2.ProgrammingError('column "nope" does not exist'))
    with pytest.raises(db.psycopg2.ProgrammingError):
        db.query("select nope", conn=conn)
    assert raw.close_called is False, "SQL 写错不该作废连接，否则会无限重连"
