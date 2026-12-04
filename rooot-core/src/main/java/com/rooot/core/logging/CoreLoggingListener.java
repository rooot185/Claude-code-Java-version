package com.rooot.core.logging;

import com.rooot.common.config.RoootConfig;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.boot.context.logging.LoggingApplicationListener;
import org.springframework.context.ApplicationListener;
import org.springframework.core.Ordered;
import org.springframework.core.env.MapPropertySource;

/**
 * 把 Rooot 配置接入 Spring Boot 日志系统。
 * 日志在普通 Bean 创建之前初始化，因此不能等 @Bean 方法运行后再设置。
 */
public final class CoreLoggingListener implements ApplicationListener<ApplicationEnvironmentPreparedEvent>, Ordered {
    private final RoootConfig config;

    public CoreLoggingListener(RoootConfig config) {
        this.config = config;
    }

    /** 在环境准备事件中提前放入配置，供 Spring Boot 的日志监听器读取。 */
    @Override
    public void onApplicationEvent(ApplicationEnvironmentPreparedEvent event) {
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("logging.level.root", config.logLevel().name());
        settings.put("logging.file.name", config.logFile().toString());
        settings.put("logging.charset.file", "UTF-8");
        settings.put("logging.logback.rollingpolicy.max-file-size", "10MB");
        settings.put("logging.logback.rollingpolicy.max-history", "5");

        // 空字符串表示使用普通文本；JSON 模式使用 Spring Boot 内置 Logstash 格式。
        String structuredFormat = config.logFormat() == RoootConfig.LogFormat.JSON ? "logstash" : "";
        settings.put("logging.structured.format.console", structuredFormat);
        settings.put("logging.structured.format.file", structuredFormat);
        event.getEnvironment().getPropertySources().addFirst(new MapPropertySource("roootLogging", settings));
    }

    /** 比 Boot 自身的日志监听器早一步运行，确保启动日志也采用用户选择的格式。 */
    @Override
    public int getOrder() {
        return LoggingApplicationListener.DEFAULT_ORDER - 1;
    }
}
