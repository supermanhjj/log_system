package com.nari.ruilog.agent.security;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.nari.ruilog.common.security.JwtService;
import com.nari.ruilog.common.security.TenantSecurity;

/** 采集端管控的租户鉴权入口：行为全部继承自 common 的 TenantSecurity。 */
@Component
public class AgentSecurity extends TenantSecurity {

    public AgentSecurity(JdbcTemplate jdbc, JwtService jwt) {
        super(jdbc, jwt);
    }
}
