package com.rooot.agent.config;

import com.rooot.common.config.ConfigException;
import java.io.IOException;
import java.io.BufferedReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;

/**
 * 只在执行 run 命令时读取模型配置，因此 ping 和 --version 不需要模型密钥。
 * 非密钥项沿用 S0 的优先级：默认值 → 用户属性文件 → 环境变量。
 */
public final class AgentConfigLoader {
    public static final String DEFAULT_MODEL = "deepseek-v4-pro";
    public static final String DEFAULT_BASE_URL = "https://api.deepseek.com/anthropic";
    public static final int DEFAULT_MAX_STEPS = 20;

    private AgentConfigLoader() {
    }

    /** 子 Agent 的前台等待时间独立配置，未配置时沿用教程的 120 秒。 */
    public static int subagentTimeoutSeconds(Path userHome, Map<String, String> environment) {
        Path path = userHome.resolve(".rooot/config.properties");
        Properties values = new Properties();
        if (Files.exists(path)) {
            try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                reader.mark(1);
                if (reader.read() != '\uFEFF') reader.reset();
                values.load(reader);
            } catch (IOException | IllegalArgumentException e) {
                throw new ConfigException("无法读取用户配置文件: " + path, e);
            }
        }
        String text = environment.getOrDefault("ROOOT_SUBAGENT_TIMEOUT_SECONDS",
                values.getProperty("subagent.timeout-seconds", "120"));
        try {
            int seconds = Integer.parseInt(text.trim());
            if (seconds <= 0) throw new NumberFormatException("not positive");
            return seconds;
        } catch (NumberFormatException | NullPointerException e) {
            throw new ConfigException("subagent.timeout-seconds 必须是正整数", e);
        }
    }

    public static AgentConfig load() {
        return load(Path.of(System.getProperty("user.home")), System.getenv());
    }

    /** 审批配置独立读取：Core 启动时不应强迫用户先配置模型密钥。 */
    public static int permissionTimeoutSeconds(Path userHome, Map<String, String> environment) {
        Path path = userHome.resolve(".rooot").resolve("config.properties");
        Properties values = new Properties();
        if (Files.exists(path)) {
            try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                reader.mark(1);
                if (reader.read() != '\uFEFF') reader.reset();
                values.load(reader);
            } catch (IOException | IllegalArgumentException e) {
                throw new ConfigException("无法读取用户配置文件: " + path, e);
            }
        }
        String text = environment.getOrDefault("ROOOT_PERMISSION_TIMEOUT_SECONDS",
                values.getProperty("permission.timeout-seconds", "60"));
        try {
            int seconds = Integer.parseInt(text.trim());
            if (seconds <= 0) throw new NumberFormatException("not positive");
            return seconds;
        } catch (NumberFormatException | NullPointerException e) {
            throw new ConfigException("permission.timeout-seconds 必须是正整数", e);
        }
    }

    /** 传入目录和环境便于测试，不需要读取或修改真实用户的配置。 */
    public static AgentConfig load(Path userHome, Map<String, String> environment) {
        Path path = userHome.resolve(".rooot").resolve("config.properties");
        Properties values = new Properties();
        if (Files.exists(path)) {
            try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                // 某些 Windows 编辑器会在 UTF-8 文件开头写入 BOM；它不属于属性名。
                reader.mark(1);
                if (reader.read() != '\uFEFF') {
                    reader.reset();
                }
                values.load(reader);
            } catch (IOException | IllegalArgumentException e) {
                throw new ConfigException("无法读取用户配置文件: " + path, e);
            }
        }

        // 用户选择将密钥放在个人配置文件中；错误提示只说缺少什么，不回显值。
        String apiKey = values.getProperty("llm.api-key");
        if (apiKey == null || apiKey.isBlank()) {
            throw new ConfigException("缺少 llm.api-key，请在用户目录的 .rooot/config.properties 中配置");
        }
        String model = environment.getOrDefault("ROOOT_LLM_MODEL",
                values.getProperty("llm.model", DEFAULT_MODEL));
        String baseUrl = environment.getOrDefault("ROOOT_LLM_BASE_URL",
                values.getProperty("llm.base-url", DEFAULT_BASE_URL));
        String steps = environment.getOrDefault("ROOOT_AGENT_MAX_STEPS",
                values.getProperty("agent.max-steps", Integer.toString(DEFAULT_MAX_STEPS)));
        if (model == null || model.isBlank()) {
            throw new ConfigException("llm.model 不能为空");
        }
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new ConfigException("llm.base-url 必须是有效的 HTTP 或 HTTPS 地址");
        }
        try {
            URI uri = URI.create(baseUrl.trim());
            if ((!"https".equalsIgnoreCase(uri.getScheme()) && !"http".equalsIgnoreCase(uri.getScheme()))
                    || uri.getHost() == null || uri.getUserInfo() != null
                    || uri.getQuery() != null || uri.getFragment() != null) {
                throw new IllegalArgumentException("invalid base URL");
            }
        } catch (IllegalArgumentException e) {
            throw new ConfigException("llm.base-url 必须是有效的 HTTP 或 HTTPS 地址", e);
        }
        int maxSteps;
        try {
            maxSteps = Integer.parseInt(steps.trim());
            if (maxSteps <= 0) {
                throw new NumberFormatException("not positive");
            }
        } catch (NumberFormatException | NullPointerException e) {
            throw new ConfigException("agent.max-steps 必须是正整数", e);
        }
        String windowText = environment.getOrDefault("ROOOT_CONTEXT_WINDOW_TOKENS",
                values.getProperty("context.window-tokens", ""));
        Long window = null;
        if (windowText != null && !windowText.isBlank()) {
            try {
                window = Long.parseLong(windowText.trim());
                if (window <= 0) throw new NumberFormatException("not positive");
            } catch (NumberFormatException e) {
                throw new ConfigException("context.window-tokens 必须是正整数", e);
            }
        }
        String thresholdText = environment.getOrDefault("ROOOT_CONTEXT_AUTO_COMPACT_PERCENT",
                values.getProperty("context.auto-compact-percent", "90"));
        int threshold;
        try {
            threshold = Integer.parseInt(thresholdText.trim());
            if (threshold < 0 || threshold > 100) throw new NumberFormatException("out of range");
        } catch (NumberFormatException | NullPointerException e) {
            throw new ConfigException("context.auto-compact-percent 必须是 0 到 100 的整数", e);
        }
        String modelsUrl = environment.getOrDefault("ROOOT_LLM_MODELS_URL", values.getProperty("llm.models-url"));
        if (modelsUrl != null && modelsUrl.isBlank()) modelsUrl = null;
        // 地址的同源校验由实际发送请求的 resolver 再做一次，避免绕开配置加载器时泄露凭据。
        return new AgentConfig(apiKey.trim(), model.trim(), baseUrl.trim(), maxSteps, window, threshold,
                modelsUrl == null ? null : modelsUrl.trim(), userHome.toAbsolutePath().normalize());
    }
}
