"""统一结构化日志层：所有服务 stdout 输出单行 JSON，便于平台自采、检索与告警。

设计原则：
1. **只写 stdout**：容器日志即数据源，不落本地文件，避免多副本与磁盘占用；
2. **单行 JSON**：一条日志一行，采集器/解析器无需多行合并；
3. **必备字段**：ts / level / service / host / trace_id / tenant / message，
   异常额外带 error.type / error.stack；
4. **请求级关联**：HTTP 中间件为每个请求生成 trace_id 并回写响应头 X-Trace-Id，
   同一请求链路上的业务日志共享该 trace_id；
5. **降噪**：/health、/metrics 探活请求默认不记 INFO，避免淹没业务日志；
6. **不落敏感信息**：只记录路径、状态码、耗时，不记录请求体与鉴权头。

各服务用法（main.py 顶部）：

    _SERVICES_DIR = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
    if _SERVICES_DIR not in sys.path:
        sys.path.insert(0, _SERVICES_DIR)
    from log_setup import setup_logging, install_http_logging, get_logger

    setup_logging("ingest-service")
    app = FastAPI(...)
    install_http_logging(app, "ingest-service")
    log = get_logger(__name__)

日志字段约定（与平台解析规则对齐）：
    source     = service 名（写入时由采集器按容器名/服务名赋值）
    level      = INFO / WARNING / ERROR
    tenant_id  = 当前租户，未识别为 "-"
    trace_id   = 请求链路追踪
    event      = 业务事件名，如 mq.consume.failed / search.slow_query
    duration_ms= 耗时（HTTP 请求或业务操作）
"""
from __future__ import annotations

import json
import logging
import os
import socket
import sys
import threading
import time
import uuid
from contextvars import ContextVar
from typing import Any, Dict, Optional

trace_id_var: ContextVar[str] = ContextVar("trace_id", default="-")
tenant_var: ContextVar[str] = ContextVar("tenant", default="-")

_HOST = os.getenv("HOSTNAME") or socket.gethostname() or "-"
_NOISY_PATHS = ("/health", "/healthz", "/metrics", "/ready", "/live")
# 采集入口自身：成功请求静默（否则采集器写日志 → 日志又被采集，形成自激）；
# 失败仍要留痕，但按服务实例节流，避免持续故障时把日志通道打爆。
_FEEDBACK_PATHS = ("/ingest/collector",)
_FEEDBACK_THROTTLE_SEC = 10.0
_feedback_ts = 0.0
_feedback_lock = threading.Lock()


def _feedback_should_log() -> bool:
    global _feedback_ts
    now = time.time()
    with _feedback_lock:
        if now - _feedback_ts < _FEEDBACK_THROTTLE_SEC:
            return False
        _feedback_ts = now
        return True
_EXTRA_FIELDS = (
    "event", "duration_ms", "path", "method", "status", "tenant", "count",
    "target", "reason", "queue", "index", "rule_id", "consumer", "retry",
    "backend", "service_name", "topic", "stage",
    "summary", "remote_addr", "user_agent", "referer", "caller",
    "hits", "user", "ip", "rules", "fired", "rejected", "result",
)


class JsonFormatter(logging.Formatter):
    """把 LogRecord 序列化成单行 JSON。"""

    def __init__(self, service: str):
        super().__init__()
        self.service = service

    def format(self, record: logging.LogRecord) -> str:
        payload: Dict[str, Any] = {
            "ts": time.strftime("%Y-%m-%dT%H:%M:%S", time.gmtime(record.created))
                  + ".%03dZ" % int(record.msecs),
            "level": record.levelname,
            "service": self.service,
            "host": _HOST,
            "logger": record.name,
            "trace_id": trace_id_var.get(),
            "tenant_id": tenant_var.get(),
            "message": record.getMessage(),
        }
        for key in _EXTRA_FIELDS:
            value = getattr(record, key, None)
            if value is not None:
                payload[key] = value
        if record.exc_info:
            exc_type, exc_value, _ = record.exc_info
            payload["error"] = {
                "type": getattr(exc_type, "__name__", str(exc_type)),
                "detail": str(exc_value)[:500],
                "stack": self.formatException(record.exc_info)[-2000:],
            }
        return json.dumps(payload, ensure_ascii=False, default=str)


def setup_logging(service: str, level: Optional[str] = None) -> None:
    """初始化 root logger：stdout + JSON，并接管 uvicorn 的默认输出。"""
    log_level = (level or os.getenv("LOG_LEVEL") or "INFO").upper()
    root = logging.getLogger()
    for handler in list(root.handlers):
        root.removeHandler(handler)
    handler = logging.StreamHandler(sys.stdout)
    handler.setFormatter(JsonFormatter(service))
    root.addHandler(handler)
    root.setLevel(getattr(logging, log_level, logging.INFO))

    # uvicorn 自带的 access/error logger 交给 root，避免出现两种格式；
    # access 日志由 install_http_logging 的中间件替代（带 trace_id 与耗时）。
    for name in ("uvicorn", "uvicorn.error"):
        lg = logging.getLogger(name)
        lg.handlers = []
        lg.propagate = True
        lg.setLevel(getattr(logging, log_level, logging.INFO))
    access = logging.getLogger("uvicorn.access")
    access.handlers = []
    access.propagate = False
    access.disabled = True

    # 第三方库降噪
    for name in ("httpx", "httpcore", "urllib3", "elastic_transport"):
        logging.getLogger(name).setLevel(logging.WARNING)

    # 历史代码里仍有 print() 输出，直接打到 stdout 会混进非 JSON 行、破坏解析。
    # 统一捕获为 JSON 日志（logger=print），保证一行一条、字段完整。
    if os.getenv("LOG_CAPTURE_PRINT", "1").strip().lower() not in ("0", "false", "no", "off"):
        import builtins

        if not getattr(builtins.print, "_ruilog_captured", False):
            def _print_to_log(*args, **kwargs):  # noqa: ANN001
                text = " ".join(str(a) for a in args)
                logging.getLogger("print").info(text, extra={"event": "app.print"})

            _print_to_log._ruilog_captured = True  # type: ignore[attr-defined]
            builtins.print = _print_to_log  # type: ignore[assignment]


def get_logger(name: str) -> logging.Logger:
    return logging.getLogger(name)


def _is_noisy(path: str) -> bool:
    return any(path.startswith(p) for p in _NOISY_PATHS)


def install_http_logging(app, service: str) -> None:
    """给 FastAPI 挂请求日志中间件：trace_id、租户、状态码、耗时、异常堆栈。"""
    from fastapi import Request
    from fastapi.responses import JSONResponse

    log = logging.getLogger(f"{service}.http")

    @app.middleware("http")
    async def _http_log_middleware(request: Request, call_next):
        incoming = request.headers.get("x-trace-id") or request.headers.get("x-request-id")
        trace_id = (incoming or uuid.uuid4().hex)[:32]
        tenant = (
            request.headers.get("x-tenant")
            or request.query_params.get("tenant")
            or "-"
        )[:64]
        token_trace = trace_id_var.set(trace_id)
        token_tenant = tenant_var.set(tenant)
        started = time.perf_counter()
        try:
            response = await call_next(request)
        except Exception as exc:  # noqa: BLE001
            duration = round((time.perf_counter() - started) * 1000, 1)
            log.error(
                "http.request.failed",
                exc_info=exc,
                extra={
                    "event": "http.request.failed",
                    "path": request.url.path,
                    "method": request.method,
                    "status": 500,
                    "duration_ms": duration,
                    "reason": str(exc)[:200],
                },
            )
            trace_id_var.reset(token_trace)
            tenant_var.reset(token_tenant)
            raise
        duration = round((time.perf_counter() - started) * 1000, 1)
        status = getattr(response, "status_code", 200)
        response.headers["X-Trace-Id"] = trace_id
        is_feedback = request.url.path.startswith(_FEEDBACK_PATHS)
        if is_feedback and status < 400:
            pass
        elif is_feedback and not _feedback_should_log():
            pass
        elif not _is_noisy(request.url.path):
            if status >= 500:
                level = logging.ERROR
            elif status >= 400:
                level = logging.WARNING
            else:
                level = logging.INFO
            log.log(
                level,
                "http.request",
                extra={
                    "event": "http.request",
                    "path": request.url.path,
                    "method": request.method,
                    "status": status,
                    "duration_ms": duration,
                    # 「谁请求谁」靠这三项：来源 IP、客户端类型、来源页
                    "remote_addr": (request.client.host if request.client else "")[:64],
                    "user_agent": request.headers.get("user-agent", "")[:200],
                    "referer": request.headers.get("referer", "")[:200],
                },
            )
        trace_id_var.reset(token_trace)
        tenant_var.reset(token_tenant)
        return response

    @app.exception_handler(Exception)
    async def _unhandled_exception(request: Request, exc: Exception):
        # 兜底：未捕获异常必须留下堆栈，不能只留一个 500 状态码
        log.error(
            "http.unhandled",
            exc_info=exc,
            extra={"event": "http.unhandled", "path": request.url.path, "method": request.method},
        )
        return JSONResponse(status_code=500, content={"detail": "internal server error"})


def log_event(logger: logging.Logger, event: str, level: int = logging.INFO, **fields: Any) -> None:
    """业务埋点入口：log_event(log, "mq.consume.failed", queue=q, reason=r)。"""
    extra = {"event": event}
    extra.update({k: v for k, v in fields.items() if v is not None})
    logger.log(level, event, extra=extra)
