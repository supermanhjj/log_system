package com.nari.ruilog.common.db;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * UPSERT 语句白名单：GaussDB 走两步法时，这 40 多条 SQL 全都会被拆开重写，
 * 新增一条没人验证过的 ON CONFLICT 就可能在现场才炸。
 *
 * <p>基线只记归一化后的 hash，不记原文；新增语句没登记就失败。
 * 需要重新生成时加 {@code -Druilog.baseline.write=true}，并在提交里说明新增了哪几条。
 */
class UpsertWhitelistTest {

    private static final Path ROOT = Paths.get(System.getProperty("ruilog.repo.root", ".."));
    private static final Path BASELINE = ROOT.resolve(
            "ruilog-common/src/test/resources/sql/upsert-baseline.tsv");
    private static final Pattern TEXT_BLOCK = Pattern.compile("\"\"\"(.*?)\"\"\"", Pattern.DOTALL);
    private static final Pattern QUOTED = Pattern.compile("\"((?:[^\"\\\\\\n]|\\\\.)*)\"");

    @Test
    @DisplayName("所有 ON CONFLICT 语句都在基线里")
    void everyUpsertIsRegistered() throws Exception {
        Map<String, String> found = scan();
        assertThat(found).as("没扫到任何 ON CONFLICT，路径可能不对").isNotEmpty();

        if (!Files.exists(BASELINE) || Boolean.getBoolean("ruilog.baseline.write")) {
            Files.createDirectories(BASELINE.getParent());
            StringBuilder sb = new StringBuilder("# hash\tsql\n");
            found.entrySet().stream().sorted(Map.Entry.comparingByKey())
                    .forEach(e -> sb.append(e.getKey()).append('\t')
                            .append(e.getValue()).append('\n'));
            Files.writeString(BASELINE, sb.toString(), StandardCharsets.UTF_8);
            return;
        }

        List<String> known = new ArrayList<>();
        for (String line : Files.readAllLines(BASELINE, StandardCharsets.UTF_8)) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            known.add(line.split("\t", 2)[0]);
        }
        assertThat(found.keySet()).as("新增未登记的 ON CONFLICT 语句，先在 GaussDB 上验证再更新基线")
                .containsAll(known);
        assertThat(known).as("基线里有语句已从代码删除，请重新生成基线")
                .containsAll(found.keySet());
    }

    @Test
    @DisplayName("禁止 INSERT…SELECT…ON CONFLICT（GaussDB 解析器直接拒绝）")
    void noInsertSelectUpsert() throws Exception {
        Pattern insertSelect = Pattern.compile(
                "(?is)INSERT\\s+INTO[^;]*?\\bSELECT\\b[^;]*?ON\\s+CONFLICT");
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> files = Files.walk(ROOT)) {
            files.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> p.toString().contains("/src/main/java/"))
                    .forEach(p -> {
                        try {
                            String text = Files.readString(p, StandardCharsets.UTF_8);
                            for (String sql : literals(text)) {
                                if (insertSelect.matcher(sql).find()) {
                                    offenders.add(p.getFileName() + ": " + snippet(sql.replaceAll("\\s+", " ")));
                                }
                            }
                        } catch (IOException ignored) {
                            // 读不到就跳过，交给基线测试兜底
                        }
                    });
        }
        assertThat(offenders).as("这些 SQL 在 GaussDB 上会被直接拒绝，改成先查后写").isEmpty();
    }

    private static Map<String, String> scan() throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        try (Stream<Path> files = Files.walk(ROOT)) {
            files.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> p.toString().contains("/src/main/java/"))
                    .forEach(p -> {
                        String text;
                        try {
                            text = Files.readString(p, StandardCharsets.UTF_8);
                        } catch (IOException ex) {
                            return;
                        }
                        for (String sql : literals(text)) {
                            if (!sql.toUpperCase(java.util.Locale.ROOT).contains("ON CONFLICT")) {
                                continue;
                            }
                            String normalized = sql.replaceAll("\\s+", " ").trim();
                            out.putIfAbsent(hash(normalized), snippet(normalized));
                        }
                    });
        }
        return out;
    }

    private static List<String> literals(String text) {
        List<String> out = new ArrayList<>();
        Matcher tb = TEXT_BLOCK.matcher(text);
        while (tb.find()) {
            out.add(tb.group(1));
        }
        Matcher q = QUOTED.matcher(TEXT_BLOCK.matcher(text).replaceAll("\"\""));
        while (q.find()) {
            out.add(q.group(1));
        }
        return out;
    }

    private static String hash(String sql) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256")
                    .digest(sql.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", d[i]));
            }
            return sb.toString();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String snippet(String sql) {
        return sql.length() > 120 ? sql.substring(0, 120) + "…" : sql;
    }
}