package com.nari.ruilog.ai.security;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.nari.ruilog.common.security.JwtService;
import com.nari.ruilog.common.security.TenantSecurity;

/** AI 中心的租户鉴权入口：行为全部继承自 common 的 TenantSecurity。 */
@Component
public class AiSecurity extends TenantSecurity {

    public AiSecurity(JdbcTemplate jdbc, JwtService jwt) {
        super(jdbc, jwt);
    }
}
