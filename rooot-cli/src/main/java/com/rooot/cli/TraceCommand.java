package com.rooot.cli;

import com.rooot.common.config.RoootConfig;
import com.rooot.common.protocol.JsonCodec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/** 本地 trace 查看器：不连接 Core，也不需要模型密钥。 */
final class TraceCommand {
    private static final Set<String> LAYERS = Set.of("ipc", "event", "llm");
    private static final Set<String> DIRECTIONS = Set.of("CLIENT→CORE", "CORE→CLIENT", "CORE", "CORE→LLM", "LLM→CORE");

    private TraceCommand() { }

    static int run(String[] args, RoootConfig config, PrintStream out, PrintStream err) {
        String runId = null;
        String layer = null;
        String direction = null;
        boolean raw = false;
        boolean follow = false;
        for (int i = 1; i < args.length; i++) {
            switch (args[i]) {
                case "--raw" -> raw = true;
                case "--follow" -> follow = true;
                case "--layer" -> {
                    if (++i >= args.length || layer != null || !LAYERS.contains(args[i])) {
                        err.println("error: --layer 必须是 ipc、event 或 llm");
                        return 1;
                    }
                    layer = args[i];
                }
                case "--direction" -> {
                    if (++i >= args.length || direction != null || !DIRECTIONS.contains(args[i])) {
                        err.println("error: --direction 不是有效的 trace 方向");
                        return 1;
                    }
                    direction = args[i];
                }
                default -> {
                    if (args[i].startsWith("-") || runId != null || args[i].isBlank()) {
                        err.println("error: trace 参数无效");
                        return 1;
                    }
                    runId = args[i];
                }
            }
        }
        if (!Files.isRegularFile(config.traceFile())) {
            err.println("error: trace 文件不存在或不是普通文件: " + config.traceFile());
            return 1;
        }
        Filter filter = new Filter(runId, layer, direction, raw);
        try (RandomAccessFile file = new RandomAccessFile(config.traceFile().toFile(), "r")) {
            ByteArrayOutputStream pending = new ByteArrayOutputStream();
            byte[] bytes = new byte[8192];
            while (true) {
                int count = file.read(bytes);
                if (count < 0) {
                    if (!follow) {
                        // 最后一行即使缺少换行，也尝试解析；半条 JSON 会被提示并跳过。
                        if (pending.size() > 0) process(pending.toString(StandardCharsets.UTF_8), filter, out, err);
                        return 0;
                    }
                    Thread.sleep(100);
                    continue;
                }
                for (int i = 0; i < count; i++) {
                    if (bytes[i] == '\n') {
                        process(pending.toString(StandardCharsets.UTF_8), filter, out, err);
                        pending.reset();
                    } else {
                        pending.write(bytes[i]);
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 0;
        } catch (IOException e) {
            err.println("error: 无法读取 trace 文件");
            return 1;
        }
    }

    private static void process(String line, Filter filter, PrintStream out, PrintStream err) {
        if (line.isBlank()) return;
        JsonNode record;
        try {
            record = JsonCodec.readTree(line);
            if (record == null || !record.isObject() || text(record, "direction").isEmpty()
                    || text(record, "layer").isEmpty() || text(record, "kind").isEmpty()) {
                throw new IllegalArgumentException("invalid trace");
            }
        } catch (RuntimeException e) {
            err.println("warning: 已跳过无效的 trace 记录");
            return;
        }
        if (filter.runId() != null && !filter.runId().equals(text(record, "run_id"))) return;
        if (filter.layer() != null && !filter.layer().equals(text(record, "layer"))) return;
        if (filter.direction() != null && !filter.direction().equals(text(record, "direction"))) return;
        if (filter.raw()) {
            out.println(line);
            return;
        }
        String run = text(record, "run_id");
        JsonNode step = record.get("step");
        out.println(text(record, "ts") + "  " + text(record, "direction") + "  "
                + text(record, "layer") + "/" + text(record, "kind")
                + (run.isEmpty() ? "" : "  run=" + run)
                + (step == null || step.isNull() ? "" : "  step=" + step.asText())
                + "  " + summarize(record));
    }

    private static String summarize(JsonNode record) {
        JsonNode data = record.get("data");
        return switch (text(record, "kind")) {
            case "command" -> "method=" + text(data, "method");
            case "response" -> "response";
            case "error", "api_error" -> "error";
            case "push" -> "event=" + text(data, "event_type");
            case "event" -> "type=" + text(data, "type");
            case "api_call" -> "messages=" + number(data, "message_count") + " tools=" + number(data, "tool_count");
            case "api_response" -> "stop=" + text(data, "stop_reason") + " latency=" + number(data, "latency_ms")
                    + "ms output_tokens=" + number(data == null ? null : data.get("usage"), "output_tokens");
            default -> "";
        };
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || !value.isString() ? "" : value.stringValue();
    }

    private static String number(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || !value.isNumber() ? "?" : value.asText();
    }

    private record Filter(String runId, String layer, String direction, boolean raw) { }
}
