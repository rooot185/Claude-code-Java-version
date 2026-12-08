package com.rooot.agent.tool;

import static org.junit.jupiter.api.Assertions.*;

import com.rooot.common.protocol.JsonCodec;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

class FileToolsTest {
    @TempDir Path temp;

    @Test
    void writesAndOverwritesUnderWorkspaceAndListsWithLimits() throws Exception {
        Path root = Files.createDirectory(temp.resolve("work"));
        WriteFileTool write = new WriteFileTool(root);
        ListDirTool list = new ListDirTool(root);
        assertFalse(write.execute(args(Map.of("path", "nested/报告.txt", "content", "第一版"))).error());
        assertFalse(write.execute(args(Map.of("path", "nested/报告.txt", "content", "第二版"))).error());
        assertEquals("第二版", Files.readString(root.resolve("nested/报告.txt")));
        assertTrue(list.execute(args(Map.of("path", ".", "max_depth", 2))).content().contains("报告.txt"));
        assertFalse(list.execute(args(Map.of("path", ".", "max_depth", 1))).content().contains("报告.txt"));
        assertTrue(write.execute(args(Map.of("path", "../outside.txt", "content", "no"))).error());
        assertTrue(write.execute(args(Map.of("path", temp.resolve("absolute.txt").toString(), "content", "no"))).error());
        assertTrue(list.execute(args(Map.of("path", "../"))).error());
        assertTrue(write.execute(args(Map.of("path", "large", "content", "a".repeat(1024 * 1024 + 1)))).error());
        for (int i = 0; i < 205; i++) Files.createFile(root.resolve("file-" + i));
        assertTrue(list.execute(args(Map.of())).content().contains("truncated"));
    }

    @Test
    void doesNotFollowLinksOutsideWorkspace() throws Exception {
        Path root = Files.createDirectory(temp.resolve("work"));
        Path outside = Files.createDirectory(temp.resolve("outside"));
        try {
            Files.createSymbolicLink(root.resolve("link"), outside);
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            Assumptions.abort("当前系统不允许创建符号链接");
        }
        assertTrue(new WriteFileTool(root).execute(args(Map.of("path", "link/x.txt", "content", "no"))).error());
        assertFalse(Files.exists(outside.resolve("x.txt")));
        assertTrue(new ListDirTool(root).execute(args(Map.of("path", "link"))).error());
        assertTrue(new ListDirTool(root).execute(args(Map.of())).content().contains("outside workspace"));
    }

    private static JsonNode args(Map<String, Object> values) { return JsonCodec.readTree(JsonCodec.write(values)); }
}
