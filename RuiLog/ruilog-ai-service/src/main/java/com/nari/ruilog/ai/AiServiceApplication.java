package com.nari.ruilog.ai;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** AI 能力服务启动类（模型接入 / 语法规则库 / NL→PPL 生成）。 */
@SpringBootApplication(scanBasePackages = "com.nari.ruilog")
public class AiServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(AiServiceApplication.class, args);
    }
}
