#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""GaussDB 认证代理（PG wire 协议）。

背景
----
华为 GaussDB 的 sha256/sm3 口令认证走的是**私有认证码**（10/11/12/13），
不是标准 SASL 流程。标准 libpq / psycopg2 收到认证码 10 就按 SASL 机制列表解析，
解析不出 ``SCRAM-SHA-256``，于是报：

    none of the server's SASL authentication mechanisms are supported

它根本没走到认证这一步。算法与报文格式取自现场提供的 ``gsjdbc4.jar``
（GaussDB-Kernel_505.2）反编译结果 ``ConnectionFactoryImpl`` / ``MD5Digest``。

做法
----
应用侧把本代理当成一个普通 PostgreSQL（明文口令，只监听回环）；
上游侧用上面那套算法完成握手，之后**全字节透传**——SQL、事务、COPY、
扩展查询协议都不解析，因此不会改变任何既有语义。

约定
----
* 两种部署形态共用同一份代码：
  - **独立 Deployment（生产推荐）**：监听 ``0.0.0.0``，端口固定（默认 36543），
    由 Service 暴露成 ClusterIP，各业务服务的 GAUSSDB_HOST 指向该 Service 名。
    端口绑不上直接退出，不随机漂移——生产端口必须提前报备。
  - **Pod 内进程（仅应急）**：只监听 127.0.0.1，端口可回退，由入口脚本拉起。
* 监听侧支持 TLS：配 ``GAUSSDB_PROXY_TLS_CERT/KEY`` 即启用，客户端用
  ``sslmode=require``（不校验链）即可，口令不会明文过网络。
* 上游地址取 ``GAUSSDB_PROXY_UPSTREAM_HOST/PORT/SSLMODE``（缺省回落到 GAUSSDB_*）。
"""
from __future__ import annotations

import binascii
import errno
import hashlib
import hmac
import json
import logging
import os
import random
import socket
import ssl
import struct
import sys
import threading
import time

LISTEN_HOST = os.getenv("GAUSSDB_PROXY_LISTEN_HOST", "127.0.0.1").strip() or "127.0.0.1"
# 独立 Deployment 模式下要绑 0.0.0.0，必须显式声明「我知道它在集群里可达」，
# 否则一旦误配就是把一个能直连库的入口暴露到整个集群。
ALLOW_REMOTE = os.getenv("GAUSSDB_PROXY_ALLOW_REMOTE", "0") == "1"
try:
    DEFAULT_PORT = int(os.getenv("GAUSSDB_PROXY_PORT", "36543").strip() or "36543")
except ValueError:
    DEFAULT_PORT = 36543
# 生产端口要提前报备，默认不允许随机漂移：绑不上就退出，让 K8s 明确报错。
ALLOW_FALLBACK = os.getenv("GAUSSDB_PROXY_ALLOW_FALLBACK", "0") == "1"
FALLBACK_RANGE = (30001, 39999)

# 集群内部这一跳同样承载数据库口令，默认要求 TLS（自签证书，客户端 sslmode=require）。
TLS_CERT = os.getenv("GAUSSDB_PROXY_TLS_CERT", "").strip()
TLS_KEY = os.getenv("GAUSSDB_PROXY_TLS_KEY", "").strip()

UP_CONNECT_TIMEOUT = float(os.getenv("GAUSSDB_PROXY_CONNECT_TIMEOUT", "10"))
AUTH_TIMEOUT = float(os.getenv("GAUSSDB_PROXY_AUTH_TIMEOUT", "10"))
DEBUG = os.getenv("GAUSSDB_PROXY_DEBUG", "0") == "1"

# 只有 Pod 内模式才需要把实际端口回传给入口脚本；独立部署不写文件。
_PORT_FILE = os.getenv("GAUSSDB_PROXY_PORT_FILE", "").strip()


# ---------------------------------------------------------------------------
# 结构化日志：与 services/log_setup.py 的 JsonFormatter 字段契约对齐
# ---------------------------------------------------------------------------
# 代理是独立脚本（不走 FastAPI 的 setup_logging），因此自带一份等价的 JSON
# 输出：单行 / ts 为 UTC ISO8601（毫秒 + Z）/ 必备字段齐全。字段与其余服务
# 完全一致，采集端按同一套规则归一，level 直接落到契约枚举、不再出现
# UNKNOWN。time.strftime 用 gmtime——避免容器 TZ 漂移导致正文时间与事件时间
# 差 8 小时（stdout 采集以事件时间为准，正文时间只是给人看的）。
SERVICE_NAME = "gaussdb-proxy"
_HOST = os.getenv("HOSTNAME") or socket.gethostname() or "-"
_LEVEL_NAMES = {logging.DEBUG: "DEBUG", logging.INFO: "INFO",
                logging.WARNING: "WARN", logging.ERROR: "ERROR",
                logging.CRITICAL: "FATAL"}
# 与 log_setup.py 的 _EXTRA_FIELDS 同源：event 驱动判级（.failed/.warn/.error）
# 与平台规则一致；status/reason/target 等进入 attrs 供检索。
_LOG = logging.getLogger(SERVICE_NAME)
_LOG.setLevel(getattr(logging, (os.getenv("LOG_LEVEL", "INFO")).upper(), logging.INFO))
if not _LOG.handlers:  # 幂等：被作为模块 import 时只挂一次
    _stream = logging.StreamHandler(sys.stdout)
    _stream.setFormatter(logging.Formatter("%(message)s"))
    _LOG.addHandler(_stream)


def _emit(level: int, msg: str, event: str, **fields) -> None:
    # 走 logging 而不是 print：LOG_LEVEL=WARN 时 DEBUG 探针日志必须真的不打，
    # 否则现场"到底有没有 DEBUG 噪声"这个判断永远是假的。
    if not _LOG.isEnabledFor(level):
        return
    payload = {
        "ts": time.strftime("%Y-%m-%dT%H:%M:%S", time.gmtime()) + ".%03dZ" % int(time.time() * 1000 % 1000),
        "level": _LEVEL_NAMES.get(level, "INFO"),
        "service": SERVICE_NAME,
        "host": _HOST,
        "logger": SERVICE_NAME,
        "trace_id": "-",
        "tenant_id": "-",
        "message": msg,
        "event": event,
    }
    payload.update({k: v for k, v in fields.items() if v is not None})
    _LOG.log(level, json.dumps(payload, ensure_ascii=False, default=str))


def log(msg: str) -> None:
    """向上兼容旧调用：常规运行信息记为 INFO（event 不带失败后缀）。"""
    _emit(logging.INFO, msg, "gaussdb_proxy.info")


def log_debug(msg: str, event: str = "gaussdb_proxy.connection.ok", **fields) -> None:
    """每次连接都会发生的动作记 DEBUG：平台是一次查询一次连接，
    这类日志按 INFO 打会以业务查询量级涌入平台，直接把代理自身日志刷成噪声。
    排查时把 LOG_LEVEL 调成 DEBUG 即可看到逐连接明细。"""
    _emit(logging.DEBUG, msg, event, **fields)


# ---------------------------------------------------------------------------
# 连接量汇总：逐连接明细降到 DEBUG 后，需要一个"服务确实在干活"的低频证据。
# 每 TRACE_INTERVAL 秒（默认 5 分钟）有流量时汇总一条 INFO，零流量不打。
# 必须由定时线程触发：只在"下一条连接"时汇总的话，突发流量后转入空闲就永远不会出汇总。
# ---------------------------------------------------------------------------
TRACE_INTERVAL = float(os.getenv("GAUSSDB_PROXY_TRACE_INTERVAL") or 300)
_TRACE_LOCK = threading.Lock()
_TRACE = {"ok": 0, "failed": 0, "since": time.time()}


def note_traffic(ok: bool) -> None:
    with _TRACE_LOCK:
        _TRACE["ok" if ok else "failed"] += 1


def flush_traffic() -> None:
    """把窗口内的连接计数落成一条汇总日志（由定时线程每 TRACE_INTERVAL 调用）。"""
    global _TRACE
    with _TRACE_LOCK:
        now = time.time()
        if now - _TRACE["since"] < TRACE_INTERVAL:
            return
        ok_n, fail_n = _TRACE["ok"], _TRACE["failed"]
        _TRACE = {"ok": 0, "failed": 0, "since": now}
    total = ok_n + fail_n
    if not total:
        return                                   # 没有任何连接就不打日志，避免空转噪声
    level = logging.WARNING if fail_n else logging.INFO
    window = int(TRACE_INTERVAL // 60) or 1
    _emit(level, f"近 {window} 分钟连接汇总：成功 {ok_n} 次，失败 {fail_n} 次",
          "gaussdb_proxy.traffic.warn" if fail_n else "gaussdb_proxy.traffic",
          status=200 if not fail_n else 503, count=total, ok_count=ok_n, failed_count=fail_n)


def start_traffic_reporter() -> threading.Thread:
    def _loop() -> None:
        while True:
            time.sleep(min(30.0, max(1.0, TRACE_INTERVAL / 6)))
            try:
                flush_traffic()
            except Exception:                    # noqa: BLE001 - 汇总失败不能拖垮代理
                pass

    th = threading.Thread(target=_loop, daemon=True, name="gaussdb-proxy-traffic")
    th.start()
    return th


def log_failed(msg: str, reason: str = "", remote_addr: str = "") -> None:
    """真实连接失败：ERROR + .failed 事件名，进入告警与检索的 ERROR 口径。"""
    _emit(logging.ERROR, msg, "gaussdb_proxy.connect.failed",
          status=500, reason=reason[:500] or None, remote_addr=remote_addr or None)


# 探针/端口探测导致的写失败每 5 秒一次，只按 30 秒节流记 DEBUG 级，
# 既不刷屏也保留"确实有人在探"的痕迹；正常业务连接失败仍走 log_failed。
_PROBE_NOISE_TS = 0.0


def _is_probe_disconnect(exc: Exception) -> bool:
    """对端已断开却仍往回写 → Broken pipe / Connection reset，属探针噪音。"""
    if isinstance(exc, (BrokenPipeError, ConnectionResetError)):
        return True
    return getattr(exc, "errno", None) in (errno.EPIPE, errno.ECONNRESET)


def log_probe(msg: str, remote_addr: str = "") -> None:
    global _PROBE_NOISE_TS
    now = time.time()
    if now - _PROBE_NOISE_TS < 30:
        return
    _PROBE_NOISE_TS = now
    _emit(logging.DEBUG, msg, "gaussdb_proxy.probe.disconnect",
          remote_addr=remote_addr or None)


# ---------------------------------------------------------------------------
# 报文读写
# ---------------------------------------------------------------------------
class ClientGone(ConnectionError):
    """客户端连上后什么都没发就断开：健康探针、端口探测都长这样，不值得刷日志。"""


def _recv_exact(sock, n: int) -> bytes:
    buf = b""
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise ClientGone("对端提前关闭连接")
        buf += chunk
    return buf


def _recv_msg(sock):
    """读一个带类型字节的报文，返回 (类型, 载荷)。"""
    mtype = _recv_exact(sock, 1)
    (length,) = struct.unpack("!I", _recv_exact(sock, 4))
    if length < 4:
        raise ConnectionError(f"报文长度非法：{length}")
    return mtype, _recv_exact(sock, length - 4)


def _pack_msg(mtype: bytes, payload: bytes) -> bytes:
    return mtype + struct.pack("!I", len(payload) + 4) + payload


def _hmac256(key: bytes, data: bytes) -> bytes:
    return hmac.new(key, data, hashlib.sha256).digest()


# ---------------------------------------------------------------------------
# GaussDB 私有认证算法
# ---------------------------------------------------------------------------
def gauss_password_digest(password: str, scheme: str, ctx, salt: bytes = b"") -> str:
    """按认证方案算出口令应答（字符串形式，统一下发到 PasswordMessage）。"""
    pw = password.encode("utf-8")

    if scheme == "md5":                       # 认证码 5：标准 MD5 口令
        user = ctx
        inner = hashlib.md5(pw + user.encode("utf-8")).hexdigest().encode()
        return "md5" + hashlib.md5(inner + salt).hexdigest()

    if scheme == "sha256_md5":                # 认证码 10/12，口令存储方式=1
        user = ctx
        inner = hashlib.md5(pw + user.encode("utf-8")).hexdigest().encode()
        return "sha256" + hashlib.sha256(inner + salt).hexdigest()

    # 认证码 10/12（存储方式 0/2/6）：RFC5802 变形，算法见 MD5Digest.RFC5802Algorithm
    random64, token, iterations, digest_name = ctx
    if digest_name == "sm3":
        raise RuntimeError("上游使用 SM3 认证，当前代理未实现，请联系平台侧处理")

    # 驱动里常量就叫 "Sever Key"（原文拼写如此），不能按 "Server Key" 算
    salted = hashlib.pbkdf2_hmac(
        "sha1", pw, binascii.unhexlify(random64), iterations, 32
    )
    server_key = _hmac256(salted, b"Sever Key")
    client_key = _hmac256(salted, b"Client Key")
    stored_key = hashlib.sha256(client_key).digest()
    signature = _hmac256(stored_key, binascii.unhexlify(token))
    proof = bytes(a ^ b for a, b in zip(signature, client_key))
    return binascii.hexlify(proof).decode()


# ---------------------------------------------------------------------------
# 上游（GaussDB）握手
# ---------------------------------------------------------------------------
def _open_upstream(params, password: str, host: str, port: int, sslmode: str):
    """连上游并完成认证，返回 (socket, 认证通过后需要回灌给应用的字节)。"""
    sock = socket.create_connection((host, port), UP_CONNECT_TIMEOUT)
    sock.settimeout(AUTH_TIMEOUT)

    if sslmode != "disable":
        sock.sendall(struct.pack("!II", 8, 80877103))   # SSLRequest
        answer = _recv_exact(sock, 1)
        if answer == b"S":
            ctx = ssl.create_default_context()
            if sslmode in ("require", "prefer", "allow"):
                # 现场库多为自签证书，require 语义只要求加密、不校验证书链
                ctx.check_hostname = False
                ctx.verify_mode = ssl.CERT_NONE
            else:                                       # verify-ca / verify-full
                root = os.getenv("GAUSSDB_SSLROOTCERT", "").strip()
                if root:
                    ctx.load_verify_locations(root)
                ctx.check_hostname = sslmode == "verify-full"
                ctx.verify_mode = ssl.CERT_REQUIRED
            sock = ctx.wrap_socket(sock, server_hostname=host)
        elif sslmode in ("require", "verify-ca", "verify-full"):
            raise ConnectionError(f"上游不接受 SSL，但配置要求 sslmode={sslmode}")
    sock.settimeout(AUTH_TIMEOUT)

    startup = struct.pack("!I", 196608)
    for key, value in params.items():
        startup += key.encode("utf-8") + b"\x00" + value.encode("utf-8") + b"\x00"
    startup += b"\x00"
    sock.sendall(struct.pack("!I", len(startup) + 4) + startup)

    user = params.get("user", "")
    while True:
        mtype, payload = _recv_msg(sock)

        if mtype == b"E":
            raise ConnectionError("上游拒绝连接：" + _parse_error(payload))
        if mtype != b"R":
            raise ConnectionError(f"认证阶段收到意外报文类型 {mtype!r}")

        (code,) = struct.unpack("!I", payload[:4])
        rest = payload[4:]

        if code == 0:                                    # AuthenticationOk
            # 逐连接成功明细只作排查用（DEBUG），INFO 留给启动、失败、降级等事件
            log_debug("上游认证通过")
            return sock, _pack_msg(b"R", payload)
        if code == 3:                                    # 明文口令
            sock.sendall(_pack_msg(b"p", password.encode("utf-8") + b"\x00"))
            continue
        if code == 5:                                    # MD5
            digest = gauss_password_digest(password, "md5", user, rest[:4])
            sock.sendall(_pack_msg(b"p", digest.encode() + b"\x00"))
            continue
        if code in (10, 12, 13):                         # GaussDB sha256 / sm3
            (stored_method,) = struct.unpack("!I", rest[:4])
            body = rest[4:]
            if code == 13:
                if stored_method != 3:
                    raise RuntimeError(f"SM3 分支不支持的口令存储方式 {stored_method}")
                random64 = body[:64].decode()
                token = body[64:72].decode()
                (iterations,) = struct.unpack("!I", body[72:76])
                digest = gauss_password_digest(
                    password, "rfc5802", (random64, token, iterations, "sm3"))
                sock.sendall(_pack_msg(b"p", digest.encode() + b"\x00"))
                continue
            if stored_method == 1:                       # md5(sha256) 变体
                digest = gauss_password_digest(password, "sha256_md5", user, body[:4])
                sock.sendall(_pack_msg(b"p", digest.encode() + b"\x00"))
                continue
            if stored_method in (0, 2, 6):               # RFC5802 变形
                random64 = body[:64].decode()
                token = body[64:72].decode()
                if len(body) >= 140:                     # 老协议带 64 字节服务端签名
                    iterations = 2048
                else:
                    (iterations,) = struct.unpack("!I", body[72:76])
                if iterations <= 0:
                    iterations = 2048
                if DEBUG:
                    log(f"认证参数 存储方式={stored_method} 迭代={iterations} "
                        f"随机码={random64[:8]}… 令牌={token}")
                digest = gauss_password_digest(
                    password, "rfc5802", (random64, token, iterations, "sha256"))
                sock.sendall(_pack_msg(b"p", digest.encode() + b"\x00"))
                continue
            raise RuntimeError(f"不支持的口令存储方式 {stored_method}（认证码 {code}）")

        if code in (7, 8, 9, 2):
            raise RuntimeError(f"上游要求 GSS/Kerberos 认证（认证码 {code}），代理不支持")
        raise RuntimeError(f"未知认证码 {code}")


def _parse_error(payload: bytes) -> str:
    """把 ErrorResponse 里的字段拼成人能看的文本。"""
    text = []
    for field in payload.split(b"\x00"):
        if not field:
            continue
        tag, value = field[:1], field[1:]
        if tag in (b"S", b"M"):
            text.append(value.decode("utf-8", "replace"))
    return " / ".join(dict.fromkeys(text)) or "未知错误"


def _drain_until_ready(sock) -> bytes:
    """把认证成功后的 ParameterStatus / BackendKeyData 一直到 ReadyForQuery 缓存下来。"""
    buf = b""
    while True:
        mtype = _recv_exact(sock, 1)
        (length,) = struct.unpack("!I", _recv_exact(sock, 4))
        rest = _recv_exact(sock, length - 4)
        buf += mtype + struct.pack("!I", length) + rest
        if mtype in (b"Z", b"E"):
            return buf


# ---------------------------------------------------------------------------
# 双向转发
# ---------------------------------------------------------------------------
def _pump(src, dst) -> None:
    try:
        while True:
            data = src.recv(65536)
            if not data:
                break
            dst.sendall(data)
    except Exception:
        pass
    finally:
        for sock in (src, dst):
            try:
                sock.shutdown(socket.SHUT_RDWR)
            except Exception:
                pass


def _parse_startup(version: int, rest: bytes) -> dict:
    """校验协议版本并解析 startup 里的参数。"""
    if version != 196608:
        raise ConnectionError(f"不支持的启动协议版本 {version}")
    params = {}
    fields = rest.split(b"\x00")
    for i in range(0, len(fields) - 1, 2):
        if not fields[i]:
            break
        params[fields[i].decode("utf-8", "replace")] = fields[i + 1].decode("utf-8", "replace")
    return params


def _negotiate(client, tls_ctx):
    """处理 PostgreSQL 的连接前协商，返回 (后续要用的 socket, startup 参数)。

    PG 客户端即使在 sslmode=require 下，也是先发明文 SSLRequest（8 字节），
    收到 'S' 之后才在同一连接上升级 TLS，然后再发 startup 包。
    直接把 accept 到的 socket 包一层 TLS 会握手失败（WRONG_VERSION_NUMBER），
    所以必须在协议层接过这一步。
    """
    while True:
        head = _recv_exact(client, 8)                 # int32 长度 + int32 代码/版本
        (length,) = struct.unpack("!I", head[:4])
        (code,) = struct.unpack("!I", head[4:])
        if code == 80877103:                          # SSLRequest
            if tls_ctx is None:
                client.sendall(b"N")                  # 未配证书：按未加密继续
                continue
            client.sendall(b"S")
            tls_sock = tls_ctx.wrap_socket(client, server_side=True)
            (l2,) = struct.unpack("!I", _recv_exact(tls_sock, 4))
            (ver,) = struct.unpack("!I", _recv_exact(tls_sock, 4))
            rest = _recv_exact(tls_sock, l2 - 8)
            return tls_sock, _parse_startup(ver, rest)
        if code == 80877104:                          # GSSENCRequest
            client.sendall(b"N")
            continue
        if length >= 8:                               # 客户端没协商，直接发 startup
            if tls_ctx is not None:
                # 配了证书就只收 TLS 连接，否则等于给集群留了一条明文口令通道
                msg = "本代理要求 TLS 连接，请把 sslmode 设为 require".encode("utf-8")
                client.sendall(_pack_msg(
                    b"E", b"SERROR\x00C28000\x00M" + msg + b"\x00\x00"))
                raise ConnectionError("客户端未使用 TLS，已拒绝（sslmode 需为 require 及以上）")
            rest = _recv_exact(client, length - 8)
            return client, _parse_startup(code, rest)
        raise ConnectionError(f"报文长度非法：{length}")


class Proxy:
    def __init__(self, up_host: str, up_port: int, sslmode: str, tls_ctx=None):
        self.up_host = up_host
        self.up_port = up_port
        self.sslmode = sslmode
        self.tls_ctx = tls_ctx
        self._stop = threading.Event()

    def handle(self, client) -> None:
        upstream = None
        peer = client.getpeername()
        try:
            client.settimeout(AUTH_TIMEOUT)
            # 协议层协商：先接 SSLRequest 并回 'S'，之后才是 TLS 握手与 startup
            client, params = _negotiate(client, self.tls_ctx)

            # 对客户端：代理在协议层要口令（明文口令只在本跳的 TLS 里跑，
            # 上游那一段由代理自己重新走 TLS 认证）。
            client.sendall(_pack_msg(b"R", struct.pack("!I", 3)))
            mtype, payload = _recv_msg(client)
            if mtype != b"p":
                raise ConnectionError(f"期待口令报文，收到 {mtype!r}")
            password = payload.split(b"\x00")[0].decode("utf-8", "replace")

            upstream, auth_ok = _open_upstream(
                params, password, self.up_host, self.up_port, self.sslmode)
            client.sendall(auth_ok + _drain_until_ready(upstream))
            note_traffic(True)

            client.settimeout(None)
            upstream.settimeout(None)

            back = threading.Thread(target=_pump, args=(client, upstream), daemon=True)
            back.start()
            _pump(upstream, client)
        except ClientGone:
            pass                                  # 探针/端口探测，正常现象，不记日志
        except Exception as exc:                      # noqa: BLE001 - 统一回错误给应用
            src = peer[0] if peer else "?"
            reason = f"{type(exc).__name__}: {exc}"
            if _is_probe_disconnect(exc):
                # 客户端连上后立刻断开（健康探针/端口探测），回错误报文时
                # 才抛 Broken pipe——不是 GaussDB 连不上，降噪且不进 ERROR。
                log_probe(f"探针连接提前断开（来源 {src}），已忽略", remote_addr=src)
            else:
                note_traffic(False)
                log_failed(f"连接失败（来源 {src}）：{exc}",
                           reason=reason, remote_addr=src)
            try:
                message = str(exc).encode("utf-8")[:200]
                client.sendall(_pack_msg(
                    b"E", b"SERROR\x00C08006\x00M" + message + b"\x00\x00"))
            except Exception:
                pass
        finally:
            for sock in (client, upstream):
                if sock is not None:
                    try:
                        sock.close()
                    except Exception:
                        pass

    def serve(self, server: socket.socket) -> None:
        """在已绑定的监听 socket 上循环接受连接。"""
        while not self._stop.is_set():
            try:
                client, _ = server.accept()
            except OSError:
                continue
            threading.Thread(target=self.handle, args=(client,), daemon=True).start()


# ---------------------------------------------------------------------------
# 端口绑定：先试 36543，被占用则从 30001-39999 随机取
# ---------------------------------------------------------------------------
def _try_bind(port: int) -> socket.socket | None:
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        sock.bind((LISTEN_HOST, port))
        sock.listen(64)
        return sock
    except OSError:
        sock.close()
        return None


def bind_listener(default_port: int = DEFAULT_PORT, attempts: int = 3):
    """返回已 listen 的 socket 与端口。

    独立部署时端口是报备过的固定值，绑不上就让进程退出（K8s 会显示
    CrashLoopBackOff/CreateContainerError），而不是悄悄漂到一个没人申请过的端口。
    """
    for i in range(attempts):
        sock = _try_bind(default_port)
        if sock is not None:
            return sock, default_port
        if i < attempts - 1:
            time.sleep(0.2)          # 上一轮进程退出后的 TIME_WAIT，稍等再试
    if not ALLOW_FALLBACK:
        raise RuntimeError(f"端口 {LISTEN_HOST}:{default_port} 绑定失败，请检查是否被占用或端口未申请")
    low, high = FALLBACK_RANGE
    for _ in range(50):
        port = random.randint(low, high)
        sock = _try_bind(port)
        if sock is not None:
            log(f"端口 {default_port} 被占用，改用 {port}（应用侧已同步）")
            return sock, port
    raise RuntimeError(f"端口 {default_port} 及 {low}-{high} 范围内均无可用端口")


def write_port_file(port: int, path: str = "") -> None:
    path = path or _PORT_FILE
    if not path:
        return                        # 独立部署无需回传端口
    try:
        with open(path, "w", encoding="utf-8") as fh:
            fh.write(str(port))
    except OSError as exc:
        log(f"端口文件写入失败（不影响运行）：{exc}")


def _server_tls_context():
    """监听侧 TLS：证书由 Secret 挂进来，客户端 sslmode=require（不校验证书链）。"""
    if not (TLS_CERT and TLS_KEY):
        return None
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.load_cert_chain(TLS_CERT, TLS_KEY)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    return ctx


def main() -> int:
    # 上游地址优先取代理专用变量：入口脚本拿到端口后会把 GAUSSDB_HOST/PORT
    # 改写成回环给 initContainer 与业务共用，改完这两组变量就不再是真实地址了。
    host = (os.getenv("GAUSSDB_PROXY_UPSTREAM_HOST") or os.getenv("GAUSSDB_HOST", "")).strip()
    port_raw = (os.getenv("GAUSSDB_PROXY_UPSTREAM_PORT") or os.getenv("GAUSSDB_PORT", "8000")).strip()
    sslmode = (os.getenv("GAUSSDB_PROXY_UPSTREAM_SSLMODE") or os.getenv("GAUSSDB_SSLMODE", "require")
               or "require").strip().lower()
    if not host:
        log("未配置 GAUSSDB_HOST，代理退出")
        return 1
    try:
        up_port = int(port_raw)
    except ValueError:
        log(f"GAUSSDB_PORT 非法：{port_raw}，代理退出")
        return 1
    if host in ("127.0.0.1", "localhost"):
        log(f"上游地址 {host} 指向本机，疑似代理回环，已退出以避免自连")
        return 1
    if LISTEN_HOST not in ("127.0.0.1", "localhost", "::1") and not ALLOW_REMOTE:
        log(f"监听地址 {LISTEN_HOST} 不是回环，需同时设置 GAUSSDB_PROXY_ALLOW_REMOTE=1；已退出")
        return 1

    try:
        server, actual_port = bind_listener()
    except RuntimeError as exc:
        log(str(exc))
        return 1
    write_port_file(actual_port)
    log(f"监听 {LISTEN_HOST}:{actual_port} → 上游 {host}:{up_port}"
        f"（上游 sslmode={sslmode}，监听侧 TLS={'开启' if (TLS_CERT and TLS_KEY) else '关闭'}）")
    if LISTEN_HOST not in ("127.0.0.1", "localhost", "::1"):
        log("注意：当前监听非回环地址，请确认 Service 为 ClusterIP 且已用 NetworkPolicy 限制来源")

    tls_ctx = _server_tls_context()
    if tls_ctx is None and LISTEN_HOST not in ("127.0.0.1", "localhost", "::1"):
        log("警告：监听在非回环地址但未配置 TLS 证书，口令会明文过集群网络")
    start_traffic_reporter()
    Proxy(host, up_port, sslmode, tls_ctx).serve(server)
    return 0


if __name__ == "__main__":
    sys.exit(main())
