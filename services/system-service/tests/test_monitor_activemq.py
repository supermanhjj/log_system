"""自监测：MQ_TYPE=activemq 时拓扑节点叫 ActiveMQ，探活走 STOMP 端口。"""
from app import monitor


def test_mq_node_label_is_activemq(monkeypatch):
    monkeypatch.setattr(monitor, "MQ_TYPE", "activemq")
    monkeypatch.setattr(monitor, "INGEST_STORAGE_MODE", "kafka")
    monkeypatch.setattr(monitor, "ACTIVEMQ_HOST", "amq")
    monkeypatch.setattr(monitor, "ACTIVEMQ_PORT", 61613)
    monkeypatch.setattr(monitor, "_tcp_check", lambda h, p: {"ok": True, "latencyMs": 2})

    item = monitor._check_mq()

    assert item["name"] == "ActiveMQ"
    assert item["status"] == "ok"
    assert "61613" in item["detail"] and "STOMP" in item["detail"]


def test_mq_node_unreachable(monkeypatch):
    monkeypatch.setattr(monitor, "MQ_TYPE", "activemq")
    monkeypatch.setattr(monitor, "INGEST_STORAGE_MODE", "kafka")
    monkeypatch.setattr(monitor, "_tcp_check", lambda h, p: {"ok": False, "latencyMs": 2000})

    item = monitor._check_mq()

    assert item["name"] == "ActiveMQ"
    assert item["status"] == "fail"
