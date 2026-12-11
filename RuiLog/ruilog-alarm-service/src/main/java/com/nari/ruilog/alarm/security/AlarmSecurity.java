package com.nari.ruilog.alarm.security;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.nari.ruilog.common.security.JwtService;
import com.nari.ruilog.common.security.TenantSecurity;

/** 告警中心的租户鉴权入口：行为全部继承自 common 的 TenantSecurity。 */
@Component
public class AlarmSecurity extends TenantSecurity {

    public AlarmSecurity(JdbcTemplate jdbc, JwtService jwt) {
        super(jdbc, jwt);
    }
}
