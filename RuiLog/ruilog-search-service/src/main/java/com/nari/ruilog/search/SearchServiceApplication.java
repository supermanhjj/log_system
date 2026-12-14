package com.nari.ruilog.search;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;

import com.nari.ruilog.common.db.JsonCodec;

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
}
