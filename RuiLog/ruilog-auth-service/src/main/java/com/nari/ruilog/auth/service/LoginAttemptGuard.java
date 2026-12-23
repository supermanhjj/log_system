package com.nari.ruilog.auth.service;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.stereotype.Component;

/**
 * 登录失败锁定与 IP 限流。
 *
 * <p>计数保存在进程内有界 LRU 表中：账号 1 万、IP 2 万；随机账号/IP 攻击不会无限增长内存。
 * 当前 auth-service 单副本够用；多副本如需共享计数，后续替换为 Redis 实现。
 */
@Component
public class LoginAttemptGuard {

    static final int DEFAULT_MAX_ACCOUNTS = 10_000;
    static final int DEFAULT_MAX_IPS = 20_000;
    private static final long CLEANUP_INTERVAL_MS = 60_000L;

    private final int maxAccounts;
    private final int maxIps;
    private final Map<String, AccountState> accounts;
    private final Map<String, IpState> ips;
    private long lastCleanupAt;

    public LoginAttemptGuard() {
        this(DEFAULT_MAX_ACCOUNTS, DEFAULT_MAX_IPS);
    }

    LoginAttemptGuard(int maxAccounts, int maxIps) {
        this.maxAccounts = Math.max(1, maxAccounts);
        this.maxIps = Math.max(1, maxIps);
        this.accounts = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, AccountState> eldest) {
                return size() > LoginAttemptGuard.this.maxAccounts;
            }
        };
        this.ips = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, IpState> eldest) {
                return size() > LoginAttemptGuard.this.maxIps;
            }
        };
    }

    private static final class AccountState {
        int failures;
        long lockedUntil;
        long lastFailureAt;
    }

    private static final class IpState {
        long windowStart;
        int failures;
        long lastFailureAt;
    }

    /** 返回 0 表示允许继续校验；大于 0 表示应拒绝并给出 Retry-After 秒数。 */
    public synchronized long retryAfterSeconds(String account, String ip,
                                               LoginSecurityPolicy policy, long now) {
        prune(now, policy);
        AccountState a = accounts.get(account);
        if (a != null) {
            if (a.lockedUntil > now) {
                return ceilSeconds(a.lockedUntil - now);
            }
            if (a.lockedUntil > 0) {
                a.lockedUntil = 0;
                a.failures = 0;
            }
        }
        IpState s = ips.get(ip);
        if (s != null) {
            long windowMs = policy.ipWindowSeconds() * 1000L;
            if (now - s.windowStart >= windowMs) {
                s.windowStart = now;
                s.failures = 0;
            } else if (s.failures >= policy.ipMaxFailures()) {
                return ceilSeconds(Math.max(1L, s.windowStart + windowMs - now));
            }
        }
        return 0L;
    }

    /** 记录一次凭证失败，返回触发锁定后的 Retry-After 秒数；未触发返回 0。 */
    public synchronized long recordFailure(String account, String ip,
                                           LoginSecurityPolicy policy, long now) {
        prune(now, policy);
        AccountState a = accounts.computeIfAbsent(account, k -> new AccountState());
        if (a.lockedUntil > 0 && a.lockedUntil <= now) {
            a.lockedUntil = 0;
            a.failures = 0;
        }
        a.failures++;
        a.lastFailureAt = now;
        long accountRetry = 0L;
        if (a.failures >= policy.maxFailures()) {
            a.lockedUntil = now + policy.lockSeconds() * 1000L;
            a.failures = 0;
            accountRetry = policy.lockSeconds();
        }

        IpState s = ips.computeIfAbsent(ip, k -> new IpState());
        long windowMs = policy.ipWindowSeconds() * 1000L;
        if (s.windowStart == 0 || now - s.windowStart >= windowMs) {
            s.windowStart = now;
            s.failures = 0;
        }
        s.failures++;
        s.lastFailureAt = now;
        long ipRetry = 0L;
        if (s.failures >= policy.ipMaxFailures()) {
            ipRetry = ceilSeconds(Math.max(1L, s.windowStart + windowMs - now));
        }
        return Math.max(accountRetry, ipRetry);
    }

    public synchronized void recordSuccess(String account, String ip) {
        // 只清账号维度；IP 失败计数必须保留到窗口结束，避免有效账号帮同一 IP 重置暴力破解预算。
        accounts.remove(account);
    }

    private void prune(long now, LoginSecurityPolicy policy) {
        if (lastCleanupAt > 0 && now - lastCleanupAt < CLEANUP_INTERVAL_MS) {
            return;
        }
        lastCleanupAt = now;
        long accountTtl = Math.max(policy.lockSeconds() * 1000L, 300_000L);
        long ipTtl = Math.max(policy.ipWindowSeconds() * 1000L, 60_000L);
        accounts.entrySet().removeIf(e -> {
            AccountState st = e.getValue();
            return st.lockedUntil <= now && now - st.lastFailureAt > accountTtl;
        });
        ips.entrySet().removeIf(e -> {
            IpState st = e.getValue();
            return now - st.lastFailureAt > ipTtl;
        });
    }

    private static long ceilSeconds(long millis) {
        return Math.max(1L, (millis + 999L) / 1000L);
    }

    synchronized int accountCacheSize() {
        return accounts.size();
    }

    synchronized int ipCacheSize() {
        return ips.size();
    }
}