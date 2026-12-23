package com.nari.ruilog.search.web;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nari.ruilog.search.security.SearchSecurity;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 日志异步导出接口：创建/查询/列表/取消/下载，全部按当前登录态做租户与所有者隔离。
 */
@RestController
@RequestMapping("/export-tasks")
public class LogExportController {

    private final SearchSecurity security;
    private final LogExportService exports;

    public LogExportController(SearchSecurity security, LogExportService exports) {
        this.security = security;
        this.exports = exports;
    }

    @GetMapping("/options")
    public Map<String, Object> options(@RequestHeader(value = "Authorization", required = false) String authorization) {
        security.currentIdentity(authorization);
        return exports.options();
    }

    @GetMapping
    public Map<String, Object> list(@RequestParam(required = false) String tenant,
                                    @RequestParam(defaultValue = "20") int limit,
                                    @RequestHeader(value = "Authorization", required = false) String authorization) {
        SearchSecurity.Identity identity = security.currentIdentity(authorization);
        String effective = security.resolveTenant(identity, tenant);
        return exports.list(identity, effective, limit);
    }

    @PostMapping
    public Map<String, Object> create(@RequestBody Map<String, Object> payload,
                                      @RequestHeader(value = "Authorization", required = false) String authorization,
                                      HttpServletRequest request) {
        SearchSecurity.Identity identity = security.currentIdentity(authorization);
        String effective = security.resolveTenant(identity, str(payload.get("tenant")));
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("timeRange", payload.get("timeRange") == null ? Map.of() : payload.get("timeRange"));
        snapshot.put("filters", payload.get("filters") == null ? Map.of() : payload.get("filters"));
        return exports.create(identity, effective, snapshot, clientIp(request));
    }

    @GetMapping("/{taskId}")
    public Map<String, Object> get(@PathVariable String taskId,
                                   @RequestHeader(value = "Authorization", required = false) String authorization) {
        SearchSecurity.Identity identity = security.currentIdentity(authorization);
        return exports.get(identity, taskId);
    }

    @PostMapping("/{taskId}/cancel")
    public Map<String, Object> cancel(@PathVariable String taskId,
                                      @RequestHeader(value = "Authorization", required = false) String authorization,
                                      HttpServletRequest request) {
        SearchSecurity.Identity identity = security.currentIdentity(authorization);
        return exports.cancel(identity, taskId, clientIp(request));
    }

    @GetMapping("/{taskId}/download")
    public ResponseEntity<Resource> download(@PathVariable String taskId,
                                             @RequestHeader(value = "Authorization", required = false) String authorization,
                                             HttpServletRequest request) {
        SearchSecurity.Identity identity = security.currentIdentity(authorization);
        LogExportService.ExportFile file = exports.download(identity, taskId, clientIp(request));
        Resource resource = new FileSystemResource(file.path());
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("text/csv; charset=UTF-8"))
                .contentLength(file.size())
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(file.fileName(), StandardCharsets.UTF_8).build().toString())
                .body(resource);
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    private static String clientIp(HttpServletRequest request) {
        String xff = request.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            return xff.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }
}