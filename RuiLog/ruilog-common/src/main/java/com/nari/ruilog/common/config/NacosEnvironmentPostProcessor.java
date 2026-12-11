package com.nari.ruilog.common.config;

import java.util.Map;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * Nacos 配置注入：{@code CONFIG_SOURCE=nacos} 时，启动最早期把 Nacos 的键值作为最高优先级
 * PropertySource 放进 Environment，随后 {@code @Value}/${...}} 占位符都能取到。
 *
 * <p>优先级刻意高于 ConfigMap/环境变量：与 Python 版一致——Nacos 是配置中心，改配置不该被
 * 清单里遗留的旧值压住。Nacos 里没有的键，照旧回落到清单/默认值。
 *
 * <p>加载失败直接抛出，Pod 起不来；不带空配置继续跑，避免"起来了但连的是默认地址"的假成功。
 */
public class NacosEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    public static final String SOURCE_NAME = "nacosConfig";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        String source = environment.getProperty("CONFIG_SOURCE", "env").trim();
        if (!"nacos".equalsIgnoreCase(source)) {
            return;
        }
        // 这一步早于日志系统初始化，slf4j 的输出会被丢掉；关键信息用 stdout 打一份，
        // 现场 kubectl logs 一定看得到"从哪读、读到几项、耗时多少"。
        long startedAt = System.currentTimeMillis();
        Map<String, String> values = NacosConfigLoader.load();
        System.out.println("[nacos] config loaded keys=" + values.size()
                + " dataId=" + environment.getProperty("NACOS_DATA_ID", "ruilog-application")
                + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
        RuntimeConfig.putAll(values);
        // MapPropertySource 构造签名要求 Map<String,Object>，这里只做视图转换，不复制
        environment.getPropertySources().addFirst(
                new MapPropertySource(SOURCE_NAME, new java.util.LinkedHashMap<String, Object>(values)));
        if (environment.getProperty("SERVICE_NAME", "").isEmpty()) {
            // Spring 侧没有 SERVICE_NAME 也能跑，但 Nacos 按服务取 services.<svc>，缺了会取错段
            throw new IllegalStateException("Nacos 模式必须设置 SERVICE_NAME");
        }
    }

    @Override
    public int getOrder() {
        // 早于 application.yml 的占位符解析，晚于系统环境
        return Ordered.HIGHEST_PRECEDENCE + 10;
    }
}
