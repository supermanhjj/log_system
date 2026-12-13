package com.nari.ruilog.ingest.web;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import com.nari.ruilog.ingest.Env;
import com.nari.ruilog.ingest.db.IngestDb;
import com.nari.ruilog.ingest.db.IngestSchema;
import com.nari.ruilog.ingest.es.EsClient;
import com.nari.ruilog.ingest.index.IndexManager;
import com.nari.ruilog.ingest.mq.MqConsumer;
import com.nari.ruilog.ingest.schema.LogSchema;
import com.nari.ruilog.ingest.source.SourceHealth;
import com.nari.ruilog.ingest.source.SourceService;

/**
 * 启动编排（Python startup 的移植）：建表/播种 → 后台就绪门 → 别名校正 + 内置消费端 + 数据源巡检。
 *
 * <p>全部放后台线程：/health 立刻可用，探针不受 Elasticsearch 冷启动影响。
 */
@Component
public class IngestBootstrap {

    private static final Logger log = LoggerFactory.getLogger(IngestBootstrap.class);

    private static final int READY_TIMEOUT_SEC = Env.getInt("SEARCH_READY_TIMEOUT", 60);
    private static final int HEALTH_INTERVAL_SEC = Env.getInt("SOURCE_HEALTH_INTERVAL_SEC", 300);
    private static final boolean CONSUMER_ONLY = MqConsumer.consumerOnly();
    /** true 时模板/ILM 未就绪就不启动消费端，避免先用动态 mapping 写脏索引。 */
    private static final boolean REQUIRE_TEMPLATE = Env.flag("SEARCH_REQUIRE_TEMPLATE", false);
    private static final long TEMPLATE_RETRY_MS = 10_000L;

    private final IngestSchema schema;
    private final IngestDb db;
    private final EsClient es;
    private final IndexManager index;
    private final MqConsumer consumer;
    private final SourceService sources;
    private final SourceHealth sourceHealth;
    private final com.nari.ruilog.ingest.pipeline.Pipeline pipeline;

    public IngestBootstrap(IngestSchema schema, IngestDb db, EsClient es, IndexManager index,
                           MqConsumer consumer, SourceService sources, SourceHealth sourceHealth,
                           com.nari.ruilog.ingest.pipeline.Pipeline pipeline) {
        this.schema = schema;
        this.db = db;
        this.es = es;
        this.index = index;
        this.consumer = consumer;
        this.sources = sources;
        this.sourceHealth = sourceHealth;
        this.pipeline = pipeline;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        schema.init();
        schema.seedBuiltinSources();
        // 规则预热：否则 /health 的 rules 会一直显示 0，现场误判成"规则没生效"
        try {
            pipeline.load();
        } catch (RuntimeException ex) {
            log.warn("解析规则预热失败（首条日志到达时会再加载）：{}: {}",
                    ex.getClass().getSimpleName(), ex.getMessage());
        }
        daemon("ingest-bootstrap", this::bootstrapDownstream);
        if (!CONSUMER_ONLY) {
            // 别名刷新与数据源巡检属于接入侧职责，消费实例重复跑只会两边互相覆盖状态
            daemon("ingest-alias-refresh", this::aliasRefreshLoop);
            daemon("source-health-sweep", this::sourceHealthLoop);
        }
    }

    private static void daemon(String name, Runnable body) {
        Thread t = new Thread(body, name);
        t.setDaemon(true);
        t.start();
    }

    private void bootstrapDownstream() {
        waitSearchReady();
        // 模板/ILM 必须在建索引之前就绪；失败时由 /health/ready 把 Pod 摘流，不靠人工记得跑脚本。
        // REQUIRE_TEMPLATE=true 时还要暂停消费端：否则 Pod 虽未就绪，消费线程仍可能先写脏索引。
        if (!awaitSearchTemplate() && REQUIRE_TEMPLATE) {
            log.error("Elasticsearch 索引模板/ILM 未就绪，消费端不启动；"
                    + "修复 ES 权限/地址后重启 Pod，或设置 SEARCH_REQUIRE_TEMPLATE=false 跳过闸门");
            return;
        }
        // 消费专用实例（第 10 个 Deployment）只跑消费端：不建租户索引别名、不写业务表，
        // 这些由接入实例负责，避免两个角色互相覆盖。
        if (CONSUMER_ONLY) {
            log.info("当前实例为消费专用实例（CONSUMER_ONLY=true），只启动 MQ 消费端");
            consumer.start();
            return;
        }
        ensureTenantTargets();
        consumer.start();
    }

    /** 返回模板是否就绪；强制要求时按 10s 重试，避免 ES 短暂抖动导致 Pod 直接崩溃。 */
    private boolean awaitSearchTemplate() {
        while (!Thread.currentThread().isInterrupted()) {
            if (index.ensureSearchTemplate(es)) {
                return true;
            }
            if (!REQUIRE_TEMPLATE) {
                return false;
            }
            log.error("索引模板/ILM 仍未就绪，{}s 后重试（消费端保持暂停）", TEMPLATE_RETRY_MS / 1000);
            try {
                Thread.sleep(TEMPLATE_RETRY_MS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    /** 就绪门：Docker/节点重启后 ES 要 20~40s 才监听，先等可消掉首条「消费失败」噪音。 */
    private void waitSearchReady() {
        long deadline = System.currentTimeMillis() + READY_TIMEOUT_SEC * 1000L;
        boolean announced = false;
        while (System.currentTimeMillis() < deadline) {
            try {
                es.info();
                return;
            } catch (EsClient.EsException ex) {
                if (ex.getStatus() == 401 || ex.getStatus() == 403) {
                    log.error("Elasticsearch 认证失败（HTTP {}），请检查检索账号与密码配置", ex.getStatus());
                    return;
                }
                if (!announced) {
                    log.warn("Elasticsearch 尚未就绪，继续等待（最多 {}s）：{}", READY_TIMEOUT_SEC, ex.getMessage());
                    announced = true;
                }
            } catch (RuntimeException ex) {
                if (!announced) {
                    log.warn("Elasticsearch 尚未就绪，继续等待（最多 {}s）：{}", READY_TIMEOUT_SEC,
                            ex.getClass().getSimpleName());
                    announced = true;
                }
            }
            sleep(2000);
        }
        log.error("等待 Elasticsearch 就绪超时（{}s），先启动消费端，写入侧继续重试", READY_TIMEOUT_SEC);
    }

    /** 维护每个租户的当天索引与读写别名；kafka 稳态下没有它，Flink 首写会建出同名真实索引。 */
    private void ensureTenantTargets() {
        List<String> codes = new ArrayList<>();
        try {
            for (Map<String, Object> row : db.query("SELECT code FROM tenants WHERE enabled ORDER BY id")) {
                codes.add(LogSchema.str(row.get("code")));
            }
        } catch (RuntimeException ex) {
            log.warn("租户列表读取失败，跳过别名校正：{}: {}", ex.getClass().getSimpleName(), ex.getMessage());
            return;
        }
        for (String code : codes) {
            try {
                index.ensureWriteTarget(es, code);
            } catch (RuntimeException ex) {
                log.warn("租户 {} 索引别名校正失败：{}: {}", code, ex.getClass().getSimpleName(), ex.getMessage());
            }
        }
    }

    private void aliasRefreshLoop() {
        while (true) {
            sleep(600_000);
            ensureTenantTargets();
        }
    }

    /** 数据源巡检：没人刷页面时状态也要动；末尾收口陈旧告警事件。 */
    private void sourceHealthLoop() {
        sleep(30_000);
        while (true) {
            List<String> tenants = new ArrayList<>();
            try {
                for (Map<String, Object> row : db.query("SELECT code FROM tenants")) {
                    String code = LogSchema.str(row.get("code"));
                    if (!code.isEmpty()) {
                        tenants.add(code);
                    }
                }
            } catch (RuntimeException ex) {
                log.warn("数据源巡检读取租户失败，仅巡检 log-system：{}: {}",
                        ex.getClass().getSimpleName(), ex.getMessage());
            }
            if (tenants.isEmpty()) {
                tenants.add(Env.get("PLATFORM_TENANT", "log-system"));
            }
            Map<String, Object> settings = sources.loadSettings();
            for (String t : tenants) {
                try {
                    sources.mergeSources(t, settings, false);
                } catch (RuntimeException ex) {
                    log.warn("数据源巡检失败（租户 {}）：{}: {}", t, ex.getClass().getSimpleName(), ex.getMessage());
                }
            }
            try {
                sourceHealth.reconcileStale(db::exec);
            } catch (RuntimeException ex) {
                log.warn("陈旧告警事件收口失败：{}: {}", ex.getClass().getSimpleName(), ex.getMessage());
            }
            sleep(HEALTH_INTERVAL_SEC * 1000L);
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
