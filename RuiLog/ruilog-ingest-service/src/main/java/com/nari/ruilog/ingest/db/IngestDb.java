package com.nari.ruilog.ingest.db;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** PostgreSQL / GaussDB 访问薄封装：参数统一用 JDBC 的 ? 占位符。 */
@Component
public class IngestDb {

    private final JdbcTemplate jdbc;

    public IngestDb(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public JdbcTemplate jdbc() {
        return jdbc;
    }

    public List<Map<String, Object>> query(String sql, Object... args) {
        return jdbc.queryForList(sql, args);
    }

    public Map<String, Object> one(String sql, Object... args) {
        List<Map<String, Object>> rows = jdbc.queryForList(sql, args);
        return rows.isEmpty() ? new LinkedHashMap<>() : rows.get(0);
    }

    /** 统一执行入口：DDL 由 RuiLogJdbcTemplate.update 内部收口到 executeDdl，不再绕路。 */
    public void exec(String sql, Object... args) {
        jdbc.update(sql, args);
    }

    /**
     * UPSERT 后取主键。拿不到主键就是没写进去，必须抛错——不能返回 null 让上层照旧回 201。
     */
    public Long insertReturningId(String sql, Object... args) {
        Long id;
        try {
            id = jdbc.queryForObject(sql, Long.class, args);
        } catch (EmptyResultDataAccessException ex) {
            throw new IllegalStateException("UPSERT 未返回主键（零行或回落查询为空），数据未落库", ex);
        }
        if (id == null) {
            throw new IllegalStateException("UPSERT 返回空主键，数据未落库");
        }
        return id;
    }
}
