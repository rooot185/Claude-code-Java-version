package com.rooot.agent.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rooot.common.config.ConfigException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AgentConfigLoaderTest {
    @Test
    void permissionTimeoutDefaultsToSixtyAndRejectsInvalidValues(@org.junit.jupiter.api.io.TempDir java.nio.file.Path home) {
        assertEquals(60, AgentConfigLoader.permissionTimeoutSeconds(home, java.util.Map.of()));
        assertEquals(7, AgentConfigLoader.permissionTimeoutSeconds(home, java.util.Map.of("ROOOT_PERMISSION_TIMEOUT_SECONDS", "7")));
        org.junit.jupiter.api.Assertions.assertThrows(com.rooot.common.config.ConfigException.class,
                () -> AgentConfigLoader.permissionTimeoutSeconds(home, java.util.Map.of("ROOOT_PERMISSION_TIMEOUT_SECONDS", "0")));
    }
    @TempDir
    Path home;

    @Test
    void missingKeyIsReportedWithoutNeedingRealUserConfiguration() {
        ConfigException error = assertThrows(ConfigException.class, () -> AgentConfigLoader.load(home, Map.of()));
        assertTrue(error.getMessage().contains("llm.api-key"));
    }

    @Test
    void fileSuppliesKeyAndEnvironmentOverridesNonSecretSettings() throws Exception {
        Path directory = Files.createDirectories(home.resolve(".rooot"));
        Files.writeString(directory.resolve("config.properties"),
                "llm.api-key=test-only-key\nllm.model=file-model\nagent.max-steps=4\n", StandardCharsets.UTF_8);
        AgentConfig config = AgentConfigLoader.load(home,
                Map.of("ROOOT_LLM_MODEL", "selected-model", "ROOOT_AGENT_MAX_STEPS", "7"));
        assertEquals("test-only-key", config.apiKey());
        assertEquals("selected-model", config.model());
        assertEquals(7, config.maxSteps());
        assertEquals(AgentConfigLoader.DEFAULT_BASE_URL, config.baseUrl());
        assertFalse(config.toString().contains("test-only-key"));
    }

    @Test
    void invalidStepsAndBaseUrlHaveClearErrors() throws Exception {
        Path directory = Files.createDirectories(home.resolve(".rooot"));
        Files.writeString(directory.resolve("config.properties"), "llm.api-key=test-only-key\n", StandardCharsets.UTF_8);
        assertTrue(assertThrows(ConfigException.class, () -> AgentConfigLoader.load(home,
                Map.of("ROOOT_AGENT_MAX_STEPS", "0"))).getMessage().contains("max-steps"));
        assertTrue(assertThrows(ConfigException.class, () -> AgentConfigLoader.load(home,
                Map.of("ROOOT_LLM_BASE_URL", "file:///tmp"))).getMessage().contains("base-url"));
    }

    @Test
    void utf8BomFromWindowsEditorDoesNotBecomePartOfTheKeyName() throws Exception {
        Path directory = Files.createDirectories(home.resolve(".rooot"));
        Files.writeString(directory.resolve("config.properties"), "\uFEFFllm.api-key=test-only-key\n",
                StandardCharsets.UTF_8);
        assertEquals("test-only-key", AgentConfigLoader.load(home, Map.of()).apiKey());
    }
}
