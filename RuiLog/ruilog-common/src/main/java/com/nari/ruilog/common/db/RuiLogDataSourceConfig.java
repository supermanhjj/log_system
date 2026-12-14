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

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(RuiLogDataSourceConfig.class);
    private static final java.util.regex.Pattern SCHEMA =
            java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z0-9_$]{0,62}");

    @Bean
    public DataSource dataSource(@Value("${ruilog.service-name:ruilog}") String serviceName) {
        HikariDataSource ds = new HikariDataSource();
        String url = buildJdbcUrl(serviceName);
        checkDriverConsistency(serviceName, url);
        ds.setJdbcUrl(url);
        ds.setUsername(username(serviceName));
        ds.setPassword(password(serviceName));
        ds.setMaximumPoolSize(intEnv("DB_POOL_MAX", 10));
        ds.setMinimumIdle(intEnv("DB_POOL_MIN", 1));
        ds.setConnectionTimeout(intEnv("RUILOG_DB_CONNECT_TIMEOUT_MS", 5_000));
        ds.setValidationTimeout(3_000);
        ds.setPoolName("ruilog-" + serviceName);
        verifySchema(ds);
        DbCapabilities.ensure(ds);
        return ds;
    }

    /**
     * 连上以后核对 current_schema()：配了不等于生效，等于白配。
     *
     * <p>只有显式配置了 schema 才强校验——原生 PG 不配就老老实实用库默认 schema，
     * 不能被这里强行要求成 public；校验查不出结果（权限/只读代理）直接失败，不放过。
     */
    private static void verifySchema(DataSource ds) {
        if (DbDialect.isMysql()) {
            return;
        }
        if (!schemaConfigured()) {
            return;
        }
        String want = schemaName();
        String sql = "SELECT current_schema()";
        String actual;
        try (java.sql.Connection con = ds.getConnection();
             java.sql.Statement st = con.createStatement();
             java.sql.ResultSet rs = st.executeQuery(sql)) {
            actual = rs.next() ? rs.getString(1) : null;
        } catch (java.sql.SQLException ex) {
            throw new IllegalStateException("schema 校验失败（无法读取 current_schema）: " + ex.getMessage(), ex);
        }
        if (actual == null) {
            throw new IllegalStateException("schema 校验失败：current_schema() 返回空，配置值为 " + want);
        }
        if (!want.equalsIgnoreCase(actual)) {
            throw new IllegalStateException("current_schema=" + actual + " 与配置 " + want
                    + " 不一致：检查 DB_SCHEMA/" + pgFlavor().toUpperCase(java.util.Locale.ROOT)
                    + "_SCHEMA 是否进了容器 env，或 JDBC URL 覆盖串里是否漏了 currentSchema");
        }
    }

    /**
     * 驱动与 URL 一致性：现场最常见的坑就是 URL 是 GaussDB（postgres 协议）却装了 MySQL 驱动，
     * 或 DB_FLAVOR=gaussdb 但 Nacos 里的 URL 指向 mysql。这里在启动即失败，不等连库才报错。
     */
    private static void checkDriverConsistency(String service, String url) {
        String lower = url.toLowerCase(java.util.Locale.ROOT);
        String flavor = Config.get("DB_FLAVOR", "");
        String dialect = Config.get("DB_DIALECT", "");
        boolean urlMysql = lower.startsWith("jdbc:mysql:");
        boolean urlPg = lower.startsWith("jdbc:postgresql:");
        if (!urlMysql && !urlPg) {
            throw new IllegalStateException("无法识别的 JDBC URL 协议：" + redact(url));
        }
        boolean flavorGauss = "gaussdb".equalsIgnoreCase(flavor);
        if ((urlMysql && flavorGauss) || (urlPg && "mysql".equalsIgnoreCase(dialect))) {
            throw new IllegalStateException("驱动配置冲突：DB_FLAVOR=" + flavor + " / DB_DIALECT=" + dialect
                    + " 与 JDBC URL 协议不一致（" + redact(url) + "），请核对 Nacos 与容器环境变量");
        }
        String driver = urlMysql ? "com.mysql.cj.jdbc.Driver" : "org.postgresql.Driver";
        Class<?> driverClass;
        try {
            driverClass = Class.forName(driver);
        } catch (ClassNotFoundException ex) {
            throw new IllegalStateException("缺少 JDBC 驱动 " + driver + "，URL=" + redact(url)
                    + "，请检查镜像内是否打入对应驱动 jar", ex);
        }
        // Nacos/环境里如果显式指定了驱动类，必须和 URL 协议推出来的一致，否则连库时才报错
        String declared = firstNonBlank(Config.get("SPRING_DATASOURCE_DRIVER_CLASS_NAME"),
                Config.get("DB_DRIVER_CLASS"));
        if (declared != null && !declared.trim().equals(driver)) {
            throw new IllegalStateException("驱动配置冲突：URL 协议要求 " + driver
                    + "，但配置里写的是 " + declared + "（" + redact(url) + "）");
        }
        String jar = jarOf(driverClass);
        log.info("数据源就绪 service={} flavor={} dialect={} driver={} jar={} url={} schema={}",
                service, flavor.isEmpty() ? "-" : flavor,
                dialect.isEmpty() ? DbDialect.dialectType().name().toLowerCase(java.util.Locale.ROOT) : dialect,
                driver, jar, redact(url), urlMysql ? "-" : schemaName());
    }

    /** 记录驱动真实来源：容器里到底加载的是哪个 jar，排障时不用再猜。 */
    private static String jarOf(Class<?> clazz) {
        try {
            java.security.CodeSource cs = clazz.getProtectionDomain().getCodeSource();
            if (cs == null || cs.getLocation() == null) {
                return "unknown";
            }
            String path = cs.getLocation().getPath();
            int slash = path.lastIndexOf('/');
            return slash >= 0 ? path.substring(slash + 1) : path;
        } catch (RuntimeException ex) {
            return "unknown";
        }
    }

    /** 日志里不留口令：去掉 URL 中的 password=/pwd=。 */
    private static String redact(String url) {
        return url.replaceAll("(?i)(password|pwd)=[^&]*", "$1=***");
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
        // 显式配了 schema 就带上 currentSchema，不分 gaussdb / polardb：
        // 否则 verifySchema 会读到库默认 schema，报"配了不生效"，而用户其实只想换 schema。
        if (schemaConfigured()) {
            params.add("currentSchema=" + schemaName());
        }
        return "jdbc:postgresql://" + host + ":" + port + "/" + db + "?" + String.join("&", params);
    }

    /** 是否显式配置了目标 schema（三者任一非空）。 */
    static boolean schemaConfigured() {
        return firstNonBlank(
                Config.get(pgFlavor().toUpperCase(java.util.Locale.ROOT) + "_SCHEMA"),
                Config.get("DB_SCHEMA"),
                Config.get("GAUSSDB_SCHEMA")) != null;
    }

    /**
     * 目标 schema：现场库里 public 常常不给建表权限，必须能换成业务自己的 schema。
     *
     * <p>取值优先级 {@code <FLAVOR>_SCHEMA} → {@code DB_SCHEMA} → public；
     * 只接受合法标识符，避免拼进 URL 后变成注入面。
     */
    static String schemaName() {
        String raw = firstNonBlank(
                Config.get(pgFlavor().toUpperCase(java.util.Locale.ROOT) + "_SCHEMA"),
                Config.get("DB_SCHEMA"),
                Config.get("GAUSSDB_SCHEMA"));
        String schema = raw == null ? "public" : raw.trim();
        if (!SCHEMA.matcher(schema).matches()) {
            throw new IllegalArgumentException("schema 名称非法（只允许字母数字下划线，且不以数字开头）：" + schema);
        }
        return schema;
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
