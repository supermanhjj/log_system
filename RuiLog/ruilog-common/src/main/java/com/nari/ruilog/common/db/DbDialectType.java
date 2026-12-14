package com.nari.ruilog.common.db;

import java.util.Locale;

import com.nari.ruilog.common.config.Config;

/** 数据库方言三态：GaussDB 不再当作 PostgreSQL 的别名。 */
public enum DbDialectType {
    POSTGRES,
    GAUSSDB,
    MYSQL;

    /** DB_DIALECT 优先，其次 DB_FLAVOR。 */
    public static DbDialectType of(String dialect, String flavor) {
        String d = dialect == null ? "" : dialect.trim().toLowerCase(Locale.ROOT);
        String f = flavor == null ? "" : flavor.trim().toLowerCase(Locale.ROOT);
        if (isMysqlWord(d) || isMysqlWord(f)) {
            return MYSQL;
        }
        if ("gaussdb".equals(d) || "gauss".equals(d) || "gaussdb".equals(f) || "gauss".equals(f)) {
            return GAUSSDB;
        }
        return POSTGRES;
    }

    public static DbDialectType ofConfig() {
        return of(Config.get("DB_DIALECT"), Config.get("DB_FLAVOR"));
    }

    private static boolean isMysqlWord(String v) {
        return "mysql".equals(v) || "mariadb".equals(v) || "polardb-mysql".equals(v)
                || "polardb_mysql".equals(v) || "polardb_mysql_5_7".equals(v);
    }
}