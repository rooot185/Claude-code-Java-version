package com.rooot.common.trace;

import static org.junit.jupiter.api.Assertions.*;

import com.rooot.common.protocol.JsonCodec;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

class TraceWriterTest {
    @TempDir Path temp;

    @Test
    void concurrentRecordsAreWholeAndCloseDrainsTheQueue() throws Exception {
        Path file = temp.resolve("traces/daemon.jsonl");
        try (TraceWriter writer = new TraceWriter(file, true, System.err);
             var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>();
            for (int producer = 0; producer < 4; producer++) {
                int id = producer;
                futures.add(workers.submit(() -> {
                    for (int i = 0; i < 30; i++) {
                        writer.emit(TraceRecord.of("CORE", "event", "event", "run-1", null, null,
                                Map.of("producer", id, "index", i)));
                    }
                }));
            }
            for (Future<?> future : futures) future.get();
        }
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        assertEquals(120, lines.size());
        int[] next = {0, 0, 0, 0};
        for (String line : lines) {
            JsonNode record = JsonCodec.readTree(line);
            assertEquals("run-1", record.get("run_id").stringValue());
            int producer = record.get("data").get("producer").intValue();
            assertEquals(next[producer]++, record.get("data").get("index").intValue());
        }
    }

    @Test
    void disabledTraceDoesNotCreateAFileAndIoFailureDoesNotHangClose() throws Exception {
        Path disabled = temp.resolve("disabled/out.jsonl");
        try (TraceWriter writer = new TraceWriter(disabled, false, System.err)) {
            writer.emit(TraceRecord.of("CORE", "event", "event", null, null, null, Map.of()));
        }
        assertFalse(Files.exists(disabled));

        Path directoryInsteadOfFile = Files.createDirectory(temp.resolve("directory"));
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        TraceWriter failing = new TraceWriter(directoryInsteadOfFile, true,
                new PrintStream(errors, true, StandardCharsets.UTF_8));
        failing.emit(TraceRecord.of("CORE", "event", "event", null, null, null, Map.of()));
        assertTimeoutPreemptively(Duration.ofSeconds(5), failing::close);
        assertTrue(errors.toString(StandardCharsets.UTF_8).contains("trace 写入失败"));
    }
}
