package com.nari.ruilog.auth.web;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import com.nari.ruilog.auth.service.AuthService;
import com.nari.ruilog.auth.service.AuthService.ChangePwdRequest;
import com.nari.ruilog.auth.service.AuthService.LoginRequest;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 端点与 Python 版一致：/health / / /tenants /login /me /logout /password。
 */
@RestController
public class AuthController {

    private final AuthService auth;

    public AuthController(AuthService auth) {
        this.auth = auth;
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "ok");
        body.put("service", "auth-service");
        return body;
    }

    @GetMapping("/")
    public Map<String, Object> root() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("service", "auth-service");
        body.put("version", com.nari.ruilog.common.config.Config.get("RUILOG_VERSION", "0.2.2"));
        body.put("scope", "登录 / JWT / 当前用户与权限");
        body.put("endpoints", new String[] {"/login", "/me", "/logout", "/password", "/tenants"});
        return body;
    }

    @GetMapping("/tenants")
    public Map<String, Object> tenants() {
        return auth.tenants();
    }

    @PostMapping("/login")
    public Map<String, Object> login(@RequestBody LoginRequest req, HttpServletRequest request) {
        return auth.login(req, clientIp(request));
    }

    @GetMapping("/me")
    public Map<String, Object> me(@RequestHeader(value = "Authorization", required = false) String authorization) {
        return auth.me(authorization);
    }

    @PostMapping("/logout")
    public Map<String, Object> logout(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest request) {
        return auth.logout(authorization, clientIp(request));
    }

    @PutMapping("/password")
    public Map<String, Object> changePassword(
            @RequestBody ChangePwdRequest req,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            HttpServletRequest request) {
        return auth.changePassword(req, authorization, clientIp(request));
    }

    private String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        return request.getRemoteAddr() == null ? "" : request.getRemoteAddr();
    }
}
