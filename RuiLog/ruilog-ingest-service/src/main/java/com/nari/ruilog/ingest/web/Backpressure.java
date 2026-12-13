package com.nari.ruilog.ingest.web;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import org.springframework.stereotype.Component;

import com.nari.ruilog.common.web.BizException;
import com.nari.ruilog.ingest.Env;

/**
 * 接入端背压：过载时明确拒收（429 + Retry-After），而不是先回 200 再把延迟拖到 9 秒。
 *
 * <p>压测结论：发布端串行等回执、消费端逐条 bulk 时，队列会堆到 40 万条以上，
 * 客户端仍然收到 200，只是延迟一路涨到 9s——这比直接报错更难排查。
 *
 * <p>两个闸门，都可单独关闭（配 0）：
 * <ul>
 *   <li>{@code INGEST_MAX_INFLIGHT}：同时在处理中的写请求数上限，防线程池被慢请求占满；</li>
 *   <li>{@code INGEST_MAX_EPS}：每秒接收条数上限，按 1 秒窗口统计，超了就拒收。</li>
 * </ul>
 */
@Component
public class Backpressure {

    private static final int MAX_INFLIGHT = Math.max(0, Env.getInt("INGEST_MAX_INFLIGHT", 64));
    private static final int MAX_EPS = Math.max(0, Env.getInt("INGEST_MAX_EPS", 0));

    private final Semaphore inflight = new Semaphore(Math.max(1, MAX_INFLIGHT), true);
    private final LongSupplier clock;
    private final AtomicLong windowStart;
    private final AtomicLong windowDocs = new AtomicLong();

    public Backpressure() {
        this(System::currentTimeMillis);
    }

    /** 测试注入时钟，避免 1 秒窗口在慢机器上跨边界导致限流单测偶发失效。 */
    Backpressure(LongSupplier clock) {
        this.clock = clock;
        this.windowStart = new AtomicLong(clock.getAsLong());
    }

    private final AtomicLong accepted = new AtomicLong();
    private final AtomicLong acceptedDocs = new AtomicLong();
    private final AtomicLong rejected = new AtomicLong();

    /**
     * 申请一个写入名额；成功返回的 Permit 必须在 finally 里 close。
     *
     * @param docs 本次请求携带的日志条数
     */
    public Permit acquire(int docs) {
        if (MAX_INFLIGHT > 0 && !inflight.tryAcquire()) {
            rejected.incrementAndGet();
            throw BizException.throttled("写入并发已达上限（" + MAX_INFLIGHT
                    + "），请降低并发或稍后重试", 1);
        }
        boolean held = MAX_INFLIGHT > 0;
        if (MAX_EPS > 0 && !takeEps(docs)) {
            if (held) {
                inflight.release();
            }
            rejected.incrementAndGet();
            throw BizException.throttled("写入速率已达上限（" + MAX_EPS
                    + " 条/秒），请降低发送速率或稍后重试", 1);
        }
        accepted.incrementAndGet();
        acceptedDocs.addAndGet(docs);
        return new Permit(held);
    }

    /** 1 秒滑动窗口内已受理的条数达到上限就拒收；单批超限只允许一次越界，避免大批次永远被拒。 */
    private boolean takeEps(int docs) {
        long now = clock.getAsLong();
        long start = windowStart.get();
        if (now - start >= 1000) {
            synchronized (windowStart) {
                if (windowStart.compareAndSet(start, now)) {
                    windowDocs.set(0);
                }
            }
        }
        if (windowDocs.get() >= MAX_EPS) {
            return false;
        }
        windowDocs.addAndGet(Math.max(docs, 1));
        return true;
    }

    public Map<String, Object> health() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("maxInflight", MAX_INFLIGHT);
        out.put("maxEps", MAX_EPS);
        out.put("inflight", MAX_INFLIGHT > 0 ? MAX_INFLIGHT - inflight.availablePermits() : 0);
        out.put("accepted", accepted.get());
        out.put("acceptedDocs", acceptedDocs.get());
        out.put("rejected", rejected.get());
        return out;
    }

    /** 释放名额；未开启并发闸门时是空操作。 */
    public final class Permit implements AutoCloseable {
        private final boolean held;
        private boolean closed;

        private Permit(boolean held) {
            this.held = held;
        }

        @Override
        public void close() {
            if (!closed && held) {
                closed = true;
                inflight.release();
            }
        }
    }
}
