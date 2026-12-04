"""告警生命周期状态机：关闭幂等、关闭后新命中自动重开、维护中不被自动改写。"""
from datetime import datetime, timedelta, timezone

import pytest

from app import main

IDENT = {"username": "admin", "role_key": "platform_admin", "tenant_code": "i6000"}


BASE = datetime.fromtimestamp(1763900000, tz=timezone.utc)  # 与 now_ms 桩同一个时间点


def _ts(minutes_ago: int) -> datetime:
    return BASE - timedelta(minutes=minutes_ago)


def _rule(rule_id=7):
    return {"id": rule_id, "name": "磁盘写入失败", "level": "ERROR", "enabled": True,
            "tenant": "i6000", "window_minutes": 5, "threshold": 3}


def _event():
    return {"name": "磁盘写入失败", "level": "ERROR", "source": "i6000",
            "firstSeen": "2026-11-24 09:00:00", "firstSeenTs": 1763900000000,
            "lastSeen": "2026-11-24 09:05:00", "lastSeenTs": main.now_ms()}


# ---------------- 关闭幂等 ----------------

def test_bulk_close_skips_already_closed(monkeypatch):
    executed = []
    monkeypatch.setattr(main, "pg_query", lambda sql, params=(): [{"status": "已恢复"}])
    monkeypatch.setattr(main, "pg_exec", lambda sql, params=(): executed.append((sql, params)))
    out = main.close_events(main.CloseReq(ids=["rule:7"], handler="陈立", reason="误报"),
                            None, IDENT)
    assert out == {"ok": True, "closed": 0, "skipped": 1}
    assert executed == []


def test_bulk_close_writes_state_for_active_event(monkeypatch):
    executed = []
    monkeypatch.setattr(main, "pg_query", lambda sql, params=(): [{"status": "告警中"}])
    monkeypatch.setattr(main, "pg_exec", lambda sql, params=(): executed.append((sql, params)))
    out = main.close_events(main.CloseReq(ids=["rule:7"], handler="陈立", reason="已处理"),
                            None, IDENT)
    assert out == {"ok": True, "closed": 1, "skipped": 0}
    params = executed[0][1]
    assert params[:3] == ("i6000", "rule:7", "已恢复")
    assert params[3] == "陈立" and params[4] == "已处理"


def test_single_close_is_idempotent_and_keeps_first_handler(monkeypatch):
    executed = []
    monkeypatch.setattr(main, "pg_query", lambda sql, params=(): [{"status": "已恢复"}])
    monkeypatch.setattr(main, "pg_exec", lambda sql, params=(): executed.append((sql, params)))
    out = main.close_one("rule:7", {"handler": "周航", "reason": "再点一次"}, None, IDENT)
    assert out["status"] == "已恢复"
    assert executed == [], "重复关闭不得覆盖首个处理人与关闭时间"


# ---------------- 关闭后新命中 ----------------

def test_closed_event_reopens_only_when_new_hit_after_close(monkeypatch):
    reopened = []
    monkeypatch.setattr(main, "pg_exec", lambda sql, params=(): reopened.append(params))
    closed_at = _ts(10)
    assert main._closed_event_has_new_hit(
        {"status": "已恢复", "updated_at": closed_at}, {"lastSeenTs": main.now_ms()}) is True
    # 关闭时间之后没有新日志：保持已恢复
    assert main._closed_event_has_new_hit(
        {"status": "已恢复", "updated_at": _ts(1)},
        {"lastSeenTs": int((_ts(5)).timestamp() * 1000)}) is False


def test_closed_event_boundary_equal_timestamps_stay_closed(monkeypatch):
    same = _ts(3)
    assert main._closed_event_has_new_hit(
        {"status": "已恢复", "updated_at": same},
        {"lastSeenTs": int(same.timestamp() * 1000)}) is False


def test_maintain_status_is_not_auto_cleared(monkeypatch):
    assert main._closed_event_has_new_hit(
        {"status": "维护中", "updated_at": _ts(10)}, {"lastSeenTs": main.now_ms()}) is False


# ---------------- 事件列表装配 ----------------

def _build_env(monkeypatch, state_rows, new_hit_ts=None):
    main._EVAL_CACHE.clear()
    monkeypatch.setattr(main, "index_for", lambda tenant: "logs-i6000")
    monkeypatch.setattr(main, "source_aliases", lambda tenant: {})
    monkeypatch.setattr(main, "now_ms", lambda: 1763900000000)

    def query(sql, params=()):
        if "FROM platform_health_events" in sql:
            return []
        if "FROM alarm_rules" in sql:
            return [_rule()]
        return state_rows

    monkeypatch.setattr(main, "pg_query", query)
    ev = _event()
    if new_hit_ts:
        ev["lastSeenTs"] = new_hit_ts
    monkeypatch.setattr(main, "evaluate_rule", lambda rule, idx, now: dict(ev))
    written = []
    monkeypatch.setattr(main, "set_event_state",
                        lambda tenant, eid, status, handler=None, reason=None:
                        written.append((tenant, eid, status, handler, reason)))
    return written


def test_closed_event_with_new_hit_is_reopened_in_list(monkeypatch):
    written = _build_env(monkeypatch, [{"status": "已恢复", "handler": "陈立",
                                        "reason": "误报", "updated_at": _ts(10)}])
    events = main.build_events("i6000")
    assert events[0]["status"] == "告警中"
    assert events[0]["handler"] is None
    assert written == [("i6000", "rule:7", "告警中", None, None)]


def test_closed_event_without_new_hit_stays_closed(monkeypatch):
    written = _build_env(monkeypatch, [{"status": "已恢复", "handler": "陈立",
                                        "reason": "误报", "updated_at": _ts(1)}],
                         new_hit_ts=int(_ts(30).timestamp() * 1000))
    events = main.build_events("i6000")
    assert events[0]["status"] == "已恢复"
    assert events[0]["handler"] == "陈立"
    assert events[0]["closeReason"] == "误报"
    assert written == []


def test_state_change_invalidates_eval_cache(monkeypatch):
    main._EVAL_CACHE["i6000"] = {"ts": main.now_ms(), "data": [{"id": "rule:7"}]}
    monkeypatch.setattr(main, "pg_exec", lambda sql, params=(): None)
    main.set_event_state("i6000", "rule:7", "已恢复", "陈立", "误报")
    assert "i6000" not in main._EVAL_CACHE


def test_platform_health_event_is_merged_without_log_rule_fields(monkeypatch):
    main._EVAL_CACHE.clear()
    monkeypatch.setattr(main, "index_for", lambda tenant: "logs-i6000")
    monkeypatch.setattr(main, "source_aliases", lambda tenant: {})
    monkeypatch.setattr(main, "now_ms", lambda: 1763900000000)
    row = {
        "event_id": "health:mq", "name": "ActiveMQ 不可达", "level": "严重",
        "source": "平台自监测 / 数据层", "component": "mq", "group_name": "数据层",
        "health_status": "fail", "detail": "host.docker.internal:61613（STOMP）不可达",
        "status": "告警中", "first_seen": _ts(5), "last_seen": _ts(0),
    }

    def query(sql, params=()):
        if "FROM platform_health_events" in sql:
            return [row]
        return []

    monkeypatch.setattr(main, "pg_query", query)
    events = main.build_events("i6000")
    assert len(events) == 1
    ev = events[0]
    assert ev["id"] == "health:mq"
    assert ev["eventType"] == "platform_health"
    assert ev["sourceName"] == "平台自监测"
    assert ev["count"] is None
    assert ev["sample"] is None
    assert ev["healthStatus"] == "fail"
