package com.rooot.cli;

import static org.junit.jupiter.api.Assertions.*;

import com.rooot.common.config.RoootConfig;
import com.rooot.common.protocol.JsonCodec;
import com.rooot.common.trace.TraceRecord;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TraceCommandTest {
    @TempDir Path temp;

    @Test
    void filtersRawAndSummaryAndReportsInvalidLines() throws Exception {
        Path file = temp.resolve("trace.jsonl");
        String first = record("CORE", "event", "event", "run-a", Map.of("type", "run.started"));
        String second = record("CORE→LLM", "llm", "api_call", "run-b", Map.of("message_count", 2, "tool_count", 8));
        Files.writeString(file, first + "\n" + second + "\n{broken", StandardCharsets.UTF_8);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        int result = TraceCommand.run(new String[]{"trace", "run-b", "--layer", "llm", "--raw"}, config(file),
                print(output), print(errors));
        assertEquals(0, result);
        assertEquals(second, output.toString(StandardCharsets.UTF_8).strip());
        assertTrue(errors.toString(StandardCharsets.UTF_8).contains("跳过无效"));
        output.reset();
        assertEquals(0, TraceCommand.run(new String[]{"trace", "--direction", "CORE→LLM"}, config(file),
                print(output), print(errors)));
        assertTrue(output.toString(StandardCharsets.UTF_8).contains("messages=2 tools=8"));
        assertEquals(1, TraceCommand.run(new String[]{"trace", "--layer", "wrong"}, config(file),
                print(output), print(errors)));
        assertEquals(1, TraceCommand.run(new String[]{"trace"}, config(temp.resolve("missing")),
                print(output), print(errors)));
    }

    @Test
    void followsNewCompleteLinesWithoutLosingPartialUtf8() throws Exception {
        Path file = Files.createFile(temp.resolve("follow.jsonl"));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        Thread follower = Thread.ofVirtual().start(() -> TraceCommand.run(new String[]{"trace", "--raw", "--follow"},
                config(file), print(output), print(errors)));
        String line = record("CORE", "event", "event", "run-1", Map.of("type", "中文事件"));
        byte[] bytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
        int split = line.substring(0, line.indexOf("中文")).getBytes(StandardCharsets.UTF_8).length + 1;
        // 故意分两次追加，验证 --follow 不会把未结束的一行当成损坏记录。
        Files.write(file, java.util.Arrays.copyOfRange(bytes, 0, split), StandardOpenOption.APPEND);
        Thread.sleep(150);
        Files.write(file, java.util.Arrays.copyOfRange(bytes, split, bytes.length), StandardOpenOption.APPEND);
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (!output.toString(StandardCharsets.UTF_8).contains("中文事件") && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        follower.interrupt();
        follower.join(3000);
        assertFalse(follower.isAlive());
        assertEquals(line, output.toString(StandardCharsets.UTF_8).strip());
        assertEquals("", errors.toString(StandardCharsets.UTF_8));
    }

    private RoootConfig config(Path file) {
        return new RoootConfig("127.0.0.1", 7437, RoootConfig.LogLevel.INFO, temp.resolve("log"),
                RoootConfig.LogFormat.TEXT, true, file, true);
    }
    private static PrintStream print(ByteArrayOutputStream output) {
        return new PrintStream(output, true, StandardCharsets.UTF_8);
    }
    private static String record(String direction, String layer, String kind, String run, Object data) {
        return JsonCodec.write(TraceRecord.of(direction, layer, kind, run, null, null, data));
    }
}
