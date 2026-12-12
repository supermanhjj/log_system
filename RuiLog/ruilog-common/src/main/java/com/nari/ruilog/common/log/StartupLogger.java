package com.nari.ruilog.common.log;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * 进程生命周期埋点：每个服务启动留一条 {@code app.startup}。
 *
 * <p>对应 Python 版 {@code log_setup.setup_logging} 里的 "服务启动：<service>"。
 * 现场发版/重启后，先按这条日志对时间线，再看后续业务事件，避免把启动期的
 * 框架噪声当成业务日志。
 */
@Component
public class StartupLogger implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger("ruilog.boot");

    @Value("${spring.application.name:ruilog-service}")
    private String serviceName;

    @Override
    public void run(ApplicationArguments args) {
        MDC.put("event", "app.startup");
        MDC.put("service_name", serviceName);
        try {
            log.info("服务启动：{}", serviceName);
        } finally {
            MDC.remove("event");
            MDC.remove("service_name");
        }
    }
}
