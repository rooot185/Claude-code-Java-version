package com.rooot.agent.config;

import java.nio.file.Path;
/**
 * 一次 Agent 运行需要的配置。
 *
 * <p>密钥和模型参数放在同一个对象中便于传递，但不能使用 record 自动生成的
 * toString：默认实现会把每个字段都打印出来，包括密钥。</p>
 */
public final class AgentConfig {
    private final String apiKey;
    private final String model;
    private final String baseUrl;
    private final int maxSteps;
    private final Long contextWindow;
    private final int autoCompactPercent;
    private final String modelsUrl;
    private final Path userHome;

    public AgentConfig(String apiKey, String model, String baseUrl, int maxSteps) {
        this(apiKey, model, baseUrl, maxSteps, null, 90, null, null);
    }

    public AgentConfig(String apiKey, String model, String baseUrl, int maxSteps, Long contextWindow,
                       int autoCompactPercent, String modelsUrl, Path userHome) {
        this.apiKey = apiKey;
        this.model = model;
        this.baseUrl = baseUrl;
        this.maxSteps = maxSteps;
        this.contextWindow = contextWindow;
        this.autoCompactPercent = autoCompactPercent;
        this.modelsUrl = modelsUrl;
        this.userHome = userHome;
    }

    public String apiKey() {
        return apiKey;
    }

    public String model() {
        return model;
    }

    public String baseUrl() {
        return baseUrl;
    }

    public int maxSteps() {
        return maxSteps;
    }

    public Long contextWindow() { return contextWindow; }
    public int autoCompactPercent() { return autoCompactPercent; }
    public String modelsUrl() { return modelsUrl; }
    public Path userHome() { return userHome; }

    /** 即使调试时打印配置对象，也不输出身份凭据。 */
    @Override
    public String toString() {
        return "AgentConfig[apiKey=<redacted>, model=" + model
                + ", baseUrl=" + baseUrl + ", maxSteps=" + maxSteps + "]";
    }
}
