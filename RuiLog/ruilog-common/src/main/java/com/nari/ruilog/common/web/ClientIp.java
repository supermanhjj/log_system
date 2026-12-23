package com.nari.ruilog.common.web;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 客户端 IP 提取：网关/Nginx 已通过 X-Real-IP 注入真实对端地址，优先采信该头；
 * 直连或未经过代理时回退 TCP peer。不再读取可被客户端伪造的 X-Forwarded-For 首跳。
 */
public final class ClientIp {

    private ClientIp() {
    }

    public static String resolve(HttpServletRequest request) {
        if (request == null) {
            return "";
        }
        String realIp = request.getHeader("X-Real-IP");
        if (realIp != null && !realIp.isBlank()) {
            String trimmed = realIp.trim();
            int comma = trimmed.indexOf(',');
            if (comma >= 0) {
                trimmed = trimmed.substring(0, comma).trim();
            }
            if (!trimmed.isEmpty() && trimmed.length() <= 255) {
                return trimmed;
            }
        }
        String remote = request.getRemoteAddr();
        return remote == null ? "" : remote.trim();
    }
}