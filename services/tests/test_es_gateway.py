"""ES 7 / ES 8 统一网关契约：配置解析、版本探测、bulk 报文与错误语义。

这些用例不联网，只校验网关自己产生的请求形状——
ES8 最容易踩的坑是 bulk 里带 type、以及认证/证书没带上，
所以把「发出去的报文」本身作为断言对象。
"""
import base64

import pytest

import es_gateway


@pytest.fixture(autouse=True)
def _clean_env(monkeypatch):
    for k in ("SEARCH_URL", "SEARCH_USER", "SEARCH_PASSWORD", "SEARCH_API_KEY",
              "SEARCH_HOST", "SEARCH_PORT", "SEARCH_SCHEME", "SEARCH_VERSION",
              "SEARCH_INSECURE", "SEARCH_CA_CERT",
              "OPENSEARCH_URL", "OPENSEARCH_HOST", "OPENSEARCH_PORT",
              "OPENSEARCH_SCHEME", "OPENSEARCH_USER", "OPENSEARCH_PASSWORD"):
        monkeypatch.delenv(k, raising=False)


# ---------------- 连接配置解析 ----------------
def test_search_url_wins_over_legacy(monkeypatch):
    monkeypatch.setenv("SEARCH_URL", "http://es8:9200/")
    monkeypatch.setenv("OPENSEARCH_URL", "http://legacy:9200")
    assert es_gateway.resolve_url() == "http://es8:9200"


def test_legacy_host_port_fallback(monkeypatch):
    monkeypatch.setenv("OPENSEARCH_HOST", "old-es")
    monkeypatch.setenv("OPENSEARCH_PORT", "9201")
    monkeypatch.setenv("OPENSEARCH_SCHEME", "http")
    assert es_gateway.resolve_url() == "http://old-es:9201"


def test_basic_auth_from_search_user(monkeypatch):
    monkeypatch.setenv("SEARCH_USER", "elastic")
    monkeypatch.setenv("SEARCH_PASSWORD", "s3cret")
    basic, key = es_gateway._auth_from_env()
    assert basic == ("elastic", "s3cret") and key is None


def test_api_key_takes_precedence(monkeypatch):
    monkeypatch.setenv("SEARCH_API_KEY", "id:key")
    monkeypatch.setenv("SEARCH_USER", "elastic")
    monkeypatch.setenv("SEARCH_PASSWORD", "s3cret")
    basic, key = es_gateway._auth_from_env()
    assert basic is None
    assert base64.b64decode(key).decode() == "id:key"


def test_insecure_and_ca(monkeypatch):
    monkeypatch.setenv("SEARCH_INSECURE", "1")
    assert es_gateway._verify_from_env() is False
    monkeypatch.delenv("SEARCH_INSECURE")
    monkeypatch.setenv("SEARCH_CA_CERT", "/certs/ca.pem")
    assert es_gateway._verify_from_env() == "/certs/ca.pem"


# ---------------- 版本 ----------------
def test_version_forced_by_env(monkeypatch):
    monkeypatch.setenv("SEARCH_VERSION", "8.5.3")
    client = es_gateway.EsClient(url="http://es:9200")
    assert client.version == "8"


def test_version_detected_from_info(monkeypatch):
    client = es_gateway.EsClient(url="http://es:9200")
    monkeypatch.setattr(client, "info", lambda: {"version": {"number": "7.10.2"}})
    assert client.version == "7"


# ---------------- bulk 报文 ----------------
def _capture_bulk(monkeypatch):
    client = es_gateway.EsClient(url="http://es:9200")
    seen = {}

    def fake_send(method, path, body=None, params=None, ignore=(), content=None, head_only=False):
        seen.update({"method": method, "path": path, "content": content})
        return 200, {"items": [{"index": {"_index": "logs-i6000", "_id": "e1", "status": 201}}]}

    monkeypatch.setattr(client, "_send", fake_send)
    return client, seen


def test_bulk_never_sends_type(monkeypatch):
    client, seen = _capture_bulk(monkeypatch)
    es_gateway.bulk(client, [
        {"_index": "logs-i6000", "_id": "e1", "_type": "_doc", "_source": {"a": 1}},
        {"_op_type": "update", "_index": "logs-i6000", "_id": "e2", "doc": {"b": 2}},
        {"_op_type": "delete", "_index": "logs-i6000", "_id": "e3"},
    ])
    assert seen["method"] == "POST" and seen["path"] == "/_bulk"
    assert "_type" not in seen["content"]
    lines = [l for l in seen["content"].strip().split("\n")]
    assert len(lines) == 5          # index: meta+body；update: meta+body；delete: meta
    assert '"doc"' in lines[3]


def test_bulk_reports_error(monkeypatch):
    client = es_gateway.EsClient(url="http://es:9200")
    monkeypatch.setattr(client, "_send", lambda *a, **k: (200, {"items": [
        {"index": {"_index": "logs-i6000", "_id": "e1", "status": 400,
                   "error": {"reason": "mapper_parsing_exception"}}}]}))
    ok, errors = es_gateway.bulk(client, [{"_index": "logs-i6000", "_source": {}}],
                                 raise_on_error=False)
    assert ok == 0 and errors[0]["status"] == 400
    with pytest.raises(es_gateway.SearchError):
        es_gateway.bulk(client, [{"_index": "logs-i6000", "_source": {}}])


# ---------------- 元数据路径 ----------------
def test_alias_calls_hit_expected_paths(monkeypatch):
    client = es_gateway.EsClient(url="http://es:9200")
    calls = []

    def fake_send(method, path, body=None, params=None, ignore=(), content=None, head_only=False):
        calls.append((method, path))
        if method == "HEAD":
            return 404, {}
        return 200, {"logs-i6000-2026.12.01": {"aliases": {}}}

    monkeypatch.setattr(client, "_send", fake_send)
    assert client.indices.exists_alias(name="logs-i6000-write") is False
    assert client.indices.get_alias(name="logs-i6000-write") == {"logs-i6000-2026.12.01": {"aliases": {}}}
    assert ("HEAD", "/_alias/logs-i6000-write") in calls
    assert ("GET", "/_alias/logs-i6000-write") in calls
