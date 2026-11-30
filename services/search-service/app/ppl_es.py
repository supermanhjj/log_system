"""PPL → Elasticsearch DSL 转译层（ES 双引擎改造）。

背景：RuiLog 原生检索走 OpenSearch 的 PPL 插件（/_plugins/_ppl）。阿里云 ES、
以及多数云上 Elasticsearch 7/8 没有该插件，检索框的 PPL 语句必须由应用层翻译成
ES DSL 才能跨云执行。

支持的命令子集（与 ChatPPL 规则白名单一致）：
    source / where / fields / stats / sort / head
暂不支持（明确报错，不静默降级）：
    eval / span / case / dedup / top / rename / parse / rex

设计约束：
1. 只读：本模块不生成任何写请求，索引名由调用方按租户强制指定。
2. 语义对齐：时间字段 @timestamp 一律按 date range 处理，字面量保持 ISO8601。
3. 结果形态与 OpenSearch PPL 一致（schema/datarows/total），前端无需改动。
"""

from __future__ import annotations

import re
from datetime import datetime, timezone
from typing import Any, Dict, List, Optional, Tuple


class PPLUnsupported(Exception):
    """语句超出 ES 转译支持范围时抛出，由上层转成 400/501。"""


class PPLSyntaxError(Exception):
    """语句语法错误。"""


# 全文字段：等值/模糊匹配走 match_phrase，避免 text 字段 term 查询恒不命中。
# 与 ingest 索引模板中的 text 字段保持一致。
TEXT_FIELDS = {"message", "content", "raw", "stack", "reason"}

_MAX_HEAD = 10000
_DEFAULT_HEAD = 1000


# ---------------------------------------------------------------------------
# 1. 语句切分
# ---------------------------------------------------------------------------
def split_commands(stmt: str) -> List[str]:
    """按顶层 `|` 切命令，忽略字符串与括号内的竖线。"""
    out, buf, quote, depth = [], [], None, 0
    i = 0
    while i < len(stmt):
        ch = stmt[i]
        if quote:
            buf.append(ch)
            if ch == quote and not (i > 0 and stmt[i - 1] == "\\"):
                quote = None
        elif ch in "'\"":
            quote = ch
            buf.append(ch)
        elif ch == "(":
            depth += 1
            buf.append(ch)
        elif ch == ")":
            depth -= 1
            buf.append(ch)
        elif ch == "|" and depth == 0:
            out.append("".join(buf).strip())
            buf = []
        else:
            buf.append(ch)
        i += 1
    out.append("".join(buf).strip())
    return [c for c in out if c]


# ---------------------------------------------------------------------------
# 2. where 表达式解析（递归下降）
# ---------------------------------------------------------------------------
_TOKEN_RE = re.compile(
    r"""
    (?:'((?:[^'\\]|\\.)*)')              # 单引号字符串
    |(?:"((?:[^"\\]|\\.)*)")             # 双引号字符串
    |([@A-Za-z0-9_.\u4e00-\u9fa5]+)      # 标识符 / 字段名 / 关键字 / 数字
    |(>=|<=|!=|<>)                       # 双字符比较符必须优先匹配
    |([()<>!=,])                         # 标点
    """,
    re.X,
)

_KEYWORDS = {"and", "or", "not", "in", "like", "is", "null", "true", "false"}


def _tokenize(expr: str) -> List[Tuple[str, str]]:
    toks: List[Tuple[str, str]] = []
    pos = 0
    while pos < len(expr):
        ch = expr[pos]
        if ch.isspace():
            pos += 1
            continue
        m = _TOKEN_RE.match(expr, pos)
        if not m:
            raise PPLSyntaxError(f"无法识别的字符 {ch!r}（位置 {pos}）")
        pos = m.end()
        if m.group(1) is not None or m.group(2) is not None:
            toks.append(("str", m.group(1) if m.group(1) is not None else m.group(2)))
        elif m.group(5):  # 标点 + 双字符比较符
            toks.append(("comma", ",") if m.group(5) == "," else ("op", m.group(5)))
        elif m.group(3):
            word = m.group(3)
            # 字段名与其他词区分交给解析器：小写命中关键字的才是关键字
            if word.lower() in _KEYWORDS:
                toks.append(("kw", word.lower()))
            else:
                toks.append(("id", word))
        elif m.group(4):  # 双字符比较符 >= <= != <>
            toks.append(("op", m.group(4)))
        else:  # pragma: no cover - 正则已覆盖
            raise PPLSyntaxError(f"无法解析的片段：{expr[pos:pos + 10]}")
    return toks


class _WhereParser:
    def __init__(self, tokens: List[Tuple[str, str]]):
        self.toks = tokens
        self.i = 0

    def peek(self) -> Optional[Tuple[str, str]]:
        return self.toks[self.i] if self.i < len(self.toks) else None

    def take(self) -> Tuple[str, str]:
        if self.i >= len(self.toks):
            raise PPLSyntaxError("where 表达式意外结束")
        tok = self.toks[self.i]
        self.i += 1
        return tok

    def parse(self) -> Dict[str, Any]:
        node = self.parse_or()
        if self.peek() is not None:
            raise PPLSyntaxError(f"多余的内容：{self.peek()[1]}")
        return node

    def parse_or(self) -> Dict[str, Any]:
        node = self.parse_and()
        while self.peek() == ("kw", "or"):
            self.take()
            node = {"bool": {"should": [node, self.parse_and()], "minimum_should_match": 1}}
        return node

    def parse_and(self) -> Dict[str, Any]:
        node = self.parse_not()
        while self.peek() == ("kw", "and"):
            self.take()
            node = {"bool": {"filter": [node, self.parse_not()]}}
        return node

    def parse_not(self) -> Dict[str, Any]:
        if self.peek() == ("kw", "not"):
            self.take()
            return {"bool": {"must_not": [self.parse_not()]}}
        return self.parse_primary()

    def parse_primary(self) -> Dict[str, Any]:
        nxt = self.peek()
        if nxt == ("op", "("):
            self.take()
            node = self.parse_or()
            if self.peek() != ("op", ")"):
                raise PPLSyntaxError("缺少右括号")
            self.take()
            return node
        # PPL 另一套写法：函数式 like(field, '%kw%')。
        # 告警「查看关联日志」生成的语句用这种前缀形式，必须与中缀 `field like '%kw%'` 等价。
        if (nxt in (("id", "like"), ("kw", "like"))
                and self.i + 1 < len(self.toks) and self.toks[self.i + 1] == ("op", "(")):
            self.take()                       # like
            self.take()                       # (
            field_tok = self.take()
            if field_tok[0] != "id":
                raise PPLSyntaxError("like() 的第一个参数必须是字段名")
            if self.peek() in (("comma", ","), ("op", ",")):
                self.take()
            pat = self.take()
            if pat[0] != "str":
                raise PPLSyntaxError("like() 的第二个参数必须是字符串")
            if self.peek() != ("op", ")"):
                raise PPLSyntaxError("like() 缺少右括号")
            self.take()
            return _like_query(field_tok[1], pat[1])
        return self.parse_cmp()

    def _next_is_lparen(self) -> bool:
        # take() 已把当前 token 消费掉，self.i 指向的就是紧随其后的 token
        return self.peek() == ("op", "(")

    def parse_cmp(self) -> Dict[str, Any]:
        field_tok = self.take()
        if field_tok[0] != "id":
            raise PPLSyntaxError(f"期望字段名，实际是 {field_tok[1]!r}")
        field = field_tok[1]

        nxt = self.peek()
        if nxt == ("kw", "is"):
            self.take()
            negate = False
            if self.peek() == ("kw", "not"):
                self.take()
                negate = True
            if self.peek() != ("kw", "null"):
                raise PPLSyntaxError("is 之后只支持 null / not null")
            self.take()
            exists = {"exists": {"field": field}}
            return {"bool": {"must_not": [exists]}} if negate else exists

        if nxt == ("kw", "like"):
            self.take()
            val = self.take()
            if val[0] != "str":
                raise PPLSyntaxError("like 之后必须是字符串")
            return _like_query(field, val[1])

        if nxt == ("kw", "not"):
            # not in
            self.take()
            if self.peek() != ("kw", "in"):
                raise PPLSyntaxError("not 之后只支持 in")
            self.take()
            values = self._value_list()
            return {"bool": {"must_not": [{"terms": {field: values}}]}}

        if nxt == ("kw", "in"):
            self.take()
            return {"terms": {field: self._value_list()}}

        op_tok = self.take()
        if op_tok[0] != "op" or op_tok[1] not in {"=", "!=", "<>", ">", ">=", "<", "<="}:
            raise PPLSyntaxError(f"不支持的比较符 {op_tok[1]!r}")
        val_tok = self.take()
        if val_tok[0] not in ("str", "id"):
            raise PPLSyntaxError(f"比较右侧不支持 {val_tok[1]!r}")
        if val_tok[0] == "id" and self._next_is_lparen():
            # 时间/日期字面量：timestamp('2026-11-26T17:33:06+08:00') / date('...')
            # 告警关联查询按 ISO（带本地偏移）生成，这里取括号内字符串原样交给 range 查询，
            # ES 与 OpenSearch 都能按绝对时刻解析。
            if val_tok[1].lower() not in {"timestamp", "date", "datetime"}:
                raise PPLSyntaxError(f"不支持的函数 {val_tok[1]!r}")
            self.take()                       # (
            arg = self.take()
            if arg[0] != "str":
                raise PPLSyntaxError(f"{val_tok[1]}() 的参数必须是字符串")
            if self.peek() in (("comma", ","), ("op", ",")):  # 允许 timestamp('...', 时区)
                self.take()
                tz = self.take()
                if tz[0] != "str":
                    raise PPLSyntaxError(f"{val_tok[1]}() 的时区参数必须是字符串")
            if self.peek() != ("op", ")"):
                raise PPLSyntaxError(f"{val_tok[1]}() 缺少右括号")
            self.take()
            return _compare(field, op_tok[1], arg[1])
        value = _coerce(val_tok[1])
        return _compare(field, op_tok[1], value)

    def _value_list(self) -> List[Any]:
        if self.peek() != ("op", "("):
            single = self.take()
            return [_coerce(single[1])]
        self.take()
        values: List[Any] = []
        while True:
            tok = self.take()
            if tok == ("op", ")"):
                break
            if tok == ("comma", ","):
                continue
            values.append(_coerce(tok[1]))
            if self.peek() == ("op", ")"):
                self.take()
                break
            if self.peek() not in (("comma", ","), ("op", ")")) and self.peek() is not None:
                # 例如 in (a b)：PPL 不允许省略逗号
                raise PPLSyntaxError("in 列表必须以逗号分隔")
        return values


def _coerce(raw: str) -> Any:
    low = raw.lower()
    if low == "true":
        return True
    if low == "false":
        return False
    if low == "null":
        return None
    if re.fullmatch(r"-?\d+", raw):
        return int(raw)
    if re.fullmatch(r"-?\d+\.\d+", raw):
        return float(raw)
    return raw


def _like_query(field: str, pattern: str) -> Dict[str, Any]:
    """LIKE 语义近似：两侧 %% 视为包含。

    text 字段用 match_phrase（分词后可命中中文/英文句子片段），keyword 字段用 wildcard。
    """
    wildcard = pattern.replace("%", "*").replace("_", "?")
    if field in TEXT_FIELDS:
        return {"match_phrase": {field: pattern.strip("%")}}
    return {"wildcard": {field: {"value": wildcard, "case_insensitive": True}}}


def _compare(field: str, op: str, value: Any) -> Dict[str, Any]:
    if value is None:
        exists = {"exists": {"field": field}}
        return exists if op == "=" else {"bool": {"must_not": [exists]}}

    if op in ("=", "!=", "<>"):
        if field in TEXT_FIELDS and isinstance(value, str):
            q: Dict[str, Any] = {"match_phrase": {field: value}}
        else:
            q = {"term": {field: value}}
        return {"bool": {"must_not": [q]}} if op in ("!=", "<>") else q

    rng = {">": "gt", ">=": "gte", "<": "lt", "<=": "lte"}[op]
    return {"range": {field: {rng: _date_aware(field, value)}}}


def _date_aware(field: str, value: Any) -> Any:
    """@timestamp 统一成 UTC ISO（ES date 字段按 UTC 存）。

    除带 Z 的 ISO 外，还要处理带时区偏移的字面量（告警关联查询生成的是 +08:00）：
    必须先 astimezone(UTC) 再格式化，否则 15:00+08:00 会被当成 15:00Z，
    查询窗口整体偏移 8 小时，表现为「语句能跑但一条日志都查不到」。
    """
    if field != "@timestamp" or not isinstance(value, str):
        return value
    try:
        dt = datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError:
        return value
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=timezone.utc)
    return dt.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.%f")[:-3] + "Z"


def parse_where(expr: str) -> Dict[str, Any]:
    return _WhereParser(_tokenize(expr)).parse()


# ---------------------------------------------------------------------------
# 3. 命令解析与 DSL 组装
# ---------------------------------------------------------------------------
_STATS_METRIC = re.compile(
    r"(count|avg|sum|min|max|dc)\s*\(\s*([^)]*?)\s*\)(?:\s*(?:as)\s*([@\w\u4e00-\u9fa5]+))?",
    re.I,
)

_SORT_RE = re.compile(r"([@\w.\u4e00-\u9fa5]+)(?:\s+(asc|desc|a|d))?", re.I)
# 时间粒度聚合：stats count() by span(@timestamp, 5m) → date_histogram
_SPAN_RE = re.compile(r"span\s*\(\s*([@\w.]+)\s*,\s*([0-9]+\s*[smhdw])\s*\)", re.I)


def build_es_query(stmt: str, default_size: int = _DEFAULT_HEAD) -> Dict[str, Any]:
    """把一条 PPL 语句转成 ES _search 请求体（不含索引名）。

    返回 {"query":..., "size":..., "sort":..., "_source":..., "aggs":..., "meta":...}
    meta 记录 stats 维度/指标，供结果还原使用。
    """
    cmds = split_commands(stmt)
    if not cmds:
        raise PPLSyntaxError("PPL 语句为空")

    filters: List[Dict[str, Any]] = []
    source_fields: Optional[List[str]] = None
    sort_spec: List[Dict[str, Any]] = []
    size: Optional[int] = None
    stats_spec: Optional[Dict[str, Any]] = None
    meta_fields: List[str] = []

    first = cmds[0]
    m_source = re.match(r"source\s*=\s*([@\w.\-*]+)", first, re.I)
    if m_source:
        rest = first[m_source.end():].strip().lstrip("|").strip()
        cmds = ([rest] if rest else []) + cmds[1:]
    elif re.match(r"source\b", first, re.I):
        raise PPLSyntaxError("source 命令必须写成 source=<索引或模式>")

    for cmd in cmds:
        verb, _, body = cmd.partition(" ")
        verb = verb.strip().lower()
        body = body.strip()

        if verb in ("eval", "span", "case", "dedup", "top", "rename", "parse", "rex", "lookup"):
            raise PPLUnsupported(
                f"ES 引擎暂不支持 `{verb}` 命令，请改用 where / stats / fields / sort / head")
        if verb == "where":
            if not body:
                raise PPLSyntaxError("where 缺少条件")
            filters.append(parse_where(body))
        elif verb == "search":
            # search 关键字：按 message 全文匹配
            filters.append({"match_phrase": {"message": body}})
        elif verb == "fields":
            source_fields = [f.strip() for f in body.split(",") if f.strip()]
            meta_fields = source_fields
        elif verb == "stats":
            if stats_spec is not None:
                raise PPLUnsupported("暂不支持多条 stats 串联")
            stats_spec = _parse_stats(body)
        elif verb == "sort":
            for part in body.split(","):
                mm = _SORT_RE.match(part.strip())
                if not mm:
                    raise PPLSyntaxError(f"无法解析 sort 子句：{part!r}")
                order = (mm.group(2) or "asc").lower()
                order = "desc" if order.startswith("d") else "asc"
                sort_spec.append({mm.group(1): {"order": order}})
        elif verb == "head":
            mm = re.match(r"(\d+)", body)
            if not mm:
                raise PPLSyntaxError("head 后必须是数字")
            size = min(int(mm.group(1)), _MAX_HEAD)
        else:
            raise PPLUnsupported(f"ES 引擎不支持命令 `{verb}`")

    body: Dict[str, Any] = {
        "query": {"bool": {"filter": filters}} if filters else {"match_all": {}},
        "track_total_hits": True,
    }

    if stats_spec:
        body["size"] = 0
        body["aggs"] = stats_spec["aggs"]
        body["meta"] = {"stats": stats_spec}
        return body

    body["size"] = size if size is not None else default_size
    if sort_spec:
        body["sort"] = sort_spec
    if source_fields:
        body["_source"] = source_fields
    if meta_fields:
        body["meta"] = {"fields": meta_fields}
    return body


def _parse_stats(body: str) -> Dict[str, Any]:
    """`stats count() as total, avg(duration) by level, host` → composite 聚合。"""
    parts = re.split(r"\bby\b", body, maxsplit=1, flags=re.I)
    metric_part = parts[0].strip()
    dim_part = parts[1].strip() if len(parts) > 1 else ""

    metrics: List[Dict[str, Any]] = []
    for seg in _split_top(metric_part, ","):
        seg = seg.strip()
        if not seg:
            continue
        mm = _STATS_METRIC.fullmatch(seg)
        if not mm:
            raise PPLUnsupported(f"暂不支持 stats 函数：{seg}")
        fn = mm.group(1).lower()
        arg = mm.group(2).strip()
        alias = mm.group(3) or (f"{fn}_{arg}" if arg and arg != "*" else fn)
        metrics.append({"fn": fn, "arg": arg, "alias": alias})

    dims = [d.strip() for d in _split_top(dim_part, ",") if d.strip()]
    if not metrics:
        raise PPLSyntaxError("stats 至少需要一个聚合函数")
    if any(not d for d in dims):
        raise PPLSyntaxError("stats by 子句存在空维度")

    # 时间粒度：span(@timestamp, 5m) → date_histogram。
    # 只支持「span 单独作为维度」：混着普通字段分组需要嵌套聚合，
    # 语义容易和 OpenSearch PPL 产生偏差，宁可明确拒绝也不给错结果。
    span = None
    for d in dims:
        m_span = _SPAN_RE.fullmatch(d)
        if m_span:
            if len(dims) != 1:
                raise PPLUnsupported(
                    "span 时间粒度目前只支持单独分组，"
                    "例如 `stats count() by span(@timestamp, 5m)`；"
                    "如需同时按字段分组，请拆成两条查询")
            span = {"field": m_span.group(1), "interval": m_span.group(2).replace(" ", "")}

    aggs: Dict[str, Any] = {}
    if span:
        aggs = {"timebuckets": {
            "date_histogram": {
                "field": span["field"],
                "fixed_interval": span["interval"],
                "min_doc_count": 0,
            },
            "aggs": _metric_aggs(metrics),
        }}
        return {"aggs": aggs, "metrics": metrics, "dims": [], "span": span}
    if dims:
        sources = [{d.replace("@", "at"): {"terms": {"field": d, "missing_bucket": True}}}
                   for d in dims]
        inner = _metric_aggs(metrics)
        aggs = {
            "groupby": {
                "composite": {"size": 1000, "sources": sources},
                "aggs": inner,
            }
        }
    else:
        aggs = {"all": {"global": {}, "aggs": _metric_aggs(metrics)}}

    return {"aggs": aggs, "metrics": metrics, "dims": dims}


def _metric_aggs(metrics: List[Dict[str, Any]]) -> Dict[str, Any]:
    aggs: Dict[str, Any] = {}
    for m in metrics:
        fn, arg, alias = m["fn"], m["arg"], m["alias"]
        if fn == "count":
            if arg and arg != "*":
                aggs[alias] = {"value_count": {"field": arg}}
            else:
                # count() / count(*) 直接用桶的 doc_count，不额外建聚合
                continue
        elif fn in ("avg", "sum", "min", "max"):
            if not arg:
                raise PPLSyntaxError(f"{fn} 需要字段参数")
            aggs[alias] = {fn: {"field": arg}}
        elif fn == "dc":
            aggs[alias] = {"cardinality": {"field": arg, "precision_threshold": 10000}}
    return aggs


def _split_top(text: str, sep: str) -> List[str]:
    out, buf, quote, depth = [], [], None, 0
    i = 0
    while i < len(text):
        ch = text[i]
        if quote:
            buf.append(ch)
            if ch == quote:
                quote = None
        elif ch in "'\"":
            quote = ch
            buf.append(ch)
        elif ch == "(":
            depth += 1
            buf.append(ch)
        elif ch == ")":
            depth -= 1
            buf.append(ch)
        elif ch == sep and depth == 0:
            out.append("".join(buf))
            buf = []
        else:
            buf.append(ch)
        i += 1
    out.append("".join(buf))
    return out


# ---------------------------------------------------------------------------
# 4. 结果还原：ES 响应 → OpenSearch PPL 形态
# ---------------------------------------------------------------------------
_FIELD_TYPE_MAP = {
    "@timestamp": "timestamp",
    "level": "string",
}


def to_ppl_shape(resp: Dict[str, Any], es_body: Dict[str, Any]) -> Dict[str, Any]:
    """把 ES _search 响应还原成 {schema, datarows, total}。"""
    meta = es_body.get("meta") or {}
    if meta.get("stats"):
        return _stats_rows(resp, meta["stats"])

    hits = (resp.get("hits") or {}).get("hits") or []
    names: List[str] = list(meta.get("fields") or [])
    sources: List[Dict[str, Any]] = []
    for h in hits:
        src = h.get("_source") or {}
        sources.append(src)
        for k in src:
            if k not in names:
                names.append(k)
    if not names:
        names = ["message"]
    rows = [[_normalize_value(src.get(n)) for n in names] for src in sources]
    schema = [{"name": n, "type": _FIELD_TYPE_MAP.get(n, "string")} for n in names]
    total = ((resp.get("hits") or {}).get("total") or {})
    total = total.get("value") if isinstance(total, dict) else total
    return {"schema": schema, "datarows": rows, "total": total or 0}


def _stats_rows(resp: Dict[str, Any], spec: Dict[str, Any]) -> Dict[str, Any]:
    metrics: List[Dict[str, Any]] = spec["metrics"]
    dims: List[str] = spec["dims"]
    span = spec.get("span")

    if span:
        names = [span["field"]] + [m["alias"] for m in metrics]
        schema = [{"name": span["field"], "type": "timestamp"}]
        schema += [{"name": m["alias"],
                    "type": "long" if m["fn"] in ("count", "dc") else "double"}
                   for m in metrics]
        rows: List[List[Any]] = []
        buckets = ((resp.get("aggregations") or {}).get("timebuckets") or {}).get("buckets") or []
        for b in buckets:
            row: List[Any] = [b.get("key_as_string") or b.get("key")]
            for m in metrics:
                if m["fn"] == "count" and m["arg"] in ("", "*"):
                    row.append(b.get("doc_count", 0))
                else:
                    row.append(_normalize_value((b.get(m["alias"]) or {}).get("value")))
            rows.append(row)
        return {"schema": schema, "datarows": rows, "total": len(rows)}
    names = dims + [m["alias"] for m in metrics]
    schema = [{"name": d, "type": _FIELD_TYPE_MAP.get(d, "string")} for d in dims]
    schema += [{"name": m["alias"],
                "type": "long" if m["fn"] in ("count", "dc") else "double"}
               for m in metrics]
    rows: List[List[Any]] = []

    def emit(bucket: Dict[str, Any], key: Dict[str, Any]) -> None:
        row: List[Any] = []
        for d in dims:
            k = d.replace("@", "at")
            row.append(_normalize_value(key.get(k)))
        for m in metrics:
            if m["fn"] == "count" and m["arg"] in ("", "*"):
                row.append(bucket.get("doc_count", 0))
            else:
                val = (bucket.get(m["alias"]) or {}).get("value")
                row.append(_normalize_value(val))
        rows.append(row)

    aggs = resp.get("aggregations") or {}
    if dims:
        buckets = (aggs.get("groupby") or {}).get("buckets") or []
        for b in buckets:
            emit(b, b.get("key") or {})
    else:
        allb = aggs.get("all") or {}
        emit(allb, {})
    return {"schema": schema, "datarows": rows, "total": len(rows)}


def _normalize_value(v: Any) -> Any:
    if isinstance(v, list):
        return ",".join(str(x) for x in v)
    return v
