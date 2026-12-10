"""级别过滤契约：单选走 term，多选/逗号串走 terms，不能把数组塞进 term。"""
from app import main


def test_level_single_uses_term():
    must = main.build_must(None, {"level": "ERROR"}, "i6000")
    assert {"term": {"level": "ERROR"}} in must


def test_level_list_uses_terms():
    must = main.build_must(None, {"level": ["WARN", "ERROR"]}, "i6000")
    assert {"terms": {"level": ["WARN", "ERROR"]}} in must
    assert not any(isinstance(item.get("term", {}).get("level"), list) for item in must)


def test_level_comma_string_uses_terms():
    must = main.build_must(None, {"level": "WARN,ERROR"}, "i6000")
    assert {"terms": {"level": ["WARN", "ERROR"]}} in must


def test_level_empty_is_ignored():
    must = main.build_must(None, {"level": ""}, "i6000")
    assert not any("level" in item.get("term", {}) for item in must)
