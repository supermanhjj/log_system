package com.nari.ruilog.agent;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** 采集端管控服务启动类（心跳 / 主机台账 / 指令队列 / 升级编排 / 接入包）。 */
@SpringBootApplication(scanBasePackages = "com.nari.ruilog")
public class AgentServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(AgentServiceApplication.class, args);
    }
}
