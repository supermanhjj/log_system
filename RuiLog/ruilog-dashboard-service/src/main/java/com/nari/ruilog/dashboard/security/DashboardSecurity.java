package com.nari.ruilog.dashboard.security;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.nari.ruilog.common.security.JwtService;
import com.nari.ruilog.common.security.TenantSecurity;

/** 概览/看板的租户解析入口，规则继承自 common。 */
@Component
public class DashboardSecurity extends TenantSecurity {

    public DashboardSecurity(JdbcTemplate jdbc, JwtService jwt) {
        super(jdbc, jwt);
    }
}
