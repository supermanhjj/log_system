"""MQ 消费 Topic 解析：Kafka 保留点号，RocketMQ 才归一化。"""
from app.mq_consumer import resolve_topic


def test_kafka_topic_keeps_original_dots():
    assert resolve_topic("kafka", "ruilog.logs.raw", "ruilog.logs.raw") == "ruilog.logs.raw"


def test_rocketmq_topic_normalizes_dots():
    assert resolve_topic("rocketmq", "ruilog.logs.raw", "ruilog.logs.raw") == "ruilog-logs-raw"


def test_rocketmq_explicit_topic_wins():
    assert resolve_topic("rocketmq", "ruilog.logs.raw", "ruilog.logs.raw", "custom-topic") == "custom-topic"


def test_activemq_topic_uses_queue_name():
    assert resolve_topic("activemq", "ruilog.logs.raw", "legacy-queue") == "legacy-queue"
