package com.nari.ruilog.common.db;

import java.util.Locale;

/**
 * JSON 列的降级策略（M4 中间档）。
 *
 * <p>GaussDB 2.x 不一定有 {@code JSONB}（9.4 才引入），{@code JSON} 一般有，最差退 {@code TEXT}。
 * 平台只在三张表上真正依赖 JSON 能力（pipelines / log_collectors / saved_views），
 * 所以这里只提供「建表用哪种类型」和「占位符要不要带 ::jsonb 后缀」两个入口，
 * 其余位置继续按 JSONB 写，靠 {@link DbDialect} 统一剥掉类型转换。
 *
 * <p>现场开关：{@code GAUSSDB_JSON_MODE=auto|jsonb|json|text}，auto 按能力自检结果选。
 */
public final class JsonCodec {

    private JsonCodec() {
    }

    /** 当前生效的列类型：JSONB / JSON / TEXT。 */
    public static String type() {
        return DbCapabilities.jsonMode().toUpperCase(Locale.ROOT);
    }

    /** 建表里的列定义片段，默认值跟着类型走。 */
    public static String objectColumn() {
        return type() + " NOT NULL DEFAULT " + emptyObject();
    }

    public static String arrayColumn() {
        return type() + " NOT NULL DEFAULT " + emptyArray();
    }

    public static String nullableColumn() {
        return type();
    }

    public static String emptyObject() {
        return "TEXT".equals(type()) ? "'{}'" : "'{}'::" + type().toLowerCase(Locale.ROOT);
    }

    public static String emptyArray() {
        return "TEXT".equals(type()) ? "'[]'" : "'[]'::" + type().toLowerCase(Locale.ROOT);
    }

    /** 写参数后缀：JSONB/JSON 都要显式转型（pgjdbc 把 String 当 varchar），TEXT 不需要。 */
    public static String cast() {
        if ("JSONB".equals(type())) {
            return "::jsonb";
        }
        return "JSON".equals(type()) ? "::json" : "";
    }

    /**
     * 建表 DDL 渲染：把模板里的 {{jsonObj}} / {{jsonArr}} / {{jsonObjNullable}}
     * 换成当前模式的列定义，避免 DDL 里写死 JSONB。
     */
    public static String ddl(String sql) {
        return sql.replace("{{jsonObj}}", objectColumn())
                .replace("{{jsonArr}}", arrayColumn())
                .replace("{{jsonArrNullable}}", nullableColumn())
                .replace("{{jsonObjNullable}}", nullableColumn());
    }

    /** 读出来以后统一按字符串处理，调用方自己用 Jackson 解析。 */
    public static String readAsText(String raw) {
        return raw == null ? null : raw;
    }
}