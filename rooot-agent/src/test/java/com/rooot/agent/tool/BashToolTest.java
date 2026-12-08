package com.rooot.agent.tool;

import static org.junit.jupiter.api.Assertions.*;

import com.rooot.common.protocol.JsonCodec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BashToolTest {
    @TempDir Path temp;

    @Test
    void findsInstalledShellAndHandlesOutputFailuresTimeoutAndTruncation() throws Exception {
        Path bash = BashTool.findBash(System.getenv(), System.getProperty("os.name"));
        assertNotNull(bash, "测试需要本机的 Git Bash 或 Unix Bash");
        BashTool tool = new BashTool(temp, bash);
        ToolResult output = tool.execute(args("printf 'out'; printf 'err' >&2", 2));
        assertFalse(output.error());
        assertTrue(output.content().contains("out"));
        assertTrue(output.content().contains("err"));
        ToolResult failed = tool.execute(args("printf fail; exit 7", 2));
        assertTrue(failed.error());
        assertTrue(failed.content().contains("exit 7"));
        ToolResult large = tool.execute(args("printf '%070000d' 0", 3));
        assertFalse(large.error());
        assertTrue(large.content().endsWith("[truncated]"));
        ToolResult timeout = tool.execute(args("sleep 4", 1));
        assertTrue(timeout.error());
        assertEquals("timeout", timeout.errorType());
        // 后台子进程若没有一起结束，会在超时后继续创建 marker 文件。
        ToolResult childTimeout = tool.execute(args("(sleep 3; printf survived > orphan.txt) & wait", 1));
        assertTrue(childTimeout.error());
        Thread.sleep(3000);
        assertFalse(Files.exists(temp.resolve("orphan.txt")), "超时后子进程仍在运行");
        assertTrue(tool.execute(args("echo bad", 0)).error());
    }

    @Test
    void missingGitBashIsAnExplicitErrorAndWindowsSystemBashIsNotSelected() throws Exception {
        Path fakeWindows = Files.createDirectory(temp.resolve("system32"));
        Files.createFile(fakeWindows.resolve("bash.exe"));
        assertNull(BashTool.findBash(Map.of("PATH", fakeWindows.toString()), "Windows 11"));
        ToolResult result = new BashTool(temp, null).execute(args("echo hi", 1));
        assertTrue(result.error());
        assertTrue(result.content().contains("Git Bash"));
    }

    @Test
    void interruptionAlsoStopsTheStartedProcessTree() throws Exception {
        Path bash = BashTool.findBash(System.getenv(), System.getProperty("os.name"));
        assertNotNull(bash);
        BashTool tool = new BashTool(temp, bash);
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var future = executor.submit(() -> tool.execute(args(
                    "(sleep 3; printf survived > cancelled.flag) & printf started > started.flag; wait", 20)));
            try {
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                while (!Files.exists(temp.resolve("started.flag")) && System.nanoTime() < deadline) Thread.sleep(50);
                assertTrue(Files.exists(temp.resolve("started.flag")), "测试命令没有启动");
                Thread.sleep(100);
            } finally {
                future.cancel(true);
                executor.shutdownNow();
            }
            assertTrue(executor.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS));
            Thread.sleep(3200);
            assertFalse(Files.exists(temp.resolve("cancelled.flag")), "取消后子进程仍在运行");
        }
    }

    private static tools.jackson.databind.JsonNode args(String command, int timeout) {
        return JsonCodec.readTree(JsonCodec.write(Map.of("command", command, "timeout", timeout)));
    }
}
