"""RocketMQ 纯 Python 生产端（阿里云 RocketMQ / Apache RocketMQ 4.x-5.x 兼容）。

为什么不用 rocketmq-client-python：
    该 SDK 是 librocketmq 的 CFFI 封装，需要在镜像里编译 C++ 动态库；在 arm64 与
    国产化现场构建失败率高。这里按 RocketMQ remoting 协议（TCP + JSON header）实现
    最小生产端，只依赖标准库，amd64/arm64 都可用，镜像体积不变。

协议要点：
    帧 = [4B 总长度][4B header 长度(最高字节=序列化类型)][header JSON][body]
    路由查询 = code 105(GET_ROUTEINFO_BY_TOPIC)，body 为 topic 名
    发送消息 = code 10(SEND_MESSAGE)，body 为消息内容，properties 放 header.extFields

只实现「发送 + 路由缓存 + 健康检查」，不做消费、事务、顺序消息；消费侧由云平台
实时计算（Flink/实时计算）通过 RocketMQ Source 承担。
"""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
import logging
import os
import re
import socket
import struct
import threading
import time
from typing import Any, Dict, List, Optional, Tuple

log = logging.getLogger(__name__)

CODE_SEND_MESSAGE = 10
CODE_GET_ROUTE = 105
LANGUAGE = "PYTHON"
VERSION = 393  # RemotingCommand.version 是 int（4.9.3 的客户端版本号），写字符串会 NumberFormatException

_route_cache: Dict[str, Tuple[List[Tuple[str, int]], int, float]] = {}
ACCESS_KEY = os.getenv("ROCKETMQ_ACCESS_KEY", "").strip()
SECRET_KEY = os.getenv("ROCKETMQ_SECRET_KEY", "").strip()
SECURITY_TOKEN = os.getenv("ROCKETMQ_SECURITY_TOKEN", "").strip()

_cache_lock = threading.Lock()
_CACHE_TTL = 30.0


class RocketMQError(RuntimeError):
    pass


# RocketMQ 的 Topic 只允许 ^[%|a-zA-Z0-9_-]+$，最长 127；Kafka 习惯用的
# "ruilog.logs.raw" 带点号会被 namesrv 直接拒绝（CODE:1 illegal characters），
# 所以发送前统一把非法字符换成 '-'，保证同一份配置在两个 MQ 上都能跑。
_ILLEGAL_TOPIC = re.compile(r"[^%|a-zA-Z0-9_-]")


def normalize_topic(topic: str) -> str:
    return _ILLEGAL_TOPIC.sub("-", topic)[:127]


_BARE_INT_KEY = re.compile(r'([{,])\s*(\d+)\s*:')


def _loads_tolerant(text: str) -> Any:
    """RocketMQ 用 fastjson 序列化 HashMap<Integer,String>，会输出 {0:"ip:port"} 这种
    不带引号的整数 key——不是合法 JSON。先按标准 JSON 解析，失败再把裸整数 key 补上引号。"""
    try:
        return json.loads(text)
    except json.JSONDecodeError:
        log.debug("rocketmq.json.compat", extra={
            "event": "rocketmq.json.compat", "size": len(text)})
        return json.loads(_BARE_INT_KEY.sub(r'\1"\2":', text))


def _encode_frame(code: int, ext: Dict[str, Any], body: bytes, opaque: int) -> bytes:
    header = {
        "code": code,
        "language": LANGUAGE,
        "version": VERSION,
        "opaque": opaque,
        "flag": 0,
        "remark": "",
        "extFields": {k: (str(v) if not isinstance(v, str) else v) for k, v in ext.items()},
    }
    raw = json.dumps(header, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    total = 4 + len(raw) + len(body)
    # 最高字节 0 表示 JSON 序列化，低 3 字节是 header 长度
    return struct.pack(">I", total) + struct.pack(">I", len(raw)) + raw + body


def _read_frame(sock: socket.socket) -> Tuple[Dict[str, Any], bytes]:
    # 线格式：[4B 长度][4B header 长度][header][body]
    # 长度字段的值 = 4 + headerLen + bodyLen（含它后面的 header 长度字段自身）
    total = struct.unpack(">I", _recv_exact(sock, 4))[0]
    buf = _recv_exact(sock, total)
    hlen = struct.unpack(">I", buf[:4])[0] & 0x00FFFFFF
    header = json.loads(buf[4:4 + hlen].decode("utf-8") or "{}")
    body = buf[4 + hlen:]
    return header, body


def _recv_exact(sock: socket.socket, n: int) -> bytes:
    buf = b""
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise RocketMQError("connection closed by broker")
        buf += chunk
    return buf


def _sign(ext: Dict[str, Any], body: bytes) -> Dict[str, Any]:
    """ACL 1.0 签名：配置了 AK/SK 才签，未配置（未开 ACL 的实例）原样发送。

    content = 按字段名排序后拼接各字段的值（不含 Signature）+ 消息体
    signature = base64(HMAC-SHA1(secret, content))，同时回填 AccessKey / SecurityToken。
    """
    if not ACCESS_KEY or not SECRET_KEY:
        return ext
    fields = {k: (v if isinstance(v, str) else str(v)) for k, v in ext.items()}
    fields["AccessKey"] = ACCESS_KEY
    if SECURITY_TOKEN:
        fields["SecurityToken"] = SECURITY_TOKEN
    content = "".join(v for k, v in sorted(fields.items()) if k != "Signature").encode("utf-8") + (body or b"")
    sig = base64.b64encode(hmac.new(SECRET_KEY.encode("utf-8"), content, hashlib.sha1).digest()).decode()
    fields["Signature"] = sig
    return fields


class _Client:
    def __init__(self, namesrv: str, timeout: float = 5.0, group: str = "ruilog-ingest"):
        host, _, port = namesrv.partition(":")
        self.host = host
        self.port = int(port or 9876)
        self.timeout = timeout
        self.group = group
        self._opaque = 0

    def _next_opaque(self) -> int:
        self._opaque = (self._opaque + 1) % 2_000_000_000
        return self._opaque

    def _request(self, addr: Tuple[str, int], code: int, ext: Dict[str, Any],
                 body: bytes = b"") -> Tuple[Dict[str, Any], bytes]:
        opaque = self._next_opaque()
        frame = _encode_frame(code, _sign(ext, body), body, opaque)
        with socket.create_connection(addr, timeout=self.timeout) as s:
            s.sendall(frame)
            header, resp_body = _read_frame(s)
        if header.get("opaque") != opaque:
            # 乱序响应：remoting 是单连接单请求，这里直接报错暴露问题
            raise RocketMQError("opaque mismatch")
        return header, resp_body

    def route(self, topic: str) -> Tuple[List[Tuple[str, int]], int]:
        """返回 (broker 地址列表, 写队列数)。带 30s 缓存。"""
        topic = normalize_topic(topic)
        now = time.time()
        with _cache_lock:
            hit = _route_cache.get(topic)
            if hit and now - hit[2] < _CACHE_TTL:
                return hit[0], hit[1]
        header, body = self._request((self.host, self.port), CODE_GET_ROUTE,
                                     {"topic": topic}, topic.encode("utf-8"))
        if header.get("code") != 0:
            raise RocketMQError(f"route query failed: {header.get('remark') or header}")
        data = _loads_tolerant(body.decode("utf-8") or "{}")
        addrs: List[Tuple[str, int]] = []
        for bd in data.get("brokerDatas") or []:
            for _, a in (bd.get("brokerAddrs") or {}).items():
                h, _, p = str(a).partition(":")
                addrs.append((h, int(p)))
        queues = 4
        for qd in data.get("queueDatas") or []:
            queues = max(queues, int(qd.get("writeQueueNums") or 0))
        if not addrs:
            raise RocketMQError(f"topic {topic} 无可用 broker（是否已在控制台创建 Topic？）")
        with _cache_lock:
            _route_cache[topic] = (addrs, queues, now)
        return addrs, queues

    def send(self, topic: str, body: bytes, keys: str = "", tag: str = "") -> str:
        topic = normalize_topic(topic)
        addrs, queues = self.route(topic)
        queue_id = abs(hash(keys)) % max(queues, 1)
        props = {"KEYS": keys} if keys else {}
        if tag:
            props["TAGS"] = tag
        props["WAIT"] = "true"
        ext = {
            "producerGroup": self.group,
            "topic": topic,
            "defaultTopicQueueNums": queues,
            "queueId": queue_id,
            "sysFlag": 0,
            "bornTimestamp": int(time.time() * 1000),
            "flag": 0,
            "properties": json.dumps(props, separators=(",", ":")),
            "reconsumeTimes": 0,
            "unitMode": "false",
            "batch": "false",
            "maxReconsumeTimes": -1,
        }
        last_err: Optional[Exception] = None
        for addr in addrs:
            try:
                header, _ = self._request(addr, CODE_SEND_MESSAGE, ext, body)
            except Exception as e:  # noqa: BLE001
                last_err = e
                log.warning("rocketmq.send.broker_failed", extra={
                    "event": "rocketmq.send.broker_failed", "target": f"{addr[0]}:{addr[1]}",
                    "reason": f"{type(e).__name__}: {e}"[:200]})
                continue
            if header.get("code") == 0:
                return str((header.get("extFields") or {}).get("msgId", ""))
            last_err = RocketMQError(f"send failed: {header.get('remark') or header}")
        raise RocketMQError(f"rocketmq send failed: {last_err}")


_clients: Dict[str, _Client] = {}
_clients_lock = threading.Lock()


def get_client(namesrv: str, group: str) -> _Client:
    key = f"{namesrv}|{group}"
    with _clients_lock:
        if key not in _clients:
            _clients[key] = _Client(namesrv, group=group)
        return _clients[key]

def send_batch(namesrv: str, topic: str, docs: List[Dict[str, Any]],
               tenant: str, group: str = "ruilog-ingest") -> int:
    """批量发送：逐条同步发送，租户编码作 KEYS 便于按租户回溯。"""
    client = get_client(namesrv, group)
    ok = 0
    for d in docs:
        client.send(topic, json.dumps(d, ensure_ascii=False).encode("utf-8"), keys=tenant)
        ok += 1
    return ok


# ---------------------------------------------------------------------------
# PULL_MESSAGE 响应体解码（MessageDecoder 二进制格式）
# ---------------------------------------------------------------------------
def decode_pull_body(body: bytes) -> List[Dict[str, Any]]:
    """把 broker 返回的二进制消息体解成 [{body, properties, queueOffset}]。

    线格式（每条消息）：
        totalSize(4) magic(4) bodyCRC(4) queueId(4) flag(4)
        queueOffset(8) physicOffset(8) sysFlag(4)
        bornTimestamp(8) bornHost(8: ipv4+port)
        storeTimestamp(8) storeHost(8)
        reconsumeTimes(4) preparedTransactionOffset(8)
        bodyLen(4) body
        topicLen(1) topic
        propsLen(2) props("k\x01v\x02k\x01v")
    单条解析失败不影响其余消息（坏消息跳过）。
    """
    import struct
    out: List[Dict[str, Any]] = []
    pos = 0
    n = len(body)
    while pos + 4 <= n:
        total = struct.unpack_from(">I", body, pos)[0]
        if total <= 0 or pos + total > n:
            break
        start = pos
        pos += 4
        try:
            magic = struct.unpack_from(">I", body, pos)[0]; pos += 4
            body_crc = struct.unpack_from(">i", body, pos)[0]; pos += 4
            queue_id = struct.unpack_from(">i", body, pos)[0]; pos += 4
            flag = struct.unpack_from(">i", body, pos)[0]; pos += 4
            queue_offset = struct.unpack_from(">q", body, pos)[0]; pos += 8
            physic_offset = struct.unpack_from(">q", body, pos)[0]; pos += 8
            sys_flag = struct.unpack_from(">i", body, pos)[0]; pos += 4
            born_ts = struct.unpack_from(">q", body, pos)[0]; pos += 8
            pos += 8   # bornHost
            store_ts = struct.unpack_from(">q", body, pos)[0]; pos += 8
            pos += 8   # storeHost
            pos += 4   # reconsumeTimes
            pos += 8   # preparedTransactionOffset
            body_len = struct.unpack_from(">i", body, pos)[0]; pos += 4
            msg_body = body[pos:pos + body_len]; pos += body_len
            topic_len = body[pos]; pos += 1
            topic = body[pos:pos + topic_len].decode("utf-8", "ignore"); pos += topic_len
            props_len = struct.unpack_from(">H", body, pos)[0]; pos += 2
            props_raw = body[pos:pos + props_len].decode("utf-8", "ignore"); pos += props_len
            props: Dict[str, str] = {}
            for item in props_raw.split("\x02"):
                if "\x01" in item:
                    k, v = item.split("\x01", 1)
                    props[k] = v
            out.append({
                "body": msg_body, "topic": topic, "queueId": queue_id,
                "queueOffset": queue_offset, "properties": props,
                "bornTimestamp": born_ts, "storeTimestamp": store_ts,
                "msgId": props.get("UNIQ_KEY") or props.get("KEYS") or "",
            })
        except Exception as e:  # noqa: BLE001
            log.warning("rocketmq.consume.decode_failed", exc_info=e, extra={
                "event": "rocketmq.consume.decode_failed",
                "queue": str(queue_id), "offset": str(queue_offset),
                "size": total, "reason": f"{type(e).__name__}: {e}"[:200]})
            pos = start + total
            continue
        # 用 totalSize 校正游标，避免字段解析偏差累积
        pos = start + total
    return out
