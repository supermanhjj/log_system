package com.nari.ruilog.common.web;

/**
 * 业务异常：由 GlobalExceptionHandler 统一转换成 FastAPI 风格的 {"detail": "..."}。
 * 保留与 Python 版一致的 HTTP 状态码语义，前端无需改动。
 */
public class BizException extends RuntimeException {

    private final int status;

    public BizException(int status, String message) {
        super(message);
        this.status = status;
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

    public int getStatus() {
        return status;
    }
}
