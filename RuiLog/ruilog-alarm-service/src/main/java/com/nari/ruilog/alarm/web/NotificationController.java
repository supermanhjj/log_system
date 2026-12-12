package com.nari.ruilog.alarm.web;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nari.ruilog.alarm.security.AlarmSecurity;
import com.nari.ruilog.common.security.TenantSecurity;
import com.nari.ruilog.common.web.BizException;

/**
 * 站内通知接口：顶栏铃铛的未读数、通知列表与已读。
 *
 * <p>只服务于登录用户本人：用户身份取自 JWT，不接受前端传 user_id，避免互相看别人的通知。
 * 通知按租户产生，平台管理员切换租户巡检时看的是自己账号在目标租户下的通知。
 */
@RestController
public class NotificationController {

    private final NotificationService service;
    private final AlarmSecurity security;

    public NotificationController(NotificationService service, AlarmSecurity security) {
        this.service = service;
        this.security = security;
    }

    @GetMapping("/notifications")
    public Map<String, Object> list(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestParam(value = "unread", defaultValue = "false") boolean unread,
            @RequestParam(value = "limit", defaultValue = "20") int limit) {

        TenantSecurity.Identity me = security.currentIdentity(auth);
        List<Map<String, Object>> items = service.list(me.id(), unread, limit);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("unread", service.unreadCount(me.id()));
        return out;
    }

    @GetMapping("/notifications/unread-count")
    public Map<String, Object> unreadCount(
            @RequestHeader(value = "Authorization", required = false) String auth) {

        TenantSecurity.Identity me = security.currentIdentity(auth);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("unread", service.unreadCount(me.id()));
        return out;
    }

    public record ReadIn(List<Long> ids) {
    }

    @PostMapping("/notifications/read")
    public Map<String, Object> read(
            @RequestBody(required = false) ReadIn body,
            @RequestHeader(value = "Authorization", required = false) String auth) {

        TenantSecurity.Identity me = security.currentIdentity(auth);
        if (body == null || body.ids() == null || body.ids().isEmpty()) {
            throw BizException.badRequest("请指定要标记已读的通知 id");
        }
        int n = service.markRead(me.id(), new ArrayList<>(body.ids()));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("updated", n);
        out.put("unread", service.unreadCount(me.id()));
        return out;
    }

    @PostMapping("/notifications/read-all")
    public Map<String, Object> readAll(
            @RequestHeader(value = "Authorization", required = false) String auth) {

        TenantSecurity.Identity me = security.currentIdentity(auth);
        int n = service.markAllRead(me.id());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("updated", n);
        out.put("unread", 0);
        return out;
    }
}
