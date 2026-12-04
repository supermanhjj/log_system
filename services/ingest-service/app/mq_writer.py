"""ingest-service —— MQ 多协议写入层（阶段3：云托管中间件）。

为什么要多这一层：
    现场/云平台给的消息中间件不统一——阿里云是 RocketMQ，华为云是 Kafka(DMS)
    或 ActiveMQ。业务代码不应该感知具体 MQ 产品，所以把「写消息」抽成 mq_writer，
    用 MQ_TYPE 切换：
        MQ_TYPE=kafka       → confluent-kafka（原有主干，幂等 producer）
        MQ_TYPE=rocketmq    → mq_rocketmq（纯标准库 remoting 生产端）
        MQ_TYPE=activemq    → mq_activemq（STOMP 1.2，持久化 Queue）

对上游暴露的接口与 kafka_writer 完全一致（mode/use_kafka/use_opensearch/publish/health），
所以 main.py 只需改一行 import。

环境变量：
    MQ_TYPE             kafka | rocketmq | activemq，默认 kafka
    KAFKA_BROKER        仅 kafka 用
    ROCKETMQ_NAMESRV    仅 rocketmq 用，如 rmqnamesrv:9876
    ROCKETMQ_TOPIC      可选，缺省用 KAFKA_TOPIC_RAW 归一化后的名字
                        （RocketMQ 不允许 '.'，会自动替换为 '-'）
    ACTIVEMQ_HOST/PORT  仅 activemq 用，默认 activemq:61613（STOMP）
    ACTIVEMQ_QUEUE      不填时用 KAFKA_TOPIC_RAW 原名
"""
import logging
import os
from typing import Any, Dict, List

from . import mq_activemq
from . import mq_rocketmq

MQ_TYPE = os.getenv("MQ_TYPE", "kafka").strip().lower()
ROCKETMQ_NAMESRV = os.getenv("ROCKETMQ_NAMESRV", "rmqnamesrv:9876")
ROCKETMQ_GROUP = os.getenv("ROCKETMQ_GROUP", "ruilog-ingest")
ROCKETMQ_TOPIC = os.getenv(
    "ROCKETMQ_TOPIC",
    mq_rocketmq.normalize_topic(os.getenv("KAFKA_TOPIC_RAW", "ruilog.logs.raw")),
)

log = logging.getLogger(__name__)

ACTIVEMQ_QUEUE = os.getenv("ACTIVEMQ_QUEUE") or os.getenv("KAFKA_TOPIC_RAW", "ruilog.logs.raw")


def _kw():
    """惰性导入 kafka_writer：RocketMQ 部署不需要 confluent-kafka/librdkafka。"""
    from . import kafka_writer as _k

    return _k


def mode() -> str:
    """沿用 kafka_writer 的存储模式语义（direct/dual/kafka），与 MQ 类型无关。"""
    return _kw().mode()


def use_kafka() -> bool:
    return _kw().use_kafka()


def use_opensearch() -> bool:
    return _kw().use_opensearch()


def backend() -> str:
    if MQ_TYPE in ("rocketmq", "activemq"):
        return MQ_TYPE
    return "kafka"


def publish(docs: List[Dict[str, Any]], tenant: str) -> int:
    """把一批归一化日志写进 MQ，返回成功条数。

    埋点说明：现场会按部署形态切换 Kafka / RocketMQ / ActiveMQ，
    因此失败日志统一记 mq.publish.failed，backend 字段取当前真实组件，
    便于在不同形态下用同一条检索语句定位（event:mq.publish.failed）。
    """
    name = backend()
    target = {
        "kafka": os.getenv("KAFKA_BROKER", "kafka:9092"),
        "rocketmq": ROCKETMQ_NAMESRV,
        "activemq": f"{os.getenv('ACTIVEMQ_HOST', 'activemq')}:{os.getenv('ACTIVEMQ_PORT', '61613')}",
    }.get(name, "-")
    try:
        if name == "rocketmq":
            # RocketMQ 消息体与 Kafka 保持同一份 schema：补 event_id 作为下游写入的幂等键
            enriched = []
            for seq, d in enumerate(docs):
                payload = dict(d)
                payload.setdefault("event_id", _kw()._event_id(d, seq))
                enriched.append(payload)
            return mq_rocketmq.send_batch(
                ROCKETMQ_NAMESRV, ROCKETMQ_TOPIC, enriched, tenant, group=ROCKETMQ_GROUP
            )
        if name == "activemq":
            enriched = []
            for seq, d in enumerate(docs):
                payload = dict(d)
                payload.setdefault("event_id", _kw()._event_id(d, seq))
                enriched.append(payload)
            return mq_activemq.send_batch(ACTIVEMQ_QUEUE, enriched, tenant)
        return _kw().publish(docs, tenant)
    except Exception as e:  # noqa: BLE001
        log.error("mq.publish.failed", exc_info=e, extra={
            "event": "mq.publish.failed",
            "backend": name,
            "target": target,
            "count": len(docs),
            "tenant": tenant or "-",
            "reason": f"{type(e).__name__}: {e}"[:200],
        })
        raise


def health() -> Dict[str, Any]:
    """健康检查：只做路由探测，不真发消息，避免探活污染业务 topic。"""
    if backend() == "rocketmq":
        try:
            addrs, queues = mq_rocketmq.get_client(
                ROCKETMQ_NAMESRV, ROCKETMQ_GROUP
            ).route(ROCKETMQ_TOPIC)
            return {
                "backend": "rocketmq",
                "namesrv": ROCKETMQ_NAMESRV,
                "topic": ROCKETMQ_TOPIC,
                "brokers": [f"{h}:{p}" for h, p in addrs],
                "writeQueues": queues,
                "ok": True,
            }
        except Exception as e:  # noqa: BLE001
            return {"backend": "rocketmq", "namesrv": ROCKETMQ_NAMESRV, "topic": ROCKETMQ_TOPIC, "ok": False, "error": str(e)}
    if backend() == "activemq":
        res = mq_activemq.ping()
        return {
            "backend": "activemq",
            "host": res["host"],
            "port": res["port"],
            "queue": ACTIVEMQ_QUEUE,
            "destinationType": mq_activemq.DEST_TYPE,
            "ok": res["ok"],
            "latencyMs": res["latencyMs"],
            **({"error": res["error"]} if res.get("error") else {}),
        }
    return {"backend": "kafka", **_kw().health()}
