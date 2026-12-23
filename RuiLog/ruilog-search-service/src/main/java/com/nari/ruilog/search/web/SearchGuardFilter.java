package com.nari.ruilog.search.web;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 检索保护：动态并发闸门 + 慢查询留证。
 *
 * <p>并发上限和慢查询阈值来自 {@code system_params}（系统设置 · 检索设置），
 * 每次请求热读取，无需重启；配 0 表示关闭对应保护。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 30)
public class SearchGuardFilter implements Filter {

    private static final Logger log = LoggerFactory.getLogger(SearchGuardFilter.class);

    /** 只保护会打 ES 的查询接口；关闭游标、保存视图这类轻操作不受影响。 */
    private static final List<String> GUARDED = List.of("/query", "/pql", "/histogram", "/context");

    private final SearchRuntimePolicy policy;
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicLong rejected = new AtomicLong();

    public SearchGuardFilter(SearchRuntimePolicy policy) {
        this.policy = policy;
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        SearchRuntimePolicy.Settings cfg = policy.current();
        int maxConcurrent = cfg.maxConcurrent();
        if (!(request instanceof HttpServletRequest req) || !(response instanceof HttpServletResponse res)
                || maxConcurrent <= 0 || !GUARDED.contains(path(req))) {
            chain.doFilter(request, response);
            return;
        }
        if (!tryAcquire(maxConcurrent)) {
            rejected.incrementAndGet();
            res.setStatus(429);
            res.setHeader("Retry-After", "1");
            res.setContentType("application/json;charset=UTF-8");
            res.getOutputStream().write(("{\"detail\":\"检索并发已达上限（" + maxConcurrent
                    + "），请稍后重试\"}").getBytes(StandardCharsets.UTF_8));
            return;
        }
        long t0 = System.currentTimeMillis();
        try {
            chain.doFilter(request, response);
        } finally {
            inFlight.decrementAndGet();
            long cost = System.currentTimeMillis() - t0;
            int slowMs = cfg.slowMs();
            if (slowMs > 0 && cost >= slowMs) {
                log.warn("慢查询：{} {} 耗时 {}ms（阈值 {}ms）", req.getMethod(), req.getRequestURI(), cost, slowMs);
            }
        }
    }

    private boolean tryAcquire(int maxConcurrent) {
        while (true) {
            int current = inFlight.get();
            if (current >= maxConcurrent) {
                return false;
            }
            if (inFlight.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    private static String path(HttpServletRequest req) {
        String uri = req.getRequestURI();
        String ctx = req.getContextPath();
        return ctx != null && !ctx.isEmpty() && uri.startsWith(ctx) ? uri.substring(ctx.length()) : uri;
    }
}