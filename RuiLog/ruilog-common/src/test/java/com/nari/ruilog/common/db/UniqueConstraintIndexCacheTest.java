package com.nari.ruilog.common.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class UniqueConstraintIndexCacheTest {

    @BeforeEach
    void setUp() {
        UniqueConstraintIndex.clear();
    }

    @Test
    void failedMetadataLoadIsNotCached() throws Exception {
        Connection con = mock(Connection.class);
        AtomicInteger loadCalls = new AtomicInteger();
        when(con.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0, String.class);
            if (sql.contains("current_schema")) {
                return singleValueStatement("public");
            }
            if (sql.contains("FROM pg_class t")) {
                if (loadCalls.getAndIncrement() == 0) {
                    PreparedStatement failing = mock(PreparedStatement.class);
                    when(failing.executeQuery()).thenThrow(new SQLException("metadata busy"));
                    return failing;
                }
                PreparedStatement ps = mock(PreparedStatement.class);
                ResultSet rs = mock(ResultSet.class);
                when(ps.executeQuery()).thenReturn(rs);
                when(rs.next()).thenReturn(true, false);
                when(rs.getString("idx")).thenReturn("uq_code");
                when(rs.getString("col")).thenReturn("code");
                return ps;
            }
            PreparedStatement empty = mock(PreparedStatement.class);
            ResultSet rs = mock(ResultSet.class);
            when(empty.executeQuery()).thenReturn(rs);
            when(rs.next()).thenReturn(false);
            return empty;
        });

        SQLException duplicate = new SQLException(
                "duplicate key value violates unique constraint \"uq_code\"", "23505");

        // 第一次元数据查询失败：本次按无法确认处理，且不能把空结果缓存住
        assertEquals(null, UniqueConstraintIndex.matches(con, "log_items", List.of("code"), duplicate));
        // 数据库恢复后第二次查询成功，应能正常识别目标唯一索引
        assertEquals(Boolean.TRUE,
                UniqueConstraintIndex.matches(con, "log_items", List.of("code"), duplicate));
        assertEquals(2, loadCalls.get());
    }

    private static PreparedStatement singleValueStatement(String value) throws Exception {
        PreparedStatement ps = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true);
        when(rs.getString(1)).thenReturn(value);
        return ps;
    }
}