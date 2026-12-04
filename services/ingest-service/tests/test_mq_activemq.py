"""ActiveMQ 接入契约：MQ_TYPE=activemq 时写入/消费/探活都路由到 STOMP 实现。

真实链路已在 ActiveMQ 5.18 上跑通（生产回执、消费 ACK、ES8 落库），
这里只锁住代码层面的分支选择，避免以后加 MQ 类型时漏掉 activemq。
"""
import types

import pytest

from app import mq_activemq, mq_consumer, mq_writer


def test_backend_routes_to_activemq(monkeypatch):
    monkeypatch.setattr(mq_writer, "MQ_TYPE", "activemq")
    assert mq_writer.backend() == "activemq"


def test_publish_enriches_event_id_and_uses_stomp(monkeypatch):
    captured = {}

    def fake_send_batch(queue, docs, tenant=""):
        captured.update(queue=queue, docs=docs, tenant=tenant)
        return len(docs)

    monkeypatch.setattr(mq_writer, "MQ_TYPE", "activemq")
    monkeypatch.setattr(mq_writer.mq_activemq, "send_batch", fake_send_batch)
    monkeypatch.setattr(
        mq_writer, "_kw",
        lambda: types.SimpleNamespace(_event_id=lambda d, seq: f"evt-{seq}"),
    )

    n = mq_writer.publish([{"message": "a"}, {"event_id": "keep-me"}], "tenant-a")

    assert n == 2
    assert captured["queue"] == mq_writer.ACTIVEMQ_QUEUE
    assert captured["tenant"] == "tenant-a"
    # 缺 event_id 的补上，已有的不覆盖（下游靠它做幂等 _id）
    assert [d["event_id"] for d in captured["docs"]] == ["evt-0", "keep-me"]


def test_health_reports_activemq(monkeypatch):
    monkeypatch.setattr(mq_writer, "MQ_TYPE", "activemq")
    monkeypatch.setattr(
        mq_writer.mq_activemq, "ping",
        lambda: {"ok": True, "host": "amq", "port": 61613, "latencyMs": 3},
    )
    h = mq_writer.health()

    assert h["backend"] == "activemq"
    assert h["port"] == 61613
    assert h["ok"] is True


def test_consumer_start_dispatches_activemq(monkeypatch):
    started = {}

    class FakeConsumer:
        def __init__(self, queue, group, batch):
            started.update(queue=queue, group=group, batch=batch)

        def start(self):
            started["started"] = True

    monkeypatch.setattr(mq_consumer, "MQ_TYPE", "activemq")
    monkeypatch.setattr(mq_consumer, "ENABLED", True)
    monkeypatch.setattr(mq_consumer, "TOPIC", "ruilog.logs.raw")
    monkeypatch.setattr(mq_consumer, "GROUP", "ruilog-ingest")
    monkeypatch.setattr(mq_consumer, "BATCH", 32)
    monkeypatch.setattr(mq_consumer.mq_activemq, "ActiveMQConsumer", FakeConsumer)

    mq_consumer.start()

    assert started["started"] is True
    assert started["queue"] == "ruilog.logs.raw"
    assert started["batch"] == 32


def test_activemq_destination_type(monkeypatch):
    monkeypatch.setattr(mq_activemq, "DEST_TYPE", "topic")
    assert mq_activemq.destination("ruilog.logs.raw") == "/topic/ruilog.logs.raw"
    monkeypatch.setattr(mq_activemq, "DEST_TYPE", "queue")
    assert mq_activemq.destination("ruilog.logs.raw") == "/queue/ruilog.logs.raw"


def test_active_consumer_loop_raises_when_connection_is_down():
    """broker 重启后连接断开，_loop 必须抛错让外层 start() 进入重连，不能原地 sleep。"""
    consumer = mq_activemq.ActiveMQConsumer("ruilog.logs.raw", "ruilog-ingest", 16)
    consumer.conn = types.SimpleNamespace(is_connected=lambda: False)

    with pytest.raises(ConnectionError, match="准备重连"):
        consumer._loop()


def test_active_consumer_loop_raises_when_listener_reports_disconnect():
    """STOMP 已断开但 is_connected() 仍为 True 时，也要按监听器标志触发重连。"""
    consumer = mq_activemq.ActiveMQConsumer("ruilog.logs.raw", "ruilog-ingest", 16)
    consumer.conn = types.SimpleNamespace(is_connected=lambda: True)
    consumer._listener = types.SimpleNamespace(disconnected=True)

    with pytest.raises(ConnectionError, match="准备重连"):
        consumer._loop()
