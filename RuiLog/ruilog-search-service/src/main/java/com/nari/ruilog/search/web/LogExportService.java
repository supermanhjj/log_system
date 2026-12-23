package com.nari.ruilog.search.web;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.nari.ruilog.common.config.Config;
import com.nari.ruilog.common.security.TenantSecurity;
import com.nari.ruilog.common.security.TenantSecurity.Identity;
import com.nari.ruilog.common.web.BizException;
import com.nari.ruilog.search.es.EsClient;

import jakarta.annotation.PreDestroy;

/**
 * 日志异步导出：按当前筛选条件用 ES scroll 分批读取，流式写 CSV。
 *
 * <p>任务状态落库（log_export_tasks），文件放本地导出目录；搜索服务当前单副本部署，
 * 任务由本进程线程池执行。多副本扩容时需要把导出目录换成共享存储或对象存储。
 */
@Component
public class LogExportService {

    private static final Logger log = LoggerFactory.getLogger(LogExportService.class);

    static final String STATUS_PENDING = "pending";
    static final String STATUS_RUNNING = "running";
    static final String STATUS_SUCCEEDED = "succeeded";
    static final String STATUS_FAILED = "failed";
    static final String STATUS_CANCELLED = "cancelled";
    static final String STATUS_EXPIRED = "expired";

    private static final String[] CSV_HEADER = {
            "time", "log_class", "source_type", "level", "source", "host", "app",
            "traceId", "status", "tenant", "message", "raw", "log"
    };
    private static final List<String> EXPORT_SOURCE_FIELDS = List.of(
            "@timestamp", "level", "log_class", "source_type", "source", "host", "app",
            "traceId", "status", "tenant_id", "message", "raw", "log"
    );

    static final String KEY_MAX_ROWS = "search_export_max_rows";
    static final String KEY_TTL_HOURS = "search_export_ttl_hours";
    static final String KEY_MAX_ACTIVE_PER_USER = "search_export_max_active_per_user";
    static final String KEY_MAX_ACTIVE_PER_TENANT = "search_export_max_active_per_tenant";
    static final String KEY_BATCH_SIZE = "search_export_batch_size";
    static final String KEY_DIR = "search_export_dir";
    private static final String[] SETTING_KEYS = {
            KEY_MAX_ROWS, KEY_TTL_HOURS, KEY_MAX_ACTIVE_PER_USER,
            KEY_MAX_ACTIVE_PER_TENANT, KEY_BATCH_SIZE, KEY_DIR
    };
    private static final String DEFAULT_EXPORT_DIR = Paths.get(
            System.getProperty("java.io.tmpdir"), "ruilog-exports").toAbsolutePath().normalize().toString();

    private final JdbcTemplate jdbc;
    private final EsClient es;

    // 任务线程池、清理周期和 scroll keepalive 属于部署参数，仍由 Nacos/环境变量决定；
    // 导出上限、保留时长、并发数、批大小和目录可由「系统设置 · 日志导出」在线配置。
    private final int workers = Math.max(1, Math.min(8, Config.getInt("SEARCH_EXPORT_WORKERS", 2)));
    private final int queueSize = Math.max(1, Config.getInt("SEARCH_EXPORT_QUEUE", 20));
    private final int cleanupMinutes = Math.max(1, Config.getInt("SEARCH_EXPORT_CLEANUP_MINUTES", 60));
    private final String keepAlive = Config.get("SEARCH_EXPORT_SCROLL_KEEPALIVE", "2m");

    public record ExportSettings(int maxRows, int ttlHours, int maxActivePerUser, int maxActivePerTenant,
                                 int batchSize, String exportDir) {
        public Path exportDirPath() {
            return Paths.get(exportDir).toAbsolutePath().normalize();
        }
    }

    private final Object createLock = new Object();
    private final ThreadPoolExecutor executor;
    private final ScheduledExecutorService cleaner;

    public LogExportService(JdbcTemplate jdbc, EsClient es) {
        this.jdbc = jdbc;
        this.es = es;
        this.executor = new ThreadPoolExecutor(workers, workers, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queueSize),
                r -> {
                    Thread t = new Thread(r, "search-export-worker");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
        this.cleaner = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "search-export-cleaner");
            t.setDaemon(true);
            return t;
        });
        this.cleaner.scheduleWithFixedDelay(this::cleanupExpired, cleanupMinutes, cleanupMinutes, TimeUnit.MINUTES);
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
        cleaner.shutdownNow();
    }

    /** 建表后调用：上次进程中断遗留的 running/pending 任务无法继续，统一标记失败并清理过期文件。 */
    public void initialize() {
        Timestamp now = now();
        try {
            jdbc.update("""
                    UPDATE log_export_tasks
                       SET status='failed', error_message=?, updated_at=?, finished_at=?
                     WHERE status IN ('pending', 'running')
                    """, "服务重启导致导出任务中断，请重新发起导出", now, now);
            cleanupExpired();
        } catch (Exception ex) {
            log.warn("日志导出任务初始化跳过：{}: {}", ex.getClass().getSimpleName(), ex.getMessage());
        }
    }

    /** 读取「系统设置 · 日志导出」保存的参数；缺失或读取失败时回落到代码内置默认值。 */
    ExportSettings settings() {
        Map<String, String> values = new LinkedHashMap<>();
        try {
            String sql = "SELECT pkey, pvalue FROM system_params WHERE pkey IN ("
                    + "?,".repeat(SETTING_KEYS.length - 1) + "?)";
            for (Map<String, Object> row : jdbc.queryForList(sql, (Object[]) SETTING_KEYS)) {
                String key = str(val(row, "pkey"));
                if (!key.isEmpty()) {
                    values.put(key, str(val(row, "pvalue")));
                }
            }
        } catch (RuntimeException ex) {
            log.debug("读取日志导出配置失败，使用部署默认值：{}: {}", ex.getClass().getSimpleName(), ex.getMessage());
        }
        return parseSettings(values);
    }

    static ExportSettings parseSettings(Map<String, String> values) {
        Map<String, String> v = values == null ? Map.of() : values;
        int maxRows = clampInt(v.get(KEY_MAX_ROWS), 50000, 1, 1_000_000);
        int ttlHours = clampInt(v.get(KEY_TTL_HOURS), 24, 1, 720);
        int perUser = clampInt(v.get(KEY_MAX_ACTIVE_PER_USER), 1, 1, 20);
        int perTenant = clampInt(v.get(KEY_MAX_ACTIVE_PER_TENANT), 2, 1, 100);
        int batch = clampInt(v.get(KEY_BATCH_SIZE), 1000, 100, 5000);
        String dir = normalizeDir(v.get(KEY_DIR));
        return new ExportSettings(maxRows, ttlHours, perUser, perTenant, batch, dir);
    }

    private static int clampInt(String raw, int fallback, int min, int max) {
        try {
            return Math.max(min, Math.min(max, Integer.parseInt(String.valueOf(raw).trim())));
        } catch (RuntimeException ex) {
            return fallback;
        }
    }

    /** 解析任务创建时固化的参数；在线配置只用于旧任务缺失字段的兜底，不覆盖已有快照。 */
    static ExportSettings settingsFromSnapshot(Map<String, Object> snapshot, ExportSettings current) {
        Map<String, Object> snap = snapshot == null ? Map.of() : snapshot;
        int maxRows = snapshotInt(snap.get("maxRows"), current.maxRows(), 1, 1_000_000);
        int ttlHours = snapshotInt(snap.get("ttlHours"), current.ttlHours(), 1, 720);
        int batchSize = snapshotInt(snap.get("batchSize"), current.batchSize(), 100, 5000);
        String exportDir = pathFromSnapshot(snap.get("exportDir"), current.exportDirPath()).toString();
        // 并发上限控制“此刻还能不能新建任务”，不属于已建任务的执行快照。
        return new ExportSettings(maxRows, ttlHours, current.maxActivePerUser(),
                current.maxActivePerTenant(), batchSize, exportDir);
    }

    private static int snapshotInt(Object raw, int fallback, int min, int max) {
        if (raw == null) {
            return clampInt(String.valueOf(fallback), fallback, min, max);
        }
        if (raw instanceof Number n) {
            return Math.max(min, Math.min(max, (int) n.longValue()));
        }
        return clampInt(str(raw), fallback, min, max);
    }

    private static String normalizeDir(String raw) {
        try {
            String candidate = raw == null || raw.isBlank() ? DEFAULT_EXPORT_DIR : raw.trim();
            return Paths.get(candidate).toAbsolutePath().normalize().toString();
        } catch (RuntimeException ex) {
            return DEFAULT_EXPORT_DIR;
        }
    }

    private static Path pathFromSnapshot(Object raw, Path fallback) {
        try {
            String value = str(raw).trim();
            if (!value.isEmpty()) {
                return Paths.get(value).toAbsolutePath().normalize();
            }
        } catch (RuntimeException ignored) {
            // 快照损坏时回落到当前配置目录
        }
        return fallback.toAbsolutePath().normalize();
    }

    private Path exportDirForTask(Map<String, Object> row) {
        try {
            Map<String, Object> snapshot = SearchController.JsonBridge.readMap(val(row, "request_payload"));
            String dir = str(snapshot.get("exportDir")).trim();
            if (!dir.isEmpty()) {
                return Paths.get(dir).toAbsolutePath().normalize();
            }
        } catch (RuntimeException ignored) {
            // 老任务没有目录快照，按当前配置目录校验
        }
        return settings().exportDirPath();
    }

    /** 当前搜索服务的导出配置，供前端展示上限与有效期。 */
    public Map<String, Object> options() {
        ExportSettings cfg = settings();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("maxRows", cfg.maxRows());
        out.put("ttlHours", cfg.ttlHours());
        out.put("maxActivePerTenant", cfg.maxActivePerTenant());
        out.put("maxActivePerUser", cfg.maxActivePerUser());
        out.put("format", "csv");
        return out;
    }

    public Map<String, Object> create(Identity identity, String tenant, Map<String, Object> request, String ip) {
        cleanupExpired();
        ExportSettings cfg = settings();
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("tenant", tenant);
        snapshot.put("timeRange", request.get("timeRange") == null ? Map.of() : request.get("timeRange"));
        snapshot.put("filters", request.get("filters") == null ? Map.of() : request.get("filters"));
        // 任务快照固定本次执行参数，在线修改配置不影响已发起任务，也避免旧目录文件失效
        snapshot.put("maxRows", cfg.maxRows());
        snapshot.put("ttlHours", cfg.ttlHours());
        snapshot.put("batchSize", cfg.batchSize());
        snapshot.put("exportDir", cfg.exportDir());
        String payload = SearchController.JsonBridge.write(snapshot);
        String taskId = "exp-" + UUID.randomUUID().toString().replace("-", "");
        Timestamp now = now();

        synchronized (createLock) {
            int userActive = countActive("tenant_id=? AND owner=?", tenant, identity.account());
            if (userActive >= cfg.maxActivePerUser()) {
                throw BizException.conflict("当前账号已有导出任务在运行，请等待完成后再试");
            }
            int tenantActive = countActive("tenant_id=?", tenant);
            if (tenantActive >= cfg.maxActivePerTenant()) {
                throw BizException.throttled("当前租户导出任务已达并发上限（" + cfg.maxActivePerTenant()
                        + " 个），请稍后再试", 5);
            }
            jdbc.update("""
                    INSERT INTO log_export_tasks (task_id, tenant_id, owner, status, request_payload,
                                                  total, processed, file_name, file_path, file_size,
                                                  error_message, note, created_at, updated_at)
                    VALUES (?, ?, ?, 'pending', ?, -1, 0, '', '', 0, '', '', ?, ?)
                    """, taskId, tenant, identity.account(), payload, now, now);
        }

        try {
            executor.submit(() -> process(taskId));
        } catch (RejectedExecutionException ex) {
            jdbc.update("""
                    UPDATE log_export_tasks SET status='failed', error_message=?, updated_at=?, finished_at=?
                     WHERE task_id=? AND status='pending'
                    """, "导出队列已满，请稍后重试", now(), now(), taskId);
            throw new BizException(429, "导出队列已满，请稍后重试", 5);
        }
        audit(identity, tenant, taskId, "log_export.create", "{\"format\":\"csv\"}", ip);
        return publicTask(requireTask(taskId));
    }

    public Map<String, Object> list(Identity identity, String tenant, int limit) {
        cleanupExpired();
        int lim = Math.max(1, Math.min(50, limit));
        List<Map<String, Object>> rows;
        if ("all".equals(tenant)) {
            rows = jdbc.queryForList("""
                    SELECT * FROM log_export_tasks WHERE owner=? ORDER BY created_at DESC LIMIT ?
                    """, identity.account(), lim);
        } else {
            rows = jdbc.queryForList("""
                    SELECT * FROM log_export_tasks WHERE tenant_id=? AND owner=? ORDER BY created_at DESC LIMIT ?
                    """, tenant, identity.account(), lim);
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            items.add(publicTask(row));
        }
        Map<String, Object> out = new LinkedHashMap<>(options());
        out.put("items", items);
        return out;
    }

    public Map<String, Object> get(Identity identity, String taskId) {
        Map<String, Object> row = requireAccessible(identity, taskId);
        row = expireIfNeeded(row);
        return publicTask(row);
    }

    public Map<String, Object> cancel(Identity identity, String taskId, String ip) {
        requireAccessible(identity, taskId);
        Timestamp now = now();
        int updated = jdbc.update("""
                UPDATE log_export_tasks
                   SET status='cancelled', error_message=?, updated_at=?, finished_at=?
                 WHERE task_id=? AND status IN ('pending', 'running')
                """, "任务已取消", now, now, taskId);
        if (updated == 0) {
            throw BizException.conflict("任务已结束，无法取消");
        }
        audit(identity, str(requireTask(taskId).get("tenant_id")), taskId, "log_export.cancel", "{}", ip);
        return publicTask(requireTask(taskId));
    }

    public ExportFile download(Identity identity, String taskId, String ip) {
        Map<String, Object> row = requireAccessible(identity, taskId);
        row = expireIfNeeded(row);
        String status = str(val(row, "status"));
        if (STATUS_EXPIRED.equals(status)) {
            throw new BizException(410, "导出文件已过期，请重新导出");
        }
        if (!STATUS_SUCCEEDED.equals(status)) {
            throw BizException.conflict("导出任务尚未完成，暂不能下载");
        }
        Path path = Paths.get(str(val(row, "file_path"))).toAbsolutePath().normalize();
        if (!path.startsWith(exportDirForTask(row)) || !Files.isRegularFile(path)) {
            markExpired(str(val(row, "task_id")));
            throw new BizException(410, "导出文件不存在或已过期，请重新导出");
        }
        try {
            long size = Files.size(path);
            audit(identity, str(val(row, "tenant_id")), taskId, "log_export.download",
                    "{\"size\":" + size + "}", ip);
            return new ExportFile(path, str(val(row, "file_name")), size);
        } catch (IOException ex) {
            throw new BizException(410, "导出文件读取失败，请重新导出");
        }
    }

    public record ExportFile(Path path, String fileName, long size) {
    }

    // ------------------------------------------------------------------
    // 后台任务
    // ------------------------------------------------------------------

    private void process(String taskId) {
        Map<String, Object> row = load(taskId);
        if (row == null || !STATUS_PENDING.equals(str(val(row, "status")))) {
            return;
        }
        Timestamp started = now();
        int claimed = jdbc.update("""
                UPDATE log_export_tasks SET status='running', updated_at=?
                 WHERE task_id=? AND status='pending'
                """, started, taskId);
        if (claimed == 0) {
            return;
        }
        row = load(taskId);
        Path tempPath = null;
        Path finalPath = null;
        String fileName = "ruilog-logs-" + taskId.substring(Math.max(0, taskId.length() - 8)) + ".csv";
        String scrollId = null;
        BufferedWriter writer = null;
        try {
            Map<String, Object> snapshot = SearchController.JsonBridge.readMap(val(row, "request_payload"));
            ExportSettings task = settingsFromSnapshot(snapshot, settings());
            int maxRows = task.maxRows();
            int ttlHours = task.ttlHours();
            int batchSize = task.batchSize();
            Path exportDir = Paths.get(task.exportDir());
            tempPath = exportDir.resolve(taskId + ".csv.part");
            finalPath = exportDir.resolve(taskId + ".csv");

            String tenant = str(snapshot.get("tenant"));
            String idx = SearchController.indexFor(tenant);
            Map<String, Object> timeRange = SearchController.JsonBridge.mapOf(snapshot.get("timeRange"));
            Map<String, Object> filters = SearchController.JsonBridge.mapOf(snapshot.get("filters"));

            List<Object> must = SearchController.buildMust(timeRange, filters, false);
            Map<String, Object> query = queryClause(must);
            // 与检索页一致：关键词默认字段完全没命中时，再回退到 log 原始整行。
            if (!str(filters.get("keyword")).isEmpty()) {
                Map<String, Object> probe = new LinkedHashMap<>();
                probe.put("size", 1);
                probe.put("track_total_hits", false);
                probe.put("_source", false);
                probe.put("query", query);
                Map<String, Object> probeResp = es.search(idx, probe);
                if (listHits(probeResp).isEmpty()) {
                    must = SearchController.buildMust(timeRange, filters, true);
                    query = queryClause(must);
                }
            }

            Files.createDirectories(exportDir);
            writer = Files.newBufferedWriter(tempPath, StandardCharsets.UTF_8);
            writer.write('\ufeff');
            writer.write(csvLine(CSV_HEADER));
            writer.newLine();

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("size", Math.min(batchSize, maxRows));
            // ES 不允许在 scroll 上下文里关闭 track_total_hits，这里省略该参数（默认统计一次）
            body.put("query", query);
            body.put("sort", List.of(Map.of("@timestamp", Map.of("order", "desc"))));
            body.put("_source", EXPORT_SOURCE_FIELDS);

            Map<String, Object> resp = es.scrollStart(idx, body, keepAlive);
            scrollId = str(resp.get("_scroll_id"));
            long processed = 0;
            boolean truncated = false;

            while (true) {
                if (!STATUS_RUNNING.equals(currentStatus(taskId))) {
                    throw new TaskCancelled();
                }
                List<Object> hits = listHits(resp);
                if (hits.isEmpty()) {
                    break;
                }
                boolean hitLimit = false;
                for (Object h : hits) {
                    if (processed >= maxRows) {
                        truncated = true;
                        hitLimit = true;
                        break;
                    }
                    Map<String, Object> hit = mapOf(h);
                    writer.write(csvRow(mapOf(hit.get("_source"))));
                    writer.newLine();
                    processed++;
                }
                writer.flush();
                jdbc.update("""
                        UPDATE log_export_tasks SET processed=?, updated_at=?
                         WHERE task_id=? AND status='running'
                        """, processed, now(), taskId);
                if (hitLimit) {
                    break;
                }
                if (processed >= maxRows) {
                    truncated = true;
                    break;
                }
                if (scrollId.isEmpty()) {
                    break;
                }
                resp = es.scrollNext(scrollId, keepAlive);
                String nextScrollId = str(resp.get("_scroll_id"));
                if (!nextScrollId.isEmpty()) {
                    scrollId = nextScrollId;
                }
            }
            if (writer != null) {
                writer.close();
                writer = null;
            }
            long size = Files.size(tempPath);
            Files.move(tempPath, finalPath, StandardCopyOption.REPLACE_EXISTING);
            Timestamp done = now();
            Timestamp expires = Timestamp.from(done.toInstant().plus(Duration.ofHours(ttlHours)));
            String note = truncated ? "已达到导出上限 " + maxRows + " 条，仅导出前 " + maxRows + " 条" : "";
            int updated = jdbc.update("""
                    UPDATE log_export_tasks
                       SET status='succeeded', total=?, processed=?, file_name=?, file_path=?,
                           file_size=?, note=?, error_message='', updated_at=?, finished_at=?, expires_at=?
                     WHERE task_id=? AND status='running'
                    """, processed, processed, fileName, finalPath.toString(), size, note,
                    done, done, expires, taskId);
            if (updated == 0) {
                Files.deleteIfExists(finalPath);
            }
        } catch (TaskCancelled ex) {
            closeQuietly(writer);
            deleteQuietly(tempPath);
            jdbc.update("""
                    UPDATE log_export_tasks
                       SET status='cancelled', error_message=?, updated_at=?, finished_at=?
                     WHERE task_id=? AND status IN ('pending', 'running')
                    """, "任务已取消", now(), now(), taskId);
        } catch (Exception ex) {
            closeQuietly(writer);
            deleteQuietly(tempPath);
            deleteQuietly(finalPath);
            String detail = EsClient.truncate(ex.getClass().getSimpleName()
                    + ": " + (ex.getMessage() == null ? "" : ex.getMessage()), 900);
            log.warn("日志导出任务失败 task={}：{}", taskId, detail);
            jdbc.update("""
                    UPDATE log_export_tasks
                       SET status='failed', error_message=?, updated_at=?, finished_at=?
                     WHERE task_id=? AND status='running'
                    """, detail, now(), now(), taskId);
        } finally {
            closeQuietly(writer);
            if (scrollId != null && !scrollId.isEmpty()) {
                try {
                    es.scrollClear(scrollId);
                } catch (Exception ex) {
                    log.debug("清理 ES scroll 上下文失败 task={}：{}", taskId, ex.getMessage());
                }
            }
        }
    }

    private static final class TaskCancelled extends RuntimeException {
    }

    private static Map<String, Object> queryClause(List<Object> must) {
        return must.isEmpty() ? Map.of("match_all", Map.of())
                : Map.of("bool", Map.of("must", must));
    }

    private String currentStatus(String taskId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT status FROM log_export_tasks WHERE task_id=?", taskId);
        return rows.isEmpty() ? "" : str(val(rows.get(0), "status"));
    }

    private int countActive(String where, Object... args) {
        Integer n = jdbc.queryForObject(
                "SELECT count(*) FROM log_export_tasks WHERE status IN ('pending', 'running') AND " + where,
                Integer.class, args);
        return n == null ? 0 : n;
    }

    private Map<String, Object> load(String taskId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM log_export_tasks WHERE task_id=?", taskId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Map<String, Object> requireTask(String taskId) {
        Map<String, Object> row = load(taskId);
        if (row == null) {
            throw BizException.notFound("导出任务不存在");
        }
        return row;
    }

    private Map<String, Object> requireAccessible(Identity identity, String taskId) {
        Map<String, Object> row = requireTask(taskId);
        if (!identity.account().equals(str(val(row, "owner")))) {
            throw BizException.forbidden("无权访问该导出任务");
        }
        boolean admin = TenantSecurity.ADMIN_ROLE.equals(identity.roleKey());
        if (!admin && !identity.tenantCode().equals(str(val(row, "tenant_id")))) {
            throw BizException.forbidden("无权访问该租户的导出任务");
        }
        return row;
    }

    private Map<String, Object> expireIfNeeded(Map<String, Object> row) {
        String status = str(val(row, "status"));
        if (!STATUS_SUCCEEDED.equals(status)) {
            return row;
        }
        Timestamp expires = timestamp(val(row, "expires_at"));
        if (expires != null && expires.before(now())) {
            markExpired(str(val(row, "task_id")));
            return requireTask(str(val(row, "task_id")));
        }
        return row;
    }

    private void markExpired(String taskId) {
        Map<String, Object> row = load(taskId);
        if (row != null) {
            Path path = Paths.get(str(val(row, "file_path"))).toAbsolutePath().normalize();
            if (path.startsWith(exportDirForTask(row))) {
                deleteQuietly(path);
            }
        }
        jdbc.update("""
                UPDATE log_export_tasks SET status='expired', file_path='', updated_at=?
                 WHERE task_id=? AND status='succeeded'
                """, now(), taskId);
    }

    private void cleanupExpired() {
        try {
            Timestamp now = now();
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT task_id FROM log_export_tasks
                     WHERE status='succeeded' AND expires_at IS NOT NULL AND expires_at < ?
                    """, now);
            for (Map<String, Object> row : rows) {
                markExpired(str(val(row, "task_id")));
            }
            jdbc.update("""
                    DELETE FROM log_export_tasks
                     WHERE status IN ('failed', 'cancelled', 'expired') AND updated_at < ?
                    """, Timestamp.from(Instant.now().minus(Duration.ofDays(7))));
        } catch (Exception ex) {
            log.debug("日志导出文件清理跳过：{}: {}", ex.getClass().getSimpleName(), ex.getMessage());
        }
    }

    private void audit(Identity identity, String tenant, String taskId, String action, String detail, String ip) {
        try {
            jdbc.update("""
                    INSERT INTO audit_log (tenant_id, user_id, user_name, account,
                                           action, target, detail, ip, result)
                    VALUES ((SELECT id FROM tenants WHERE code=?), ?, ?, ?, ?, ?, ?::jsonb, ?, 'success')
                    """, tenant == null || "all".equals(tenant) ? "" : tenant,
                    identity.id(), identity.name(), identity.account(), action, taskId,
                    detail == null ? "{}" : detail, ip == null ? "" : ip);
        } catch (Exception ex) {
            log.warn("导出审计日志写入失败：{}: {}", ex.getClass().getSimpleName(), ex.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // 数据转换与 CSV
    // ------------------------------------------------------------------

    private static Map<String, Object> publicTask(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("taskId", str(val(row, "task_id")));
        out.put("status", str(val(row, "status")));
        out.put("tenant", str(val(row, "tenant_id")));
        out.put("processed", longVal(val(row, "processed")));
        out.put("total", longVal(val(row, "total")));
        out.put("fileName", str(val(row, "file_name")));
        out.put("fileSize", longVal(val(row, "file_size")));
        out.put("error", str(val(row, "error_message")));
        out.put("note", str(val(row, "note")));
        out.put("createdAt", millis(val(row, "created_at")));
        out.put("updatedAt", millis(val(row, "updated_at")));
        out.put("finishedAt", millis(val(row, "finished_at")));
        out.put("expiresAt", millis(val(row, "expires_at")));
        return out;
    }

    static String csvLine(String[] values) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < values.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('"').append(csvCell(values[i])).append('"');
        }
        return sb.toString();
    }

    /** 防止 Excel 把日志字段当作公式执行；检查首个非空白字符，危险时前置单引号且不改写原文。 */
    private static String csvCell(String raw) {
        String value = raw == null ? "" : raw;
        if (!value.isEmpty()) {
            char first = value.charAt(0);
            boolean dangerous = first == '\t' || first == '\r';
            if (!dangerous) {
                for (int i = 0; i < value.length(); i++) {
                    char c = value.charAt(i);
                    if (Character.isWhitespace(c)) {
                        continue;
                    }
                    dangerous = c == '=' || c == '+' || c == '-' || c == '@';
                    break;
                }
            }
            if (dangerous) {
                value = "'" + value;
            }
        }
        return value.replace("\"", "\"\"");
    }

    static String csvRow(Map<String, Object> source) {
        String[] values = {
                str(SearchController.toLocal(source.get("@timestamp"))),
                str(source.get("log_class")),
                str(source.get("source_type")),
                str(source.get("level")),
                str(source.get("source")),
                str(source.get("host")),
                str(source.get("app")),
                str(source.get("traceId")),
                str(source.get("status")),
                str(source.get("tenant_id")),
                str(source.get("message")),
                str(source.get("raw")),
                str(source.get("log"))
        };
        return csvLine(values);
    }

    private static List<Object> listHits(Map<String, Object> resp) {
        Object hits = SearchController.JsonBridge.mapOf(resp.get("hits")).get("hits");
        return hits instanceof List<?> l ? (List<Object>) l : List.of();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapOf(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : new LinkedHashMap<>();
    }

    private static Object val(Map<String, Object> row, String key) {
        if (row == null) {
            return null;
        }
        if (row.containsKey(key)) {
            return row.get(key);
        }
        for (Map.Entry<String, Object> e : row.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(key)) {
                return e.getValue();
            }
        }
        return null;
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    private static long longVal(Object v) {
        if (v instanceof Number n) {
            return n.longValue();
        }
        try {
            return Long.parseLong(str(v));
        } catch (NumberFormatException ex) {
            return 0L;
        }
    }

    private static Long millis(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Timestamp ts) {
            return ts.getTime();
        }
        if (v instanceof java.util.Date d) {
            return d.getTime();
        }
        if (v instanceof Number n) {
            return n.longValue();
        }
        return null;
    }

    private static Timestamp timestamp(Object v) {
        if (v instanceof Timestamp ts) {
            return ts;
        }
        if (v instanceof java.util.Date d) {
            return new Timestamp(d.getTime());
        }
        return null;
    }

    private static Timestamp now() {
        return Timestamp.from(Instant.now());
    }

    private static void closeQuietly(BufferedWriter writer) {
        if (writer != null) {
            try {
                writer.close();
            } catch (IOException ignored) {
                // 文件已不可写时不再覆盖原始异常
            }
        }
    }

    private static void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // 清理失败不阻塞任务状态落库
        }
    }
}