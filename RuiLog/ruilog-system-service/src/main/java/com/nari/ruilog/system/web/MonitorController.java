package com.nari.ruilog.system.web;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nari.ruilog.system.audit.AuditService;
import com.nari.ruilog.system.db.DbInitializer;
import com.nari.ruilog.system.monitor.MonitorService;
import com.nari.ruilog.system.security.SystemSecurity;
import com.nari.ruilog.system.security.SystemSecurity.CurrentUser;

import jakarta.servlet.http.HttpServletRequest;

/** 自监测：组件健康、全链路拓扑、采集器心跳、链路诊断。 */
@RestController
@RequestMapping("/monitor")
public class MonitorController {

    private final MonitorService monitor;
    private final SystemSecurity security;
    private final DbInitializer db;
    private final AuditService audit;

    public MonitorController(MonitorService monitor, SystemSecurity security,
                             DbInitializer db, AuditService audit) {
        this.monitor = monitor;
        this.security = security;
        this.db = db;
        this.audit = audit;
    }

    public record DiagnoseIn(String tenant, String hostname) {
    }

    @GetMapping("/health")
    public Map<String, Object> health(
            @RequestHeader(value = "Authorization", required = false) String authorization) {

        security.require(authorization, "monitor", "view");
        db.ensureReady();
        return monitor.collectHealth();
    }

    @GetMapping("/topology")
    public Map<String, Object> topology(
            @RequestParam(required = false) String tenant,
            @RequestHeader(value = "Authorization", required = false) String authorization) {

        CurrentUser user = security.require(authorization, "monitor", "view");
        return monitor.topology(tenant, user);
    }

    @GetMapping("/collectors")
    public Map<String, Object> collectors(
            @RequestParam(required = false) String tenant,
            @RequestHeader(value = "Authorization", required = false) String authorization) {

        CurrentUser user = security.require(authorization, "monitor", "view");
        String effective = monitor.scopeOf(tenant, user, true);
        return Map.of(
                "tenant", effective,
                "items", monitor.collectors(effective),
                "updatedAt", com.nari.ruilog.common.util.TimeFmt.cst(java.time.OffsetDateTime.now(
                        java.time.ZoneId.of("Asia/Shanghai"))));
    }

    @PostMapping("/diagnose")
    public Map<String, Object> diagnose(
            @RequestBody(required = false) DiagnoseIn req,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest request) {

        CurrentUser user = security.require(authorization, "monitor", "diagnose");
        String tenant = req == null ? null : req.tenant();
        String hostname = req == null || req.hostname() == null ? null : req.hostname().trim();
        String effective = monitor.scopeOf(tenant, user, false);
        Map<String, Object> result = monitor.diagnose(effective, hostname, user, authorization);

        StringBuilder detail = new StringBuilder("{\"hostname\":\"")
                .append(String.valueOf(result.get("hostname")).replace("\"", ""))
                .append("\",\"overall\":\"").append(result.get("overall")).append("\"}");
        audit.write(user, "自监测诊断", effective, detail.toString(), UserController.clientIp(request));
        return result;
    }
}
