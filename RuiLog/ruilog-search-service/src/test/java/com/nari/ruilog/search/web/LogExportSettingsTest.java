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
    void snapshotWinsOverChangedOnlineSettings() {
        LogExportService.ExportSettings current = new LogExportService.ExportSettings(
                100, 2, 1, 2, 100, "/var/lib/ruilog-exports");
        Map<String, Object> snapshot = Map.of(
                "maxRows", 50000,
                "ttlHours", 24,
                "batchSize", 1000,
                "exportDir", "/data/ruilog-exports");
        LogExportService.ExportSettings task = LogExportService.settingsFromSnapshot(snapshot, current);
        // 在线配置调小后，已经创建的任务仍按创建时快照执行，不丢数据也不换目录。
        assertThat(task.maxRows()).isEqualTo(50000);
        assertThat(task.ttlHours()).isEqualTo(24);
        assertThat(task.batchSize()).isEqualTo(1000);
        assertThat(task.exportDir()).isEqualTo("/data/ruilog-exports");
    }

    @Test
    void snapshotFallsBackToCurrentAndKeepsHardBounds() {
        LogExportService.ExportSettings current = new LogExportService.ExportSettings(
                1200, 48, 3, 6, 500, "/var/lib/ruilog-exports");
        LogExportService.ExportSettings missing = LogExportService.settingsFromSnapshot(Map.of(), current);
        assertThat(missing.maxRows()).isEqualTo(1200);
        assertThat(missing.ttlHours()).isEqualTo(48);
        assertThat(missing.batchSize()).isEqualTo(500);
        assertThat(missing.exportDir()).isEqualTo("/var/lib/ruilog-exports");

        LogExportService.ExportSettings clamped = LogExportService.settingsFromSnapshot(Map.of(
                "maxRows", 10_000_000,
                "ttlHours", 0,
                "batchSize", "abc"), current);
        assertThat(clamped.maxRows()).isEqualTo(1_000_000);
        assertThat(clamped.ttlHours()).isEqualTo(1);
        assertThat(clamped.batchSize()).isEqualTo(500);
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