package com.nari.ruilog.ai.nl2ppl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 模型输出闸门单测：模型返回的东西一律按不可信输入处理。
 *
 * <p>线上真实故障：思考型模型把 max_tokens 全花在 reasoning 上，content 是空串，
 * 前端只看到「既不是 JSON 也不是 PPL」这种与原因无关的提示。这里把空输出、
 * 带 ``` 围栏、纯 PPL、散文四类形态都钉住，避免再回归成模糊报错。
 */
class Nl2PplOutputTest {

    private static List<Map<String, Object>> rules() {
        List<Map<String, Object>> rules = new ArrayList<>();
        for (String cmd : List.of("source", "where", "fields", "stats", "sort", "head")) {
            rules.add(rule("command", cmd, cmd + " ..."));
        }
        rules.add(rule("field_alias", "级别", "level"));
        rules.add(rule("field_alias", "服务", "source"));
        rules.add(rule("field_alias", "日志内容", "message"));
        rules.add(rule("field_alias", "时间", "@timestamp"));
        return rules;
    }

    private static Map<String, Object> rule(String category, String key, String value) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("category", category);
        m.put("rule_key", key);
        m.put("rule_value", value);
        m.put("enabled", true);
        return m;
    }

    @Test
    @DisplayName("标准 JSON 输出可解析")
    void parsePlainJson() {
        Map<String, Object> out = Nl2Ppl.parseModelOutput(
                "{\"ppl\": \"where level = 'ERROR' | head 100\", \"explanation\": \"查错误日志\"}");
        assertThat(out.get("ppl")).isEqualTo("where level = 'ERROR' | head 100");
    }

    @Test
    @DisplayName("```json 围栏包裹的 JSON 可解析")
    void parseFencedJson() {
        Map<String, Object> out = Nl2Ppl.parseModelOutput(
                "```json\n{\"ppl\": \"where level in ('WARN','WARNING','ERROR') | head 100\"}\n```");
        assertThat(out.get("ppl")).isEqualTo("where level in ('WARN','WARNING','ERROR') | head 100");
    }

    @Test
    @DisplayName("模型直接吐一行 PPL 时不再报 parse 失败")
    void parseRawPpl() {
        Map<String, Object> out = Nl2Ppl.parseModelOutput("where level = 'ERROR' | head 100");
        assertThat(out.get("ppl")).isEqualTo("where level = 'ERROR' | head 100");
        assertThat(String.valueOf(out.get("explanation"))).contains("未按 JSON");
    }

    @Test
    @DisplayName("散文（如「抱歉，我无法…」）必须明确报 parse，不能当语句执行")
    void proseRejected() {
        assertThatThrownBy(() -> Nl2Ppl.parseModelOutput("抱歉，我无法完成这个请求。"))
                .isInstanceOf(Nl2PplException.class);
    }

    @Test
    @DisplayName("空输出必须报 parse（对应思考型模型吃满 max_tokens）")
    void emptyRejected() {
        assertThatThrownBy(() -> Nl2Ppl.parseModelOutput("   "))
                .isInstanceOf(Nl2PplException.class);
    }

    @Test
    @DisplayName("模型自带的 source= 索引段被剥离，索引由检索网关按租户补齐")
    void sourceClauseStripped() {
        Object[] res = Nl2Ppl.normalizePpl(
                "source=logs-i6000-* | where level = 'ERROR' | head 100", rules(), false);
        assertThat((String) res[0]).doesNotContain("source=");
        assertThat((String) res[0]).contains("where level = 'ERROR'");
        assertThat((List<?>) res[1]).isNotEmpty();
    }

    @Test
    @DisplayName("缺 head 自动补默认上限，超大 head 收敛到上限")
    void headGuarded() {
        Object[] missing = Nl2Ppl.normalizePpl("where level = 'ERROR'", rules(), false);
        assertThat((String) missing[0]).contains("head ");
        Object[] huge = Nl2Ppl.normalizePpl("where level = 'ERROR' | head 100000", rules(), false);
        assertThat((String) huge[0]).doesNotContain("head 100000");
    }

    @Test
    @DisplayName("写操作语句被拒绝")
    void writeRejected() {
        assertThatThrownBy(() -> Nl2Ppl.normalizePpl("where level = 'ERROR' | delete", rules(), false))
                .isInstanceOf(Nl2PplException.class);
    }

    @Test
    @DisplayName("时间词由代码确定性换算，不交给模型算")
    void timeResolvedByCode() {
        java.time.OffsetDateTime now = java.time.OffsetDateTime.of(
                2026, 12, 12, 14, 0, 0, 0, java.time.ZoneOffset.ofHours(8));
        Map<String, Object> r = Nl2Ppl.resolveTime("查询最近 10 分钟的告警日志", now);
        assertThat(String.valueOf(r.get("from"))).contains("13:50");
    }
}
