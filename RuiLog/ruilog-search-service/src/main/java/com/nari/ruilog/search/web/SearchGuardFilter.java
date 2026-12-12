package com.nari.ruilog.search.web;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import com.nari.ruilog.common.config.Config;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 检索保护：并发闸门 + 慢查询留证。
 *
 * <p>压测时写入把 ES 的写线程和 CPU 吃到 90% 以上，检索会被拖到几百毫秒甚至超时。
 * 这里限制同时在跑的检索请求数，超了直接 429（带 Retry-After），
 * 让前端立刻退避，而不是把请求堆在 ES 里一起变慢。
 *
 * <p>两个参数都可关闭（配 0）：{@code SEARCH_MAX_CONCURRENT}、{@code SEARCH_SLOW_MS}。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 30)
public class SearchGuardFilter implements Filter {

    private static final Logger log = LoggerFactory.getLogger(SearchGuardFilter.class);

    private static final int MAX_CONCURRENT = Math.max(0, Config.getInt("SEARCH_MAX_CONCURRENT", 0));
    private static final int SLOW_MS = Math.max(0, Config.getInt("SEARCH_SLOW_MS", 3000));

    /** 只保护会打 ES 的查询接口，保存视图这类轻查询不受影响。 */
    private static final List<String> GUARDED = List.of("/query", "/pql", "/histogram", "/context");

    private final Semaphore permits = new Semaphore(Math.max(1, MAX_CONCURRENT), true);
    private final AtomicLong rejected = new AtomicLong();

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (!(request instanceof HttpServletRequest req) || !(response instanceof HttpServletResponse res)
                || MAX_CONCURRENT == 0 || !GUARDED.contains(path(req))) {
            chain.doFilter(request, response);
            return;
        }
        if (!permits.tryAcquire()) {
            rejected.incrementAndGet();
            res.setStatus(429);
            res.setHeader("Retry-After", "1");
            res.setContentType("application/json;charset=UTF-8");
            res.getOutputStream().write(("{\"detail\":\"检索并发已达上限（" + MAX_CONCURRENT
                    + "），请稍后重试\"}").getBytes(StandardCharsets.UTF_8));
            return;
        }
        long t0 = System.currentTimeMillis();
        try {
            chain.doFilter(request, response);
        } finally {
            permits.release();
            long cost = System.currentTimeMillis() - t0;
            if (SLOW_MS > 0 && cost >= SLOW_MS) {
                log.warn("慢查询：{} {} 耗时 {}ms（阈值 {}ms）", req.getMethod(), req.getRequestURI(), cost, SLOW_MS);
            }
        }
    }

    private static String path(HttpServletRequest req) {
        String uri = req.getRequestURI();
        String ctx = req.getContextPath();
        return ctx != null && !ctx.isEmpty() && uri.startsWith(ctx) ? uri.substring(ctx.length()) : uri;
    }
}
