package com.nari.ruilog.common.db;

import java.util.ArrayList;
import java.util.List;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.zaxxer.hikari.HikariDataSource;

/**
 * 数据源装配：环境变量口径与 Python 版 dbconf.py 保持一致，换库只改环境变量。
 *
 * <p>优先级：
 * <ol>
 *   <li>{@code <SERVICE>_JDBC_URL} / {@code DATABASE_URL} / {@code PG_JDBC_URL} 整串</li>
 *   <li>{@code DB_FLAVOR=gaussdb|polardb} + {@code GAUSSDB_*}/{@code POLARDB_*} 五项</li>
 *   <li>{@code POSTGRES_*}（本地替身，仅为兼容保留）</li>
 * </ol>
 * GaussDB 默认 {@code sslmode=require}，并带 {@code ApplicationName=ruilog-<service>}。
 */
@Configuration
public class RuiLogDataSourceConfig {

    @Bean
    public DataSource dataSource(@Value("${ruilog.service-name:ruilog}") String serviceName) {
        HikariDataSource ds = new HikariDataSource();
        ds.setJdbcUrl(buildJdbcUrl(serviceName));
        ds.setUsername(username());
        ds.setPassword(password());
        ds.setMaximumPoolSize(intEnv("DB_POOL_MAX", 10));
        ds.setMinimumIdle(intEnv("DB_POOL_MIN", 1));
        ds.setConnectionTimeout(5_000);
        ds.setValidationTimeout(3_000);
        ds.setPoolName("ruilog-" + serviceName);
        return ds;
    }

    static String buildJdbcUrl(String service) {
        String override = firstNonBlank(
                System.getenv(serviceEnvKey(service) + "_JDBC_URL"),
                System.getenv("DATABASE_URL"),
                System.getenv("PG_JDBC_URL"));
        if (override != null && override.startsWith("jdbc:")) {
            return override;
        }

        String flavor = System.getenv().getOrDefault("DB_FLAVOR", "").trim().toLowerCase();
        if (!"polardb".equals(flavor) && !"gaussdb".equals(flavor)) {
            flavor = isBlank(System.getenv("GAUSSDB_HOST")) ? "polardb" : "gaussdb";
        }
        String prefix = "gaussdb".equals(flavor) ? "GAUSSDB" : "POLARDB";
        String cloudHost = trimToNull(System.getenv(prefix + "_HOST"));

        String host = cloudHost != null ? cloudHost : envOr("POSTGRES_HOST", "postgres");
        String port = cloudHost != null ? envOr(prefix + "_PORT", "5432") : envOr("POSTGRES_PORT", "5432");
        String user = cloudHost != null ? envOr(prefix + "_USER", "loguser") : envOr("POSTGRES_USER", "loguser");
        String db = cloudHost != null ? envOr(prefix + "_DB", "logdb") : envOr("POSTGRES_DB", "logdb");

        List<String> params = new ArrayList<>();
        params.add("ApplicationName=ruilog-" + service);
        if (cloudHost != null) {
            params.add("sslmode=" + envOr(prefix + "_SSLMODE", "require"));
            String rootCert = trimToNull(System.getenv(prefix + "_SSLROOTCERT"));
            if (rootCert != null) {
                params.add("sslrootcert=" + rootCert);
            }
        }
        if ("gaussdb".equals(flavor)) {
            params.add("currentSchema=public");
        }
        return "jdbc:postgresql://" + host + ":" + port + "/" + db + "?" + String.join("&", params);
    }

    /** 连接口令单独取，避免把密码拼进 URL 被日志带出。 */
    public static String password() {
        String flavor = System.getenv().getOrDefault("DB_FLAVOR", "").trim().toLowerCase();
        if (!"polardb".equals(flavor) && !"gaussdb".equals(flavor)) {
            flavor = isBlank(System.getenv("GAUSSDB_HOST")) ? "polardb" : "gaussdb";
        }
        String prefix = "gaussdb".equals(flavor) ? "GAUSSDB" : "POLARDB";
        if (!isBlank(System.getenv(prefix + "_HOST"))) {
            return envOr(prefix + "_PASSWORD", "");
        }
        return envOr("POSTGRES_PASSWORD", "");
    }

    public static String username() {
        String flavor = System.getenv().getOrDefault("DB_FLAVOR", "").trim().toLowerCase();
        if (!"polardb".equals(flavor) && !"gaussdb".equals(flavor)) {
            flavor = isBlank(System.getenv("GAUSSDB_HOST")) ? "polardb" : "gaussdb";
        }
        String prefix = "gaussdb".equals(flavor) ? "GAUSSDB" : "POLARDB";
        if (!isBlank(System.getenv(prefix + "_HOST"))) {
            return envOr(prefix + "_USER", "loguser");
        }
        return envOr("POSTGRES_USER", "loguser");
    }

    private static String serviceEnvKey(String service) {
        return service.toUpperCase().replace('-', '_');
    }

    private static String envOr(String key, String fallback) {
        String v = trimToNull(System.getenv(key));
        return v == null ? fallback : v;
    }

    private static int intEnv(String key, int fallback) {
        try {
            return Integer.parseInt(envOr(key, String.valueOf(fallback)));
        } catch (NumberFormatException ex) {
            return fallback;
        }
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
