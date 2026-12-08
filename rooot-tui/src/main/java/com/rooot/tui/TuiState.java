package com.rooot.tui;

import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;

/** 存放界面状态；网络线程只更新数据，绘制始终由终端线程完成。 */
final class TuiState {
    private static final int MAX_LINES = 5000;
    private final List<String> lines = new ArrayList<>();
    private final StringBuilder tokens = new StringBuilder();
    private String status = "正在连接 Core…";
    private int scrollOffset;

    synchronized void status(String value) {
        status = value;
    }

    synchronized void event(JsonNode event) {
        String type = text(event, "type");
        if (type.equals("llm.token")) {
            tokens.append(text(event, "token"));
            if (tokens.length() > 1024 * 1024) {
                flushTokens();
            }
            return;
        }
        flushTokens();
        String line = switch (type) {
            case "run.started" -> "▶ run " + text(event, "run_id") + "  " + text(event, "goal");
            case "step.started" -> "  step " + text(event, "step") + " planning…";
            case "step.finished" -> "  step " + text(event, "step") + " done";
            case "tool.call_started" -> "  tool " + text(event, "tool_name") + " " + text(event, "params");
            case "tool.call_finished" -> "  tool " + text(event, "tool_name") + " ✓ " + text(event, "elapsed_ms") + "ms";
            case "tool.call_failed" -> "  tool " + text(event, "tool_name") + " ✗ " + text(event, "error_message");
            case "run.finished" -> "■ run " + text(event, "status") + "  " + text(event, "steps") + " steps";
            case "llm.usage" -> "  usage in=" + text(event, "input_tokens") + " out=" + text(event, "output_tokens");
            case "log.line" -> text(event, "level") + " " + text(event, "message");
            default -> "";
        };
        if (!line.isEmpty()) {
            add(line);
        }
    }

    synchronized void scroll(int delta) {
        scrollOffset = Math.max(0, Math.min(lines.size(), scrollOffset + delta));
    }

    synchronized View view(int height) {
        List<String> all = new ArrayList<>(lines);
        if (!tokens.isEmpty()) {
            all.addAll(List.of(tokens.toString().split("\\R", -1)));
        }
        int end = Math.max(0, all.size() - scrollOffset);
        int start = Math.max(0, end - Math.max(0, height));
        return new View(status, List.copyOf(all.subList(start, end)));
    }

    private void flushTokens() {
        if (!tokens.isEmpty()) {
            for (String line : tokens.toString().split("\\R", -1)) {
                add(line);
            }
            tokens.setLength(0);
        }
    }

    private void add(String line) {
        lines.add(line);
        if (lines.size() > MAX_LINES) {
            lines.removeFirst();
        }
    }

    private static String text(JsonNode event, String field) {
        JsonNode value = event.get(field);
        if (value == null || value.isNull()) {
            return "";
        }
        return value.isString() ? value.stringValue() : value.toString();
    }

    record View(String status, List<String> lines) { }
}
