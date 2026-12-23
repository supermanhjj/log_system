package com.nari.ruilog.common.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class ClientIpTest {

    @Test
    void prefersGatewayInjectedRealIpOverForwardedFor() {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("172.16.0.10");
        req.addHeader("X-Real-IP", "203.0.113.9");
        req.addHeader("X-Forwarded-For", "1.2.3.4, 172.16.0.10");
        assertThat(ClientIp.resolve(req)).isEqualTo("203.0.113.9");
    }

    @Test
    void fallsBackToRemoteAddressWithoutRealIp() {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("172.16.0.10");
        req.addHeader("X-Forwarded-For", "1.2.3.4");
        assertThat(ClientIp.resolve(req)).isEqualTo("172.16.0.10");
    }

    @Test
    void handlesCommaSeparatedRealIp() {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("172.16.0.10");
        req.addHeader("X-Real-IP", "203.0.113.9, 10.0.0.1");
        assertThat(ClientIp.resolve(req)).isEqualTo("203.0.113.9");
    }
}