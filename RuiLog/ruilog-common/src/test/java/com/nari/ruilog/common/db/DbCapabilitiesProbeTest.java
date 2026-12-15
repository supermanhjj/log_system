package com.nari.ruilog.common.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.Map;
import java.util.function.Predicate;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.nari.ruilog.common.config.RuntimeConfig;

/**
 * 能力自检的失败语义：探针本身出问题（没 TEMP 权限、语法不支持）时，
 * 只能得出"不支持"或"未知"，不能把连接/schema 类问题当成数据库没能力。
 */
class DbCapabilitiesProbeTest {

    @AfterEach
    void tearDown() {
        RuntimeConfig.clear();
        DbCapabilities.reset();
    }

    @Test
    @DisplayName("没有 TEMP 权限：全部能力判未知，仍能选出一条可跑的 UPSERT 路径")
    void noTempPermissionIsUnknownNotUnsupported() {
        RuntimeConfig.putAll(Map.of("DB_DIALECT", "gaussdb", "DB_FLAVOR", "gaussdb",
                "GAUSSDB_UPSERT_MODE", "auto"));
        DbCapabilities.reset();
        DataSource ds = fakeDataSource(sql -> sql.contains("TEMP"), "42501");

        DbCapabilities.ensure(ds);

        assertThat(DbCapabilities.statusOf(DbCapabilities.Feature.ON_CONFLICT))
                .isEqualTo(CapabilityStatus.UNKNOWN);
        assertThat(DbCapabilities.statusOf(DbCapabilities.Feature.JSONB))
                .isEqualTo(CapabilityStatus.UNKNOWN);
        // 未知也要能落地：走两步法，不依赖 ON CONFLICT
        assertThat(DbCapabilities.upsertPath()).isEqualTo(DbCapabilities.UpsertPath.TWO_STEP);
        // GaussDB 上 RETURNING 未知按"不可用"处理：走写后回查，不会把不确定的语法下发出去
        assertThat(DbCapabilities.returningUsable()).isFalse();
    }

    @Test
    @DisplayName("内核不认 ON CONFLICT：只该否定这一项，JSONB/RETURNING 仍然可用")
    void syntaxErrorOnlyDowngradesThatFeature() {
        RuntimeConfig.putAll(Map.of("DB_DIALECT", "gaussdb", "DB_FLAVOR", "gaussdb",
                "GAUSSDB_UPSERT_MODE", "auto"));
        DbCapabilities.reset();
        DataSource ds = fakeDataSource(sql -> sql.contains("ON CONFLICT"), "42601");

        DbCapabilities.ensure(ds);

        assertThat(DbCapabilities.statusOf(DbCapabilities.Feature.ON_CONFLICT))
                .isEqualTo(CapabilityStatus.UNSUPPORTED);
        assertThat(DbCapabilities.statusOf(DbCapabilities.Feature.JSONB))
                .isEqualTo(CapabilityStatus.SUPPORTED);
        assertThat(DbCapabilities.upsertPath()).isEqualTo(DbCapabilities.UpsertPath.TWO_STEP);
    }

    @Test
    @DisplayName("对象不可见（42P01）不是能力缺失")
    void tableInvisibleIsUnknown() {
        // 0.2.3 起 GaussDB 不再实测 ON CONFLICT，这条语义改在仍走实测的 PG 分支上验证
        RuntimeConfig.putAll(Map.of("DB_DIALECT", "postgres", "DB_FLAVOR", "postgres"));
        DbCapabilities.reset();
        DataSource ds = fakeDataSource(sql -> sql.contains("ON CONFLICT"), "42P01");

        DbCapabilities.ensure(ds);

        assertThat(DbCapabilities.statusOf(DbCapabilities.Feature.ON_CONFLICT))
                .isEqualTo(CapabilityStatus.UNKNOWN);
    }

    @Test
    @DisplayName("驱动把错误包成 RuntimeException：探针不穿透，能力按未知处理")
    void runtimeExceptionFromDriverDoesNotEscape() {
        RuntimeConfig.putAll(Map.of("DB_DIALECT", "gaussdb", "DB_FLAVOR", "gaussdb"));
        DbCapabilities.reset();
        // 现场 GaussDatabaseException 就是这种形态：不是 SQLException，catch(SQLException) 接不住
        DataSource ds = brokenDataSource();

        assertThatCode(() -> DbCapabilities.ensure(ds)).doesNotThrowAnyException();
        assertThat(DbCapabilities.statusOf(DbCapabilities.Feature.ON_CONFLICT))
                .isEqualTo(CapabilityStatus.UNKNOWN);
    }

    // ------------------------------------------------------------------
    // 用代理伪造一次"探针全部执行完但没有 TEMP 权限/语法不支持"的连接
    // ------------------------------------------------------------------
    /** 建连接就抛 RuntimeException，模拟驱动把 SQL 错误包装成非受检异常。 */
    private static DataSource brokenDataSource() {
        InvocationHandler dataSource = (proxy, method, args) -> {
            if ("getConnection".equals(method.getName())) {
                throw new IllegalStateException("GaussDatabaseException: wrapped");
            }
            return defaultValue(method);
        };
        return (DataSource) Proxy.newProxyInstance(
                DbCapabilitiesProbeTest.class.getClassLoader(), new Class<?>[] {DataSource.class}, dataSource);
    }

    private static DataSource fakeDataSource(Predicate<String> failing, String sqlState) {
        InvocationHandler connection = (proxy, method, args) -> switch (method.getName()) {
            case "getAutoCommit" -> Boolean.TRUE;
            case "setAutoCommit", "rollback", "close", "commit" -> null;
            case "setSavepoint" -> savepoint();
            case "createStatement" -> statement(null, failing, sqlState, false);
            case "prepareStatement" -> statement(String.valueOf(args[0]), failing, sqlState, true);
            case "isValid" -> Boolean.TRUE;
            default -> defaultValue(method);
        };
        Connection con = (Connection) Proxy.newProxyInstance(
                DbCapabilitiesProbeTest.class.getClassLoader(), new Class<?>[] {Connection.class}, connection);
        InvocationHandler dataSource = (proxy, method, args) -> switch (method.getName()) {
            case "getConnection" -> con;
            case "close" -> null;
            default -> defaultValue(method);
        };
        return (DataSource) Proxy.newProxyInstance(
                DbCapabilitiesProbeTest.class.getClassLoader(), new Class<?>[] {DataSource.class}, dataSource);
    }

    private static Object statement(String preparedSql, Predicate<String> failing, String sqlState, boolean prepared) {
        InvocationHandler handler = (proxy, method, args) -> {
            switch (method.getName()) {
                case "execute":
                case "executeUpdate":
                    String sql = preparedSql != null ? preparedSql : String.valueOf(args[0]);
                    if (failing.test(sql)) {
                        throw new SQLException("probe failed", sqlState);
                    }
                    return method.getName().equals("execute") ? Boolean.FALSE : 0;
                case "executeQuery":
                    String query = preparedSql != null ? preparedSql : String.valueOf(args[0]);
                    if (failing.test(query)) {
                        throw new SQLException("probe failed", sqlState);
                    }
                    return resultSet();
                case "close":
                    return null;
                default:
                    return defaultValue(method);
            }
        };
        Class<?> type = prepared ? PreparedStatement.class : Statement.class;
        return Proxy.newProxyInstance(DbCapabilitiesProbeTest.class.getClassLoader(),
                new Class<?>[] {type}, handler);
    }

    private static ResultSet resultSet() {
        InvocationHandler handler = (proxy, method, args) -> switch (method.getName()) {
            case "next" -> Boolean.TRUE;
            case "getString" -> "1";
            case "getInt" -> 1;
            case "close" -> null;
            default -> defaultValue(method);
        };
        return (ResultSet) Proxy.newProxyInstance(
                DbCapabilitiesProbeTest.class.getClassLoader(), new Class<?>[] {ResultSet.class}, handler);
    }

    private static Savepoint savepoint() {
        InvocationHandler handler = (proxy, method, args) -> switch (method.getName()) {
            case "getSavepointId" -> 1;
            case "getSavepointName" -> "sp";
            default -> null;
        };
        return (Savepoint) Proxy.newProxyInstance(
                DbCapabilitiesProbeTest.class.getClassLoader(), new Class<?>[] {Savepoint.class}, handler);
    }

    private static Object defaultValue(Method method) {
        Class<?> type = method.getReturnType();
        if (type == boolean.class) {
            return false;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        return null;
    }
}