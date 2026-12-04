"""ingest-service —— MQ 消费回写（让「MQ 缓冲」在没有 Flink 的形态下也能闭环）。

背景：
    云上定型链路是「接入网关 → 消息队列 → 消费写入 → ES/CH」。原实现里消费端只有
    Flink 作业；现场/云上不部署 Flink 时，`INGEST_STORAGE_MODE=kafka/dual` 写进 MQ 的
    消息没人消费，链路断在缓冲层。
    本模块把消费端内置到 ingest-service：拉取 MQ 消息 → 批量写 ES（+ CH），
    位点提交在写成功之后，失败重试；ES 侧用 event_id 作为 _id，重复消费不会产生重复文档。

开关：
    INGEST_STORAGE_MODE   kafka（仅 MQ）时，接入网关不直写 ES，由本模块回写
    MQ_CONSUMER_ENABLED   1/0，显式开关（默认：kafka 模式下开启）
    MQ_CONSUMER_START     latest（默认，只消费新消息）| earliest（从最早位点开始）
    MQ_CONSUMER_BATCH     单次拉取条数，默认 64
    MQ_CONSUMER_GROUP     消费组，默认复用 ROCKETMQ_GROUP / ruilog-ingest

支持三种 MQ：
    MQ_TYPE=rocketmq  纯标准库 remoting 长轮询（不额外引入客户端依赖）
    MQ_TYPE=kafka     confluent-kafka Consumer
    MQ_TYPE=activemq  STOMP 1.2 订阅（ack=client，写成功后再确认）
"""
import base64
import json
import logging
import os
import threading
import time
from typing import Any, Dict, List, Optional, Tuple

from . import ch_writer
from . import index_manager

log = logging.getLogger(__name__)

# 消费成功按分钟汇总成一条，避免每批一条把日志本身变成噪声（也会被采集回采）。
_CONSUME_SUM = {"batches": 0, "docs": 0, "since": time.time()}
_FAIL_LOG_TS = [0.0]


def _note_consume(n: int) -> None:
    _CONSUME_SUM["batches"] += 1
    _CONSUME_SUM["docs"] += n
    now = time.time()
    if now - _CONSUME_SUM["since"] < 60:
        return
    batches, docs = _CONSUME_SUM["batches"], _CONSUME_SUM["docs"]
    _CONSUME_SUM.update({"batches": 0, "docs": 0, "since": now})
    log.info(
        f"MQ 消费正常：近 60 秒消费 {batches} 批共 {docs} 条",
        extra={"event": "mq.consume.ok", "status": 200, "count": docs},
    )
from . import mq_activemq
from .es_client import bulk as es_bulk
from . import mq_rocketmq

MODE = (os.getenv("INGEST_STORAGE_MODE", "direct") or "direct").strip().lower()
MQ_TYPE = (os.getenv("MQ_TYPE", "kafka") or "kafka").strip().lower()
NAMESRV = os.getenv("ROCKETMQ_NAMESRV", "")
KAFKA_BROKER = os.getenv("KAFKA_BROKER", "kafka:9092")
ACTIVEMQ_QUEUE = os.getenv("ACTIVEMQ_QUEUE") or os.getenv("KAFKA_TOPIC_RAW", "ruilog.logs.raw")
_RAW_TOPIC = os.getenv("KAFKA_TOPIC_RAW", "ruilog.logs.raw")


def resolve_topic(mq_type: str, raw_topic: str, activemq_queue: str,
                  rocketmq_topic: str = "") -> str:
    """按 MQ 类型选择消费 Topic；只有 RocketMQ 需要把点号归一化成连字符。"""
    mq_type = (mq_type or "kafka").strip().lower()
    if mq_type == "activemq":
        return activemq_queue
    if mq_type == "rocketmq":
        return rocketmq_topic or mq_rocketmq.normalize_topic(raw_topic)
    return raw_topic


TOPIC = resolve_topic(MQ_TYPE, _RAW_TOPIC, ACTIVEMQ_QUEUE,
                      os.getenv("ROCKETMQ_TOPIC", ""))
GROUP = os.getenv("MQ_CONSUMER_GROUP") or os.getenv("ROCKETMQ_GROUP", "ruilog-ingest")
START_FROM = (os.getenv("MQ_CONSUMER_START", "latest") or "latest").strip().lower()
BATCH = int(os.getenv("MQ_CONSUMER_BATCH", "64"))

# 默认口径：只有「仅写 MQ」形态才需要内置消费；dual 会直写 ES，再消费会重复。
_ENABLED_ENV = os.getenv("MQ_CONSUMER_ENABLED", "").strip().lower()
# 未显式配置时：仅「只写 MQ」形态默认开启（dual 直写 ES，重复消费没有意义）
ENABLED = (_ENABLED_ENV not in ("0", "false", "no", "off")) if _ENABLED_ENV else MODE in ("kafka", "mq")

STATS: Dict[str, Any] = {
    "enabled": ENABLED, "mqType": MQ_TYPE, "topic": TOPIC, "group": GROUP,
    "consumed": 0, "written": 0, "failed": 0, "lastTs": None,
    "lastError": None, "lastErrTs": None, "lastOkTs": None, "queues": 0,
    "startedAt": None,
}
_stats_lock = threading.Lock()
_os_client = None


# ---------------------------------------------------------------------------
# 写入：MQ → ES（_id=event_id 幂等）+ CH（可选聚合）
# ---------------------------------------------------------------------------
def _doc_id(d: Dict[str, Any]) -> str:
    return str(d.get("event_id") or d.get("_event_id") or "")


def _write_batch(docs: List[Dict[str, Any]]) -> None:
    """按租户分组批量写；任一组失败抛异常，由调用方决定不提交位点。

    单批内部对连接级失败做退避重试：ES/CH 冷启动或瞬时抖动不该被记成消费失败
    （否则自监测的「内置消费端」会长期停在 warn）。位点仍在整批成功后提交，
    失败重试不会产生重复文档（_id=event_id 幂等）。
    """
    if not docs:
        return
    from .main import os_client  # 延迟导入，避免模块加载期依赖网络

    by_tenant: Dict[str, List[Dict[str, Any]]] = {}
    for d in docs:
        tenant = str(d.get("tenant_id") or d.get("tenant") or "").strip()
        if not tenant:
            continue
        by_tenant.setdefault(tenant, []).append(d)


    for tenant, group in by_tenant.items():
        idx = index_manager.ensure_write_target(os_client, tenant)
        actions = []
        for d in group:
            did = _doc_id(d)
            actions.append({"_index": idx, "_id": did, "_source": d} if did else {"_index": idx, "_source": d})
        index_manager.retry_transient(es_bulk, os_client, actions)
        if ch_writer.enabled():
            ch_writer.publish(group, tenant)
    now = int(time.time() * 1000)
    with _stats_lock:
        STATS["written"] += len(docs)
        STATS["lastTs"] = now
        # 成功即恢复：清掉上一次错误，避免一条历史报错把健康状态永久拖成 warn
        STATS["lastOkTs"] = now
        STATS["lastError"] = None


# ---------------------------------------------------------------------------
# RocketMQ 拉取消费（remoting 协议，标准库实现）
# ---------------------------------------------------------------------------
CODE_PULL = 11
CODE_QUERY_OFFSET = 14
CODE_UPDATE_OFFSET = 15
CODE_MAX_OFFSET = 30
CODE_HEART_BEAT = 34
CODE_GET_CONSUMERS = 38
PULL_NOT_FOUND = 19
PULL_OFFSET_MOVED = 20


class _RocketConsumer:
    def __init__(self, namesrv: str, topic: str, group: str):
        host, _, port = namesrv.partition(":")
        if not host:
            raise mq_rocketmq.RocketMQError("未配置 ROCKETMQ_NAMESRV")
        self.namesrv = f"{host}:{port or 9876}"
        self.client = mq_rocketmq._Client(self.namesrv, group=group)
        self.topic = topic
        self.group = group
        self.client_id = f"ruilog-ingest-consumer-{os.getpid()}"
        self._stop = False
        self._local = threading.local()

    # 消费组注册是「按连接（channel）」绑定的：心跳和拉取必须在同一条 socket 上，
    # 且 broker 并发处理请求、响应可能乱序，必须按 opaque 取自己的响应。
    def _conn(self, addr) -> "socket":
        """按 broker 地址维护长连接（不能连 NameServer：34/14/11 都会被拒）。"""
        import socket as _s
        st = self._local
        socks = getattr(st, "socks", None) or {}
        st.socks = socks
        if addr not in socks:
            socks[addr] = _s.create_connection((addr[0], int(addr[1])), timeout=5)
        return socks[addr]

    def _drop(self) -> None:
        st = self._local
        for sock in (getattr(st, "socks", None) or {}).values():
            try:
                sock.close()
            except Exception:  # noqa: BLE001
                pass
        st.socks = {}

    def _req(self, addr, code: int, ext: Dict[str, Any], body: bytes = b"") -> Tuple[Dict[str, Any], bytes]:
        st = self._local
        sock = self._conn(addr)
        st.opaque = (getattr(st, "opaque", 0) + 1) % 2_000_000_000
        sock.sendall(mq_rocketmq._encode_frame(code, mq_rocketmq._sign(ext, body), body, st.opaque))
        while True:
            header, resp_body = mq_rocketmq._read_frame(sock)
            if header.get("opaque") == st.opaque:
                return header, resp_body

    # --- 协议封装 ---------------------------------------------------------
    def _broker(self) -> Tuple[str, int]:
        addrs, queues = self.client.route(self.topic)
        if not addrs:
            raise mq_rocketmq.RocketMQError(f"topic {self.topic} 无可用 broker")
        STATS["queues"] = queues
        return addrs[0], queues

    def _query_offset(self, broker, queue_id: int) -> int:
        h, _ = self._req(broker, CODE_QUERY_OFFSET, {
            "consumerGroup": self.group, "topic": self.topic, "queueId": queue_id,
        })
        if h.get("code") != 0:
            return -1
        try:
            return int((h.get("extFields") or {}).get("offset", "-1"))
        except (TypeError, ValueError):
            return -1

    def _max_offset(self, broker, queue_id: int) -> int:
        h, _ = self._req(broker, CODE_MAX_OFFSET, {
            "topic": self.topic, "queueId": queue_id,
        })
        if h.get("code") != 0:
            return 0
        try:
            return int((h.get("extFields") or {}).get("offset", "0"))
        except (TypeError, ValueError):
            return 0

    def _commit(self, broker, queue_id: int, offset: int) -> None:
        self._req(broker, CODE_UPDATE_OFFSET, {
            "consumerGroup": self.group, "topic": self.topic,
            "queueId": queue_id, "commitOffset": offset,
        })

    def _heartbeat(self, broker, queues: int) -> None:
        # 心跳体是 HeartbeatData（不是单个 ConsumerData），否则 broker 解析失败、
        # 消费组不会注册，拉取会一直报 "consumer's group info not exist"。
        cd = {
            "groupName": self.group, "consumeType": "CONSUME_PASSIVELY",
            "messageModel": "CLUSTERING", "consumeFromWhere": "CONSUME_FROM_LAST_OFFSET",
            "subscriptionDataSet": [{"topic": self.topic, "subString": "*", "tagsSet": [],
                                      "codeSet": [], "subVersion": 0, "expressionType": "TAG",
                                      "classFilterMode": False}],
            "unitMode": False, "attributes": {},
        }
        hb = {"clientID": self.client_id, "consumerDataSet": [cd], "producerDataSet": []}
        try:
            self._req(broker, CODE_HEART_BEAT, {
                "clientID": self.client_id, "consumerGroup": self.group,
            }, json.dumps(hb).encode("utf-8"))
        except Exception:  # noqa: BLE001  心跳失败不影响拉取，下一轮再发
            pass

    def _pull(self, broker, queue_id: int, offset: int) -> Tuple[int, List[Dict[str, Any]]]:
        h, body = self._req(broker, CODE_PULL, {
            "consumerGroup": self.group, "topic": self.topic, "queueId": queue_id,
            "queueOffset": offset, "maxMsgNums": BATCH, "sysFlag": 0, "commitOffset": 0,
            "suspendTimeoutMillis": 1000, "subscription": "*", "subVersion": 0,
            "expressionType": "TAG",
        })
        code = h.get("code")
        if code in (PULL_NOT_FOUND,):
            return offset, []
        if code == PULL_OFFSET_MOVED:
            # 位点被 broker 挪走（过期/重置）：跳到 broker 给的新位点，不重复不丢旧账
            nxt = (h.get("extFields") or {}).get("nextBeginOffset")
            return (int(nxt) if nxt is not None else offset), []
        if code != 0:
            raise mq_rocketmq.RocketMQError(f"pull failed: code={code} {h.get('remark') or ''}")
        nxt = (h.get("extFields") or {}).get("nextBeginOffset")
        nxt = int(nxt) if nxt is not None else offset
        docs: List[Dict[str, Any]] = []
        # PULL_MESSAGE 的响应体是 MessageDecoder 二进制格式（不是 JSON），
        # 由 mq_rocketmq.decode_pull_body 解包；单条坏消息跳过，不阻塞队列。
        for m in mq_rocketmq.decode_pull_body(body or b""):
            try:
                docs.append(json.loads(m["body"].decode("utf-8")))
            except Exception:  # noqa: BLE001
                with _stats_lock:
                    STATS["failed"] += 1
        return nxt, docs

    # --- 主循环 -----------------------------------------------------------
    def run_queue(self, queue_id: int) -> None:
        broker = None
        offset = -1
        last_hb = 0.0
        while not self._stop:
            try:
                if broker is None:
                    broker, queues = self._broker()
                    last_hb = 0.0   # 新连接必须重新心跳：消费组是绑在 channel 上的
                    offset = self._query_offset(broker, queue_id)
                    if offset < 0:
                        offset = self._max_offset(broker, queue_id) if START_FROM != "earliest" else 0
                        self._commit(broker, queue_id, offset)
                if time.time() - last_hb > 20:
                    self._heartbeat(broker, STATS.get("queues") or 1)
                    last_hb = time.time()
                nxt, docs = self._pull(broker, queue_id, offset)
                with _stats_lock:
                    STATS["consumed"] += len(docs)
                if docs:
                    _write_batch(docs)          # 失败抛异常 → 不提交位点
                    self._commit(broker, queue_id, nxt)
                    offset = nxt
                    _note_consume(len(docs))
                elif nxt != offset:
                    offset = nxt
                else:
                    time.sleep(0.2)
            except Exception as e:  # noqa: BLE001
                with _stats_lock:
                    STATS["failed"] += 1
                    STATS["lastError"] = f"{type(e).__name__}: {e}"[:200]
                    STATS["lastErrTs"] = int(time.time() * 1000)
                now = time.time()
                if now - _FAIL_LOG_TS[0] >= 30:   # 同因失败 3 秒一轮重试，30 秒记一次
                    _FAIL_LOG_TS[0] = now
                    log.error(
                        f"MQ 消费失败：队列 {queue_id} 拉取/写库出错，将重连重试，原因 {type(e).__name__}: {e}",
                        exc_info=e,
                        extra={"event": "mq.consume.failed", "queue": str(queue_id),
                               "reason": f"{type(e).__name__}: {e}"[:200]},
                    )
                self._drop()
                broker = None
                time.sleep(3)

    def start(self) -> None:
        # topic 可能还没被第一次发送创建（自动建 Topic），此时 route 会报无 broker：
        # 先用默认并发起线程，让每个队列在自己的重试循环里等 topic 就绪。
        try:
            _, queues = self.client.route(self.topic)
            queues = max(queues, 1)
        except Exception:  # noqa: BLE001
            queues = 4
        STATS["queues"] = queues
        STATS["startedAt"] = int(time.time() * 1000)
        for q in range(queues):
            threading.Thread(target=self.run_queue, args=(q,), daemon=True,
                             name=f"mq-consume-{q}").start()


# ---------------------------------------------------------------------------
# Kafka 消费（confluent-kafka）
# ---------------------------------------------------------------------------
def _start_kafka() -> None:
    from confluent_kafka import Consumer

    conf = {
        "bootstrap.servers": KAFKA_BROKER,
        "group.id": GROUP,
        "enable.auto.commit": False,
        "auto.offset.reset": "earliest" if START_FROM == "earliest" else "latest",
    }
    family = os.getenv("KAFKA_BROKER_ADDRESS_FAMILY", "").strip()
    if family:
        # 双栈环境里 librdkafka 可能先走 IPv6，而 broker 只有 IPv4；
        # 现场网络不支持 IPv6 时显式指定 v4，避免一直连不上。
        conf["broker.address.family"] = family
    proto = os.getenv("KAFKA_SECURITY_PROTOCOL", "").strip().upper()
    if proto:
        conf["security.protocol"] = proto
    if os.getenv("KAFKA_SASL_MECHANISM"):
        conf["sasl.mechanism"] = os.getenv("KAFKA_SASL_MECHANISM")
    if os.getenv("KAFKA_SASL_USERNAME"):
        conf["sasl.username"] = os.getenv("KAFKA_SASL_USERNAME")
    if os.getenv("KAFKA_SASL_PASSWORD"):
        conf["sasl.password"] = os.getenv("KAFKA_SASL_PASSWORD")
    if os.getenv("KAFKA_SSL_CA_LOCATION"):
        conf["ssl.ca.location"] = os.getenv("KAFKA_SSL_CA_LOCATION")
    consumer = Consumer(conf)
    consumer.subscribe([TOPIC])
    STATS["startedAt"] = int(time.time() * 1000)

    def loop():
        while not _stop_flag.is_set():
            msgs = consumer.consume(num_messages=BATCH, timeout=1.0)
            if not msgs:
                continue
            docs = []
            for m in msgs:
                if m.error():
                    continue
                try:
                    docs.append(json.loads(m.value().decode("utf-8")))
                except Exception:  # noqa: BLE001
                    with _stats_lock:
                        STATS["failed"] += 1
            with _stats_lock:
                STATS["consumed"] += len(docs)
            try:
                _write_batch(docs)
                consumer.commit(asynchronous=False)
                _note_consume(len(docs))
            except Exception as e:  # noqa: BLE001
                with _stats_lock:
                    STATS["failed"] += 1
                    STATS["lastError"] = f"{type(e).__name__}: {e}"[:200]
                    STATS["lastErrTs"] = int(time.time() * 1000)
                log.error(f"MQ 消费失败：一批 {len(docs)} 条消息写入存储失败，将重试，原因 {type(e).__name__}: {e}", exc_info=e, extra={
                    "event": "mq.consume.write.failed", "count": len(docs),
                    "reason": f"{type(e).__name__}: {e}"[:200]})
                time.sleep(3)
    threading.Thread(target=loop, daemon=True, name="mq-consume-kafka").start()


_stop_flag = threading.Event()


def health() -> Dict[str, Any]:
    with _stats_lock:
        return dict(STATS)


def start() -> None:
    if not ENABLED:
        return
    try:
        if MQ_TYPE == "rocketmq":
            _RocketConsumer(NAMESRV, TOPIC, GROUP).start()
        elif MQ_TYPE == "activemq":
            mq_activemq.ActiveMQConsumer(TOPIC, GROUP, BATCH).start()
        else:
            _start_kafka()
        log.info(
            f"MQ 消费端已启动：类型 {MQ_TYPE}，主题 {TOPIC}，消费组 {GROUP}",
            extra={"event": "mq.start.ok", "status": 200, "backend": MQ_TYPE},
        )
    except Exception as e:  # noqa: BLE001  消费端起不来不阻塞接入网关
        with _stats_lock:
            STATS["lastError"] = f"{type(e).__name__}: {e}"[:200]
            STATS["lastErrTs"] = int(time.time() * 1000)
        log.error(
            f"MQ 消费启动失败：{MQ_TYPE} 消费端未能启动，原因 {type(e).__name__}: {e}",
            exc_info=e,
            extra={"event": "mq.start.failed", "status": 503, "backend": MQ_TYPE,
                   "reason": f"{type(e).__name__}: {e}"[:200]},
        )


def stop() -> None:
    _stop_flag.set()
