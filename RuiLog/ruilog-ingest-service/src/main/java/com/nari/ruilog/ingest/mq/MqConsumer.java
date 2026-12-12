package com.nari.ruilog.ingest.mq;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.nari.ruilog.ingest.Env;
import com.nari.ruilog.ingest.es.EsClient;
import com.nari.ruilog.ingest.index.IndexManager;
import com.nari.ruilog.ingest.schema.LogSchema;
import com.nari.ruilog.ingest.storage.ChWriter;
import com.nari.ruilog.ingest.util.Json;

/**
 * 内置消费端：MQ → ES（_id=event_id 幂等）+ CH，让「只写 MQ」形态在没有 Flink 时也能闭环。
 *
 * <p>位点只在整批写成功后提交；写失败先 seek 回批次起点再退避重试，
 * 重复消费不会产生重复文档（_id 幂等）。
 */
@Component
public class MqConsumer {

    private static final Logger log = LoggerFactory.getLogger(MqConsumer.class);

    private static final String MODE = Env.get("INGEST_STORAGE_MODE", "direct").trim().toLowerCase(Locale.ROOT);
    private static final String MQ_TYPE = Env.get("MQ_TYPE", "kafka").trim().toLowerCase(Locale.ROOT);
    private static final String RAW_TOPIC = Env.get("KAFKA_TOPIC_RAW", "ruilog.logs.raw");
    private static final String TOPIC = computeTopic();

    /** 与 Python resolve_topic 同口径：只有 RocketMQ 需要把点号归一化成连字符。 */
    private static String computeTopic() {
        if ("activemq".equals(MQ_TYPE)) {
            return Env.get("ACTIVEMQ_QUEUE", RAW_TOPIC);
        }
        if ("rocketmq".equals(MQ_TYPE)) {
            String topic = Env.get("ROCKETMQ_TOPIC", "");
            return topic.isEmpty() ? MqRouter.normalizeTopic(RAW_TOPIC) : topic;
        }
        return RAW_TOPIC;
    }
    private static final String GROUP = Env.first("MQ_CONSUMER_GROUP", "ROCKETMQ_GROUP", "ruilog-ingest");
    private static final String START_FROM = Env.get("MQ_CONSUMER_START", "latest").trim().toLowerCase(Locale.ROOT);
    private static final int BATCH = Env.getInt("MQ_CONSUMER_BATCH", 64);
    private static final boolean ENABLED = envEnabled();

    private static boolean envEnabled() {
        String raw = Env.get("MQ_CONSUMER_ENABLED", "").trim().toLowerCase(Locale.ROOT);
        if (!raw.isEmpty()) {
            return !List.of("0", "false", "no", "off").contains(raw);
        }
        // 未显式配置时：仅「只写 MQ」形态默认开启（dual 直写 ES，重复消费没有意义）
        return "kafka".equals(MODE) || "mq".equals(MODE);
    }

    private final EsClient es;
    private final IndexManager index;
    private final ChWriter ch;

    private final Map<String, Object> stats = new LinkedHashMap<>();
    private final AtomicBoolean stop = new AtomicBoolean(false);
    private volatile boolean started;

    private long sumBatches;
    private long sumDocs;
    private long sumSince = System.currentTimeMillis();
    private long failLogAt;

    public MqConsumer(EsClient es, IndexManager index, ChWriter ch) {
        this.es = es;
        this.index = index;
        this.ch = ch;
        synchronized (stats) {
            stats.put("enabled", ENABLED);
            stats.put("mqType", MQ_TYPE);
            stats.put("topic", TOPIC);
            stats.put("group", GROUP);
            stats.put("consumed", 0L);
            stats.put("written", 0L);
            stats.put("failed", 0L);
            stats.put("lastTs", null);
            stats.put("lastError", null);
            stats.put("lastErrTs", null);
            stats.put("lastOkTs", null);
            stats.put("queues", 0);
            stats.put("startedAt", null);
        }
    }

    public Map<String, Object> health() {
        synchronized (stats) {
            return new LinkedHashMap<>(stats);
        }
    }

    public boolean enabled() {
        return ENABLED;
    }

    public void start() {
        if (!ENABLED || started) {
            return;
        }
        started = true;
        try {
            switch (MQ_TYPE) {
                case "rocketmq" -> startRocket();
                case "activemq" -> startStomp();
                default -> startKafka();
            }
            log.info("MQ 消费端已启动：类型 {}，主题 {}，消费组 {}", MQ_TYPE, TOPIC, GROUP);
        } catch (RuntimeException ex) {
            noteFailure(ex);
            // 消费端起不来不阻塞接入网关
            log.error("MQ 消费启动失败：{} 消费端未能启动，原因 {}: {}", MQ_TYPE,
                    ex.getClass().getSimpleName(), ex.getMessage(), ex);
        }
    }

    public void stop() {
        stop.set(true);
    }

    // ------------------------------------------------------------------
    // 写入：按租户分组 → 写别名 → bulk(_id 幂等) → 可选 CH
    // ------------------------------------------------------------------
    private void writeBatch(List<Map<String, Object>> docs) {
        if (docs == null || docs.isEmpty()) {
            return;
        }
        Map<String, List<Map<String, Object>>> byTenant = new LinkedHashMap<>();
        for (Map<String, Object> d : docs) {
            String tenant = LogSchema.firstNonEmpty(d.get("tenant_id"), d.get("tenant")).trim();
            if (tenant.isEmpty()) {
                continue;
            }
            byTenant.computeIfAbsent(tenant, k -> new ArrayList<>()).add(d);
        }
        int droppedTotal = 0;
        for (Map.Entry<String, List<Map<String, Object>>> e : byTenant.entrySet()) {
            String idx = index.ensureWriteTarget(es, e.getKey());
            List<Map<String, Object>> actions = new ArrayList<>(e.getValue().size());
            for (Map<String, Object> d : e.getValue()) {
                String id = LogSchema.firstNonEmpty(d.get("event_id"), d.get("_event_id"));
                if (id.isEmpty()) {
                    actions.add(Map.of("_index", idx, "_source", d));
                } else {
                    actions.add(Map.of("_index", idx, "_id", id, "_source", d));
                }
            }
            // 逐条看 bulk 结果：字段与索引 mapping 冲突（400 parser/illegal_argument）属于
            // 单条脏数据，重试一万次也不会成功，只能丢弃并留证；429/5xx 才值得整批重试。
            EsClient.BulkResult bulk = IndexManager.retryTransientValue(() -> es.bulk(actions, false));
            int dropped = 0;
            if (!bulk.errors().isEmpty()) {
                List<Map<String, Object>> retryable = new ArrayList<>();
                for (Map<String, Object> err : bulk.errors()) {
                    if (!isPoisonDocument(err)) {
                        retryable.add(err);
                        continue;
                    }
                    dropped++;
                    if (dropped <= 3) {
                        log.warn("跳过无法入库的日志：字段与索引映射冲突，已丢弃该条（id={}，原因 {}）",
                                err.get("id"), LogSchema.truncate(String.valueOf(err.get("error")), 200));
                    }
                }
                if (!retryable.isEmpty()) {
                    throw new EsClient.EsException("bulk 部分失败 " + retryable.size() + "/"
                            + actions.size() + "：" + retryable.get(0),
                            LogSchema.toInt(retryable.get(0).get("status"), 500));
                }
            }
            droppedTotal += dropped;
            if (dropped > 0) {
                synchronized (stats) {
                    stats.put("dropped", ((Number) stats.getOrDefault("dropped", 0L)).longValue() + dropped);
                }
            }
            if (ch.enabled()) {
                ch.publish(e.getValue(), e.getKey());
            }
        }
        long now = System.currentTimeMillis();
        synchronized (stats) {
            stats.put("written", ((Number) stats.get("written")).longValue() + docs.size() - droppedTotal);
            stats.put("lastTs", now);
            stats.put("lastOkTs", now);
            // 成功即恢复：清掉上一次错误，避免一条历史报错把健康状态永久拖成 warn
            stats.put("lastError", null);
        }
    }

    /** 该条失败是否属于「这条数据本身有问题」——映射冲突、文档格式非法，重试无意义。 */
    private static boolean isPoisonDocument(Map<String, Object> err) {
        int status = LogSchema.toInt(err.get("status"), 500);
        String reason = String.valueOf(err.get("error")).toLowerCase();
        if (status == 400 || status == 422) {
            return reason.contains("failed to parse field")
                    || reason.contains("mapper_parsing_exception")
                    || reason.contains("document_parsing_exception")
                    || reason.contains("illegal_argument_exception")
                    || reason.contains("strict_dynamic_mapping_exception");
        }
        return false;
    }

    private void noteConsume(int n) {
        sumBatches++;
        sumDocs += n;
        long now = System.currentTimeMillis();
        if (now - sumSince < 60_000) {
            return;
        }
        long batches = sumBatches;
        long docs = sumDocs;
        sumBatches = 0;
        sumDocs = 0;
        sumSince = now;
        // 按分钟汇总，避免每批一条把日志本身变成噪声（也会被采集回采）
        log.info("MQ 消费正常：近 60 秒消费 {} 批共 {} 条", batches, docs);
    }

    private void noteFailure(Throwable ex) {
        synchronized (stats) {
            stats.put("failed", ((Number) stats.get("failed")).longValue() + 1);
            stats.put("lastError", LogSchema.truncate(ex.getClass().getSimpleName() + ": " + ex.getMessage(), 200));
            stats.put("lastErrTs", System.currentTimeMillis());
        }
        long now = System.currentTimeMillis();
        if (now - failLogAt >= 30_000) {   // 同因失败 3 秒一轮重试，30 秒记一次
            failLogAt = now;
            log.error("MQ 消费失败：拉取或写库出错，将重连重试，原因 {}: {}",
                    ex.getClass().getSimpleName(), ex.getMessage(), ex);
        }
    }

    // ------------------------------------------------------------------
    // Kafka
    // ------------------------------------------------------------------
    private void startKafka() {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, MqRouter.KAFKA_BROKER);
        props.put(ConsumerConfig.GROUP_ID_CONFIG, GROUP);
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest".equals(START_FROM) ? "earliest" : "latest");
        props.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, String.valueOf(BATCH));
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        String family = Env.get("KAFKA_BROKER_ADDRESS_FAMILY", "").trim();
        if (!family.isEmpty()) {
            props.put("broker.address.family", family);
        }
        String proto = Env.get("KAFKA_SECURITY_PROTOCOL", "").trim().toUpperCase(Locale.ROOT);
        if (!proto.isEmpty()) {
            props.put("security.protocol", proto);
            if (List.of("SASL_PLAINTEXT", "SASL_SSL").contains(proto)) {
                String mech = Env.get("KAFKA_SASL_MECHANISM", "PLAIN").toUpperCase(Locale.ROOT);
                props.put("sasl.mechanism", mech);
                String loginModule = "SCRAM".equals(mech)
                        ? "org.apache.kafka.common.security.scram.ScramLoginModule"
                        : "org.apache.kafka.common.security.plain.PlainLoginModule";
                props.put("sasl.jaas.config", loginModule + " required username=\""
                        + Env.get("KAFKA_SASL_USERNAME", "") + "\" password=\""
                        + Env.get("KAFKA_SASL_PASSWORD", "") + "\";");
            }
        }
        if (!Env.get("KAFKA_SSL_CA_LOCATION", "").isEmpty()) {
            props.put("ssl.truststore.location", Env.get("KAFKA_SSL_CA_LOCATION", ""));
        }

        KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props);
        consumer.subscribe(List.of(TOPIC));
        synchronized (stats) {
            stats.put("startedAt", System.currentTimeMillis());
        }

        Thread thread = new Thread(() -> {
            while (!stop.get()) {
                ConsumerRecords<String, String> records;
                try {
                    records = consumer.poll(Duration.ofSeconds(1));
                } catch (RuntimeException ex) {
                    noteFailure(ex);
                    sleep(3000);
                    continue;
                }
                if (records.isEmpty()) {
                    continue;
                }
                List<Map<String, Object>> docs = new ArrayList<>();
                Map<TopicPartition, Long> firstOffsets = new HashMap<>();
                for (ConsumerRecord<String, String> r : records) {
                    firstOffsets.putIfAbsent(new TopicPartition(r.topic(), r.partition()), r.offset());
                    if (r.value() == null) {
                        continue;
                    }
                    try {
                        docs.add(Json.readMap(r.value()));
                    } catch (RuntimeException ex) {
                        noteFailure(ex);
                    }
                }
                synchronized (stats) {
                    stats.put("consumed", ((Number) stats.get("consumed")).longValue() + docs.size());
                }
                if (docs.isEmpty()) {
                    commit(consumer, records);
                    continue;
                }
                try {
                    writeBatch(docs);
                    commit(consumer, records);
                    noteConsume(docs.size());
                } catch (RuntimeException ex) {
                    noteFailure(ex);
                    // 整批失败：seek 回批次起点，下一轮重试；不提交位点
                    for (Map.Entry<TopicPartition, Long> e : firstOffsets.entrySet()) {
                        consumer.seek(e.getKey(), e.getValue());
                    }
                    sleep(3000);
                }
            }
            consumer.close();
        }, "mq-consume-kafka");
        thread.setDaemon(true);
        thread.start();
    }

    private static void commit(KafkaConsumer<String, String> consumer, ConsumerRecords<String, String> records) {
        Map<TopicPartition, OffsetAndMetadata> offsets = new HashMap<>();
        for (TopicPartition tp : records.partitions()) {
            List<ConsumerRecord<String, String>> list = records.records(tp);
            offsets.put(tp, new OffsetAndMetadata(list.get(list.size() - 1).offset() + 1));
        }
        if (!offsets.isEmpty()) {
            consumer.commitSync(offsets);
        }
    }

    // ------------------------------------------------------------------
    // RocketMQ
    // ------------------------------------------------------------------
    private void startRocket() {
        String namesrv = Env.get("ROCKETMQ_NAMESRV", "");
        if (namesrv.isEmpty()) {
            throw new IllegalStateException("未配置 ROCKETMQ_NAMESRV");
        }
        try {
            org.apache.rocketmq.client.consumer.DefaultMQPushConsumer consumer =
                    new org.apache.rocketmq.client.consumer.DefaultMQPushConsumer(GROUP);
            consumer.setNamesrvAddr(namesrv);
            consumer.setConsumeFromWhere(org.apache.rocketmq.common.consumer.ConsumeFromWhere.CONSUME_FROM_LAST_OFFSET);
            consumer.setConsumeMessageBatchMaxSize(BATCH);
            consumer.subscribe(TOPIC, "*");
            consumer.registerMessageListener((org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently)
                    (msgs, context) -> {
                        List<Map<String, Object>> docs = new ArrayList<>();
                        for (org.apache.rocketmq.common.message.MessageExt m : msgs) {
                            try {
                                docs.add(Json.readMap(new String(m.getBody(), java.nio.charset.StandardCharsets.UTF_8)));
                            } catch (RuntimeException ex) {
                                noteFailure(ex);
                            }
                        }
                        synchronized (stats) {
                            stats.put("consumed", ((Number) stats.get("consumed")).longValue() + docs.size());
                        }
                        try {
                            writeBatch(docs);
                            noteConsume(docs.size());
                            return org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
                        } catch (RuntimeException ex) {
                            noteFailure(ex);
                            // 返回稍后重试：位点不前进，等价于 Python「写成功后才提交」
                            return org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus.RECONSUME_LATER;
                        }
                    });
            consumer.start();
            synchronized (stats) {
                stats.put("queues", 4);
                stats.put("startedAt", System.currentTimeMillis());
            }
        } catch (org.apache.rocketmq.client.exception.MQClientException ex) {
            throw new IllegalStateException("rocketmq consumer start failed: " + ex.getMessage(), ex);
        }
    }

    // ------------------------------------------------------------------
    // ActiveMQ（STOMP）
    // ------------------------------------------------------------------
    private void startStomp() {
        Thread thread = new Thread(() -> {
            while (!stop.get()) {
                StompConnection conn = null;
                try {
                    conn = new StompConnection(MqRouter.ACTIVEMQ_HOST, MqRouter.ACTIVEMQ_PORT,
                            MqRouter.ACTIVEMQ_USER, MqRouter.ACTIVEMQ_PASSWORD, 5000, 30000);
                    conn.subscribe(TOPIC, "client");
                    synchronized (stats) {
                        stats.put("queues", 1);
                        if (stats.get("startedAt") == null) {
                            stats.put("startedAt", System.currentTimeMillis());
                        }
                    }
                    while (!stop.get()) {
                        StompConnection.Frame frame;
                        try {
                            frame = conn.readMessage();
                        } catch (java.net.SocketTimeoutException idle) {
                            // 30s 没有消息属正常空闲，不算故障
                            continue;
                        }
                        if (frame == null) {
                            continue;
                        }
                        Map<String, Object> doc = null;
                        try {
                            doc = Json.readMap(frame.bodyText());
                        } catch (RuntimeException ex) {
                            noteFailure(ex);
                        }
                        if (doc != null) {
                            synchronized (stats) {
                                stats.put("consumed", ((Number) stats.get("consumed")).longValue() + 1);
                            }
                            try {
                                writeBatch(List.of(doc));
                                noteConsume(1);
                            } catch (RuntimeException ex) {
                                noteFailure(ex);
                                // 不 ack 即重回队列；先断开重连，避免在坏消息上原地打转
                                throw ex;
                            }
                        }
                        String ackId = frame.headers().get("ack");
                        if (ackId != null) {
                            conn.ack(ackId);
                        }
                    }
                } catch (Exception ex) {
                    noteFailure(ex);
                    sleep(3000);
                } finally {
                    if (conn != null) {
                        conn.close();
                    }
                }
            }
        }, "mq-consume-stomp");
        thread.setDaemon(true);
        thread.start();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    public static String resolveTopic() {
        return TOPIC;
    }

    public static int batchSize() {
        return BATCH;
    }

    public static List<String> backendHints() {
        return Collections.singletonList(MQ_TYPE);
    }
}
