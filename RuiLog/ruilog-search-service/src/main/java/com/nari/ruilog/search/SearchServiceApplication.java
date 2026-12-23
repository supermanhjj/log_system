package com.nari.ruilog.search;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;

import com.nari.ruilog.common.db.DbDialect;
import com.nari.ruilog.common.db.JsonCodec;
import com.nari.ruilog.search.web.LogExportService;

/** 检索网关启动类：与 auth/system/ingest 共用同一套 JWT 与数据库配置。 */
@SpringBootApplication(scanBasePackages = "com.nari.ruilog")
public class SearchServiceApplication {

    private static final Logger log = LoggerFactory.getLogger(SearchServiceApplication.class);

    public static void main(String[] args) {
        SpringApplication.run(SearchServiceApplication.class, args);
    }

    /** saved_views 建表：与 Python startup 口径一致，失败不阻塞启动。 */
    @Bean
    public ApplicationRunner initSavedViews(JdbcTemplate jdbc) {
        return args -> {
            try {
                jdbc.execute("""
                        CREATE TABLE IF NOT EXISTS saved_views (
                            id SERIAL PRIMARY KEY,
                            tenant_id TEXT NOT NULL,
                            owner TEXT NOT NULL,
                            name TEXT NOT NULL,
                            payload {{jsonObj}},
                            created_at TIMESTAMPTZ DEFAULT now(),
                            updated_at TIMESTAMPTZ DEFAULT now(),
                            UNIQUE (tenant_id, owner, name)
                        )
                        """.replace("{{jsonObj}}", JsonCodec.objectColumn()));
            } catch (RuntimeException ex) {
                log.warn("数据库初始化跳过（表可能已存在或数据库暂不可用）：{}: {}",
                        ex.getClass().getSimpleName(), ex.getMessage());
            }
        };
    }

    /** 日志导出任务表：PG/GaussDB 启动建表；MySQL 由 DbSchema 的初始化脚本负责。 */
    @Bean
    public ApplicationRunner initLogExportTasks(JdbcTemplate jdbc, LogExportService exports) {
        return args -> {
            if (!DbDialect.isMysql()) {
                try {
                    jdbc.execute("""
                            CREATE TABLE IF NOT EXISTS log_export_tasks (
                                task_id VARCHAR(64) PRIMARY KEY,
                                tenant_id VARCHAR(191) NOT NULL,
                                owner VARCHAR(191) NOT NULL,
                                status VARCHAR(32) NOT NULL,
                                request_payload TEXT NOT NULL,
                                total BIGINT NOT NULL DEFAULT -1,
                                processed BIGINT NOT NULL DEFAULT 0,
                                file_name VARCHAR(255) NOT NULL DEFAULT '',
                                file_path VARCHAR(1024) NOT NULL DEFAULT '',
                                file_size BIGINT NOT NULL DEFAULT 0,
                                error_message VARCHAR(1024) NOT NULL DEFAULT '',
                                note VARCHAR(512) NOT NULL DEFAULT '',
                                created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                                updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                                finished_at TIMESTAMPTZ,
                                expires_at TIMESTAMPTZ
                            )
                            """);
                    jdbc.execute("CREATE INDEX IF NOT EXISTS idx_log_export_tasks_owner "
                            + "ON log_export_tasks(owner, created_at DESC)");
                    jdbc.execute("CREATE INDEX IF NOT EXISTS idx_log_export_tasks_status "
                            + "ON log_export_tasks(status)");
                } catch (RuntimeException ex) {
                    log.warn("日志导出任务表初始化跳过（表可能已存在或数据库暂不可用）：{}: {}",
                            ex.getClass().getSimpleName(), ex.getMessage());
                }
            }
            exports.initialize();
        };
    }
}
