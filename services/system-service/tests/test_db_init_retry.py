"""D10：启动期 init_db 一次性失败会把 /health 永久钉在 degraded。

契约：
- 首次失败后按退避重试，成功则清空 INIT_DB_ERROR（不能把瞬时失败记死）；
- 全部失败时保留最后一次原因，服务仍可启动；
- /health 与 /monitor/health 触发限频自愈（后台线程、60s 一次、单飞），
  不在探活请求里阻塞。
"""
import threading
import time

import psycopg2

from app import db


# --------------------------------------------------------------------------
# init_db 重试
# --------------------------------------------------------------------------
def test_retry_clears_error_after_transient_failure(monkeypatch):
    """前两次 DNS 解析失败，第三次成功 → 标记清空，返回 True。"""
    attempts = {"n": 0}
    real_once = db._init_db_once

    def flaky_once():
        attempts["n"] += 1
        if attempts["n"] < 3:
            db.INIT_DB_ERROR = (
                'OperationalError: could not translate host name "postgres" to address: '
                "Temporary failure in name resolution"
            )
            return False
        return real_once()

    monkeypatch.setattr(db, "_init_db_once", flaky_once)
    monkeypatch.setattr(db, "pg_exec", lambda sql, params=(): None)
    monkeypatch.setattr(db, "pg_query", lambda sql, params=(): [])
    monkeypatch.setattr(db, "pg_scalar", lambda sql, params=(): 1)
    monkeypatch.setattr(db, "INIT_DB_ERROR", "stale error")

    assert db.init_db(retry_delays=(0, 0)) is True
    assert attempts["n"] == 3
    assert db.INIT_DB_ERROR is None


def test_default_startup_path_retries_with_backoff(monkeypatch):
    """启动路径用默认参数：失败后必须按 1s/2s 退避重试，而不是一次就放弃。"""
    import types

    sleeps = []
    monkeypatch.setattr(db, "time", types.SimpleNamespace(
        sleep=lambda d: sleeps.append(d), monotonic=time.monotonic))
    n = {"c": 0}

    def flaky_once():
        n["c"] += 1
        if n["c"] < 3:
            db.INIT_DB_ERROR = 'OperationalError: could not translate host name "postgres"'
            return False
        db.INIT_DB_ERROR = None
        return True

    monkeypatch.setattr(db, "_init_db_once", flaky_once)
    assert db.init_db() is True
    assert sleeps == [1.0, 2.0]
    assert n["c"] == 3


def test_all_attempts_fail_keeps_last_reason(monkeypatch):
    """持续失败 → 跑满 1+len(delays) 次，保留原因，返回 False，且不抛异常。"""
    calls = []

    def boom(sql, params=()):
        calls.append(sql)
        raise psycopg2.OperationalError(
            'could not translate host name "postgres" to address: '
            "Temporary failure in name resolution"
        )

    monkeypatch.setattr(db, "pg_exec", boom)
    monkeypatch.setattr(db, "INIT_DB_ERROR", None)

    assert db.init_db(retry_delays=(0, 0)) is False
    assert "could not translate host name" in db.INIT_DB_ERROR
    assert len(calls) == 3  # 首次 + 2 次重试


def test_single_attempt_mode_does_not_sleep(monkeypatch):
    """运行期自愈用 retry_delays=()：只跑一次，不在请求线程里等待。"""
    attempts = {"n": 0}

    def boom_once(sql, params=()):
        attempts["n"] += 1
        raise psycopg2.OperationalError("connection refused")

    monkeypatch.setattr(db, "pg_exec", boom_once)
    started = time.monotonic()
    assert db.init_db(retry_delays=()) is False
    assert attempts["n"] == 1
    assert time.monotonic() - started < 1.0


def test_success_wipes_stale_error(monkeypatch):
    """上一次失败留下的标记，在下一次成功初始化后必须被清掉。"""
    monkeypatch.setattr(db, "INIT_DB_ERROR", "OperationalError: old failure")
    monkeypatch.setattr(db, "pg_exec", lambda sql, params=(): None)
    monkeypatch.setattr(db, "pg_query", lambda sql, params=(): [])
    monkeypatch.setattr(db, "pg_scalar", lambda sql, params=(): 1)

    assert db.init_db(retry_delays=()) is True
    assert db.INIT_DB_ERROR is None


# --------------------------------------------------------------------------
# 运行期自愈
# --------------------------------------------------------------------------
def _wait_until(predicate, timeout=1.0):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if predicate():
            return True
        time.sleep(0.01)
    return predicate()


def test_ensure_db_ready_noop_when_healthy(monkeypatch):
    monkeypatch.setattr(db, "INIT_DB_ERROR", None)
    called = []
    monkeypatch.setattr(db, "init_db", lambda retry_delays=(1, 2, 4): called.append(1))

    assert db.ensure_db_ready() is True
    assert called == []


def test_ensure_db_ready_runs_async_and_rate_limits(monkeypatch):
    """失败时后台重试一次；60s 内再次调用不重复触发。"""
    calls = []

    def slow_fail(retry_delays=(1, 2, 4)):
        calls.append(time.monotonic())
        time.sleep(0.2)  # 模拟 DNS/连接耗时，验证调用方不被阻塞
        db.INIT_DB_ERROR = "OperationalError: still failing"
        return False

    monkeypatch.setattr(db, "init_db", slow_fail)
    monkeypatch.setattr(db, "INIT_DB_ERROR", "OperationalError: boot failure")
    monkeypatch.setattr(db, "_reinit_at", 0.0)
    monkeypatch.setattr(db, "_reinit_lock", threading.Lock())

    started = time.monotonic()
    assert db.ensure_db_ready() is False
    assert time.monotonic() - started < 0.1  # 未阻塞探活
    assert _wait_until(lambda: len(calls) == 1)

    # 冷却期内：不发起第二次
    assert db.ensure_db_ready() is False
    time.sleep(0.05)
    assert len(calls) == 1

    # 冷却期满（且后台线程已释放单飞锁）：可以再试一次
    assert _wait_until(lambda: not db._reinit_lock.locked(), timeout=1.0)
    monkeypatch.setattr(db, "_reinit_at", time.monotonic() - 120)
    assert db.ensure_db_ready() is False
    assert _wait_until(lambda: len(calls) == 2)


def test_ensure_db_ready_reports_recovered(monkeypatch):
    """后台重试成功后，后续探活立即返回正常（不再 red）。"""
    def recover(retry_delays=(1, 2, 4)):
        db.INIT_DB_ERROR = None
        return True

    monkeypatch.setattr(db, "init_db", recover)
    monkeypatch.setattr(db, "INIT_DB_ERROR", "OperationalError: boot failure")
    monkeypatch.setattr(db, "_reinit_at", 0.0)
    monkeypatch.setattr(db, "_reinit_lock", threading.Lock())

    db.ensure_db_ready()
    assert _wait_until(lambda: db.INIT_DB_ERROR is None)
    assert db.ensure_db_ready() is True


# --------------------------------------------------------------------------
# 探活入口接线：/health 与 /monitor/health 都要触发自愈
# --------------------------------------------------------------------------
def test_health_endpoint_triggers_selfheal_and_reports_ok(monkeypatch):
    from app import main

    ensured = []
    monkeypatch.setattr(db, "ensure_db_ready", lambda: ensured.append(1) or True)
    monkeypatch.setattr(db, "INIT_DB_ERROR", None)

    body = main.health()
    assert ensured == [1]
    assert body == {"status": "ok", "service": "system-service", "dbInit": "ok"}


def test_health_endpoint_still_reports_degraded_with_reason(monkeypatch):
    from app import main

    monkeypatch.setattr(db, "ensure_db_ready", lambda: False)
    monkeypatch.setattr(
        db, "INIT_DB_ERROR",
        'OperationalError: could not translate host name "postgres" to address: '
        "Temporary failure in name resolution",
    )

    body = main.health()
    assert body["status"] == "degraded"
    assert "could not translate host name" in body["dbInit"]


def test_monitor_health_triggers_selfheal(monkeypatch):
    from app import monitor

    ensured = []
    monkeypatch.setattr(db, "ensure_db_ready", lambda: ensured.append(1) or True)
    monkeypatch.setattr(monitor, "collect_health", lambda: {"overall": "ok", "items": []})

    body = monitor.monitor_health({})
    assert ensured == [1]
    assert body["overall"] == "ok"
