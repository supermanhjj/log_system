package com.nari.ruilog.dashboard;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** 运行总览与仪表盘服务启动类。 */
@SpringBootApplication(scanBasePackages = "com.nari.ruilog")
public class DashboardServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(DashboardServiceApplication.class, args);
    }
}
