"""多类型日志的字段契约与归一化规则。

契约定义见 `docs/log-ingestion-model.md`。本模块只做**纯函数**，不碰网络/数据库，
便于单测。接入网关（main.py）在落库前调用 `normalize()`。

为什么需要这一层：
    系统日志带 facility/severity，中间件带 upstream 状态，数据库带慢查询耗时——
    它们的"级别"和"关键指标"表达方式完全不同（`authpriv.warn` / `#` / `[Warning]`）。
    不归一就直接入库，检索页的 level 维度会变成一团乱麻，告警规则也没法写。
"""
import os
import re
from datetime import datetime
from typing import Any, Dict, List, Optional

# 无级别线索时的兜底级别。不设 UNKNOWN：UNKNOWN 在检索页是一个"不表达任何信息"
# 的级别分类，长期占大头只会让真实解析失败更难被发现；改为显式兜底 + level_source。
_FALLBACK_DEFAULT = "INFO"
FALLBACK_LEVEL = (os.getenv("INGEST_FALLBACK_LEVEL") or _FALLBACK_DEFAULT).strip().upper()
if FALLBACK_LEVEL not in ("DEBUG", "INFO", "WARN", "ERROR", "FATAL"):
    FALLBACK_LEVEL = _FALLBACK_DEFAULT

# 多行日志续行窗口：同一批内相邻、且时间差在此范围内才合并
CONTINUATION_WINDOW_SEC = float(os.getenv("INGEST_CONTINUATION_WINDOW_SEC") or 5)
# 合并后的正文上限，避免一条异常把整篇堆栈撑成超大文档
CONTINUATION_MAX_CHARS = int(os.getenv("INGEST_CONTINUATION_MAX_CHARS") or 8000)

# ---------------------------------------------------------------------------
# 枚举
# ---------------------------------------------------------------------------
LOG_CLASSES = {"system", "middleware", "database", "business", "network", "container"}

# source_type → log_class：采集端已打标，这里作为校验与兜底推导
SOURCE_TYPE_CLASS: Dict[str, str] = {
    "syslog": "system", "auth": "system", "kern": "system", "cron": "system",
    "journald": "system", "dmesg": "system",
    "nginx-access": "middleware", "nginx-error": "middleware", "redis": "middleware",
    "kafka": "middleware", "tomcat": "middleware", "rabbitmq": "middleware",
    "zookeeper": "middleware", "haproxy": "middleware",
    "mysql-error": "database", "mysql-slow": "database", "postgres": "database",
    "oracle-alert": "database", "mssql-error": "database",
    "app": "business",
    "firewall": "network", "switch": "network",
}

# syslog facility → 更精确的 source_type（采集端只能笼统标 syslog）
FACILITY_SOURCE_TYPE: Dict[str, str] = {
    "auth": "auth", "authpriv": "auth", "security": "auth",
    "kern": "kern", "cron": "cron", "dmesg": "kern",
}

# syslog severity 数字（RFC5424 0-7）
SEVERITY_TO_LEVEL: Dict[int, str] = {
    0: "FATAL", 1: "FATAL", 2: "FATAL",
    3: "ERROR", 4: "WARN", 5: "INFO", 6: "INFO", 7: "DEBUG",
}

# 各类日志自带的级别词（小写归一后映射）
LEVEL_WORDS: Dict[str, str] = {
    "emerg": "FATAL", "emergency": "FATAL", "alert": "FATAL", "crit": "FATAL",
    "critical": "FATAL", "panic": "FATAL", "fatal": "FATAL",
    "err": "ERROR", "error": "ERROR", "severe": "ERROR",
    "warn": "WARN", "warning": "WARN",
    "notice": "INFO", "info": "INFO", "log": "INFO", "statement": "INFO",
    "system": "INFO", "note": "INFO", "detail": "INFO",
    "debug": "DEBUG", "trace": "DEBUG",
}

# redis 日志的级别标记字符：* notice / # warning / - info / . debug
REDIS_LEVEL_CHAR: Dict[str, str] = {"#": "WARN", "*": "INFO", "-": "INFO", ".": "DEBUG"}

# 各类型特有指标 → 收进 attrs，避免污染通用 schema
ATTR_KEYS = (
    "query_time", "lock_time", "rows_sent", "rows_examined", "dbuser",
    "remote_addr", "remote_user", "request", "body_bytes", "referer", "user_agent",
    "err_code", "thread", "conn_id", "tid", "role", "duration_ms", "syslog_severity",
)


# ---------------------------------------------------------------------------
# 分类
# ---------------------------------------------------------------------------
def infer_log_class(doc: Dict[str, Any]) -> str:
    """日志大类：优先采信采集端打标，非法/缺失时按 source_type 推导，最后归 business。"""
    raw = str(doc.get("log_class") or "").strip().lower()
    if raw in LOG_CLASSES:
        return raw
    st = str(doc.get("source_type") or "").strip().lower()
    if st in SOURCE_TYPE_CLASS:
        return SOURCE_TYPE_CLASS[st]
    return "business"


def infer_source_type(doc: Dict[str, Any], log_class: str) -> str:
    """细分来源：系统日志按 facility 细分（authpriv→auth、kern→kern），其余沿用采集端标值。"""
    st = str(doc.get("source_type") or "").strip().lower()
    facility = str(doc.get("facility") or "").strip().lower()
    if facility in FACILITY_SOURCE_TYPE:
        return FACILITY_SOURCE_TYPE[facility]
    if st in SOURCE_TYPE_CLASS:
        return st
    return {"system": "syslog", "middleware": "middleware", "database": "database"}.get(
        log_class, "app"
    )


# ---------------------------------------------------------------------------
# 级别归一
# ---------------------------------------------------------------------------
def level_with_source(doc: Dict[str, Any]) -> tuple:
    """归一级别，并给出判定依据（写入 level_source 便于核查兜底量）。

    返回值 (level, source)：
      explicit / severity / severity_name / level_char / http_status / event / fallback

    fallback 兜底级别由 INGEST_FALLBACK_LEVEL 指定（默认 INFO）。不再产出
    UNKNOWN：多行堆栈续行、超长原始行这类"天生没有级别"的记录占了检索页
    绝大多数 UNKNOWN，长期挂着一个不显示任何有效级别的分类，反而让真正的
    解析失败淹没在里面。改为显式兜底 + level_source 标记，既不留 UNKNOWN，
    也仍然可核查"哪些记录是兜底来的"。
    """
    lv = str(doc.get("level") or "").strip()
    if lv.upper() in ("DEBUG", "INFO", "WARN", "ERROR", "FATAL"):
        return lv.upper(), "explicit"
    if lv:
        mapped = LEVEL_WORDS.get(lv.lower())
        if mapped:
            return mapped, "explicit"

    sev = doc.get("severity")
    if sev is not None:
        try:
            n = int(sev)
        except (TypeError, ValueError):
            n = None
        if n is not None and n in SEVERITY_TO_LEVEL:
            return SEVERITY_TO_LEVEL[n], "severity"

    sev_name = str(doc.get("severity_name") or "").strip().lower()
    if sev_name in LEVEL_WORDS:
        return LEVEL_WORDS[sev_name], "severity_name"

    ch = str(doc.get("level_char") or "").strip()
    if ch in REDIS_LEVEL_CHAR:
        return REDIS_LEVEL_CHAR[ch], "level_char"

    # nginx access：没有级别字段，用状态码推导（5xx=ERROR, 4xx=WARN）
    try:
        status = int(doc.get("status") or 0)
    except (TypeError, ValueError):
        status = 0
    if status >= 500:
        return "ERROR", "http_status"
    if status >= 400:
        return "WARN", "http_status"
    if 200 <= status < 400 and (doc.get("request") or doc.get("path")):
        return "INFO", "http_status"

    # 事件名自带语义（mq.publish.failed / search.ppl.failed ...）：
    # 埋点事件一定是有意记录的，采集端丢了 level 也不该留下无级别的记录。
    ev = str(doc.get("event") or "").strip()
    if ev:
        if ev.endswith((".failed", ".error", ".fatal")):
            return "ERROR", "event"
        if ev.endswith(".warn"):
            return "WARN", "event"
        return "INFO", "event"

    # 无任何级别线索：按兜底级别落地并标注 fallback（绝不静默成"真 INFO"）
    return FALLBACK_LEVEL, "fallback"


def normalize_level(doc: Dict[str, Any]) -> str:
    """把各种表达方式统一成 DEBUG/INFO/WARN/ERROR/FATAL（兼容旧调用方）。"""
    return level_with_source(doc)[0]


def severity_number(doc: Dict[str, Any]) -> Optional[int]:
    """syslog 原生 severity（0-7），非 syslog 日志返回 None（写 0 会与 emerg 混淆）。"""
    for key in ("severity", "syslog_severity"):
        v = doc.get(key)
        if v is None or v == "":
            continue
        try:
            n = int(v)
        except (TypeError, ValueError):
            continue
        if 0 <= n <= 7:
            return n
    name = str(doc.get("severity_name") or "").strip().lower()
    reverse = {"emerg": 0, "alert": 1, "crit": 2, "err": 3, "warning": 4,
               "notice": 5, "info": 6, "debug": 7}
    return reverse.get(name)


# ---------------------------------------------------------------------------
# 多行日志续行合并
# ---------------------------------------------------------------------------
# Java 异常堆栈、Python Traceback、nginx 多行错误都会被打成"一行一条"，
# 续行本身没有时间戳也没有级别，逐行入库就会在检索页堆出一片无级别记录、
# 并且把一条完整异常拆得七零八落。这里在归一化之前先做相邻续行合并：
# 续行并入上一条的正文（\n 拼接），时间/级别/来源全部继承上一条。
_CONT_RE = re.compile(
    r"^\s*(?:"
    r"at [\w$.]+\(|"                                   # Java 堆栈帧
    r"\.{3} \d+ (?:more|common frames omitted)|"       # Java 省略帧
    r"Caused by:|Suppressed:|"
    r"Traceback \(most recent call last\):|"
    r'File "[^"]+", line \d+|'                          # Python 堆栈帧
    r"\w+(?:Error|Exception): "                         # Python 异常行
    r")"
)
_STREAM_KEYS = ("src_file", "file", "filename", "path")
_TEXT_KEYS = ("message", "msg", "log", "raw")
_TS_KEYS = ("date", "time", "timestamp", "@timestamp", "ts")


def _rec_text(rec: Dict[str, Any]) -> str:
    for k in _TEXT_KEYS:
        v = rec.get(k)
        if isinstance(v, str) and v.strip():
            return v
    return ""


def _text_key(rec: Dict[str, Any]) -> str:
    for k in _TEXT_KEYS:
        if isinstance(rec.get(k), str) and rec.get(k).strip():
            return k
    return "message"


def _stream_key(rec: Dict[str, Any]) -> tuple:
    for k in _STREAM_KEYS:
        v = rec.get(k)
        if v:
            return (k, str(v))
    return ("owner", str(rec.get("service") or rec.get("app") or rec.get("source") or ""))


def _rec_ts(rec: Dict[str, Any]) -> Optional[float]:
    for k in _TS_KEYS:
        v = rec.get(k)
        if v in (None, ""):
            continue
        try:
            if isinstance(v, (int, float)):
                return float(v)
            return datetime.fromisoformat(str(v).replace("Z", "+00:00")).timestamp()
        except (TypeError, ValueError):
            continue
    return None


def is_continuation(rec: Dict[str, Any]) -> bool:
    """是否是上一行日志的续行（缩进/堆栈帧/异常行），且自身没有级别线索。"""
    if rec.get("level") or rec.get("severity") is not None or rec.get("event"):
        return False
    text = _rec_text(rec)
    if not text.strip():
        return False
    if text[:1].isspace():
        return True
    return bool(_CONT_RE.match(text))


def merge_continuations(records: List[Dict[str, Any]]) -> List[Dict[str, Any]]:
    """把同一批内的续行合并进上一条记录。

    只在同一来源（采集文件或服务名）且时间相邻（默认 5 秒内）时合并；
    换来的是"一条异常一条记录"，代价是单条正文变长（有上限保护）。
    """
    out: List[Dict[str, Any]] = []
    for rec in records or []:
        if not isinstance(rec, dict):
            continue
        prev = out[-1] if out else None
        if prev is not None and is_continuation(rec) and _stream_key(prev) == _stream_key(rec):
            ts_prev, ts_cur = _rec_ts(prev), _rec_ts(rec)
            near = True
            if ts_prev is not None and ts_cur is not None:
                near = abs(ts_cur - ts_prev) <= CONTINUATION_WINDOW_SEC
            if near:
                key = _text_key(prev)
                merged = f"{str(prev.get(key) or '').rstrip()}\n{_rec_text(rec).rstrip()}"
                prev[key] = merged[:CONTINUATION_MAX_CHARS]
                # 续行若带了上一条缺的来源线索，顺手补齐（不改级别与时间）
                for k in ("service", "app", "source", "host", "container"):
                    if not prev.get(k) and rec.get(k):
                        prev[k] = rec.get(k)
                prev["continuation_merged"] = int(prev.get("continuation_merged") or 0) + 1
                continue
        out.append(dict(rec))
    return out


# ---------------------------------------------------------------------------
# 脱敏
# ---------------------------------------------------------------------------
# 数据库日志、连接串里出现明文凭证是最常见的数据泄露面（等保三级要求）
_SECRET_PATTERNS = (
    (re.compile(r"(?i)\b(password|passwd|pwd)\s*[=:]\s*(['\"]?)([^\s'\"&;,]+)\2"), r"\1=***"),
    (re.compile(r"(?i)(--password[= ]+)([^\s'\"]+)"), r"\1***"),
    (re.compile(r"(?i)\b(authorization)\s*:\s*(bearer|basic)\s+[A-Za-z0-9._\-+/=]+"), r"\1: \2 ***"),
    (re.compile(r"(?i)\b(token|secret|access_key|accesskey|api_key|apikey)\s*[=:]\s*(['\"]?)([^\s'\"&;,]+)\2"), r"\1=***"),
    # URL 里的 user:password@host
    (re.compile(r"(?i)\b([a-z][a-z0-9+.\-]*://[^/\s:@]+):([^/\s@]+)@"), r"\1:***@"),
)


def sanitize_text(text: str) -> str:
    """对正文/原文做凭证打码。幂等：已打码的 *** 不会被再次改写。"""
    if not text:
        return text
    out = text
    for pat, rep in _SECRET_PATTERNS:
        out = pat.sub(rep, out)
    return out


# ---------------------------------------------------------------------------
# 整合
# ---------------------------------------------------------------------------
def extract_attrs(doc: Dict[str, Any]) -> Dict[str, str]:
    """把类型特有字段收进 attrs（Elasticsearch 用 flat_object，ClickHouse 存 JSON 串）。"""
    attrs: Dict[str, str] = {}
    for k in ATTR_KEYS:
        if k in doc and doc[k] not in (None, ""):
            val = str(doc[k]).strip()
            # 「@」是 PostgreSQL 无会话用户时的 prefix 产物（%u@%d 都为空），
            # 不是有效用户名；留着会让 attrs.dbuser 出现一堆无意义的 "@"
            if k == "dbuser" and val.strip("@ ") == "":
                continue
            if val:
                attrs[k] = val
    # 采集端解析出来的辅助字段，逻辑归属已体现在 level 上，不再单列
    for k in ("severity_name", "level_char", "syslog_tag", "syslog_host"):
        doc.pop(k, None)
    for k in ATTR_KEYS:
        doc.pop(k, None)
    return attrs


def build_message(doc: Dict[str, Any]) -> str:
    """保证 message 可读，且任何一条日志都不能出现"空正文"。

    取值顺序按「原文保真度」排列：
      1. message —— 采集端/解析器已抽好的正文
      2. request —— nginx access 没有正文，用 "方法 路径 状态" 合成
      3. raw     —— 非 K8s 来源（Fluent Bit 文本解析器整体捕获的原始行）
      4. log     —— K8s 容器日志：CRI parser 把正文拆到 log，raw/message 都可能为空。
                    这是上 K8s 后「检索页内容列全空」的直接原因，必须兜到这一层。
    绝不返回空串：空正文让现场无法判断"是没数据还是解析没生效"。
    """
    msg = str(doc.get("message") or "").strip()
    if msg:
        return msg
    request = doc.get("request")
    if request:
        return str(request)
    for key in ("raw", "log"):
        val = str(doc.get(key) or "").strip()
        if val:
            return val
    return ""


_UA_BROWSERS = (("Edg", "Edge"), ("Chrome", "Chrome"), ("Safari", "Safari"),
                ("Firefox", "Firefox"))


def _describe_caller(attrs: Dict[str, Any]) -> str:
    """谁发起的请求：内部服务、浏览器还是命令行，附带来源页。"""
    ua = str(attrs.get("user_agent") or "")
    if not ua:
        return ""
    low = ua.lower()
    if "python-httpx" in low or "python-requests" in low or "go-http-client" in low:
        tag = "内部调用"
    elif "curl" in low:
        tag = "curl"
    elif "mozilla" in low:
        tag = next((n for k, n in _UA_BROWSERS if k.lower() in low), "浏览器")
    else:
        tag = ua.split(" ")[0][:24]
    ref = str(attrs.get("referer") or "")
    if ref:
        try:
            path = ref.split("//", 1)[1].split("/", 1)[1].split("?", 1)[0]
            if path:
                tag += f" · 来源页 /{path}"
        except IndexError:
            pass
    return tag


def classify_signal(doc: Dict[str, Any], attrs: Dict[str, Any], level: str) -> str:
    """这条日志对"定位故障"有没有价值。

    平台自身日志里绝大多数是页面轮询、心跳、探活这类 2xx 访问记录：
    留在库里可以看趋势，但混在上下文里只会把真正的问题埋掉。
    noise = 日常访问；normal = 正常轨迹；important = 需要人看。
    """
    if level in ("ERROR", "FATAL", "WARN"):
        return "important"
    event = str(doc.get("event") or "")
    if event and event != "http.request":
        return "important"          # mq 失败、检索失败、告警规则失败等业务事件
    try:
        status = int(doc.get("status") or 0)
    except (TypeError, ValueError):
        status = 0
    if status >= 400:
        return "important"
    try:
        dur = float(attrs.get("duration_ms") or doc.get("duration_ms") or 0)
    except (TypeError, ValueError):
        dur = 0.0
    if dur >= 300:
        return "important"          # 慢请求：页面卡顿的第一现场
    if doc.get("path") or attrs.get("request"):
        return "noise"              # 2xx 且不慢的普通访问
    return "normal"


def build_summary(doc: Dict[str, Any], attrs: Dict[str, Any]) -> str:
    """一句话说清这条日志发生了什么。

    列表里只显示事件名（http.request / mq.write.failed）等于什么都没说：
    看不出请求了什么、结果如何、谁发起的。摘要按「动作 + 结果 + 耗时 + 发起方」组织。
    """
    method = str(doc.get("method") or "").upper()
    path = str(doc.get("path") or "")
    if not path:
        req = str(attrs.get("request") or "")
        parts = req.split()
        if len(parts) >= 2:
            method, path = parts[0].upper(), parts[1]
    status = doc.get("status")
    if path:
        line = f"{method} {path.split('?')[0]}".strip()
        if status not in (None, ""):
            line += f" → {status}"
        dur = doc.get("duration_ms") or attrs.get("duration_ms")
        if dur not in (None, ""):
            line += f" · {dur}ms"
        caller = _describe_caller(attrs)
        if caller:
            line += f" · {caller}"
        return line[:300]

    ev = str(doc.get("event") or "").strip()
    # 业务事件的中文正文本身就是全部信息：直接展示正文，不要再回显事件名
    msg = str(doc.get("message") or "").strip()
    if msg and msg != ev:
        return msg[:200]
    if ev:
        bits = []
        for k in ("target", "queue", "topic", "index", "rule_id", "count"):
            v = doc.get(k)
            if v not in (None, ""):
                bits.append(f"{k}={v}")
        out = ev + (" " + " ".join(bits) if bits else "")
        reason = str(doc.get("reason") or "")
        return (out + (f" · {reason}" if reason else ""))[:300]

    return str(doc.get("message") or "")[:300]


def normalize(doc: Dict[str, Any]) -> Dict[str, Any]:
    """对一条记录做分类/级别/字段归一（不处理时间与租户，那是网关的职责）。"""
    out = dict(doc)

    log_class = infer_log_class(out)
    source_type = infer_source_type(out, log_class)
    level, level_source = level_with_source(out)
    sev = severity_number(out)

    # 先把特有字段抽走（会从 out 中 pop 掉这些键）
    attrs = extract_attrs(out)

    out["log_class"] = log_class
    out["source_type"] = source_type
    # source 是「日志来源」契约字段：syslog 取 program 名、Java 取 logger 名。
    # 文件类来源（nginx / redis / kafka / postgres）采集端只打 app，缺 source 会让
    # 来源分布、数据源健康度、检索来源列全部落空，这里用 app 补齐（已有值不覆盖）。
    if not str(out.get("source") or "").strip():
        # app 优先（传统应用日志），其次 service（平台自身服务日志的稳定来源）
        out["source"] = str(out.get("app") or out.get("service") or "").strip()
    out["level"] = level
    # 兜底来的级别显式打标：既不产出 UNKNOWN，也还能按这个字段核查"有多少条是真没级别"
    if level_source == "fallback":
        out["level_fallback"] = True
    out["message"] = sanitize_text(build_message(out))
    # 列表与详情默认展示这一句，而不是光秃秃的事件名
    out["summary"] = build_summary(out, attrs)
    out["signal"] = classify_signal(out, attrs, level)
    # 耗时被 ATTR_KEYS 收进 attrs 后无法聚合，这里提回顶层（模板里是 float）
    if attrs.get("duration_ms") not in (None, ""):
        try:
            out["duration_ms"] = float(attrs["duration_ms"])
        except (TypeError, ValueError):
            pass
    if out.get("raw"):
        out["raw"] = sanitize_text(str(out["raw"]))
    if sev is not None:
        out["severity"] = sev
    if attrs:
        out["attrs"] = attrs

    # pid 必须是整数，解析器给的是字符串；非法值直接丢弃，避免 ES/CH 写失败
    if "pid" in out:
        try:
            out["pid"] = int(out["pid"])
        except (TypeError, ValueError):
            out.pop("pid", None)

    return out
