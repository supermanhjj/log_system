package com.nari.ruilog.common.log;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;

/**
 * 请求级日志上下文：trace_id / tenant_id 注入 MDC，响应头回写 X-Trace-Id。
 *
 * <p>与 Python 版 {@code log_setup.install_http_logging} 的对齐点：
 * <ul>
 *   <li>同一个请求里的业务日志共享 trace_id，便于按链路把日志串起来；</li>
 *   <li>上游带了 X-Trace-Id / X-Request-Id 就沿用，不重新生成；</li>
 *   <li>tenant 取 X-Tenant 或 query 的 tenant，前端跨租户排查时能直接定位；</li>
 *   <li>无论成功失败都清理 MDC，避免线程池复用时串号。</li>
 * </ul>
 *
 * <p>Python 版在中间件里为每个请求打一条访问日志，成功也要打；这一版按现场口径
 * 只保留业务埋点与异常日志——HTTP 访问流水由网关侧负责，避免同一请求在
 * 平台自身日志里重复出现两次。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class TraceContextFilter extends OncePerRequestFilter {

    public static final String TRACE_HEADER = "X-Trace-Id";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String traceId = firstNonBlank(
                request.getHeader(TRACE_HEADER),
                request.getHeader("X-Request-Id"),
                UUID.randomUUID().toString().replace("-", ""));
        if (traceId.length() > 64) {
            traceId = traceId.substring(0, 64);
        }
        String tenant = firstNonBlank(
                request.getHeader("X-Tenant"),
                request.getParameter("tenant"),
                "-");
        if (tenant.length() > 64) {
            tenant = tenant.substring(0, 64);
        }

        MDC.put("trace_id", traceId);
        MDC.put("tenant_id", tenant);
        response.setHeader(TRACE_HEADER, traceId);
        try {
            chain.doFilter(request, response);
        } finally {
            MDC.remove("trace_id");
            MDC.remove("tenant_id");
        }
    }

    /** 探活与采集回执不需要日志上下文，省掉一次 UUID 与响应头。 */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path.equals("/health") || path.equals("/healthz")
                || path.equals("/metrics") || path.startsWith("/actuator");
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return "-";
    }
}
