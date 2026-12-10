"""字段契约（docs/log-ingestion-model.md）：分类 / 级别 / 特有字段 / 脱敏 / 正文兜底。"""
from app import log_schema


# ---------------- 级别归一 ----------------
def test_level_explicit_and_word_forms():
    assert log_schema.normalize_level({"level": "ERROR"}) == "ERROR"
    assert log_schema.normalize_level({"level": "err"}) == "ERROR"
    assert log_schema.normalize_level({"level": "warning"}) == "WARN"
    assert log_schema.normalize_level({"level": "trace"}) == "DEBUG"


def test_level_from_syslog_severity_numbers():
    assert log_schema.normalize_level({"severity": 0}) == "FATAL"
    assert log_schema.normalize_level({"severity": "4"}) == "WARN"
    # 越界 severity 不再是 UNKNOWN 分类，走兜底级别（来源标记为 fallback）
    assert log_schema.normalize_level({"severity": 9}) == log_schema.FALLBACK_LEVEL
    assert log_schema.level_with_source({"severity": 9})[1] == "fallback"


def test_level_from_redis_char_and_http_status():
    assert log_schema.normalize_level({"level_char": "#"}) == "WARN"
    assert log_schema.normalize_level({"status": 503}) == "ERROR"
    assert log_schema.normalize_level({"status": "404"}) == "WARN"
    # 只有状态码、没有请求路径：不是 HTTP 访问记录，按兜底处理而不是猜成 INFO
    assert log_schema.normalize_level({"status": 200}) == log_schema.FALLBACK_LEVEL
    assert log_schema.normalize_level({"status": 200, "path": "/a"}) == "INFO"


def test_level_without_hint_falls_back_and_is_marked():
    # 不产出 UNKNOWN：兜底级别 + level_fallback 标记，保证仍可核查兜底量
    assert log_schema.normalize_level({}) == log_schema.FALLBACK_LEVEL
    doc = log_schema.normalize({"message": "一堆没有级别的原始行"})
    assert doc["level"] == log_schema.FALLBACK_LEVEL
    assert doc["level_fallback"] is True
    # 有明确级别线索时不打兜底标记
    assert "level_fallback" not in log_schema.normalize({"level": "WARN", "message": "x"})


def test_event_name_grading_covers_gaussdb_proxy_events():
    # 代理结构化后 event 名带语义后缀，判级不能再落 UNKNOWN
    assert log_schema.normalize_level({"event": "gaussdb_proxy.connect.failed"}) == "ERROR"
    assert log_schema.normalize_level({"event": "gaussdb_proxy.probe.disconnect"}) == "INFO"
    assert log_schema.normalize_level({"event": "gaussdb_proxy.info"}) == "INFO"


def test_severity_number_keeps_zero_distinct_from_missing():
    assert log_schema.severity_number({"severity": 0}) == 0
    assert log_schema.severity_number({"severity": "7"}) == 7
    assert log_schema.severity_number({"severity": 8}) is None
    assert log_schema.severity_number({}) is None
    assert log_schema.severity_number({"severity_name": "err"}) == 3


# ---------------- 分类 / 来源 ----------------
def test_infer_log_class_prefers_explicit_then_source_type():
    assert log_schema.infer_log_class({"log_class": "system"}) == "system"
    assert log_schema.infer_log_class({"log_class": "bogus", "source_type": "mysql-slow"}) == "database"
    assert log_schema.infer_log_class({}) == "business"


def test_infer_source_type_uses_facility_first():
    assert log_schema.infer_source_type({"facility": "authpriv"}, "system") == "auth"
    assert log_schema.infer_source_type({"source_type": "nginx-access"}, "middleware") == "nginx-access"
    assert log_schema.infer_source_type({}, "database") == "database"


# ---------------- 特有字段 ----------------
def test_extract_attrs_moves_and_pops_type_specific_fields():
    doc = {"thread": "t-1", "rows_sent": 10, "dbuser": "@", "level": "INFO"}
    attrs = log_schema.extract_attrs(doc)
    assert attrs == {"thread": "t-1", "rows_sent": "10"}
    assert "thread" not in doc and "rows_sent" not in doc


# ---------------- 脱敏 ----------------
def test_sanitize_masks_credentials_and_is_idempotent():
    assert log_schema.sanitize_text("password=abc123") == "password=***"
    assert log_schema.sanitize_text("Authorization: Bearer abc.def.ghi") == "Authorization: Bearer ***"
    assert log_schema.sanitize_text("connect postgres://user:pwd123@db:5432/app") == (
        "connect postgres://user:***@db:5432/app")
    once = log_schema.sanitize_text("token=abcdef")
    assert once == "token=***"
    assert log_schema.sanitize_text(once) == once


# ---------------- 正文 ----------------
def test_build_message_fallback_order():
    assert log_schema.build_message({"message": "m"}) == "m"
    assert log_schema.build_message({"request": "GET / 500"}) == "GET / 500"
    assert log_schema.build_message({"raw": "r"}) == "r"
    assert log_schema.build_message({"log": "k8s-body"}) == "k8s-body"
    assert log_schema.build_message({}) == ""


def test_normalize_composes_contract_fields():
    doc = {"app": "nginx", "level": "err", "pid": "123", "message": "", "log": "boom"}
    out = log_schema.normalize(doc)
    assert out["level"] == "ERROR"
    assert out["source"] == "nginx"
    assert out["message"] == "boom"
    assert out["pid"] == 123


def test_normalize_drops_invalid_pid_without_losing_record():
    out = log_schema.normalize({"pid": "abc", "message": "x", "level": "INFO"})
    assert "pid" not in out
    assert out["message"] == "x"


def test_normalize_masks_message_and_raw():
    out = log_schema.normalize({"message": "password=hunter2", "raw": "token=abc", "level": "INFO"})
    assert out["message"] == "password=***"
    assert out["raw"] == "token=***"


# ---------------- 多行续行合并 ----------------
def test_java_stack_trace_lines_merge_into_error_record():
    recs = [
        {"src_file": "/var/log/a.log", "level": "ERROR", "message": "下单失败 java.lang.NullPointerException", "date": 1000},
        {"src_file": "/var/log/a.log", "message": "    at com.sgcc.i6000.order.service.OrderService.submit(OrderService.java:142)", "date": 1000},
        {"src_file": "/var/log/a.log", "message": "Caused by: java.sql.SQLException: 连接超时", "date": 1001},
        {"src_file": "/var/log/a.log", "level": "INFO", "message": "下一条正常日志", "date": 1002},
    ]
    out = log_schema.merge_continuations(recs)
    assert len(out) == 2
    assert out[0]["level"] == "ERROR"
    assert "at com.sgcc" in out[0]["message"]
    assert "Caused by" in out[0]["message"]
    assert out[0]["continuation_merged"] == 2
    assert out[1]["message"] == "下一条正常日志"


def test_continuation_does_not_cross_streams_or_time_window():
    recs = [
        {"src_file": "/var/log/a.log", "level": "ERROR", "message": "boom", "date": 1000},
        {"src_file": "/var/log/b.log", "message": "    at other.Stream(x.java:1)", "date": 1000},
        {"src_file": "/var/log/a.log", "message": "    at too.Late(y.java:2)", "date": 1100},
    ]
    out = log_schema.merge_continuations(recs)
    # 不同来源、超出时间窗口都不合并（宁可多一条，也不把两条无关日志串起来）
    assert len(out) == 3
    # 单独留下的续行也不会变成 UNKNOWN
    assert all(r.get("level") != "UNKNOWN" for r in out)


def test_continuation_with_explicit_level_is_kept_separate():
    recs = [
        {"src_file": "/var/log/a.log", "level": "ERROR", "message": "boom", "date": 1000},
        {"src_file": "/var/log/a.log", "level": "WARN", "message": "  padding with level", "date": 1000},
    ]
    assert len(log_schema.merge_continuations(recs)) == 2
