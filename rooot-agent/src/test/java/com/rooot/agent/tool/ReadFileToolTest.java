package com.rooot.agent.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rooot.common.protocol.JsonCodec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReadFileToolTest {
    @TempDir
    Path container;

    @Test
    void readsRelativeFileAndRejectsOutsideAndAbsolutePaths() throws Exception {
        Path root = Files.createDirectory(container.resolve("work"));
        Files.writeString(root.resolve("sample.txt"), "你好 Rooot", StandardCharsets.UTF_8);
        ReadFileTool tool = new ReadFileTool(root);
        ToolResult allowed = tool.execute(args("sample.txt"));
        assertFalse(allowed.error());
        assertEquals("你好 Rooot", allowed.content());
        assertTrue(tool.execute(args("../outside.txt")).error());
        assertTrue(tool.execute(args(root.resolve("sample.txt").toString())).error());
        assertTrue(tool.execute(JsonCodec.readTree("{}" )).error());
    }

    @Test
    void truncatesLargeFilesWithoutReadingTheWholeFile() throws Exception {
        Path root = Files.createDirectory(container.resolve("work"));
        Files.writeString(root.resolve("large.txt"), "a".repeat(ReadFileTool.MAX_BYTES + 100), StandardCharsets.UTF_8);
        ToolResult result = new ReadFileTool(root).execute(args("large.txt"));
        assertFalse(result.error());
        assertTrue(result.content().endsWith("\n[truncated]"));
        assertEquals(ReadFileTool.MAX_BYTES + "\n[truncated]".length(), result.content().length());
    }

    @Test
    void rejectsSymbolicLinkPointingOutsideWorkingDirectory() throws Exception {
        Path root = Files.createDirectory(container.resolve("work"));
        Path outside = Files.writeString(container.resolve("outside.txt"), "outside", StandardCharsets.UTF_8);
        try {
            Files.createSymbolicLink(root.resolve("link.txt"), outside);
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            Assumptions.abort("当前系统不允许创建符号链接");
        }
        ToolResult result = new ReadFileTool(root).execute(args("link.txt"));
        assertTrue(result.error());
        assertFalse(result.content().contains("outside"));
    }

    private tools.jackson.databind.JsonNode args(String path) {
        return JsonCodec.readTree(JsonCodec.write(Map.of("path", path)));
    }
}
