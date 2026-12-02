"""组件连通探测必须跟随 MQ_TYPE，不能固定探 Kafka。"""
from app import main


def test_activemq_capability_uses_active_mq(monkeypatch):
    monkeypatch.setattr(main.kafka_writer, "backend", lambda: "activemq")
    monkeypatch.setattr(
        main.kafka_writer,
        "health",
        lambda: {
            "backend": "activemq",
            "host": "amq",
            "port": 61613,
            "queue": "ruilog.logs.raw",
            "ok": True,
        },
    )

    cap = main._mq_capability()

    assert cap["type"] == "activemq"
    assert cap["label"] == "ActiveMQ"
    assert cap["endpoint"] == "amq:61613"
    assert cap["ok"] is True


def test_rocketmq_capability_uses_rocketmq(monkeypatch):
    monkeypatch.setattr(main.kafka_writer, "backend", lambda: "rocketmq")
    monkeypatch.setattr(
        main.kafka_writer,
        "health",
        lambda: {
            "backend": "rocketmq",
            "namesrv": "rmq:9876",
            "topic": "ruilog-logs-raw",
            "ok": True,
        },
    )

    cap = main._mq_capability()

    assert cap["type"] == "rocketmq"
    assert cap["label"] == "RocketMQ"
    assert cap["endpoint"] == "rmq:9876"
    assert cap["ok"] is True


def test_kafka_capability_still_probes_kafka_broker(monkeypatch):
    monkeypatch.setattr(main.kafka_writer, "backend", lambda: "kafka")
    monkeypatch.setattr(
        main.kafka_writer,
        "health",
        lambda: {"backend": "kafka", "broker": "broker:9092", "connected": False},
    )
    monkeypatch.setattr(main, "_tcp_reachable", lambda host, port, timeout=1.0: True)

    cap = main._mq_capability()

    assert cap["type"] == "kafka"
    assert cap["label"] == "Kafka"
    assert cap["endpoint"] == "broker:9092"
    assert cap["ok"] is True


def test_mq_health_error_is_reported_not_swallowed(monkeypatch):
    monkeypatch.setattr(main.kafka_writer, "backend", lambda: "activemq")
    monkeypatch.setattr(
        main.kafka_writer,
        "health",
        lambda: (_ for _ in ()).throw(RuntimeError("broker down")),
    )

    cap = main._mq_capability()

    assert cap["type"] == "activemq"
    assert cap["ok"] is False
    assert "broker down" in cap["error"]
