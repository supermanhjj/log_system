package com.nari.ruilog.common.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * HS256 JWT，payload 与 Python 版（python-jose）逐字段一致：
 * sub / account / name / role / tenant / iat / exp，并增加 ver（users.token_version）。
 *
 * <p>刻意不用 jjwt 的强密钥校验：现场 JWT_SECRET 可能短于 32 字节，
 * python-jose 不做长度限制，这里直接用原始密钥字节做 HMAC，保证两边 Token 互通。
 */
@Component
public class JwtService {

    private static final DateTimeFormatter CST =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("Asia/Shanghai"));
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64D = Base64.getUrlDecoder();

    private final ObjectMapper mapper = new ObjectMapper();
    private final byte[] keyBytes;
    private final String algorithm;
    private final long expireMinutes;

    public JwtService(
            @Value("${ruilog.jwt.secret:${JWT_SECRET:dev-only-not-secret}}") String secret,
            @Value("${ruilog.jwt.algorithm:${JWT_ALGORITHM:HS256}}") String algorithm,
            @Value("${ruilog.jwt.expire-minutes:${ACCESS_TOKEN_EXPIRE_MINUTES:1440}}") long expireMinutes,
            @Value("${ruilog.jwt.allow-dev-secret:${JWT_ALLOW_DEV_SECRET:false}}") boolean allowDevSecret) {
        if (!"HS256".equalsIgnoreCase(algorithm)) {
            throw new IllegalStateException("当前仅支持 HS256，收到：" + algorithm);
        }
        // 默认密钥只能用于本地演示：漏配 JWT_SECRET 时任何人都能伪造管理员 Token。
        // 显式设置 JWT_ALLOW_DEV_SECRET=true 才放行，避免「静默不安全」。
        if (!allowDevSecret && ("dev-only-not-secret".equals(secret) || secret == null || secret.isBlank())) {
            throw new IllegalStateException("JWT_SECRET 未配置或仍为默认值，拒绝启动；"
                    + "请设置至少 16 位的随机密钥（本地演示可显式设置 JWT_ALLOW_DEV_SECRET=true）");
        }
        this.keyBytes = secret.getBytes(StandardCharsets.UTF_8);
        this.algorithm = "HS256";
        this.expireMinutes = expireMinutes;
    }

    public long expireMinutes() {
        return expireMinutes;
    }

    /** 旧 Token 可能没有 ver claim，统一按 0 处理。 */
    public static long tokenVersion(Map<String, Object> claims) {
        Object raw = claims == null ? null : claims.get("ver");
        if (raw instanceof Number n) {
            return n.longValue();
        }
        if (raw != null) {
            try {
                return Long.parseLong(String.valueOf(raw).trim());
            } catch (NumberFormatException ignored) {
                return 0L;
            }
        }
        return 0L;
    }

    public Map<String, Object> createToken(Map<String, Object> user) {
        Instant now = Instant.now();
        Instant exp = now.plusSeconds(expireMinutes * 60);

        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("sub", String.valueOf(user.get("id")));
        claims.put("account", user.get("account"));
        claims.put("name", user.get("name"));
        claims.put("role", user.get("role_key"));
        claims.put("tenant", user.get("tenant_code"));
        Object rawVersion = user.get("token_version") == null ? user.get("ver") : user.get("token_version");
        long version = rawVersion instanceof Number n ? n.longValue() : 0L;
        claims.put("ver", version);
        claims.put("iat", now.getEpochSecond());
        claims.put("exp", exp.getEpochSecond());

        String token = sign(claims);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("token", token);
        out.put("expiresIn", expireMinutes * 60);
        out.put("expiresAt", CST.format(exp));
        return out;
    }

    public Map<String, Object> parse(String token) {
        try {
            String[] parts = token.split("\\.");
            if (parts.length != 3) {
                throw new InvalidTokenException("Token 结构不合法");
            }
            byte[] expected = hmac((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
            byte[] actual = B64D.decode(parts[2]);
            if (!MessageDigest.isEqual(expected, actual)) {
                throw new InvalidTokenException("Token 签名不匹配");
            }
            Map<String, Object> claims = mapper.readValue(B64D.decode(parts[1]),
                    new TypeReference<Map<String, Object>>() {
                    });
            Object exp = claims.get("exp");
            if (exp instanceof Number n && n.longValue() < Instant.now().getEpochSecond()) {
                throw new InvalidTokenException("Token 已过期");
            }
            return claims;
        } catch (InvalidTokenException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new InvalidTokenException("Token 解析失败", ex);
        }
    }

    /** 对 UTF-8 文本生成 HMAC-SHA256 的 Base64URL 签名，用于游标等短生命周期令牌。 */
    public String signB64(String payload) {
        if (payload == null) {
            throw new IllegalArgumentException("待签名内容不能为空");
        }
        return B64.encodeToString(hmac(payload.getBytes(StandardCharsets.UTF_8)));
    }

    /** 校验 Base64URL 签名，使用常量时间比较，签名格式异常按不通过处理。 */
    public boolean verifyB64(String payload, String signature) {
        if (payload == null || signature == null || signature.isBlank()) {
            return false;
        }
        try {
            byte[] expected = hmac(payload.getBytes(StandardCharsets.UTF_8));
            byte[] actual = B64D.decode(signature.trim());
            return MessageDigest.isEqual(expected, actual);
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private String sign(Map<String, Object> claims) {
        try {
            String headerJson = "{\"alg\":\"HS256\",\"typ\":\"JWT\"}";
            String header = B64.encodeToString(headerJson.getBytes(StandardCharsets.UTF_8));
            byte[] payloadBytes = mapper.writeValueAsBytes(claims);
            String payload = B64.encodeToString(payloadBytes);
            String signingInput = header + "." + payload;
            String signature = B64.encodeToString(hmac(signingInput.getBytes(StandardCharsets.US_ASCII)));
            return signingInput + "." + signature;
        } catch (Exception ex) {
            throw new IllegalStateException("Token 签发失败", ex);
        }
    }

    private byte[] hmac(byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(keyBytes, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (Exception ex) {
            throw new IllegalStateException("HMAC 计算失败", ex);
        }
    }
}
