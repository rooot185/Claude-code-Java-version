package com.rooot.common.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConfigLoaderTest {
    @TempDir
    Path userHome;

    // 功能：没有配置文件和环境变量时使用共同的默认地址与端口。
    // 设计：临时目录代替真实用户目录，避免测试读取或修改用户的个人配置。
    @Test
    void defaultsApplyWhenNoOverridesExist() {
        RoootConfig config = ConfigLoader.load(userHome, Map.of());
        assertEquals("127.0.0.1", config.host());
        assertEquals(7437, config.port());
        assertEquals(RoootConfig.LogLevel.INFO, config.logLevel());
        assertEquals(userHome.resolve(".rooot/logs/core.log"), config.logFile());
        assertEquals(RoootConfig.LogFormat.TEXT, config.logFormat());
        assertTrue(config.traceEnabled());
        assertTrue(config.traceIncludeLlmPayload());
        assertEquals(userHome.resolve(".rooot/traces/daemon.jsonl"), config.traceFile());
    }

    // 功能：属性文件覆盖默认值，环境变量继续覆盖属性文件。
    // 设计：同一个文件分别配合空环境和覆盖环境，直接比较各层的最终结果。
    @Test
    void environmentOverridesFileWhichOverridesDefaults() throws IOException {
        Path directory = Files.createDirectories(userHome.resolve(".rooot"));
        Files.writeString(directory.resolve("config.properties"),
                "host=localhost\nport=8123\nlog.level=ERROR\n"
                        + "log.file=~/.rooot/logs/from-file.log\nlog.format=json\n", StandardCharsets.UTF_8);

        RoootConfig fromFile = ConfigLoader.load(userHome, Map.of());
        assertEquals("localhost", fromFile.host());
        assertEquals(8123, fromFile.port());
        assertEquals(RoootConfig.LogLevel.ERROR, fromFile.logLevel());
        assertEquals(userHome.resolve(".rooot/logs/from-file.log"), fromFile.logFile());
        assertEquals(RoootConfig.LogFormat.JSON, fromFile.logFormat());

        RoootConfig fromEnvironment = ConfigLoader.load(userHome,
                Map.of("ROOOT_HOST", "127.0.0.2", "ROOOT_PORT", "9123",
                        "ROOOT_LOG_LEVEL", "debug", "ROOOT_LOG_FILE", "~/custom.log",
                        "ROOOT_LOG_FORMAT", "text"));
        assertEquals("127.0.0.2", fromEnvironment.host());
        assertEquals(9123, fromEnvironment.port());
        assertEquals(RoootConfig.LogLevel.DEBUG, fromEnvironment.logLevel());
        assertEquals(userHome.resolve("custom.log"), fromEnvironment.logFile());
        assertEquals(RoootConfig.LogFormat.TEXT, fromEnvironment.logFormat());
    }

    // 功能：非数字或超出端口范围的输入都给出清晰的配置错误。
    // 设计：分别覆盖解析失败和合法整数但不在端口范围内的情况。
    @Test
    void invalidPortsAreRejected() {
        for (String port : new String[]{"abc", "0", "65536"}) {
            ConfigException error = assertThrows(ConfigException.class,
                    () -> ConfigLoader.load(userHome, Map.of("ROOOT_PORT", port)));
            assertTrue(error.getMessage().contains("port"));
        }
    }

    // 功能：不支持的级别、格式和空日志路径都给出明确配置错误。
    // 设计：每次只传入一个错误值，检查错误消息指向对应的配置项。
    @Test
    void invalidLoggingValuesAreRejected() {
        ConfigException level = assertThrows(ConfigException.class,
                () -> ConfigLoader.load(userHome, Map.of("ROOOT_LOG_LEVEL", "invalid")));
        assertTrue(level.getMessage().contains("log.level"));
        ConfigException format = assertThrows(ConfigException.class,
                () -> ConfigLoader.load(userHome, Map.of("ROOOT_LOG_FORMAT", "xml")));
        assertTrue(format.getMessage().contains("log.format"));
        ConfigException file = assertThrows(ConfigException.class,
                () -> ConfigLoader.load(userHome, Map.of("ROOOT_LOG_FILE", "  ")));
        assertTrue(file.getMessage().contains("log.file"));
    }

    @Test
    void traceConfigurationFollowsExistingOverrideOrder() throws IOException {
        Path directory = Files.createDirectories(userHome.resolve(".rooot"));
        Files.writeString(directory.resolve("config.properties"),
                "\uFEFFtrace.enabled=false\ntrace.file=~/from-file.jsonl\ntrace.include-llm-payload=false\n");
        RoootConfig file = ConfigLoader.load(userHome, Map.of());
        assertEquals(false, file.traceEnabled());
        assertEquals(false, file.traceIncludeLlmPayload());
        assertEquals(userHome.resolve("from-file.jsonl"), file.traceFile());

        RoootConfig env = ConfigLoader.load(userHome, Map.of("ROOOT_TRACE_ENABLED", "true",
                "ROOOT_TRACE_FILE", "~/from-env.jsonl", "ROOOT_TRACE_INCLUDE_LLM_PAYLOAD", "true"));
        assertTrue(env.traceEnabled());
        assertTrue(env.traceIncludeLlmPayload());
        assertEquals(userHome.resolve("from-env.jsonl"), env.traceFile());
        assertTrue(assertThrows(ConfigException.class,
                () -> ConfigLoader.load(userHome, Map.of("ROOOT_TRACE_ENABLED", "maybe")))
                .getMessage().contains("trace.enabled"));
        assertTrue(assertThrows(ConfigException.class,
                () -> ConfigLoader.load(userHome, Map.of("ROOOT_TRACE_FILE", " ")))
                .getMessage().contains("trace.file"));
        assertTrue(assertThrows(ConfigException.class,
                () -> ConfigLoader.load(userHome, Map.of("ROOOT_TRACE_INCLUDE_LLM_PAYLOAD", "maybe")))
                .getMessage().contains("trace.include-llm-payload"));
    }
}
