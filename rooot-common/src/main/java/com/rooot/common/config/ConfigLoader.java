package com.rooot.common.config;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/**
 * 按默认值 → 用户属性文件 → 环境变量的顺序得到最终配置。
 * 这个类不依赖 Spring，因此 Core 和普通 Java CLI 读到的是同一套规则。
 */
public final class ConfigLoader {
    public static final String ENV_HOST = "ROOOT_HOST";
    public static final String ENV_PORT = "ROOOT_PORT";
    public static final String ENV_LOG_LEVEL = "ROOOT_LOG_LEVEL";
    public static final String ENV_LOG_FILE = "ROOOT_LOG_FILE";
    public static final String ENV_LOG_FORMAT = "ROOOT_LOG_FORMAT";

    private ConfigLoader() {
    }

    /** 使用当前操作系统用户目录和当前进程环境加载配置。 */
    public static RoootConfig load() {
        return load(Path.of(System.getProperty("user.home")), System.getenv());
    }

    /**
     * 将外部输入作为参数传进来，便于测试覆盖顺序时不修改真实用户目录和系统环境。
     * 配置文件不存在是正常情况；存在但无法读取则需要明确报错。
     */
    public static RoootConfig load(Path userHome, Map<String, String> environment) {
        Path configFile = userHome.resolve(".rooot").resolve("config.properties");
        Properties properties = new Properties();
        if (Files.exists(configFile)) {
            try (Reader reader = Files.newBufferedReader(configFile, StandardCharsets.UTF_8)) {
                properties.load(reader);
            } catch (IOException | IllegalArgumentException e) {
                throw new ConfigException("无法读取配置文件: " + configFile, e);
            }
        }

        // 先从低优先级来源取值，再逐层覆盖，最后统一验证最终生效的值。
        String host = properties.getProperty("host", RoootConfig.DEFAULT_HOST);
        String portText = properties.getProperty("port", Integer.toString(RoootConfig.DEFAULT_PORT));
        String levelText = properties.getProperty("log.level", RoootConfig.DEFAULT_LOG_LEVEL.name());
        String fileText = properties.getProperty("log.file", RoootConfig.defaultLogFile(userHome).toString());
        String formatText = properties.getProperty("log.format", RoootConfig.DEFAULT_LOG_FORMAT.name());
        if (environment.containsKey(ENV_HOST)) {
            host = environment.get(ENV_HOST);
        }
        if (environment.containsKey(ENV_PORT)) {
            portText = environment.get(ENV_PORT);
        }
        if (environment.containsKey(ENV_LOG_LEVEL)) {
            levelText = environment.get(ENV_LOG_LEVEL);
        }
        if (environment.containsKey(ENV_LOG_FILE)) {
            fileText = environment.get(ENV_LOG_FILE);
        }
        if (environment.containsKey(ENV_LOG_FORMAT)) {
            formatText = environment.get(ENV_LOG_FORMAT);
        }

        if (host == null || host.isBlank()) {
            throw new ConfigException("host 不能为空");
        }

        int port;
        try {
            port = Integer.parseInt(portText.trim());
        } catch (NumberFormatException | NullPointerException e) {
            throw new ConfigException("port 必须是 1 到 65535 之间的整数", e);
        }
        if (port < 1 || port > 65535) {
            throw new ConfigException("port 必须是 1 到 65535 之间的整数");
        }
        return new RoootConfig(host.trim(), port, parseLogLevel(levelText),
                resolveLogFile(userHome, fileText), parseLogFormat(formatText));
    }

    /** 把用户输入统一成枚举；兼容常见的 WARNING 写法。 */
    private static RoootConfig.LogLevel parseLogLevel(String value) {
        try {
            String name = value.trim().toUpperCase(Locale.ROOT);
            if ("WARNING".equals(name)) {
                name = "WARN";
            }
            return RoootConfig.LogLevel.valueOf(name);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new ConfigException("log.level 必须是 TRACE、DEBUG、INFO、WARN、ERROR 或 OFF", e);
        }
    }

    /** 只允许约定的两种格式，避免拼错后悄悄退回默认格式。 */
    private static RoootConfig.LogFormat parseLogFormat(String value) {
        try {
            return RoootConfig.LogFormat.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new ConfigException("log.format 必须是 text 或 json", e);
        }
    }

    /** Java 不会自动展开 ~，因此显式把它解析到当前用户目录。 */
    private static Path resolveLogFile(Path userHome, String value) {
        if (value == null || value.isBlank()) {
            throw new ConfigException("log.file 不能为空");
        }
        String path = value.trim();
        try {
            if (path.equals("~")) {
                return userHome;
            }
            if (path.startsWith("~/") || path.startsWith("~\\")) {
                return userHome.resolve(path.substring(2));
            }
            return Path.of(path);
        } catch (InvalidPathException e) {
            throw new ConfigException("log.file 不是有效路径", e);
        }
    }
}
