package com.nari.ruilog.common.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

class ReadyControllerTest {

    @Test
    void concurrentProbesShareSingleCheck() throws Exception {
        AtomicInteger checks = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        ReadyController controller = new ReadyController(null, null) {
            @Override
            Map<String, Object> check() {
                checks.incrementAndGet();
                entered.countDown();
                try {
                    Thread.sleep(250);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return Map.of("status", "ok", "ready", true, "checkedAt", "now");
            }
        };

        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                futures.add(pool.submit(() -> controller.ready().getStatusCode().value()));
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            for (Future<Integer> future : futures) {
                assertEquals(200, future.get(3, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, checks.get(), "并发探针只应执行一次依赖检查");
    }

    @Test
    void cacheStartsAtCheckCompletion() throws Exception {
        ReadyController controller = new ReadyController(null, null) {
            @Override
            Map<String, Object> check() {
                try {
                    Thread.sleep(300);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return Map.of("status", "ok", "ready", true, "checkedAt", "now");
            }
        };
        long start = System.currentTimeMillis();
        controller.ready();
        long finished = System.currentTimeMillis();
        java.lang.reflect.Field field = ReadyController.class.getDeclaredField("checkedAt");
        field.setAccessible(true);
        long cachedAt = field.getLong(controller);
        assertTrue(cachedAt >= start + 250, "缓存起点必须在检查完成后");
        assertTrue(cachedAt <= finished, "缓存起点不能晚于请求返回");
    }
}