package com.nari.ruilog.ingest.mq;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.nari.ruilog.ingest.Env;
import com.nari.ruilog.ingest.es.EsClient;
import com.nari.ruilog.ingest.index.IndexManager;
import com.nari.ruilog.ingest.schema.LogSchema;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

/**
 * MQ 不可用时的直写兜底：改成有界队列 + 后台单线程写 ES，不再占用请求线程。
 *
 * <p>故障切换时请求线程只做一次入队（几十微秒），不会被 ES 的慢 IO 拖死；
 * 队列满说明 ES 也扛不住，直接让调用方收到 503 + Retry-After，交给采集器重试，
 * 比无限堆积内存安全。
 */
@Component
public class IngestFallbackWriter {

    private static final Logger log = LoggerFactory.getLogger(IngestFallbackWriter.class);

    private record Batch(String tenant, String index, List<Map<String, Object>> docs) {
    }

    private final EsClient es;
    private final IndexManager index;
    private final BlockingQueue<Batch> queue =
            new ArrayBlockingQueue<>(Math.max(1, Env.getInt("INGEST_FALLBACK_QUEUE", 2000)));
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "es-fallback-writer");
        t.setDaemon(true);
        return t;
    });
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong written = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private volatile boolean running = true;

    public IngestFallbackWriter(EsClient es, IndexManager index) {
        this.es = es;
        this.index = index;
    }

    @PostConstruct
    void start() {
        worker.submit(() -> {
            while (running) {
                Batch b;
                try {
                    b = queue.take();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return;
                }
                try {
                    String idx = b.index();
                    if (idx == null || idx.isEmpty() || "logs-write".equals(idx)) {
                        idx = index.ensureWriteTarget(es, b.tenant());
                    }
                    es.bulk(actions(idx, b.docs()));
                    written.addAndGet(b.docs().size());
                } catch (RuntimeException ex) {
                    failed.incrementAndGet();
                    log.warn("MQ 降级直写失败，本批 {} 条未落盘：{}: {}",
                            b.docs().size(), ex.getClass().getSimpleName(), ex.getMessage());
                }
            }
        });
    }

    /** 入队成功返回 true；队列已满返回 false，由调用方回 503 让采集器重试。 */
    public boolean offer(String tenant, String index, List<Map<String, Object>> docs) {
        boolean ok = queue.offer(new Batch(tenant, index, docs));
        if (!ok) {
            dropped.addAndGet(docs.size());
            log.warn("MQ 降级队列已满（{} 批），本批 {} 条改为 503 让采集器重试",
                    queue.size(), docs.size());
        }
        return ok;
    }

    public Map<String, Object> health() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("queueDepth", queue.size());
        out.put("queueCapacity", queue.size() + queue.remainingCapacity());
        out.put("writtenDocs", written.get());
        out.put("failedBatches", failed.get());
        out.put("droppedDocs", dropped.get());
        return out;
    }

    private static List<Map<String, Object>> actions(String idx, List<Map<String, Object>> docs) {
        List<Map<String, Object>> out = new ArrayList<>(docs.size());
        for (Map<String, Object> d : docs) {
            String id = LogSchema.str(d.get("event_id"));
            if (id.isEmpty()) {
                out.add(Map.of("_index", idx, "_source", d));
            } else {
                out.add(Map.of("_index", idx, "_id", id, "_source", d));
            }
        }
        return out;
    }

    @PreDestroy
    void stop() {
        running = false;
        worker.shutdownNow();
    }
}
