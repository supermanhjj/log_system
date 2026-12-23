package com.nari.ruilog.search.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class SearchGuardFilterTest {

    private static SearchRuntimePolicy.Settings settings(int maxConcurrent) {
        return new SearchRuntimePolicy.Settings(maxConcurrent, 0, 200, 10_000,
                true, 30, 5, 5000, 40, 5000);
    }

    @Test
    void limitsConcurrentQueriesAndReleasesPermit() throws Exception {
        SearchRuntimePolicy policy = mock(SearchRuntimePolicy.class);
        when(policy.current()).thenReturn(settings(1));
        SearchGuardFilter filter = new SearchGuardFilter(policy);

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread first = new Thread(() -> {
            try {
                filter.doFilter(request("/query"), new MockHttpServletResponse(),
                        (req, res) -> {
                            entered.countDown();
                            try {
                                release.await(3, TimeUnit.SECONDS);
                            } catch (InterruptedException ex) {
                                Thread.currentThread().interrupt();
                            }
                        });
            } catch (Exception ignored) {
                // test thread
            }
        });
        first.start();
        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();

        MockHttpServletResponse rejected = new MockHttpServletResponse();
        AtomicBoolean chained = new AtomicBoolean(false);
        filter.doFilter(request("/query"), rejected, (req, res) -> chained.set(true));
        assertThat(rejected.getStatus()).isEqualTo(429);
        assertThat(rejected.getHeader("Retry-After")).isEqualTo("1");
        assertThat(chained).isFalse();

        release.countDown();
        first.join(3000);

        MockHttpServletResponse afterRelease = new MockHttpServletResponse();
        filter.doFilter(request("/query"), afterRelease, (req, res) -> chained.set(true));
        assertThat(chained).isTrue();
        assertThat(afterRelease.getStatus()).isEqualTo(200);
    }

    @Test
    void zeroDisablesGateAndCloseEndpointIsNotGuarded() throws Exception {
        SearchRuntimePolicy policy = mock(SearchRuntimePolicy.class);
        when(policy.current()).thenReturn(settings(0));
        SearchGuardFilter filter = new SearchGuardFilter(policy);
        AtomicBoolean chained = new AtomicBoolean(false);
        filter.doFilter(request("/query"), new MockHttpServletResponse(),
                (req, res) -> chained.set(true));
        assertThat(chained).isTrue();

        when(policy.current()).thenReturn(settings(1));
        MockHttpServletResponse closeResp = new MockHttpServletResponse();
        filter.doFilter(request("/cursor/close"), closeResp, (req, res) -> chained.set(true));
        assertThat(closeResp.getStatus()).isEqualTo(200);
    }

    private static MockHttpServletRequest request(String path) {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", path);
        req.setRequestURI(path);
        return req;
    }
}