package com.nari.ruilog.common.security;

/** Token 解析失败（结构、签名、过期）统一抛此异常，调用方转 401。 */
public class InvalidTokenException extends RuntimeException {

    public InvalidTokenException(String message) {
        super(message);
    }

    public InvalidTokenException(String message, Throwable cause) {
        super(message, cause);
    }
}
