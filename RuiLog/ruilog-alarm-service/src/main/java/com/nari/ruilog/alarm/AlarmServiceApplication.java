package com.nari.ruilog.alarm;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/** 告警中心服务启动类（规则模板 / 租户规则 / 实时告警事件）。 */
@EnableScheduling
@SpringBootApplication(scanBasePackages = "com.nari.ruilog")
public class AlarmServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(AlarmServiceApplication.class, args);
    }
}
