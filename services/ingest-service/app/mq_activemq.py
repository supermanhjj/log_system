"""ingest-service —— ActiveMQ 生产/消费端（STOMP 1.2）。

现场口径：阿里云继续 RocketMQ，华为云二选一（Kafka / ActiveMQ）。
ActiveMQ Classic 的默认 activemq.xml 就带 stomp://0.0.0.0:61613，因此这里选
STOMP（纯 TCP + 文本帧）而不是 OpenWire（Java JMS 私有协议，Python 没有成熟客户端）。

语义约定：
    - 默认走 JMS Queue（点对点、可持久化、多消费者分摊），destination=/queue/<name>
    - 消息头 persistent=true，落 KahaDB 后才回 receipt，宕机不丢
    - 消费端 ack=client，ES 批量写成功后才 ACK；写失败会重投（at-least-once，
      下游以 event_id 为 _id，重复消费不产生重复文档）

环境变量：
    ACTIVEMQ_HOST          默认 activemq
    ACTIVEMQ_PORT          默认 61613（STOMP）
    ACTIVEMQ_USER/PASSWORD 默认 admin/admin
    ACTIVEMQ_QUEUE         默认取 KAFKA_TOPIC_RAW（ruilog.logs.raw）
    ACTIVEMQ_DEST_TYPE     queue（默认）| topic
    ACTIVEMQ_SSL           1 时走 TLS；ACTIVEMQ_SSL_CA 指定 CA 证书则校验链
    ACTIVEMQ_PERSISTENT    默认 true；false 时消息只驻内存
    ACTIVEMQ_RECEIPT_TIMEOUT  生产端等 broker 回执的秒数，默认 8
"""
import json
import logging
import os
import threading
import time
import uuid
from typing import Any, Dict, List, Optional

import stomp

log = logging.getLogger(__name__)

HOST = os.getenv("ACTIVEMQ_HOST", "activemq")
PORT = int(os.getenv("ACTIVEMQ_PORT", "61613"))
USER = os.getenv("ACTIVEMQ_USER", "admin")
PASSWORD = os.getenv("ACTIVEMQ_PASSWORD", "admin")
QUEUE = os.getenv("ACTIVEMQ_QUEUE") or os.getenv("KAFKA_TOPIC_RAW", "ruilog.logs.raw")
DEST_TYPE = (os.getenv("ACTIVEMQ_DEST_TYPE", "queue") or "queue").strip().lower()
USE_SSL = (os.getenv("ACTIVEMQ_SSL", "0") or "0").strip().lower() in ("1", "true", "yes", "on")
PERSISTENT = (os.getenv("ACTIVEMQ_PERSISTENT", "true") or "true").strip().lower() not in (
    "0", "false", "no", "off",
)
RECEIPT_TIMEOUT = float(os.getenv("ACTIVEMQ_RECEIPT_TIMEOUT", "8"))


def destination(queue: Optional[str] = None) -> str:
    """STOMP destination：/queue/xxx 或 /topic/xxx。"""
    kind = "topic" if DEST_TYPE == "topic" else "queue"
    return f"/{kind}/{queue or QUEUE}"


def _connect() -> stomp.Connection12:
    conn = stomp.Connection12(
        [(HOST, PORT)],
        heartbeats=(0, 0),   # 现场常有防火墙掐空闲连接，心跳交给 TCP keepalive
    )
    if USE_SSL:
        # stomp.py 用 set_ssl 标记需要 TLS 的 host；不配 CA 时只加密不校验证书链
        conn.set_ssl(
            for_hosts=[(HOST, PORT)],
            ca_certs=os.getenv("ACTIVEMQ_SSL_CA") or None,
        )
    conn.connect(
        login=USER or None,
        passcode=PASSWORD or None,
        wait=True,
        headers={"host": HOST},
    )
    return conn


# ---------------------------------------------------------------------------
# 生产端：常驻连接 + 逐条 receipt，确认 broker 已收下才返回成功
# ---------------------------------------------------------------------------
class _ReceiptListener(stomp.ConnectionListener):
    def __init__(self) -> None:
        self.receipts: set = set()
        self.errors: List[str] = []
        self.disconnected = False

    def reset(self) -> None:
        self.receipts = set()
        self.errors = []
        self.disconnected = False

    def on_receipt(self, frame) -> None:
        rid = frame.headers.get("receipt-id")
        if rid:
            self.receipts.add(rid)

    def on_error(self, frame) -> None:
        self.errors.append(str(getattr(frame, "body", "") or frame.headers)[:200])

    def on_disconnected(self) -> None:
        self.disconnected = True
        now_ts = time.time()
        if now_ts - _WRITE_FAIL_LOG_TS[0] >= 30:
            _WRITE_FAIL_LOG_TS[0] = now_ts
            log.warning(
                f"MQ 写入失败：与 ActiveMQ {HOST}:{PORT} 的连接已断开，写入将重试",
                extra={"event": "mq.write.failed", "status": 503, "backend": "activemq",
                       "reason": "ActiveMQ disconnected"},
            )


_WRITE_FAIL_LOG_TS = [0.0]
_NO_ACK_LOG_TS = [0.0]


def _log_no_ack(ack_header, message_id) -> None:
    """消息缺少可用 ACK id：不 ACK，由 broker 重投；60 秒限流留一条中文告警。"""
    now_ts = time.time()
    if now_ts - _NO_ACK_LOG_TS[0] < 60:
        return
    _NO_ACK_LOG_TS[0] = now_ts
    log.warning(
        f"MQ 消费异常：队列 {QUEUE} 中一条消息缺少可用的 ACK 标识"
        f"（ack={ack_header!r}，message-id={message_id!r}），"
        "已正常入库但不发送 ACK，broker 会重投该消息",
        extra={"event": "mq.activemq.ack.missing", "status": 500, "backend": "activemq",
               "queue": QUEUE},
    )


def _valid_ack_id(value) -> str:
    """ACK id 合法性校验：空 / None / "null" / "None" 一律视为无可用 id。

    ActiveMQ 收到 id 为 null 的 ACK 会回 ProtocolException（Unexpected ACK received
    for message-id [null]）并断开连接，宁可让 broker 重投，也不能发非法 ACK。
    """
    if not isinstance(value, str):
        return ""
    text = value.strip()
    if not text or text.lower() in ("null", "none"):
        return ""
    return text
_CONNECT_LOG_TS = [0.0]


def _log_connect_ok() -> None:
    """ActiveMQ 连上后留一条中文记录，60 秒限流（重连抖动时不刷屏）。"""
    now_ts = time.time()
    if now_ts - _CONNECT_LOG_TS[0] < 60:
        return
    _CONNECT_LOG_TS[0] = now_ts
    log.info(
        f"MQ 消费连接成功：已连上 ActiveMQ {HOST}:{PORT}，队列 {QUEUE}，开始消费",
        extra={"event": "mq.connect.ok", "status": 200, "backend": "activemq",
               "queue": QUEUE},
    )


def _log_consume_failure(detail: str) -> None:
    """消费侧连不上/断开时留一条中文异常，30 秒限流。"""
    from . import mq_consumer
    now_ts = time.time()
    if now_ts - mq_consumer._FAIL_LOG_TS[0] < 30:
        return
    mq_consumer._FAIL_LOG_TS[0] = now_ts
    log.warning(
        f"MQ 消费失败：{detail}，3 秒后重试",
        extra={"event": "mq.consume.failed", "status": 503, "backend": "activemq",
               "queue": QUEUE, "reason": detail[:200]},
    )


_producer_lock = threading.Lock()
_producer_conn: Optional[stomp.Connection12] = None
_producer_listener = _ReceiptListener()


def _producer() -> stomp.Connection12:
    global _producer_conn
    if _producer_conn is not None and _producer_conn.is_connected():
        return _producer_conn
    try:
        if _producer_conn is not None:
            _producer_conn.disconnect()
    except Exception:  # noqa: BLE001
        pass
    _producer_conn = _connect()
    _producer_conn.set_listener("ruilog-producer", _producer_listener)
    return _producer_conn


def _drop_producer() -> None:
    global _producer_conn
    try:
        if _producer_conn is not None:
            _producer_conn.disconnect()
    except Exception:  # noqa: BLE001
        pass
    _producer_conn = None


def send_batch(queue: str, docs: List[Dict[str, Any]], tenant: str = "") -> int:
    """把一批日志写入 ActiveMQ，返回 broker 已确认的条数（全成功才返回 len）。"""
    if not docs:
        return 0
    dest = destination(queue)
    run_id = uuid.uuid4().hex[:8]
    total = len(docs)
    payloads = [json.dumps(d, ensure_ascii=False) for d in docs]

    with _producer_lock:
        conn = _producer()
        _producer_listener.reset()
        try:
            for i, body in enumerate(payloads):
                rid = f"ruilog-{run_id}-{i}"
                conn.send(
                    destination=dest,
                    body=body,
                    headers={
                        "content-type": "application/json",
                        "persistent": "true" if PERSISTENT else "false",
                        "receipt": rid,
                        # 租户作为 JMS 属性，便于控制台按租户排查
                        "tenant": tenant or "",
                    },
                )
            deadline = time.time() + RECEIPT_TIMEOUT
            while len(_producer_listener.receipts) < total and time.time() < deadline:
                time.sleep(0.02)
        except Exception:
            _drop_producer()
            raise

        errors = list(_producer_listener.errors)
        missing = total - len(_producer_listener.receipts)
        if _producer_listener.disconnected or errors or missing:
            _drop_producer()
            detail = "；".join(errors) if errors else f"未收到 {missing}/{total} 条 broker 回执"
            raise RuntimeError(f"ActiveMQ 写入未确认：{detail}")
        return total


# ---------------------------------------------------------------------------
# 消费端：订阅 → 批量写 ES/CH → ACK
# ---------------------------------------------------------------------------
class ActiveMQConsumer:
    """单连接、单线程消费；ack=client，写成功后再确认。"""

    def __init__(self, queue: str, group: str = "ruilog-ingest", batch: int = 64) -> None:
        self.queue = queue
        self.group = group
        self.batch = max(1, batch)
        self.sub_id = f"{group}-{uuid.uuid4().hex[:6]}"
        self.conn: Optional[stomp.Connection12] = None
        self._pending: List[tuple] = []      # (message-id, doc)
        self._lock = threading.Lock()
        self._last_flush = time.time()
        self._stop = threading.Event()
        self._listener = None

    # --- 回调 ---------------------------------------------------------
    class _Listener(stomp.ConnectionListener):
        def __init__(self, owner: "ActiveMQConsumer") -> None:
            self.owner = owner
            self.disconnected = False

        def on_message(self, frame) -> None:
            self.owner._on_message(frame)

        def on_error(self, frame) -> None:
            detail = str(getattr(frame, "body", "") or frame.headers)[:200]
            self.owner._on_error(detail)
            _log_consume_failure(f"与 ActiveMQ {HOST}:{PORT} 通信出错（队列 {QUEUE}）：{detail}")

        def on_disconnected(self) -> None:
            # broker 重启 / 网络抖动：通知消费循环退出，由外层重新建连订阅。
            self.disconnected = True
            _log_consume_failure(f"与 ActiveMQ {HOST}:{PORT} 的连接已断开（队列 {QUEUE}），将自动重连")

    def _on_error(self, msg: str) -> None:
        from . import mq_consumer
        with mq_consumer._stats_lock:
            mq_consumer.STATS["lastError"] = f"ActiveMQ: {msg}"[:200]
            mq_consumer.STATS["lastErrTs"] = int(time.time() * 1000)

    def _on_message(self, frame) -> None:
        from . import mq_consumer
        # STOMP 1.2 的 ACK id 在 ack 头里（message-id 是 broker 内部编号，不能拿来 ACK）
        ack_id = _valid_ack_id(frame.headers.get("ack") or frame.headers.get("message-id"))
        if not ack_id:
            _log_no_ack(frame.headers.get("ack"), frame.headers.get("message-id"))
        try:
            # stomp.py 对 application/json 会自动解码成 str，二进制才是 bytes
            raw = frame.body
            text = raw.decode("utf-8") if isinstance(raw, (bytes, bytearray)) else str(raw)
            doc = json.loads(text)
        except Exception as e:  # noqa: BLE001  坏消息直接 ACK 掉，不堵队列
            log.warning(f"MQ 消费失败：队列 {QUEUE} 中的消息无法解析，原因 {type(e).__name__}: {e}", exc_info=e, extra={
                "event": "mq.activemq.decode.failed", "queue": QUEUE, "status": 400,
                "reason": f"{type(e).__name__}: {e}"[:200]})
            with mq_consumer._stats_lock:
                mq_consumer.STATS["failed"] += 1
            self._ack([ack_id])
            return
        with self._lock:
            self._pending.append((ack_id, doc))
            should_flush = len(self._pending) >= self.batch or (
                time.time() - self._last_flush >= 1.0
            )
        if should_flush:
            self._flush()

    def _ack(self, ids: List[str]) -> None:
        conn = self.conn
        if conn is None:
            return
        for mid in ids:
            if _valid_ack_id(mid):
                try:
                    conn.ack(mid)
                except Exception as e:  # noqa: BLE001  连接已断则交给 broker 重投
                    log.warning(f"MQ 消费失败：队列 {QUEUE} ACK 确认失败，消息将重投，原因 {type(e).__name__}: {e}", exc_info=e, extra={
                        "event": "mq.activemq.ack.failed", "status": 503,
                        "reason": f"{type(e).__name__}: {e}"[:200]})
                    return

    def _flush(self) -> None:
        from . import mq_consumer
        while not self._stop.is_set():
            with self._lock:
                if not self._pending:
                    self._last_flush = time.time()
                    return
                batch = self._pending
                self._pending = []
            docs = [d for _, d in batch]
            ids = [mid for mid, _ in batch]
            try:
                mq_consumer._write_batch(docs)
            except Exception as e:  # noqa: BLE001  ES 抖动：不 ACK，退避后重写
                log.error(f"MQ 消费失败：一 批 {len(docs)} 条消息写入存储失败，将重试，原因 {type(e).__name__}: {e}", exc_info=e, extra={
                    "event": "mq.consume.write.failed", "backend": "activemq", "status": 503,
                    "count": len(docs), "reason": f"{type(e).__name__}: {e}"[:200]})
                with mq_consumer._stats_lock:
                    mq_consumer.STATS["failed"] += 1
                    mq_consumer.STATS["lastError"] = f"{type(e).__name__}: {e}"[:200]
                    mq_consumer.STATS["lastErrTs"] = int(time.time() * 1000)
                with self._lock:
                    self._pending = batch + self._pending
                time.sleep(3)
                continue
            self._ack(ids)
            with mq_consumer._stats_lock:
                # written/lastOkTs 由 mq_consumer._write_batch 统一累加，这里只记拉取条数
                mq_consumer.STATS["consumed"] += len(docs)
                mq_consumer._note_consume(len(docs))
            with self._lock:
                self._last_flush = time.time()

    # --- 生命周期 -----------------------------------------------------
    def _connect(self) -> None:
        self.conn = _connect()
        self._listener = self._Listener(self)
        self.conn.set_listener("ruilog-consumer", self._listener)
        self.conn.subscribe(
            destination=destination(self.queue),
            id=self.sub_id,
            ack="client",
            headers={"activemq.prefetchSize": str(self.batch * 2)},
        )

    def _loop(self) -> None:
        from . import mq_consumer
        while not self._stop.is_set():
            if (self.conn is None or not self.conn.is_connected()
                    or (self._listener and self._listener.disconnected)):
                # 不能在这里 sleep 后继续：外层 start() 只有 _loop 退出/抛错才会重连，
                # 否则 broker 重启后消费者会一直挂在死连接上，队列越积越多。
                raise ConnectionError("ActiveMQ 消费连接已断开，准备重连")
            with self._lock:
                idle = not self._pending
            if idle:
                time.sleep(0.2)
            else:
                # 低频场景：攒不满一批也要在 1 秒内落库
                with self._lock:
                    expired = time.time() - self._last_flush >= 1.0
                if expired:
                    self._flush()

    def start(self) -> None:
        def run() -> None:
            from . import mq_consumer
            while not self._stop.is_set():
                try:
                    self._connect()
                    mq_consumer.STATS["queues"] = 1
                    mq_consumer.STATS["startedAt"] = int(time.time() * 1000)
                    _log_connect_ok()
                    self._loop()
                except Exception as e:  # noqa: BLE001
                    with mq_consumer._stats_lock:
                        mq_consumer.STATS["lastError"] = f"{type(e).__name__}: {e}"[:200]
                        mq_consumer.STATS["lastErrTs"] = int(time.time() * 1000)
                    try:
                        if self.conn is not None:
                            self.conn.disconnect()
                    except Exception:  # noqa: BLE001
                        pass
                    self.conn = None
                    _log_consume_failure(f"连接 ActiveMQ {HOST}:{PORT} 失败（队列 {QUEUE}）：{type(e).__name__}: {e}")
                    # 未 ACK 的消息 broker 会重投；清掉本地 pending，避免新连接 ACK 旧 ack-id。
                    with self._lock:
                        self._pending.clear()
                    time.sleep(3)

        threading.Thread(target=run, daemon=True, name="mq-consume-activemq").start()

    def stop(self) -> None:
        self._stop.set()
        try:
            if self.conn is not None:
                self.conn.disconnect()
        except Exception:  # noqa: BLE001
            pass


def ping(timeout: float = 2.0) -> Dict[str, Any]:
    """轻量探活：只连 STOMP 端口，不发帧，不污染队列。"""
    import socket

    started = time.time()
    try:
        s = socket.create_connection((HOST, PORT), timeout=timeout)
        s.close()
        return {"ok": True, "host": HOST, "port": PORT, "latencyMs": int((time.time() - started) * 1000)}
    except Exception as e:  # noqa: BLE001
        return {"ok": False, "host": HOST, "port": PORT, "latencyMs": int((time.time() - started) * 1000),
                "error": str(e)}
