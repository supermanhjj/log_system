package com.nari.ruilog.search.security;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.nari.ruilog.common.security.JwtService;
import com.nari.ruilog.common.security.TenantSecurity;

/** 检索服务的鉴权入口：租户解析规则全部继承自 common 的 TenantSecurity。 */
@Component
public class SearchSecurity extends TenantSecurity {

    public SearchSecurity(JdbcTemplate jdbc, JwtService jwt) {
        super(jdbc, jwt);
    }
}
