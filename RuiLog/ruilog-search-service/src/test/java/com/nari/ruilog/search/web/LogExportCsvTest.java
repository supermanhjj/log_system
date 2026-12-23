package com.nari.ruilog.search.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

/** 导出 CSV 的转义与字段顺序：换行、引号、空值不能破坏表格列。 */
class LogExportCsvTest {

    @Test
    void csvFieldsEscapeQuotes() {
        String line = LogExportService.csvLine(new String[] {"a", "b\"c", null, "line1\nline2"});
        assertThat(line).isEqualTo("\"a\",\"b\"\"c\",\"\",\"line1\nline2\"");
    }

    @Test
    void csvFieldsNeutralizeSpreadsheetFormulas() {
        String line = LogExportService.csvLine(new String[] {
                "=1+1", "+cmd", "-2", "@SUM(A1)", "\tlead", "\rcarriage", "normal"
        });
        assertThat(line).isEqualTo(
                "\"'=1+1\",\"'+cmd\",\"'-2\",\"'@SUM(A1)\",\"'\tlead\",\"'\rcarriage\",\"normal\"");
    }

    @Test
    void csvFieldsNeutralizeFormulasAfterLeadingWhitespace() {
        String line = LogExportService.csvLine(new String[] {
                " =1+1", "  +cmd", "\t-2", "  @SUM(A1)", "  normal", " "
        });
        assertThat(line).isEqualTo(
                "\"' =1+1\",\"'  +cmd\",\"'\t-2\",\"'  @SUM(A1)\",\"  normal\",\" \"");
    }

    @Test
    void csvRowKeepsExpectedColumns() {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("@timestamp", "2026-12-22T01:02:03Z");
        source.put("level", "ERROR");
        source.put("source", "i6000-order");
        source.put("host", "node-1");
        source.put("message", "order failed");
        String row = LogExportService.csvRow(source);
        assertThat(row).contains("\"2026-12-22 09:02:03\"");
        assertThat(row).contains("\"ERROR\"");
        assertThat(row).contains("\"i6000-order\"");
        assertThat(row).contains("\"order failed\"");
    }
}
