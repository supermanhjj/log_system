package com.nari.ruilog.ingest.source;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 数据源删除/消失后的静默告警收口单测。
 */
class SourceHealthTest {

    @Test
    @DisplayName("当前来源全集之外的事件才收口，并转义租户名里的下划线")
    void reconcileMissingExcludesPresentKeys() {
        SourceHealth health = new SourceHealth();
        List<String> sqls = new ArrayList<>();
        List<Object[]> argList = new ArrayList<>();
        health.reconcileMissing("ruilog_test",
                List.of("i6000-order", "c.s.i.order.service.OrderService"),
                (sql, args) -> {
                    sqls.add(sql);
                    argList.add(args);
                });

        assertThat(sqls).hasSize(1);
        String sql = sqls.get(0);
        assertThat(sql).contains("status='告警中'").contains("ESCAPE '!'").contains("NOT IN (?, ?)");
        Object[] args = argList.get(0);
        assertThat(args).hasSize(6);
        assertThat(args[2]).isEqualTo("（数据源已删除或已从来源列表移除，自动收口）");
        assertThat(args[3]).isEqualTo("source:ruilog!_test:%");
        assertThat(args[4]).isEqualTo("source:ruilog_test:i6000-order");
        assertThat(args[5]).isEqualTo("source:ruilog_test:c.s.i.order.service.OrderService");
    }

    @Test
    @DisplayName("来源列表为空时收口该租户全部静默事件")
    void reconcileMissingWithNoPresentKeysRecoversAll() {
        SourceHealth health = new SourceHealth();
        List<String> sqls = new ArrayList<>();
        List<Object[]> argList = new ArrayList<>();
        health.reconcileMissing("i6000", List.of(), (sql, args) -> {
            sqls.add(sql);
            argList.add(args);
        });

        assertThat(sqls.get(0)).doesNotContain("NOT IN");
        assertThat(argList.get(0)).hasSize(4);
        assertThat(argList.get(0)[3]).isEqualTo("source:i6000:%");
    }

    @Test
    @DisplayName("收口失败不影响来源列表返回")
    void reconcileFailureIsSwallowed() {
        SourceHealth health = new SourceHealth();
        assertThatCode(() -> health.reconcileMissing("i6000", List.of("a"),
                (sql, args) -> {
                    throw new IllegalStateException("db down");
                })).doesNotThrowAnyException();
    }
}