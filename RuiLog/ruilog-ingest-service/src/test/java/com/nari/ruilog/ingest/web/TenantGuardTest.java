package com.nari.ruilog.ingest.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.LinkedHashMap;

import org.junit.jupiter.api.Test;

import com.nari.ruilog.common.web.BizException;
import com.nari.ruilog.ingest.db.IngestDb;
import com.nari.ruilog.ingest.es.EsClient;
import com.nari.ruilog.ingest.index.IndexManager;

/** 写路径缓存与租户准入（额度/限速）的边界行为。 */
class TenantGuardTest {

    @Test
    void rateLimitRejectsBurstBeyondPerTenantEps() {
        TenantGuard guard = new TenantGuard(null, null);
        try {
            guard.admit("i6000", 100000);
            org.junit.jupiter.api.Assertions.fail("超限应抛 429");
        } catch (BizException ex) {
            assertThat(ex.getStatus()).isEqualTo(429);
            assertThat(ex.getMessage()).contains("写入速率上限");
        }
    }

    @Test
    void smallBatchPassesWhenQuotaSourceUnavailable() {
        // 数据库/ES 不可用时额度按放行处理（fail-open），不能卡死接入
        TenantGuard guard = new TenantGuard(null, null);
        assertThatCode(() -> guard.admit("i6000", 1)).doesNotThrowAnyException();
    }

    @Test
    void healthExposesQuotaSwitches() {
        TenantGuard guard = new TenantGuard(null, null);
        assertThat(guard.health()).containsKeys("quotaEnforce", "maxEps",
                "quotaCacheTtlSec", "usageCacheTtlSec");
    }

    @Test
    void writeTargetIsCachedWithoutTouchingEsOnEveryRequest() {
        EsClient es = mock(EsClient.class);
        when(es.existsDataStream(anyString())).thenReturn(false);
        when(es.existsIndex(anyString())).thenReturn(false);
        when(es.getAlias(anyString(), anyBoolean())).thenReturn(new LinkedHashMap<>());
        when(es.updateAliases(any())).thenReturn(new LinkedHashMap<>());

        IndexManager manager = new IndexManager();
        String first = manager.ensureWriteTarget(es, "i6000");
        assertThat(first).isEqualTo("logs-i6000-write");

        clearInvocations(es);
        String second = manager.ensureWriteTarget(es, "i6000");
        assertThat(second).isEqualTo(first);
        // 缓存有效期内不应再访问 ES（原实现每请求一次 existsAlias，且持全局锁）
        verifyNoInteractions(es);
    }

    @Test
    void tenantQuotaCurrencyIsReadFromDatabase() {
        IngestDb db = mock(IngestDb.class);
        when(db.one(anyString(), any())).thenReturn(new LinkedHashMap<>());
        TenantGuard guard = new TenantGuard(db, null);
        // quota_gb 为空 → 视为不限额，放行
        assertThatCode(() -> guard.admit("i6000", 1)).doesNotThrowAnyException();
    }
}
