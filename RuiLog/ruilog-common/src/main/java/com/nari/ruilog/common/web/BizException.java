package com.nari.ruilog.common.web;

/**
 * 业务异常：由 GlobalExceptionHandler 统一转换成 FastAPI 风格的 {"detail": "..."}。
 * 保留与 Python 版一致的 HTTP 状态码语义，前端无需改动。
 */
public class BizException extends RuntimeException {

    private final int status;
    /** 限流时建议的重试间隔（秒），0 表示不返回 Retry-After。 */
    private final int retryAfterSeconds;

    public BizException(int status, String message) {
        this(status, message, 0);
    }

    public BizException(int status, String message, int retryAfterSeconds) {
        super(message);
        this.status = status;
        this.retryAfterSeconds = Math.max(0, retryAfterSeconds);
    }

    public static BizException badRequest(String message) {
        return new BizException(400, message);
    }

    public static BizException unauthorized(String message) {
        return new BizException(401, message);
    }

    public static BizException forbidden(String message) {
        return new BizException(403, message);
    }

    public static BizException notFound(String message) {
        return new BizException(404, message);
    }

    public static BizException conflict(String message) {
        return new BizException(409, message);
    }

    /** 过载拒收：带 Retry-After，客户端可据此退避重试。 */
    public static BizException throttled(String message, int retryAfterSeconds) {
        return new BizException(429, message, retryAfterSeconds);
    }

    public int getStatus() {
        return status;
    }

    public int getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}
