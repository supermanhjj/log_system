"""日志空间契约：索引名反解租户、容量单位、索引名白名单。"""
import re

import pytest

from app import storage


def test_index_tenant_handles_daily_index_write_alias_and_plain_index():
    assert storage.index_tenant("logs-i6000-2026.11.20") == "i6000"
    assert storage.index_tenant("logs-i6000") == "i6000"
    assert storage.index_tenant("logs-i6000-write") == "i6000"
    assert storage.index_tenant("logs-a-b-2026.11.20") == "a-b"
    assert storage.index_tenant("top_queries-2026.11.20") == ""


def test_fmt_bytes_switches_units():
    assert storage.fmt_bytes(0) == "0 B"
    assert storage.fmt_bytes(1023) == "1023 B"
    assert storage.fmt_bytes(1536) == "2 KB"  # B/KB 取整，MB 起保留两位
    assert storage.fmt_bytes(19 * 1024 ** 2) == "19.00 MB"
    assert storage.fmt_bytes(5 * 1024 ** 3) == "5.00 GB"


def test_trend_unit_follows_magnitude():
    assert storage.trend_unit(19 * 1024 ** 2) == ("MB", float(storage.MB))
    assert storage.trend_unit(2 * storage.GB) == ("GB", float(storage.GB))


def test_index_name_whitelist_blocks_path_and_injection():
    rx = re.compile(storage.INDEX_NAME_RE)
    assert rx.match("logs-i6000-2026.11.20")
    assert rx.match("logs-i6000")
    for bad in ("logs-../etc/passwd", "logs-i6000;drop", "*", "logs-i6000,logs-x"):
        assert rx.match(bad) is None


def test_quota_input_rejects_negative():
    from pydantic import ValidationError

    assert storage.QuotaIn(quotaGB=0).quotaGB == 0
    with pytest.raises(ValidationError):
        storage.QuotaIn(quotaGB="abc")


class _FakeIndices:
    def __init__(self, log):
        self.log = log
        self.exists_value = False
        self.created = []

    def exists(self, index, **kw):
        return self.exists_value

    def create(self, index, body=None, **kw):
        self.created.append((index, body))
        return {}

    def get_alias(self, name=None, ignore=None, **kw):
        return {}

    def update_aliases(self, body, **kw):
        return {}

    def put_settings(self, index, body, **kw):
        self.log.append(("put_settings", index, body))
        return {}


class _FakeTransport:
    def __init__(self, log):
        self.log = log

    def perform_request(self, method, path, body=None, params=None, **kw):
        self.log.append((method, path, body, params))
        if path.startswith("/_cat/indices"):
            return [{"index": "logs-a-2026.12.01"}, {"index": "logs-b-2026.12.01"}]
        return {}


class _FakeClient:
    def __init__(self):
        self.log = []
        self.indices = _FakeIndices(self.log)
        self.transport = _FakeTransport(self.log)


def test_retention_policy_has_no_warm_phase_for_short_retention():
    assert "warm" not in storage._ilm_policy_body(1)["policy"]["phases"]
    assert "warm" not in storage._ilm_policy_body(2)["policy"]["phases"]
    assert storage._ilm_policy_body(7)["policy"]["phases"]["delete"]["min_age"] == "7d"
    assert storage._ilm_policy_body(7)["policy"]["phases"]["warm"]["min_age"] == "2d"


def test_apply_retention_binds_existing_daily_indices(monkeypatch):
    fake = _FakeClient()
    monkeypatch.setattr(storage, "os_client", lambda: fake)

    out = storage.apply_detail_retention(7)

    paths = [entry[1] for entry in fake.log if entry[0] == "PUT"]
    assert f"/_ilm/policy/{storage.RETENTION_POLICY_ID}" in paths
    assert fake.log[0][0] == "PUT"
    # 策略写完必须立刻把存量索引绑上，否则界面成功、数据不删
    assert any(entry[0] == "put_settings" and entry[1] == storage.DETAIL_INDEX_PATTERN
               for entry in fake.log)
    assert out["boundIndices"] == 2
    assert out["mechanism"] == "ILM"


def test_new_tenant_index_carries_lifecycle_setting(monkeypatch):
    fake = _FakeClient()
    monkeypatch.setattr(storage, "os_client", lambda: fake)

    assert storage.ensure_tenant_index("acme") is True
    created = fake.indices.created
    assert created, "租户开通必须建当天索引"
    body = created[0][1]
    assert body["settings"]["index.lifecycle.name"] == storage.RETENTION_POLICY_ID


def test_clickhouse_status_marks_not_applicable_when_engine_off(monkeypatch):
    monkeypatch.setattr(storage, "CH_ACTIVE", False)
    storage._CH_STATUS.clear()

    status = storage.clickhouse_status()

    assert status["enabled"] is False
    assert status["engine"] == "none"
    assert "AGG_ENGINE" in status["reason"]


def test_clickhouse_status_reports_down_when_configured_but_unreachable(monkeypatch):
    monkeypatch.setattr(storage, "CH_ACTIVE", True)

    def _boom(sql, timeout=30):
        raise RuntimeError("Connection refused")

    storage._CH_STATUS.clear()
    monkeypatch.setattr(storage, "_ch_query", _boom)

    status = storage.clickhouse_status(force=True)

    assert status["enabled"] is False
    assert "不可用" in status["reason"]
    assert "Connection refused" in status["reason"]
    storage._CH_STATUS.clear()
