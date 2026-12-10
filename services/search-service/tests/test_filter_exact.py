"""精确匹配维度过滤契约：source/host/traceId/status 支持数组，且不改写原值。"""
from app import main


def test_exact_fields_single_value_uses_term():
    must = main.build_must(None, {
        "source": "order-service",
        "host": "node-1",
        "traceId": "trace-1",
        "status": 500,
    }, "i6000")
    assert {"term": {"source": "order-service"}} in must
    assert {"term": {"host": "node-1"}} in must
    assert {"term": {"traceId": "trace-1"}} in must
    assert {"term": {"status": 500}} in must


def test_exact_fields_accept_arrays():
    must = main.build_must(None, {
        "source": ["a-service", "b-service"],
        "host": ["node-1", "node-2"],
        "traceId": ["t1", "t2"],
        "status": [400, 500],
    }, "i6000")
    assert {"terms": {"source": ["a-service", "b-service"]}} in must
    assert {"terms": {"host": ["node-1", "node-2"]}} in must
    assert {"terms": {"traceId": ["t1", "t2"]}} in must
    assert {"terms": {"status": [400, 500]}} in must
    # 数组不能再被塞进 term，否则 ES 直接 400
    assert not any(isinstance(item.get("term", {}).get(k), list) for item in must
                   for k in ("source", "host", "traceId", "status"))


def test_source_with_comma_stays_single_term():
    # 来源名本身可能含逗号，不能被按逗号拆成多值
    must = main.build_must(None, {"source": "svc,a"}, "i6000")
    assert {"term": {"source": "svc,a"}} in must
    assert {"terms": {"source": ["svc", "a"]}} not in must


def test_status_array_keeps_numeric_type():
    must = main.build_must(None, {"status": [500, "404"]}, "i6000")
    status = next(item["terms"]["status"] for item in must if "terms" in item)
    assert status == [500, "404"]
    assert isinstance(status[0], int)
