package com.rooot.agent.config;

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

    public AgentConfig(String apiKey, String model, String baseUrl, int maxSteps) {
        this.apiKey = apiKey;
        this.model = model;
        this.baseUrl = baseUrl;
        this.maxSteps = maxSteps;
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

    /** 即使调试时打印配置对象，也不输出身份凭据。 */
    @Override
    public String toString() {
        return "AgentConfig[apiKey=<redacted>, model=" + model
                + ", baseUrl=" + baseUrl + ", maxSteps=" + maxSteps + "]";
    }
}
