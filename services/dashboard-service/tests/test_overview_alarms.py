"""运行总览「最近告警」必须与告警中心同源：取 alarm-service 事件表，失败时留空而不是伪造。"""
from app import main


class _Resp:
    def __init__(self, payload, status=200):
        self._payload = payload
        self.status_code = status

    def raise_for_status(self):
        if self.status_code >= 400:
            raise RuntimeError(f"HTTP {self.status_code}")

    def json(self):
        return self._payload


def _patch_client(monkeypatch, resp_or_exc, captured):
    class FakeClient:
        def __init__(self, *a, **k):
            captured["timeout"] = k.get("timeout")

        def __enter__(self):
            return self

        def __exit__(self, *a):
            return False

        def get(self, url, params=None, headers=None):
            captured["url"], captured["params"], captured["headers"] = url, params, headers
            if isinstance(resp_or_exc, Exception):
                raise resp_or_exc
            return resp_or_exc

    monkeypatch.setattr(main.httpx, "Client", FakeClient)


def test_recent_alarms_come_from_alarm_service(monkeypatch):
    captured = {}
    _patch_client(monkeypatch, _Resp({"items": [
        {"eventType": "log_rule", "name": "磁盘写入失败", "level": "ERROR", "source": "i6000",
         "firstSeen": "2026-11-23T10:00:00+08:00", "status": "已关闭", "handler": "陈立"},
        {"name": "心跳丢失", "level": "WARN", "source": "node-1"},
    ]}), captured)
    rows = main.recent_alarm_events("i6000", "Bearer tok")
    assert captured["url"].endswith("/events")
    assert captured["params"] == {"tenant": "i6000", "page": 1, "pageSize": 5}
    assert captured["headers"] == {"Authorization": "Bearer tok"}
    assert rows[0] == {"eventType": "log_rule", "name": "磁盘写入失败", "level": "ERROR",
                       "source": "i6000", "sourceName": "i6000",
                       "occurTime": "2026-11-23T10:00:00+08:00",
                       "status": "已关闭", "handler": "陈立"}
    # 缺失字段用占位符，但不能拿来源名冒充事件名
    assert rows[1]["eventType"] == "log_rule"
    assert rows[1]["name"] == "心跳丢失"
    assert rows[1]["sourceName"] == "node-1"
    assert rows[1]["status"] == "告警中"
    assert rows[1]["handler"] == "—"
    assert rows[1]["occurTime"] == "—"


def test_recent_alarms_keep_platform_event_type(monkeypatch):
    captured = {}
    _patch_client(monkeypatch, _Resp({"items": [
        {"eventType": "platform_health", "name": "ActiveMQ 不可达", "level": "严重",
         "source": "平台自监测 / 数据层", "firstSeen": "2026-12-02 15:20:00",
         "status": "告警中"},
    ]}), captured)
    rows = main.recent_alarm_events("i6000", "Bearer tok")
    assert rows[0]["eventType"] == "platform_health"
    assert rows[0]["handler"] == "—"


def test_recent_alarms_return_empty_when_alarm_service_down(monkeypatch):
    captured = {}
    _patch_client(monkeypatch, ConnectionError("alarm-service unreachable"), captured)
    assert main.recent_alarm_events("i6000", None) == []


def test_recent_alarms_empty_when_items_missing(monkeypatch):
    captured = {}
    _patch_client(monkeypatch, _Resp({"items": None}), captured)
    assert main.recent_alarm_events("i6000", None) == []
