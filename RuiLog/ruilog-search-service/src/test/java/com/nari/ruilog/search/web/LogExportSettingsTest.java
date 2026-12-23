package com.nari.ruilog.search.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;

/** 日志导出配置读取：系统设置值优先，缺失回落到默认值并对越界值做兜底。 */
class LogExportSettingsTest {

    @Test
    void parsesSystemSettingsOverrides() {
        LogExportService.ExportSettings s = LogExportService.parseSettings(Map.of(
                LogExportService.KEY_MAX_ROWS, "1200",
                LogExportService.KEY_TTL_HOURS, "48",
                LogExportService.KEY_MAX_ACTIVE_PER_USER, "3",
                LogExportService.KEY_MAX_ACTIVE_PER_TENANT, "6",
                LogExportService.KEY_BATCH_SIZE, "500",
                LogExportService.KEY_DIR, "/var/lib/ruilog-exports"));
        assertThat(s.maxRows()).isEqualTo(1200);
        assertThat(s.ttlHours()).isEqualTo(48);
        assertThat(s.maxActivePerUser()).isEqualTo(3);
        assertThat(s.maxActivePerTenant()).isEqualTo(6);
        assertThat(s.batchSize()).isEqualTo(500);
        assertThat(s.exportDir()).isEqualTo("/var/lib/ruilog-exports");
    }

    @Test
    void fallsBackAndClampsInvalidValues() {
        LogExportService.ExportSettings s = LogExportService.parseSettings(Map.of(
                LogExportService.KEY_MAX_ROWS, "0",
                LogExportService.KEY_TTL_HOURS, "9999",
                LogExportService.KEY_MAX_ACTIVE_PER_USER, "abc",
                LogExportService.KEY_MAX_ACTIVE_PER_TENANT, "0",
                LogExportService.KEY_BATCH_SIZE, "10"));
        assertThat(s.maxRows()).isEqualTo(1);
        assertThat(s.ttlHours()).isEqualTo(720);
        assertThat(s.maxActivePerUser()).isEqualTo(1);
        assertThat(s.maxActivePerTenant()).isEqualTo(1);
        assertThat(s.batchSize()).isEqualTo(100);
        assertThat(s.exportDir()).isNotBlank();
    }
}