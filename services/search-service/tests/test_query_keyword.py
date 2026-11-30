"""关键字检索契约：默认不搜原始整行、多个词必须同时命中。"""
import copy

from fastapi import BackgroundTasks

from app import main


def test_keyword_uses_content_fields_and_requires_all_terms():
    must = main.build_must(None, {"keyword": "ORD-20261120-9534"}, "i6000")
    keyword = next(item["multi_match"] for item in must if "multi_match" in item)

    assert keyword["query"] == "ORD-20261120-9534"
    assert keyword["operator"] == "and"
    assert keyword["fields"] == ["message", "source", "host", "traceId"]
    assert "log" not in keyword["fields"]
    assert "raw" not in keyword["fields"]


def test_keyword_fulltext_adds_log_only_on_fallback():
    must = main.build_must(None, {"keyword": "NullPointerException"}, "i6000",
                           keyword_fulltext=True)
    keyword = next(item["multi_match"] for item in must if "multi_match" in item)

    assert keyword["operator"] == "and"
    assert keyword["fields"] == ["message", "source", "host", "traceId", "log"]


def test_query_sends_fixed_keyword_dsl(monkeypatch):
    sent = []
    calls = {"n": 0}

    def fake_search(index, body):
        calls["n"] += 1
        sent.append({"index": index, "body": body})
        return {
            "took": 9,
            "hits": {
                "total": {"value": 1, "relation": "eq"},
                "hits": [{
                    "_id": "doc-1",
                    "_source": {
                        "@timestamp": "2026-11-26T13:39:54.066Z",
                        "message": "failed order ORD-20261120-9534",
                    },
                }],
            },
        }

    monkeypatch.setattr(main, "client", type("FakeClient", (), {"search": staticmethod(fake_search)})())
    monkeypatch.setattr(main, "resolve_tenant", lambda identity, requested: "i6000")
    monkeypatch.setattr(main, "tenant_directory", lambda: [])
    monkeypatch.setattr(main, "source_aliases", lambda tenant: {})

    req = main.QueryReq(
        tenant="i6000",
        filters={"keyword": "ORD-20261120-9534"},
        page=1,
        pageSize=20,
    )
    result = main.query(req, BackgroundTasks(), identity={"role_key": "ops"})

    assert result["total"] == 1
    assert calls["n"] == 1
    assert sent[0]["index"] == "logs-i6000"
    must = sent[0]["body"]["query"]["bool"]["must"]
    keyword = next(item["multi_match"] for item in must if "multi_match" in item)
    assert keyword["operator"] == "and"
    assert keyword["fields"] == ["message", "source", "host", "traceId"]


def test_query_falls_back_to_log_when_message_has_no_hit(monkeypatch):
    sent = []

    def fake_search(index, body):
        sent.append(copy.deepcopy(body))
        if len(sent) == 1:
            return {"took": 3, "hits": {"total": {"value": 0}, "hits": []}}
        return {
            "took": 12,
            "hits": {
                "total": {"value": 1},
                "hits": [{
                    "_id": "doc-stack",
                    "_source": {
                        "@timestamp": "2026-11-26T13:39:54.066Z",
                        "message": "failed to submit order",
                    },
                }],
            },
        }

    monkeypatch.setattr(main, "client", type("FakeClient", (), {"search": staticmethod(fake_search)})())
    monkeypatch.setattr(main, "resolve_tenant", lambda identity, requested: "i6000")
    monkeypatch.setattr(main, "tenant_directory", lambda: [])
    monkeypatch.setattr(main, "source_aliases", lambda tenant: {})

    req = main.QueryReq(
        tenant="i6000",
        filters={"keyword": "NullPointerException"},
        page=1,
        pageSize=20,
    )
    result = main.query(req, BackgroundTasks(), identity={"role_key": "ops"})

    assert result["total"] == 1
    assert len(sent) == 2
    first_kw = next(item["multi_match"] for item in sent[0]["query"]["bool"]["must"] if "multi_match" in item)
    second_kw = next(item["multi_match"] for item in sent[1]["query"]["bool"]["must"] if "multi_match" in item)
    assert "log" not in first_kw["fields"]
    assert second_kw["fields"] == ["message", "source", "host", "traceId", "log"]
    assert second_kw["operator"] == "and"
