package com.nari.ruilog.ingest.mq;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.nari.ruilog.ingest.Env;
import com.nari.ruilog.ingest.schema.LogSchema;
import com.nari.ruilog.ingest.util.Json;

/**
 * MQ 多协议写入层（Python mq_writer / kafka_writer / mq_activemq / mq_rocketmq 的合并实现）。
 *
 * <p>现场/云平台给的消息中间件不统一——阿里云是 RocketMQ，华为云是 Kafka(DMS)
 * 或 ActiveMQ。业务代码只认 MQ_TYPE，切产品不改一行写入逻辑。
 *
 * <p>写入模式由 INGEST_STORAGE_MODE 控制：direct 仅写 ES；dual 双写；kafka 仅写 MQ
 * （由内置消费端或 Flink 回写 ES/CH）。
 */
@Component
public class MqRouter {

    private static final Logger log = LoggerFactory.getLogger(MqRouter.class);

    public static final String TOPIC_RAW = Env.get("KAFKA_TOPIC_RAW", "ruilog.logs.raw");
    /** 死信主题：无租户、JSON 非法、mapping 冲突等「重试也不会成功」的消息落到这里留证。 */
    public static final String TOPIC_DLQ = Env.get("KAFKA_TOPIC_DLQ", "ruilog.logs.dlq");
    public static final String KAFKA_BROKER = Env.get("KAFKA_BROKER", "kafka:9092");
    public static final String MQ_TYPE = Env.get("MQ_TYPE", "kafka").toLowerCase(Locale.ROOT);
    public static final String ROCKETMQ_NAMESRV = Env.get("ROCKETMQ_NAMESRV", "rmqnamesrv:9876");
    public static final String ROCKETMQ_GROUP = Env.get("ROCKETMQ_GROUP", "ruilog-ingest");
    public static final String ROCKETMQ_TOPIC = Env.get("ROCKETMQ_TOPIC", normalizeTopic(TOPIC_RAW));
    public static final String ACTIVEMQ_QUEUE = Env.first("ACTIVEMQ_QUEUE").isEmpty()
            ? TOPIC_RAW : Env.get("ACTIVEMQ_QUEUE", TOPIC_RAW);
    /** ActiveMQ 应用级死信队列；与 broker 的 ActiveMQ.DLQ 区分，后者只会接住重投耗尽的消息。 */
    public static final String ACTIVEMQ_DLQ = Env.get("ACTIVEMQ_DLQ", "ruilog.logs.dlq");
    public static final String ROCKETMQ_DLQ = Env.get("ROCKETMQ_DLQ", "ruilog-logs-dlq");
    public static final String ACTIVEMQ_HOST = Env.get("ACTIVEMQ_HOST", "activemq");
    public static final int ACTIVEMQ_PORT = Env.getInt("ACTIVEMQ_PORT", 61613);
    public static final String ACTIVEMQ_USER = Env.get("ACTIVEMQ_USER", "admin");
    public static final String ACTIVEMQ_PASSWORD = Env.get("ACTIVEMQ_PASSWORD", "admin");
    public static final String ACTIVEMQ_DEST_TYPE = Env.get("ACTIVEMQ_DEST_TYPE", "queue").toLowerCase(Locale.ROOT);
    public static final boolean ACTIVEMQ_PERSISTENT = Env.flag("ACTIVEMQ_PERSISTENT", true);

    private static final String STORAGE_MODE = Env.get("INGEST_STORAGE_MODE", "dual").toLowerCase(Locale.ROOT);

    private final Object kafkaLock = new Object();
    private volatile KafkaProducer<String, String> producer;
    private volatile String lastError;
    private final AtomicInteger delivered = new AtomicInteger();
    private final AtomicInteger failed = new AtomicInteger();

    private final Object rocketLock = new Object();
    private volatile org.apache.rocketmq.client.producer.DefaultMQProducer rocketProducer;

    private final Object stompLock = new Object();
    private volatile StompConnection stomp;

    public static String normalizeTopic(String topic) {
        return (topic == null ? "" : topic).replace('.', '-');
    }

    /** 账面模式：direct / dual / kafka（mq 是 kafka 的兼容别名，表示只写 MQ）。 */
    public String mode() {
        return normalizeMode(STORAGE_MODE);
    }

    /** 把历史别名收敛到三种真实模式；未知值按 dual 处理，避免静默变成只写 ES。 */
    static String normalizeMode(String raw) {
        String v = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if ("mq".equals(v)) {
            return "kafka";
        }
        return List.of("direct", "dual", "kafka").contains(v) ? v : "dual";
    }

    public boolean useKafka() {
        return List.of("dual", "kafka").contains(mode());
    }

    public boolean useOpensearch() {
        return List.of("direct", "dual").contains(mode());
    }

    public String backend() {
        return switch (MQ_TYPE) {
            case "rocketmq" -> "rocketmq";
            case "activemq" -> "activemq";
            default -> "kafka";
        };
    }

    public String topicFor() {
        return switch (backend()) {
            case "rocketmq" -> ROCKETMQ_TOPIC;
            case "activemq" -> ACTIVEMQ_QUEUE;
            default -> TOPIC_RAW;
        };
    }

    /** 确定性事件 ID：与 CH / 消费端同口径，保证三处可对齐去重。 */
    public static String eventId(Map<String, Object> d, int seq) {
        Object eid = d.get("_event_id") != null ? d.get("_event_id") : d.get("event_id");
        if (eid != null && !"".equals(eid)) {
            return String.valueOf(eid);
        }
        StringBuilder raw = new StringBuilder();
        for (String k : List.of("tenant_id", "@timestamp", "traceId", "source", "host", "raw", "message")) {
            raw.append(LogSchema.str(d.get(k))).append('|');
        }
        raw.append(seq);
        return sha1(raw.toString());
    }

    public static String sha1(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception ex) {
            throw new IllegalStateException("SHA1 计算失败", ex);
        }
    }

    // ------------------------------------------------------------------
    // 发布
    // ------------------------------------------------------------------
    public int publish(List<Map<String, Object>> docs, String tenant) {
        if (docs == null || docs.isEmpty()) {
            return 0;
        }
        return switch (backend()) {
            case "rocketmq" -> publishRocket(docs, tenant);
            case "activemq" -> {
                try {
                    int n = publishStomp(docs, tenant);
                    delivered.addAndGet(n);
                    yield n;
                } catch (RuntimeException ex) {
                    failed.incrementAndGet();
                    throw ex;
                }
            }
            default -> publishKafka(docs, tenant);
        };
    }

    /** 三种 MQ 都有应用级死信出口；broker 自带 DLQ 只在重投耗尽时生效，不覆盖主动丢弃的坏消息。 */
    public boolean dlqEnabled() {
        return dlqSupported(MQ_TYPE);
    }

    static boolean dlqSupported(String mqType) {
        return "kafka".equals(mqType) || "activemq".equals(mqType) || "rocketmq".equals(mqType);
    }

    /**
     * 写一条死信，成功返回 true。失败只记录不抛出：调用方已经决定丢弃这条消息，
     * 不能因为死信主题不可用把整批消费卡死。
     */
    public boolean sendDlq(String key, String payload) {
        if (!dlqEnabled()) {
            return false;
        }
        try {
            return switch (backend()) {
                case "activemq" -> sendStompDlq(key, payload);
                case "rocketmq" -> sendRocketDlq(key, payload);
                default -> {
                    kafkaProducer().send(new ProducerRecord<>(TOPIC_DLQ, key == null ? "" : key, payload))
                            .get(10, java.util.concurrent.TimeUnit.SECONDS);
                    yield true;
                }
            };
        } catch (Exception ex) {
            lastError = "dlq: " + ex.getClass().getSimpleName() + ": " + ex.getMessage();
            log.warn("死信未确认或写入失败（backend={}，dlq={}）：{}", backend(), dlqTarget(), lastError);
            return false;
        }
    }

    private String dlqTarget() {
        return switch (backend()) {
            case "activemq" -> ACTIVEMQ_DLQ;
            case "rocketmq" -> ROCKETMQ_DLQ;
            default -> TOPIC_DLQ;
        };
    }

    /**
     * 复用生产者 STOMP 连接写死信；发送和读回执共用同一个 socket，必须在 stompLock 内串行。
     *
     * <p>死信要求 broker 回 RECEIPT（KahaDB 落盘后才回），否则只是「写进 socket」，
     * broker 重启后死信可能根本没留下。但 RECEIPT 帧不带 receipt-id，无法定向匹配：
     * 若此时有批量回执在排队，同步读会把它抢走，导致那批写入被判「未确认」。
     * 因此必须在锁内确认没有排队回执后才发；检查放到锁外会在检查与加锁之间被批量写入插队。
     */
    private boolean sendStompDlq(String key, String payload) throws java.io.IOException {
        long deadline = System.currentTimeMillis() + 5_000L;
        while (true) {
            synchronized (stompLock) {
                if (RECEIPT_PENDING.get() == 0) {
                    return sendStompDlqLocked(payload, "ruilog-dlq-"
                            + UUID.randomUUID().toString().substring(0, 8));
                }
            }
            if (System.currentTimeMillis() >= deadline) {
                break;
            }
            try {
                Thread.sleep(50L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        log.warn("死信回执仍有 {} 批待确认，本次死信不等回执直接发送（可能未落盘）",
                RECEIPT_PENDING.get());
        synchronized (stompLock) {
            return sendStompDlqLocked(payload, null);
        }
    }

    /** 调用方必须已持有 stompLock；receiptId 为空时不等回执。 */
    private boolean sendStompDlqLocked(String payload, String receiptId) throws java.io.IOException {
        try {
            // 长时间没写过，broker 可能已静默断链：先重连，避免死信写进死连接
            if (stomp != null
                    && System.currentTimeMillis() - stompLastWriteAt > STOMP_IDLE_RECONNECT_MS) {
                dropStomp();
            }
            StompConnection conn = stompConnection();
            conn.send("/queue/" + ACTIVEMQ_DLQ, payload == null ? "" : payload,
                    ACTIVEMQ_PERSISTENT, "application/json", receiptId, null);
            if (receiptId != null) {
                awaitReceipts(conn, 1);
            }
            stompLastWriteAt = System.currentTimeMillis();
            return true;
        } catch (java.io.IOException | RuntimeException ex) {
            // 连接已坏就丢掉，下一条死信重新连，避免一直往断掉的 socket 里写
            dropStomp();
            throw ex;
        }
    }

    private boolean sendRocketDlq(String key, String payload) throws Exception {
        String body = payload == null ? "" : payload;
        org.apache.rocketmq.common.message.Message msg = new org.apache.rocketmq.common.message.Message(
                ROCKETMQ_DLQ, body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        if (key != null && !key.isEmpty()) {
            msg.setKeys(key);
        }
        org.apache.rocketmq.client.producer.SendResult result = rocket().send(msg);
        return result != null && result.getSendStatus() == org.apache.rocketmq.client.producer.SendStatus.SEND_OK;
    }

    private KafkaProducer<String, String> kafkaProducer() {
        if (producer != null) {
            return producer;
        }
        synchronized (kafkaLock) {
            if (producer != null) {
                return producer;
            }
            Properties props = new Properties();
            props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA_BROKER);
            props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true");
            props.put(ProducerConfig.ACKS_CONFIG, "all");
            props.put(ProducerConfig.RETRIES_CONFIG, "5");
            props.put(ProducerConfig.LINGER_MS_CONFIG, "20");
            props.put(ProducerConfig.BATCH_SIZE_CONFIG, "163840");
            props.put(ProducerConfig.COMPRESSION_TYPE_CONFIG, "gzip");
            props.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, "15000");
            props.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, "10000");
            props.put(ProducerConfig.CLIENT_ID_CONFIG, "ruilog-ingest");
            props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
            props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());

            String proto = Env.get("KAFKA_SECURITY_PROTOCOL", "PLAINTEXT").toUpperCase(Locale.ROOT);
            props.put("security.protocol", proto);
            if (List.of("SASL_PLAINTEXT", "SASL_SSL").contains(proto)) {
                String mech = Env.get("KAFKA_SASL_MECHANISM", "PLAIN").toUpperCase(Locale.ROOT);
                props.put("sasl.mechanism", mech);
                String user = Env.get("KAFKA_SASL_USERNAME", "");
                String pwd = Env.get("KAFKA_SASL_PASSWORD", "");
                String loginModule = "SCRAM".equals(mech)
                        ? "org.apache.kafka.common.security.scram.ScramLoginModule"
                        : "org.apache.kafka.common.security.plain.PlainLoginModule";
                props.put("sasl.jaas.config", loginModule + " required username=\"" + user
                        + "\" password=\"" + pwd + "\";");
            }
            if (List.of("SSL", "SASL_SSL").contains(proto)) {
                props.put("ssl.endpoint.identification.algorithm",
                        Env.get("KAFKA_SSL_ENDPOINT_IDENTIFICATION_ALGORITHM", ""));
            }
            try {
                KafkaProducer<String, String> created = new KafkaProducer<>(props);
                created.partitionsFor(TOPIC_RAW);
                producer = created;
                lastError = null;
                return created;
            } catch (RuntimeException ex) {
                lastError = ex.getClass().getSimpleName() + ": " + ex.getMessage();
                throw new IllegalStateException("kafka producer unavailable: " + lastError, ex);
            }
        }
    }

    private int publishKafka(List<Map<String, Object>> docs, String tenant) {
        if (tenant == null || tenant.isEmpty()) {
            throw new IllegalArgumentException("Kafka 写入需要明确的租户编码（无法归属的记录应在入口拒收）");
        }
        KafkaProducer<String, String> p = kafkaProducer();
        AtomicInteger ok = new AtomicInteger();
        AtomicInteger fail = new AtomicInteger();
        List<String> errors = new ArrayList<>();
        int seq = 0;
        for (Map<String, Object> d : docs) {
            Map<String, Object> payload = new LinkedHashMap<>(d);
            payload.put("event_id", eventId(d, seq++));
            p.send(new ProducerRecord<>(TOPIC_RAW, tenant, Json.write(payload)), (meta, ex) -> {
                if (ex != null) {
                    fail.incrementAndGet();
                    if (errors.size() < 3) {
                        errors.add(ex.getMessage());
                    }
                } else {
                    ok.incrementAndGet();
                }
            });
        }
        p.flush();
        delivered.addAndGet(ok.get());
        failed.addAndGet(fail.get());
        if (fail.get() > 0 || ok.get() < docs.size()) {
            throw new IllegalStateException("kafka publish partial failure: " + ok.get() + "/" + docs.size()
                    + " fail=" + fail.get() + " err=" + (errors.isEmpty() ? "-" : errors.get(0)));
        }
        return ok.get();
    }

    private org.apache.rocketmq.client.producer.DefaultMQProducer rocket() {
        if (rocketProducer != null) {
            return rocketProducer;
        }
        synchronized (rocketLock) {
            if (rocketProducer != null) {
                return rocketProducer;
            }
            try {
                org.apache.rocketmq.client.producer.DefaultMQProducer created =
                        new org.apache.rocketmq.client.producer.DefaultMQProducer(ROCKETMQ_GROUP);
                created.setNamesrvAddr(ROCKETMQ_NAMESRV);
                created.setSendMsgTimeout(10000);
                created.start();
                rocketProducer = created;
                return created;
            } catch (Exception ex) {
                throw new IllegalStateException("rocketmq producer unavailable: "
                        + ex.getClass().getSimpleName() + ": " + ex.getMessage(), ex);
            }
        }
    }

    private int publishRocket(List<Map<String, Object>> docs, String tenant) {
        org.apache.rocketmq.client.producer.DefaultMQProducer p = rocket();
        int seq = 0;
        for (Map<String, Object> d : docs) {
            Map<String, Object> payload = new LinkedHashMap<>(d);
            payload.putIfAbsent("event_id", eventId(d, seq));
            seq++;
            org.apache.rocketmq.common.message.Message msg = new org.apache.rocketmq.common.message.Message(
                    ROCKETMQ_TOPIC, Json.write(payload).getBytes(StandardCharsets.UTF_8));
            msg.setKeys(tenant);
            try {
                p.send(msg);
            } catch (Exception ex) {
                throw new IllegalStateException("rocketmq 写入失败：" + ex.getClass().getSimpleName()
                        + ": " + ex.getMessage(), ex);
            }
        }
        return docs.size();
    }

    public static String stompDestination() {
        return ("topic".equals(ACTIVEMQ_DEST_TYPE) ? "/topic/" : "/queue/") + ACTIVEMQ_QUEUE;
    }

    private StompConnection stompConnection() {
        if (stomp != null) {
            return stomp;
        }
        synchronized (stompLock) {
            if (stomp != null) {
                return stomp;
            }
            try {
                stomp = new StompConnection(ACTIVEMQ_HOST, ACTIVEMQ_PORT,
                        ACTIVEMQ_USER, ACTIVEMQ_PASSWORD, 8000);
                return stomp;
            } catch (IOException ex) {
                throw new IllegalStateException("activemq 连接失败：" + ex.getMessage(), ex);
            }
        }
    }

    private void dropStomp() {
        synchronized (stompLock) {
            if (stomp != null) {
                stomp.close();
                stomp = null;
            }
        }
    }

    /** 生产者连接空闲多久就主动重连：broker 侧空闲超时会把连接判死（Socket closed）。 */
    private static final long STOMP_IDLE_RECONNECT_MS = 20_000L;

    private volatile long stompLastWriteAt;

    private int publishStomp(List<Map<String, Object>> docs, String tenant) {
        // STOMP 是单连接、单 socket：多线程共用时「发帧 + 等回执」必须整段串行，
        // 否则 A 线程会读走 B 线程的 RECEIPT、帧边界也会串，最后连接被判死（Socket closed）。
        // 长时间空闲后 broker 已静默断链，写入必然失败并降级直写 ES；
        // 这里在发送前先探活性重连，避免每分钟一堆「MQ 写入失败」噪音。
        if (stomp != null && System.currentTimeMillis() - stompLastWriteAt > STOMP_IDLE_RECONNECT_MS) {
            dropStomp();
        }
        RuntimeException last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                int n = publishStompOnce(docs, tenant);
                stompLastWriteAt = System.currentTimeMillis();
                return n;
            } catch (RuntimeException ex) {
                last = ex;
                dropStomp();
                if (attempt < 3) {
                    try {
                        Thread.sleep(200L * attempt);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        throw last;
    }

    /**
     * 回执异步化：提交后不在请求线程里等 RECEIPT，改由单线程读取回执。
     * broker 抖动时只影响回执确认，不再把接入线程池顶满；关掉后退回同步等待（排障用）。
     */
    private static final boolean ACTIVEMQ_ASYNC_RECEIPT = Env.flag("ACTIVEMQ_ASYNC_RECEIPT", true);
    private static final ExecutorService RECEIPT_WAITER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "mq-receipt-waiter");
        t.setDaemon(true);
        return t;
    });
    /** 回执失败计数：>0 说明有已发送但未确认的批次，看 /health 的 mq 段。 */
    private static final AtomicInteger RECEIPT_FAILURES = new AtomicInteger();
    private static final AtomicInteger RECEIPT_PENDING = new AtomicInteger();

    /** 单次事务最多装多少条：过大 broker 提交耗时高，过小回执次数多。 */
    private static final int ACTIVEMQ_TX_MAX = Math.max(1, Env.getInt("ACTIVEMQ_TX_MAX", 1000));
    /** 批量提交开关：关掉退回「逐条 SEND + 逐条 RECEIPT」的老写法，仅用于对照排障。 */
    private static final boolean ACTIVEMQ_TX_BATCH = Env.flag("ACTIVEMQ_TX_BATCH", true);

    private int publishStompOnce(List<Map<String, Object>> docs, String tenant) {
        synchronized (stompLock) {
            StompConnection conn = stompConnection();
            String dest = stompDestination();
            int total = 0;
            try {
                for (int from = 0; from < docs.size(); from += ACTIVEMQ_TX_MAX) {
                    List<Map<String, Object>> part =
                            docs.subList(from, Math.min(docs.size(), from + ACTIVEMQ_TX_MAX));
                    total += ACTIVEMQ_TX_BATCH
                            ? publishChunkTx(conn, dest, part, tenant, from)
                            : publishChunkPlain(conn, dest, part, tenant, from);
                }
                return total;
            } catch (IOException ex) {
                dropStomp();
                throw new IllegalStateException("ActiveMQ 写入失败：" + ex.getMessage(), ex);
            } catch (RuntimeException ex) {
                dropStomp();
                throw ex;
            }
        }
    }

    /**
     * 事务批量提交：BEGIN → 一批 SEND → COMMIT → 等 1 个 RECEIPT。
     *
     * <p>老写法每条消息都要一个 RECEIPT，200 条就是 200 次往返确认，实测 1.35ms/条，
     * 单连接上限约 740 条/s；事务把回执收敛成 1 个，吞吐由网络往返次数决定变成由批次大小决定。
     */
    private int publishChunkTx(StompConnection conn, String dest, List<Map<String, Object>> part,
                               String tenant, int seqBase) throws IOException {
        String runId = UUID.randomUUID().toString().substring(0, 8);
        String txId = "ruilog-tx-" + runId;
        String receiptId = "ruilog-commit-" + runId;
        List<String> bodies = new ArrayList<>(part.size());
        int seq = seqBase;
        for (Map<String, Object> d : part) {
            Map<String, Object> payload = new LinkedHashMap<>(d);
            payload.putIfAbsent("event_id", eventId(d, seq++));
            bodies.add(Json.write(payload));
        }
        try {
            conn.begin(txId);
            conn.sendBatch(dest, bodies, ACTIVEMQ_PERSISTENT, "application/json", tenant, txId, null);
            conn.commit(txId, receiptId);
            confirmAsync(conn, 1);
            return bodies.size();
        } catch (IOException | RuntimeException ex) {
            conn.abort(txId);
            throw ex;
        }
    }

    /** 兼容写法：不开事务时也走批量写缓冲，只减少 flush 次数，回执仍逐条等。 */
    private int publishChunkPlain(StompConnection conn, String dest, List<Map<String, Object>> part,
                                  String tenant, int seqBase) throws IOException {
        List<String> bodies = new ArrayList<>(part.size());
        int seq = seqBase;
        for (Map<String, Object> d : part) {
            Map<String, Object> payload = new LinkedHashMap<>(d);
            payload.putIfAbsent("event_id", eventId(d, seq++));
            bodies.add(Json.write(payload));
        }
        String receiptId = "ruilog-plain-" + UUID.randomUUID().toString().substring(0, 8);
        conn.sendBatch(dest, bodies, ACTIVEMQ_PERSISTENT, "application/json", tenant, null, receiptId);
        confirmAsync(conn, 1);
        return bodies.size();
    }

    /**
     * 提交后的确认：默认交给单线程异步收，请求线程立即返回。
     *
     * <p>STOMP 单连接必须串行读写，异步确认也在这把锁内完成，避免和发送线程抢帧。
     */
    private void confirmAsync(StompConnection conn, int expected) throws IOException {
        if (!ACTIVEMQ_ASYNC_RECEIPT) {
            awaitReceipts(conn, expected);
            return;
        }
        RECEIPT_PENDING.incrementAndGet();
        RECEIPT_WAITER.submit(() -> {
            synchronized (stompLock) {
                try {
                    awaitReceipts(conn, expected);
                } catch (IOException | RuntimeException ex) {
                    int n = RECEIPT_FAILURES.incrementAndGet();
                    log.warn("MQ 回执未确认（第 {} 次）：{}: {}；该批已发出，由客户端重试或消费端去重兜底",
                            n, ex.getClass().getSimpleName(), ex.getMessage());
                    dropStomp();
                } finally {
                    RECEIPT_PENDING.decrementAndGet();
                }
            }
        });
    }

    /** 回执状态：pending=排队待确认，failures=已发送但未确认的批次数。 */
    public java.util.Map<String, Object> receiptStats() {
        return java.util.Map.of(
                "async", ACTIVEMQ_ASYNC_RECEIPT,
                "pending", RECEIPT_PENDING.get(),
                "failures", RECEIPT_FAILURES.get());
    }

    /** 在超时窗口内等回执；未确认即视为写入失败，交由上层重连重试。 */
    private void awaitReceipts(StompConnection conn, int expected) throws IOException {
        int got = 0;
        long deadline = System.currentTimeMillis()
                + (long) (Env.getDouble("ACTIVEMQ_RECEIPT_TIMEOUT", 8) * 1000);
        conn.setTimeout(1500);
        try {
            while (got < expected && System.currentTimeMillis() < deadline) {
                try {
                    StompConnection.Frame frame = conn.readFrame();
                    if ("RECEIPT".equals(frame.command())) {
                        got++;
                    } else if ("ERROR".equals(frame.command())) {
                        throw new IllegalStateException("ActiveMQ 返回错误："
                                + frame.headers().getOrDefault("message", ""));
                    }
                } catch (java.net.SocketTimeoutException ex) {
                    // 没等到回执，继续在超时窗口内轮询
                }
            }
        } finally {
            // 恢复连接读超时，避免影响后续复用
            try {
                conn.setTimeout(30000);
            } catch (IOException ignored) {
                // 连接已不可用时由重连兜底
            }
        }
        if (got < expected) {
            throw new IllegalStateException("ActiveMQ 写入未确认：未收到 " + (expected - got)
                    + "/" + expected + " 个 broker 回执");
        }
    }

    // ------------------------------------------------------------------
    // 健康
    // ------------------------------------------------------------------
    public Map<String, Object> health() {
        Map<String, Object> out = new LinkedHashMap<>();
        switch (backend()) {
            case "rocketmq" -> {
                out.put("backend", "rocketmq");
                out.put("namesrv", ROCKETMQ_NAMESRV);
                out.put("topic", ROCKETMQ_TOPIC);
                out.put("ok", rocketReachable());
            }
            case "activemq" -> {
                out.put("backend", "activemq");
                out.put("host", ACTIVEMQ_HOST);
                out.put("port", ACTIVEMQ_PORT);
                out.put("queue", ACTIVEMQ_QUEUE);
                out.put("destinationType", ACTIVEMQ_DEST_TYPE);
                out.put("txBatch", ACTIVEMQ_TX_BATCH);
                out.put("txMax", ACTIVEMQ_TX_MAX);
                out.put("delivered", delivered.get());
                out.put("failed", failed.get());
                long started = System.currentTimeMillis();
                boolean ok = tcpReachable(ACTIVEMQ_HOST, ACTIVEMQ_PORT, 2000);
                out.put("ok", ok);
                out.put("latencyMs", System.currentTimeMillis() - started);
                if (!ok) {
                    out.put("error", "TCP " + ACTIVEMQ_HOST + ":" + ACTIVEMQ_PORT + " 不可达");
                }
            }
            default -> {
                out.put("backend", "kafka");
                out.put("enabled", useKafka());
                out.put("mode", mode());
                out.put("topic", TOPIC_RAW);
                out.put("broker", KAFKA_BROKER);
                out.put("securityProtocol", Env.get("KAFKA_SECURITY_PROTOCOL", "PLAINTEXT"));
                out.put("connected", producer != null);
                out.put("lastError", lastError);
                out.put("delivered", delivered.get());
                out.put("failed", failed.get());
            }
        }
        return out;
    }

    private boolean rocketReachable() {
        String host = ROCKETMQ_NAMESRV;
        int port = 9876;
        int idx = ROCKETMQ_NAMESRV.lastIndexOf(':');
        if (idx > 0) {
            host = ROCKETMQ_NAMESRV.substring(0, idx);
            try {
                port = Integer.parseInt(ROCKETMQ_NAMESRV.substring(idx + 1));
            } catch (NumberFormatException ignored) {
                port = 9876;
            }
        }
        return tcpReachable(host, port, 1500);
    }

    public static boolean tcpReachable(String host, int port, int timeoutMs) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), timeoutMs);
            return true;
        } catch (IOException ex) {
            return false;
        }
    }
}
