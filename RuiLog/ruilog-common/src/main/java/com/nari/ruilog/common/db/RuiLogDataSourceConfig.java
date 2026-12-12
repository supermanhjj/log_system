package com.nari.ruilog.common.db;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import com.nari.ruilog.common.config.Config;
import com.zaxxer.hikari.HikariDataSource;

/**
 * 数据源装配：换库只改环境变量，与 Python 版 dbconf.py / ruilog_db.py 同口径。
 *
 * <p>PG 侧（GaussDB / PolarDB PG）：
 * <ol>
 *   <li>{@code <SERVICE>_JDBC_URL} / {@code DATABASE_URL} / {@code PG_JDBC_URL} 整串</li>
 *   <li>{@code DB_FLAVOR=gaussdb|polardb} + {@code GAUSSDB_*}/{@code POLARDB_*}</li>
 *   <li>{@code POSTGRES_*}（本地替身）</li>
 * </ol>
 * MySQL 侧（PolarDB MySQL 5.7）：
 * <ol>
 *   <li>{@code <SERVICE>_MYSQL_DSN} / {@code MYSQL_DSN} / {@code POLARDB_MYSQL_DSN}（mysql:// 或 jdbc:mysql://）</li>
 *   <li>{@code POLARDB_MYSQL_*} / {@code MYSQL_*} / {@code POLARDB_*}（DB_DIALECT=mysql 时）</li>
 * </ol>
 */
@Configuration
public class RuiLogDataSourceConfig {

    @Bean
    public DataSource dataSource(@Value("${ruilog.service-name:ruilog}") String serviceName) {
        HikariDataSource ds = new HikariDataSource();
        ds.setJdbcUrl(buildJdbcUrl(serviceName));
        ds.setUsername(username(serviceName));
        ds.setPassword(password(serviceName));
        ds.setMaximumPoolSize(intEnv("DB_POOL_MAX", 10));
        ds.setMinimumIdle(intEnv("DB_POOL_MIN", 1));
        ds.setConnectionTimeout(intEnv("RUILOG_DB_CONNECT_TIMEOUT_MS", 5_000));
        ds.setValidationTimeout(3_000);
        ds.setPoolName("ruilog-" + serviceName);
        return ds;
    }

    /** 覆盖 Spring Boot 默认 JdbcTemplate，让所有服务自动走双方言改写。 */
    @Bean
    public JdbcTemplate jdbcTemplate(DataSource dataSource) {
        return new RuiLogJdbcTemplate(dataSource);
    }

    static String buildJdbcUrl(String service) {
        if (DbDialect.isMysql()) {
            return mysqlUrl(service);
        }
        String override = firstNonBlank(
                Config.get(serviceEnvKey(service) + "_JDBC_URL"),
                Config.get("DATABASE_URL"),
                Config.get("PG_JDBC_URL"));
        if (override != null && override.startsWith("jdbc:")) {
            return override;
        }

        String flavor = pgFlavor();
        String prefix = "gaussdb".equals(flavor) ? "GAUSSDB" : "POLARDB";
        String cloudHost = trimToNull(Config.get(prefix + "_HOST"));

        String host = cloudHost != null ? cloudHost : envOr("POSTGRES_HOST", "postgres");
        String port = cloudHost != null ? envOr(prefix + "_PORT", "5432") : envOr("POSTGRES_PORT", "5432");
        String db = cloudHost != null ? envOr(prefix + "_DB", "logdb") : envOr("POSTGRES_DB", "logdb");

        List<String> params = new ArrayList<>();
        params.add("ApplicationName=ruilog-" + service);
        if (cloudHost != null) {
            params.add("sslmode=" + envOr(prefix + "_SSLMODE", "require"));
            String rootCert = trimToNull(Config.get(prefix + "_SSLROOTCERT"));
            if (rootCert != null) {
                params.add("sslrootcert=" + rootCert);
            }
        }
        if ("gaussdb".equals(flavor)) {
            params.add("currentSchema=public");
        }
        return "jdbc:postgresql://" + host + ":" + port + "/" + db + "?" + String.join("&", params);
    }

    private static String mysqlUrl(String service) {
        String raw = firstNonBlank(
                Config.get(serviceEnvKey(service) + "_MYSQL_DSN"),
                Config.get("MYSQL_DSN"),
                Config.get("POLARDB_MYSQL_DSN"),
                mysqlOnly(Config.get(serviceEnvKey(service) + "_JDBC_URL")),
                mysqlOnly(Config.get("DATABASE_URL")));
        if (raw != null) {
            return normalizeMysqlDsn(raw);
        }

        String prefix = mysqlPrefix();
        String nested = prefix + "_";
        String host = firstValue("127.0.0.1", prefix + "_HOST", "MYSQL_HOST", "POLARDB_MYSQL_HOST", "POLARDB_HOST");
        String port = firstValue("3306", nested + "PORT", "MYSQL_PORT", "POLARDB_MYSQL_PORT", "POLARDB_PORT");
        String db = firstValue("ruilog", nested + "DB", nested + "DATABASE", "MYSQL_DB", "POLARDB_MYSQL_DB",
                "POLARDB_DB");
        List<String> params = new ArrayList<>();
        params.add("useUnicode=true");
        params.add("characterEncoding=utf8");
        params.add("serverTimezone=Asia/Shanghai");
        params.add("allowPublicKeyRetrieval=true");
        params.add("tinyInt1isBit=true");
        params.add("rewriteBatchedStatements=true");
        params.add("connectTimeout=" + intEnv("RUILOG_DB_CONNECT_TIMEOUT_MS", 5000));
        String sslmode = firstValue("", nested + "SSLMODE", "MYSQL_SSLMODE", "POLARDB_MYSQL_SSLMODE");
        if ("require".equalsIgnoreCase(sslmode) || "required".equalsIgnoreCase(sslmode)) {
            params.add("useSSL=true");
            params.add("requireSSL=true");
            params.add("verifyServerCertificate=false");
        } else {
            params.add("useSSL=false");
        }
        return "jdbc:mysql://" + host + ":" + port + "/" + db + "?" + String.join("&", params);
    }

    /** mysql:// 或 jdbc:mysql:// 统一补成 jdbc:mysql://，并保证关键参数存在。 */
    private static String normalizeMysqlDsn(String raw) {
        String dsn = raw.trim();
        if (dsn.startsWith("mysql://")) {
            dsn = "jdbc:" + dsn;
        }
        if (!dsn.startsWith("jdbc:mysql://")) {
            throw new IllegalArgumentException("MYSQL_DSN 协议必须是 mysql://，当前为 " + dsn);
        }
        StringBuilder out = new StringBuilder(dsn);
        for (String required : List.of("allowPublicKeyRetrieval=true", "tinyInt1isBit=true",
                "serverTimezone=Asia/Shanghai", "characterEncoding=utf8")) {
            String key = required.substring(0, required.indexOf('='));
            if (!dsn.contains(key + "=")) {
                out.append(dsn.contains("?") ? '&' : '?').append(required);
            }
        }
        return out.toString();
    }

    private static String mysqlOnly(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        String v = url.trim();
        return v.startsWith("mysql://") || v.startsWith("jdbc:mysql://") ? v : null;
    }

    /** 连接口令单独取，避免把密码拼进 URL 被日志带出。 */
    public static String password(String service) {
        if (DbDialect.isMysql()) {
            String dsn = firstNonBlank(
                    Config.get(serviceEnvKey(service) + "_MYSQL_DSN"),
                    Config.get("MYSQL_DSN"),
                    Config.get("POLARDB_MYSQL_DSN"));
            String fromDsn = credentialsFromDsn(dsn, true);
            if (fromDsn != null) {
                return fromDsn;
            }
            String prefix = mysqlPrefix();
            String nested = prefix + "_";
            return firstValue("", prefix + "_PASSWORD", "MYSQL_PASSWORD", "POLARDB_MYSQL_PASSWORD",
                    "POLARDB_PASSWORD");
        }
        String prefix = "gaussdb".equals(pgFlavor()) ? "GAUSSDB" : "POLARDB";
        if (!isBlank(Config.get(prefix + "_HOST"))) {
            return envOr(prefix + "_PASSWORD", "");
        }
        return envOr("POSTGRES_PASSWORD", "");
    }

    public static String username(String service) {
        if (DbDialect.isMysql()) {
            String dsn = firstNonBlank(
                    Config.get(serviceEnvKey(service) + "_MYSQL_DSN"),
                    Config.get("MYSQL_DSN"),
                    Config.get("POLARDB_MYSQL_DSN"));
            String fromDsn = credentialsFromDsn(dsn, false);
            if (fromDsn != null) {
                return fromDsn;
            }
            String prefix = mysqlPrefix();
            String nested = prefix + "_";
            return firstValue("ruilog", prefix + "_USER", "MYSQL_USER", "POLARDB_MYSQL_USER",
                    "POLARDB_USER");
        }
        String prefix = "gaussdb".equals(pgFlavor()) ? "GAUSSDB" : "POLARDB";
        if (!isBlank(Config.get(prefix + "_HOST"))) {
            return envOr(prefix + "_USER", "loguser");
        }
        return envOr("POSTGRES_USER", "loguser");
    }

    private static String credentialsFromDsn(String dsn, boolean password) {
        if (dsn == null || dsn.isBlank()) {
            return null;
        }
        String v = dsn.replaceFirst("^jdbc:", "");
        int at = v.indexOf('@');
        int scheme = v.indexOf("://");
        if (at < 0 || scheme < 0 || at < scheme) {
            return null;
        }
        String userInfo = v.substring(scheme + 3, at);
        int colon = userInfo.indexOf(':');
        String user = colon < 0 ? userInfo : userInfo.substring(0, colon);
        String pwd = colon < 0 ? "" : userInfo.substring(colon + 1);
        return URLDecoder.decode(password ? pwd : user, StandardCharsets.UTF_8);
    }

    private static String pgFlavor() {
        String flavor = Config.get("DB_FLAVOR").toLowerCase();
        if (!"polardb".equals(flavor) && !"gaussdb".equals(flavor)) {
            flavor = isBlank(Config.get("GAUSSDB_HOST")) ? "polardb" : "gaussdb";
        }
        return flavor;
    }

    private static String mysqlPrefix() {
        if (!isBlank(Config.get("POLARDB_MYSQL_HOST"))) {
            return "POLARDB_MYSQL";
        }
        if (!isBlank(Config.get("MYSQL_HOST"))) {
            return "MYSQL";
        }
        if (!isBlank(Config.get("POLARDB_HOST"))) {
            return "POLARDB";
        }
        return "MYSQL";
    }

    private static String serviceEnvKey(String service) {
        return service.toUpperCase().replace('-', '_');
    }

    private static String envOr(String key, String fallback) {
        String v = trimToNull(Config.get(key));
        return v == null ? fallback : v;
    }

    private static int intEnv(String key, int fallback) {
        try {
            return Integer.parseInt(envOr(key, String.valueOf(fallback)));
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    /** 按配置键名依次取值（不是取字面量）。 */
    private static String firstValue(String fallback, String... keys) {
        for (String key : keys) {
            String v = trimToNull(Config.get(key));
            if (v != null) {
                return v;
            }
        }
        return fallback;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (!isBlank(v)) {
                return v.trim();
            }
        }
        return null;
    }

    private static String trimToNull(String v) {
        return isBlank(v) ? null : v.trim();
    }

    private static boolean isBlank(String v) {
        return v == null || v.isBlank();
    }
}
