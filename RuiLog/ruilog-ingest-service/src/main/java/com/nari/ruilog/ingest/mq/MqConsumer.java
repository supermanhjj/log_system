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
    private static final int BATCH = Env.getInt("MQ_CONSUMER_BATCH", 500);
    /**
     * 攒批窗口：队列空转/流量稀疏时，最多等这么久就把手上的消息刷出去。
     * 有流量时按 BATCH 装满即走，不受这个值限制（否则会人为压低吞吐）。
     */
    private static final int FLUSH_MS = Math.max(10, Env.getInt("MQ_CONSUMER_FLUSH_MS", 200));
    /** 连续多少批「满批且无等待」就提示疑似积压。 */
    private static final int LAG_BATCHES = Math.max(3, Env.getInt("MQ_CONSUMER_LAG_BATCHES", 10));
    /** 单批写入超过这个耗时打一条慢写日志。 */
    private static final int SLOW_WRITE_MS = Math.max(100, Env.getInt("MQ_CONSUMER_SLOW_MS", 1000));
    /**
     * 进程角色：ingest=只接入、consumer=只消费、留空=两者都跑（兼容旧部署）。
     *
     * <p>刻意不复用 MQ_CONSUMER_ENABLED：那个键在 Nacos 里有值，而 Nacos 优先级高于
     * 容器环境变量，靠 Deployment 的 env 覆盖它是不生效的（现场踩过）。
     */
    private static final String ROLE = Env.get("INGEST_ROLE", "").trim().toLowerCase(Locale.ROOT);
    private static final boolean ENABLED = envEnabled();

    private static boolean envEnabled() {
        // 拆分部署：角色优先于 MQ_CONSUMER_ENABLED，避免 Nacos 里的全局开关把接入实例也打开
        if ("ingest".equals(ROLE)) {
            return false;
        }
        if ("consumer".equals(ROLE)) {
            return true;
        }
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
    private final MqRouter router;

    private final Map<String, Object> stats = new LinkedHashMap<>();
    private final AtomicBoolean stop = new AtomicBoolean(false);
    private volatile boolean started;

    private long sumBatches;
    private long sumDocs;
    private long sumSince = System.currentTimeMillis();
    private long failLogAt;

    public MqConsumer(EsClient es, IndexManager index, ChWriter ch, MqRouter router) {
        this.es = es;
        this.index = index;
        this.ch = ch;
        this.router = router;
        synchronized (stats) {
            stats.put("enabled", ENABLED);
            stats.put("mqType", MQ_TYPE);
            stats.put("topic", TOPIC);
            stats.put("group", GROUP);
            stats.put("consumed", 0L);
            stats.put("written", 0L);
            stats.put("failed", 0L);
            stats.put("dropped", 0L);
            stats.put("dlq", 0L);
            stats.put("dlqFailed", 0L);
            stats.put("lastTs", null);
            stats.put("lastError", null);
            stats.put("lastErrTs", null);
            stats.put("lastOkTs", null);
            stats.put("queues", 0);
            stats.put("startedAt", null);
        }
    }

    public Map<String, Object> health() {
        Map<String, Object> out;
        synchronized (stats) {
            out = new LinkedHashMap<>(stats);
            long now = System.currentTimeMillis();
            Object lastOk = out.get("lastOkTs");
            Object lastErr = out.get("lastErrTs");
            // 距今多久没成功消费：现场判断「是不是卡住了」比看绝对时间戳更直观
            out.put("sinceLastOkSec", lastOk instanceof Number n ? (now - n.longValue()) / 1000 : null);
            out.put("sinceLastErrSec", lastErr instanceof Number n ? (now - n.longValue()) / 1000 : null);
            out.put("batch", BATCH);
            out.put("flushMs", FLUSH_MS);
        }
        return out;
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
                // 无租户无法归属索引，重试也不会成功：落死信后跳过，不能静默丢
                deadLetter("缺少 tenant_id/tenant", d, "");
                continue;
            }
            byTenant.computeIfAbsent(tenant, k -> new ArrayList<>()).add(d);
        }
        int droppedTotal = 0;
        for (Map.Entry<String, List<Map<String, Object>>> e : byTenant.entrySet()) {
            String idx = index.ensureWriteTarget(es, e.getKey());
            List<Map<String, Object>> actions = new ArrayList<>(e.getValue().size());
            Map<String, Map<String, Object>> byId = new HashMap<>();
            for (Map<String, Object> d : e.getValue()) {
                Map<String, Object> doc = new LinkedHashMap<>(d);
                String id = LogSchema.firstNonEmpty(doc.get("event_id"), doc.get("_event_id"));
                if (id.isEmpty()) {
                    // 补稳定 event_id：整批重试时同一文档得到同一个 _id，不会重复入库
                    id = LogSchema.eventId(doc, e.getKey());
                    doc.put("event_id", id);
                }
                byId.put(id, doc);
                actions.add(Map.of("_index", idx, "_id", id, "_source", doc));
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
                    String id = LogSchema.str(err.get("id"));
                    deadLetter("ES 文档非法：" + LogSchema.truncate(String.valueOf(err.get("error")), 300),
                            byId.get(id), id);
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

    /**
     * 死信留证：把被丢弃的原始消息和原因写到 KAFKA_TOPIC_DLQ。
     * 写入失败不回退位点（否则死信主题不可用会把消费永久卡住），但要计入健康状态。
     */
    private void deadLetter(String reason, Object payload, String key) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("reason", reason);
        envelope.put("sourceTopic", TOPIC);
        // 原消息标识：Kafka/RocketMQ 用它做消息 key，STOMP 用 message-id，统一写进信封便于反查
        envelope.put("key", key == null ? "" : key);
        envelope.put("at", System.currentTimeMillis());
        envelope.put("payload", payload);
        boolean ok = router.sendDlq(key, Json.write(envelope));
        synchronized (stats) {
            String field = ok ? "dlq" : "dlqFailed";
            stats.put(field, ((Number) stats.getOrDefault(field, 0L)).longValue() + 1);
        }
        if (!ok) {
            log.warn("死信未确认或写入失败，消息已丢弃：{}，key={}，payload={}",
                    reason, key, LogSchema.truncate(Json.write(payload), 500));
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
                        // 非法 JSON 重试也不会成功：落死信后随整批提交，避免卡住位点
                        deadLetter("JSON 解析失败：" + ex.getMessage(), r.value(), r.key());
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
                            String body = new String(m.getBody(), java.nio.charset.StandardCharsets.UTF_8);
                            try {
                                docs.add(Json.readMap(body));
                            } catch (RuntimeException ex) {
                                // 与 STOMP 一致：坏消息先落死信，再消费成功，避免反复重投堵住队列
                                noteFailure(ex);
                                deadLetter("JSON 解析失败：" + ex.getMessage(), body, m.getKeys());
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
            boolean connectedBefore = false;
            long downAt = 0;
            int downCount = 0;
            int fastFull = 0;
            long lagLogAt = 0;
            long slowLogAt = 0;
            while (!stop.get()) {
                StompConnection conn = null;
                try {
                    // 读超时直接用攒批窗口：到期没消息就是「这批结束」，不再额外等
                    conn = new StompConnection(MqRouter.ACTIVEMQ_HOST, MqRouter.ACTIVEMQ_PORT,
                            MqRouter.ACTIVEMQ_USER, MqRouter.ACTIVEMQ_PASSWORD, 5000, FLUSH_MS);
                    conn.subscribe(TOPIC, "client");
                    long now = System.currentTimeMillis();
                    // 「已启动」不等于「已连上」：这里才是真正建链成功的时刻，必须单独记一条
                    if (!connectedBefore) {
                        log.info("MQ 消费端已连接：{}:{}，订阅 {}，批量 {}/{}ms",
                                MqRouter.ACTIVEMQ_HOST, MqRouter.ACTIVEMQ_PORT, TOPIC, BATCH, FLUSH_MS);
                        connectedBefore = true;
                    } else {
                        log.warn("MQ 消费端重连成功：断开 {} 秒，期间失败 {} 次",
                                Math.max(1, (now - downAt) / 1000), downCount);
                        downCount = 0;
                    }
                    synchronized (stats) {
                        stats.put("queues", 1);
                        stats.put("batch", BATCH);
                        stats.put("flushMs", FLUSH_MS);
                        if (stats.get("startedAt") == null) {
                            stats.put("startedAt", System.currentTimeMillis());
                        }
                    }
                    while (!stop.get()) {
                        long drainAt = System.currentTimeMillis();
                        List<StompConnection.Frame> frames = drain(conn);
                        if (frames.isEmpty()) {
                            continue;
                        }
                        // 连续满批且几乎没等：说明队列里一直有货，属于积压的典型信号
                        boolean full = frames.size() >= BATCH;
                        boolean quick = System.currentTimeMillis() - drainAt
                                < Math.max(20, FLUSH_MS / 2L);
                        fastFull = (full && quick) ? fastFull + 1 : 0;
                        long lagNow = System.currentTimeMillis();
                        if (lagSuspected(fastFull) && lagNow - lagLogAt >= 60_000) {
                            lagLogAt = lagNow;
                            log.warn("MQ 队列疑似积压：连续 {} 批满批（每批 {} 条）且无等待，"
                                    + "写入跟不上投递，请查 ES 写入耗时与消费实例数", fastFull, BATCH);
                        }
                        List<Map<String, Object>> docs = new ArrayList<>(frames.size());
                        List<String> acks = new ArrayList<>(frames.size());
                        for (StompConnection.Frame frame : frames) {
                            String ackId = frame.headers().get("ack");
                            if (ackId != null) {
                                acks.add(ackId);
                            }
                            try {
                                docs.add(Json.readMap(frame.bodyText()));
                            } catch (RuntimeException ex) {
                                // 坏消息无法解析：先写应用级死信留证，再 ack 原消息，避免永远堵在队头
                                noteFailure(ex);
                                deadLetter("JSON 解析失败：" + ex.getMessage(), frame.bodyText(),
                                        frame.headers().get("message-id"));
                            }
                        }
                        synchronized (stats) {
                            stats.put("consumed", ((Number) stats.get("consumed")).longValue() + docs.size());
                        }
                        if (!docs.isEmpty()) {
                            long writeAt = System.currentTimeMillis();
                            try {
                                writeBatch(docs);
                                long cost = System.currentTimeMillis() - writeAt;
                                if (slowWrite(cost) && writeAt - slowLogAt >= 30_000) {
                                    slowLogAt = writeAt;
                                    log.warn("MQ 批量写入偏慢：{} 条耗时 {}ms（阈值 {}ms），"
                                            + "多为 ES bulk 变慢或索引热点", docs.size(), cost, SLOW_WRITE_MS);
                                }
                                noteConsume(docs.size());
                            } catch (RuntimeException ex) {
                                // 不 ack 即整批重回队列；先断开重连，避免在坏批次上原地打转
                                throw ex;
                            }
                        }
                        conn.ackMany(acks);
                    }
                } catch (Exception ex) {
                    noteFailure(ex);
                    // 记下断开起点：重连成功时要报出「断了多久、失败几次」
                    downAt = System.currentTimeMillis();
                    downCount++;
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

    /**
     * 从连接上攒一批消息：装满 BATCH 或窗口到期即返回。
     *
     * <p>之前是「读一条 → 写一条 → ack 一条」，每条都要一次 _bulk 往返（实测 3.3ms/条），
     * 落库上限约 300 条/s；改成一次 bulk 写整批后，瓶颈交还给 ES 本身。
     */
    private List<StompConnection.Frame> drain(StompConnection conn) throws java.io.IOException {
        List<StompConnection.Frame> frames = new ArrayList<>(Math.min(BATCH, 256));
        long firstAt = System.currentTimeMillis();
        while (!stop.get() && frames.size() < BATCH) {
            StompConnection.Frame frame;
            try {
                frame = conn.readMessage();
            } catch (java.net.SocketTimeoutException idle) {
                // 窗口到期（或本来就空闲）：有货就刷，没货就回外层继续等
                break;
            }
            if (frame == null) {
                continue;
            }
            frames.add(frame);
            if (System.currentTimeMillis() - firstAt >= FLUSH_MS) {
                break;
            }
        }
        return frames;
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

    /** 当前进程是否只做消费（接入接口应直接 503）。 */
    public static boolean consumerOnly() {
        return "consumer".equals(ROLE) || Env.flag("CONSUMER_ONLY", false);
    }

    public static int batchSize() {
        return BATCH;
    }

    /** 连续满批是否已达到「疑似积压」的阈值。 */
    static boolean lagSuspected(int fastFullBatches) {
        return fastFullBatches >= LAG_BATCHES;
    }

    /** 单批写入是否达到慢写阈值。 */
    static boolean slowWrite(long costMs) {
        return costMs >= SLOW_WRITE_MS;
    }

    public static List<String> backendHints() {
        return Collections.singletonList(MQ_TYPE);
    }
}
