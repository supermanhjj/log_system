"""写入侧韧性契约：连接级失败要重试、语义失败不重试、成功要清掉历史错误。

对应两个线上问题：
1) ES 冷启动时端口代理「先接受再断开」，消费端/别名维护被记成失败，自监测长期 warn；
2) lastError/failed 是累加值，一次瞬时失败会把健康状态永久钉在 warn。
"""
import pytest

from app import index_manager, mq_consumer


class _FakeClient:
    """只实现 ensure_write_target 用到的元数据接口，够走通别名维护。"""

    def __init__(self, fail_times: int = 0, exc: Exception | None = None):
        self.fail_times = fail_times
        self.exc = exc or ConnectionError("Connection aborted.")
        self.indices = self

    def exists(self, **kw):
        return False

    def exists_alias(self, **kw):
        return False

    def delete(self, **kw):
        return None

    def create(self, **kw):
        return None

    def get_alias(self, **kw):
        return {}

    def update_aliases(self, **kw):
        if self.fail_times > 0:
            self.fail_times -= 1
            raise self.exc
        return {"acknowledged": True}


@pytest.fixture(autouse=True)
def _fast_retry(monkeypatch):
    """把重试的等待压到毫秒级，避免单测真的睡十几秒。"""
    monkeypatch.setattr(index_manager, "_RETRY_BASE", 0.001)
    monkeypatch.setattr(index_manager, "_RETRY_MAX", 0.002)
    monkeypatch.setattr(index_manager, "_RETRY_ATTEMPTS", 3)
    monkeypatch.setattr(index_manager, "_FAIL_LOG_INTERVAL", 0)
    index_manager._ready.clear()
    index_manager._fail_log_at.clear()
    mq_consumer.STATS.update({"consumed": 0, "written": 0, "failed": 0,
                              "lastError": None, "lastErrTs": None, "lastOkTs": None})


# ---------------- 分类 ----------------
def test_transient_classification():
    assert index_manager.is_transient(ConnectionError("Connection aborted."))
    assert index_manager.is_transient(Exception(
        "RemoteDisconnected('Remote end closed connection without response')"))
    assert not index_manager.is_transient(Exception("mapper_parsing_exception"))


# ---------------- 重试 ----------------
def test_retry_transient_recovers_after_cold_start():
    calls = {"n": 0}

    def flaky():
        calls["n"] += 1
        if calls["n"] < 3:
            raise ConnectionError("Remote end closed connection without response")
        return "ok"

    assert index_manager.retry_transient(flaky) == "ok"
    assert calls["n"] == 3


def test_retry_transient_does_not_retry_semantic_error():
    calls = {"n": 0}

    def broken():
        calls["n"] += 1
        raise ValueError("illegal_argument_exception")

    with pytest.raises(ValueError):
        index_manager.retry_transient(broken)
    assert calls["n"] == 1


def test_alias_setup_survives_cold_start():
    """连续两次连接失败后第三次成功：应返回写别名而不是降级日期索引。"""
    client = _FakeClient(fail_times=2)
    target = index_manager.ensure_write_target(client, "i6000")
    assert target.endswith("-write")


def test_alias_setup_falls_back_on_semantic_error():
    client = _FakeClient(fail_times=1, exc=ValueError("mapper_parsing_exception"))
    target = index_manager.ensure_write_target(client, "i6000")
    assert target.startswith("logs-i6000-") and not target.endswith("-write")


# ---------------- 成功写入清理历史错误 ----------------
def test_write_batch_clears_last_error(monkeypatch):
    import app.main as main_mod

    monkeypatch.setattr(main_mod, "os_client", object())
    monkeypatch.setattr(index_manager, "ensure_write_target", lambda *a, **k: "logs-i6000-test")
    monkeypatch.setattr(mq_consumer, "es_bulk", lambda client, actions, **kw: (1, []))
    monkeypatch.setattr(mq_consumer.ch_writer, "enabled", lambda: False)

    mq_consumer.STATS["lastError"] = "ConnectionError: boom"
    mq_consumer.STATS["lastErrTs"] = 1

    mq_consumer._write_batch([{"tenant_id": "i6000", "event_id": "e1"}])

    assert mq_consumer.STATS["lastError"] is None
    assert mq_consumer.STATS["lastOkTs"] >= mq_consumer.STATS["lastTs"]
    assert mq_consumer.STATS["written"] == 1
