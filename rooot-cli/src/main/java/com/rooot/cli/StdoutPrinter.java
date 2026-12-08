package com.rooot.cli;

import java.io.PrintStream;
import java.util.function.Consumer;
import tools.jackson.databind.JsonNode;

/** CLI 只理解网络事件，不再依赖 Core 进程内部的 Agent 类。 */
final class StdoutPrinter implements Consumer<JsonNode> {
    private final PrintStream out;
    private final PrintStream error;
    private boolean inline;

    StdoutPrinter(PrintStream out, PrintStream error) {
        this.out = out;
        this.error = error;
    }

    @Override
    public void accept(JsonNode event) {
        switch (text(event, "type")) {
            case "run.started" -> out.println("[run] " + text(event, "run_id"));
            case "step.started" -> {
                newlineIfNeeded();
                out.println("[step " + text(event, "step") + "] planning...");
            }
            case "llm.token" -> {
                out.print(text(event, "token"));
                out.flush();
                inline = true;
            }
            case "tool.call_started" -> {
                newlineIfNeeded();
                out.println("[tool] " + text(event, "tool_name") + " " + text(event, "params"));
            }
            case "tool.call_finished" -> out.println("[tool] " + text(event, "tool_name")
                    + " done (" + text(event, "elapsed_ms") + " ms)");
            case "tool.call_failed" -> error.println("[tool] " + text(event, "tool_name")
                    + " failed: " + text(event, "error_message"));
            case "run.finished" -> {
                newlineIfNeeded();
                String status = text(event, "status");
                out.println("[run] " + status + " (" + text(event, "steps") + " steps)");
                if (!"success".equals(status)) {
                    String reason = text(event, "reason");
                    error.println("error: " + reason + explanation(reason));
                }
            }
            default -> { /* 用量等事件仍会写入 JSONL，由需要的客户端自行显示。 */ }
        }
    }

    static String text(JsonNode object, String name) {
        JsonNode value = object == null ? null : object.get(name);
        if (value == null || value.isNull()) {
            return "";
        }
        return value.isString() ? value.stringValue() : value.toString();
    }

    private String explanation(String reason) {
        return switch (reason) {
            case "llm_error" -> "（请检查模型配置、网络、API Key 和账户额度）";
            case "llm_incomplete" -> "（模型回复未正常结束）";
            case "exceeded_max_steps" -> "（已达到最大执行步数）";
            case "cancelled" -> "（运行已中断）";
            default -> "";
        };
    }

    private void newlineIfNeeded() {
        if (inline) {
            out.println();
            inline = false;
        }
    }
}
