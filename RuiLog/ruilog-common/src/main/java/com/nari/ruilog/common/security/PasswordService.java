package com.nari.ruilog.common.security;

import java.nio.charset.StandardCharsets;

import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * 口令哈希与规则校验，口径与 Python 版 security.py 一致：
 * bcrypt（rounds=12）、8-32 位、必须同时含字母与数字、UTF-8 不超过 72 字节。
 */
@Component
public class PasswordService {

    public static final String PWD_RULE = "密码长度 8-32 位，需同时包含字母与数字";
    private static final int PWD_MIN = 8;
    private static final int PWD_MAX = 32;
    private static final int PWD_MAX_BYTES = 72;

    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(12);
    /** 账号不存在时也走一次同强度 BCrypt，避免用响应耗时枚举账号。 */
    private final String dummyHash = encoder.encode("RuilogDummyTimingOnly#2026");

    public String hash(String raw) {
        return encoder.encode(raw);
    }

    /** 库里可能是 Python bcrypt 生成的 $2b$，Spring 两种前缀都能校验。 */
    public boolean matches(String raw, String hashed) {
        if (hashed == null || hashed.isBlank()) {
            return false;
        }
        try {
            return encoder.matches(raw, hashed);
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    /** 账号不存在时调用，只做等耗时的 BCrypt 校验，结果恒为 false。 */
    public void verifyDummy(String raw) {
        try {
            encoder.matches(raw == null ? "" : raw, dummyHash);
        } catch (IllegalArgumentException ignored) {
            // 与 matches 一致：异常输入也按校验失败处理
        }
    }

    /** 返回 null 表示合规，否则返回提示语（与前端展示文案一致）。 */
    public String validate(String raw) {
        if (raw == null || raw.length() < PWD_MIN || raw.length() > PWD_MAX) {
            return PWD_RULE;
        }
        if (raw.getBytes(StandardCharsets.UTF_8).length > PWD_MAX_BYTES) {
            return PWD_RULE;
        }
        boolean hasLetter = false;
        boolean hasDigit = false;
        for (char c : raw.toCharArray()) {
            if (Character.isLetter(c)) {
                hasLetter = true;
            } else if (Character.isDigit(c)) {
                hasDigit = true;
            }
        }
        return hasLetter && hasDigit ? null : PWD_RULE;
    }
}
