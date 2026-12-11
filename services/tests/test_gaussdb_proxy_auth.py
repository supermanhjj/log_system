"""GaussDB 认证代理：报文解析与端到端握手回归。

背景：现场 GaussDB-Kernel 在令牌后追加了签名字段，迭代数偏移后移，
旧代码写死 body[72:76]，读到签名字节 → 迭代数每条连接都不同、还超过
auth_iteration_count 上限 → PBKDF2 跑几分钟 → 业务 5 秒超时、代理无失败日志。

本测试用假上游构造三种报文布局，验证自适应解析；再跑一遍完整的
「业务 → 代理 → 上游」握手，确认 proof 正确、日志字段齐全。
"""
from __future__ import annotations

import os
import socket
import struct
import sys
import threading
import time

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

import gaussdb_proxy as gp  # noqa: E402

SALT = "00112233445566778899aabbccddeeff" * 2      # 64 位十六进制
TOKEN = "deadbeef"                                  # 8 位十六进制
PASSWORD = "pw"
ITER = 10000


def _body(signature_len: int = 0, iterations: int = ITER) -> bytes:
    """按 [盐64][令牌8][签名 N][迭代数4] 拼报文，模拟不同内核布局。"""
    return SALT.encode() + TOKEN.encode() + b"\x00" * signature_len + \
        struct.pack("!I", iterations)


def _auth_msg(signature_len: int = 0, iterations: int = ITER,
              stored_method: int = 2) -> bytes:
    body = struct.pack("!I", 10) + struct.pack("!I", stored_method) + \
        _body(signature_len, iterations)
    return b"R" + struct.pack("!I", len(body) + 4) + body


def _rx(sock, n: int) -> bytes:
    buf = b""
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise ConnectionError("对端提前关闭")
        buf += chunk
    return buf


def _rx_msg(sock):
    mtype = _rx(sock, 1)
    (length,) = struct.unpack("!I", _rx(sock, 4))
    return mtype, _rx(sock, length - 4)


def _reset_cache():
    gp._ITER_OFFSET_CACHE = None


# ---------------------------------------------------------------------------
# 解析层：三种布局都要命中真正的迭代数
# ---------------------------------------------------------------------------
def test_parse_standard_layout():
    _reset_cache()
    salt, token, iterations = gp.parse_sha256_challenge(_body(0))
    assert (salt, token, iterations) == (SALT, TOKEN, ITER)
    assert gp._ITER_OFFSET_CACHE == 72


def test_parse_with_32byte_signature():
    """现场形态：令牌后多 32 字节签名，迭代数在 104。"""
    _reset_cache()
    salt, token, iterations = gp.parse_sha256_challenge(_body(32))
    assert (salt, token, iterations) == (SALT, TOKEN, ITER)
    assert gp._ITER_OFFSET_CACHE == 104


def test_parse_with_64byte_signature():
    """老协议 64 字节签名（旧代码用 >=140 兜底成 2048，同样没拿到真值）。"""
    _reset_cache()
    _, _, iterations = gp.parse_sha256_challenge(_body(64, iterations=4096))
    assert iterations == 4096
    assert gp._ITER_OFFSET_CACHE == 136


def test_offset_cached_after_first_parse():
    _reset_cache()
    gp.parse_sha256_challenge(_body(32))
    probed = gp._ITER_OFFSET_CACHE
    gp.parse_sha256_challenge(_body(32, iterations=8192))
    assert gp._ITER_OFFSET_CACHE == probed


def test_reject_out_of_range_iteration():
    """曾经被当合法值的 1647653168：必须拒绝，不能拿去跑 PBKDF2。"""
    _reset_cache()
    body = SALT.encode() + TOKEN.encode() + struct.pack("!I", 1647653168)
    try:
        gp.parse_sha256_challenge(body)
    except ConnectionError as exc:
        assert "找不到合法迭代数" in str(exc) or "超出" in str(exc)
    else:
        raise AssertionError("越界迭代数没有被拒绝")


def test_reject_non_hex_salt():
    _reset_cache()
    body = b"\x01" * 64 + TOKEN.encode() + struct.pack("!I", ITER)
    try:
        gp.parse_sha256_challenge(body)
    except ConnectionError as exc:
        assert "盐" in str(exc)
    else:
        raise AssertionError("非十六进制盐没有被拒绝")


# ---------------------------------------------------------------------------
# 端到端：业务 → 代理 → 假上游
# ---------------------------------------------------------------------------
def _fake_upstream(signature_len: int, seen: dict):
    srv = socket.socket()
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", 0))
    srv.listen(1)
    port = srv.getsockname()[1]

    def run():
        conn, _ = srv.accept()
        try:
            conn.settimeout(5)
            head = _rx(conn, 8)
            msg_len, code = struct.unpack("!II", head)
            if code == 80877103:                 # SSLRequest：回 N，让客户端改发明文 startup
                conn.sendall(b"N")
                msg_len = struct.unpack("!I", _rx(conn, 4))[0]
                _rx(conn, 4)                     # 协议版本
            startup = _rx(conn, msg_len - 8)
            seen["startup"] = startup.decode("utf-8", "replace")
            conn.sendall(_auth_msg(signature_len))
            mtype, payload = _rx_msg(conn)
            assert mtype == b"p"
            proof = payload.split(b"\x00")[0].decode()
            expected = gp.gauss_password_digest(
                PASSWORD, "rfc5802", (SALT, TOKEN, ITER, "sha256"))
            seen["proof_ok"] = proof == expected
            conn.sendall(b"R" + struct.pack("!I", 8) + struct.pack("!I", 0))
            ps = b"server_version\x0014.0\x00"
            conn.sendall(b"S" + struct.pack("!I", len(ps) + 4) + ps)
            conn.sendall(b"K" + struct.pack("!I", 12) + struct.pack("!II", 1, 2))
            conn.sendall(b"Z" + struct.pack("!I", 5) + b"I")
            time.sleep(0.3)
        finally:
            conn.close()
            srv.close()

    threading.Thread(target=run, daemon=True).start()
    return port


def _start_proxy(up_port: int):
    srv = socket.socket()
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", 0))
    srv.listen(8)
    proxy = gp.Proxy("127.0.0.1", up_port, "disable", tls_ctx=None)
    threading.Thread(target=proxy.serve, args=(srv,), daemon=True).start()
    return srv.getsockname()[1]


def _client_handshake(port: int, app_name: str = "ruilog-system") -> bytes:
    sock = socket.create_connection(("127.0.0.1", port), 5)
    sock.settimeout(5)
    startup = struct.pack("!I", 196608)
    for key, value in (("user", "test1"), ("database", "ruilog"),
                       ("application_name", app_name)):
        startup += key.encode() + b"\x00" + value.encode() + b"\x00"
    startup += b"\x00"
    sock.sendall(struct.pack("!I", len(startup) + 4) + startup)

    mtype, payload = _rx_msg(sock)
    assert mtype == b"R" and struct.unpack("!I", payload[:4])[0] == 3
    pwd = PASSWORD.encode() + b"\x00"
    sock.sendall(b"p" + struct.pack("!I", len(pwd) + 4) + pwd)

    seen = b""
    while True:
        mtype, payload = _rx_msg(sock)
        seen += mtype + payload
        if mtype == b"Z":
            break
    sock.close()
    return seen


def test_end_to_end_with_signature_layout():
    _reset_cache()
    seen: dict = {}
    up_port = _fake_upstream(32, seen)
    proxy_port = _start_proxy(up_port)
    _client_handshake(proxy_port)
    assert seen["proof_ok"] is True, "代理算出的认证 proof 与预期不符"
    assert "application_name" in seen["startup"]
    assert "ruilog-system" in seen["startup"]


if __name__ == "__main__":
    for name, fn in sorted(globals().items()):
        if name.startswith("test_") and callable(fn):
            fn()
            print(f"PASS {name}")
