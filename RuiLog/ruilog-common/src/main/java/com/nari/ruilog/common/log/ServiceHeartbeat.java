package com.nari.ruilog.common.log;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * 服务心跳：每 {@code ruilog.log.heartbeat-seconds}（默认 300 秒）留一条 INFO。
 *
 * <p>为什么要专门做这个：平台的数据源监测用「多久没有新日志」判断来源是否活着，
 * 而按需打日志的服务（检索、看板、认证）在没人用的时候一条日志都没有，
 * 看起来和挂掉一模一样，于是 15 分钟后就误报「日志静默」。
 * 心跳把「服务活着」变成一条周期性事实，静默告警才真正代表采集链路或进程出了问题。
 *
 * <p>只打一条单行 JSON（{@code event=app.heartbeat}），量很小：8 个服务 × 每 5 分钟。
 * 注意不要往日志里塞 {@code status} 字段：日志索引里 {@code status} 是 HTTP 状态码（integer），
 * 写成 "running" 这类字符串会被 ES 以 mapping 冲突整条拒收。
 */
@Component
public class ServiceHeartbeat implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger("ruilog.heartbeat");

    private final long startedAt = System.currentTimeMillis();

    @Value("${spring.application.name:ruilog-service}")
    private String serviceName;

    /** 心跳间隔，秒；配置为 0 或负数表示关闭。 */
    @Value("${ruilog.log.heartbeat-seconds:300}")
    private long intervalSeconds;

    @Override
    public void run(ApplicationArguments args) {
        if (intervalSeconds <= 0) {
            return;
        }
        Thread thread = new Thread(this::loop, "ruilog-heartbeat");
        thread.setDaemon(true);
        thread.start();
    }

    private void loop() {
        while (true) {
            try {
                Thread.sleep(intervalSeconds * 1000L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
            long uptimeMin = (System.currentTimeMillis() - startedAt) / 60000L;
            long heapMb = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024 * 1024);
            MDC.put("event", "app.heartbeat");
            MDC.put("service_name", serviceName);
            MDC.put("alive", "true");
            try {
                log.info("服务心跳：{} 运行正常（已运行 {} 分钟，堆内存 {}MB）",
                        serviceName, uptimeMin, heapMb);
            } finally {
                MDC.remove("event");
                MDC.remove("service_name");
                MDC.remove("alive");
            }
        }
    }
}
