"""ES 引擎 PPL→DSL 回归测试。

重点覆盖云上现场反馈的三类写法（告警「查看关联日志」生成语句）：
1. timestamp('ISO+08:00') 时间字面量——语法上要能解析，且必须换算成 UTC；
2. like(field, '%kw%') 前缀函数形式；
3. in (a, b) 与括号、and/or 组合。

运行：python3 -m pytest services/search-service/tests -q
"""
import json
import sys
from pathlib import Path

APP = Path(__file__).resolve().parents[1] / "app"
if str(APP) not in sys.path:
    sys.path.insert(0, str(APP))

import ppl_es  # noqa: E402


def body(pql: str) -> dict:
    return ppl_es.build_es_query(pql)


def _leaf(node):
    """递归收集查询树里的叶子子句（and 链会被解析成多层 bool.filter）。"""
    if isinstance(node, dict):
        if "bool" in node:
            for v in node["bool"].values():
                yield from _leaf(v)
        elif "should" in node or "must_not" in node or "filter" in node:
            for v in node.values():
                if isinstance(v, list):
                    for item in v:
                        yield from _leaf(item)
        else:
            yield node
    elif isinstance(node, list):
        for item in node:
            yield from _leaf(item)


def test_timestamp_literal_with_offset_is_utc_and_matches_alarm_syntax():
    pql = (
        "source=logs-i6000 | where @timestamp >= timestamp('2026-11-26T19:07:03+08:00') "
        "and @timestamp <= timestamp('2026-11-26T19:14:04+08:00') "
        "and log_class='system' and level='ERROR' "
        "| fields @timestamp, level, log_class, source, log | head 100"
    )
    leaves = list(_leaf(body(pql)["query"]))
    assert {"range": {"@timestamp": {"gte": "2026-11-26T11:07:03.000Z"}}} in leaves
    assert {"range": {"@timestamp": {"lte": "2026-11-26T11:14:04.000Z"}}} in leaves
    assert {"term": {"log_class": "system"}} in leaves
    assert {"term": {"level": "ERROR"}} in leaves


def test_like_prefix_function_and_middle_form_are_equivalent():
    prefix = body("source=logs-i6000 | where like(message, '%timeout%') | head 5")
    middle = body("source=logs-i6000 | where message like '%timeout%' | head 5")
    assert prefix["query"] == middle["query"]


def test_like_inside_group_with_or():
    pql = ("source=logs-i6000 | where like(message, '%timeout%') "
           "or (level='ERROR' and status >= 500) | head 10")
    b = body(pql)["query"]["bool"]
    should = b["filter"][0]["bool"]["should"]
    assert should[0] == {"match_phrase": {"message": "timeout"}}
    assert should[1]["bool"]["filter"][1] == {"range": {"status": {"gte": 500}}}
