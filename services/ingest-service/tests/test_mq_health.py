"""MQ 降级状态契约：失败置告警事件、节流写库、恢复后关闭事件。"""
from app import mq_health


def _reset():
    mq_health._STATE.update({"active": False, "backend": "", "reason": "", "sinceTs": None})
    mq_health._LAST_EVENT_AT = 0.0


def test_failure_marks_degraded_and_writes_event():
    _reset()
    calls = []
    mq_health.note_failure("activemq", "ConnectionError: broker down", lambda s, p: calls.append((s, p)))

    assert mq_health.is_active() is True
    snap = mq_health.snapshot()
    assert snap["backend"] == "activemq"
    assert "broker down" in snap["reason"]
    assert len(calls) == 1
    assert calls[0][1][0] == "mq:ingest"
    assert "'告警中'" in calls[0][0]


def test_failure_is_rate_limited_for_events_but_keeps_state():
    _reset()
    calls = []
    mq_health.note_failure("activemq", "boom-1", lambda s, p: calls.append((s, p)))
    mq_health.note_failure("activemq", "boom-2", lambda s, p: calls.append((s, p)))

    assert len(calls) == 1
    assert "boom-2" in mq_health.snapshot()["reason"]


def test_success_recovers_event_and_clears_state():
    _reset()
    calls = []
    mq_health.note_failure("activemq", "boom", lambda s, p: calls.append((s, p)))
    mq_health.note_success(lambda s, p: calls.append((s, p)))

    assert mq_health.is_active() is False
    assert calls[-1][1][-1] == "mq:ingest"
    assert "已恢复" in calls[-1][0]


def test_success_is_noop_when_not_degraded():
    _reset()
    calls = []
    mq_health.note_success(lambda s, p: calls.append((s, p)))
    assert calls == []
