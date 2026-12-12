package com.rooot.cli;

import java.io.PrintStream;
import java.util.function.Consumer;
import tools.jackson.databind.JsonNode;

/** CLI 只理解网络事件，不再依赖 Core 进程内部的 Agent 类。 */
final class StdoutPrinter implements Consumer<JsonNode> {
    private final PrintStream out;
    private final PrintStream error;
    private boolean inline;
    private String tokenRun = "";

    StdoutPrinter(PrintStream out, PrintStream error) {
        this.out = out;
        this.error = error;
    }

    @Override
    public void accept(JsonNode event) {
        switch (text(event, "type")) {
            case "run.started" -> {
                newlineIfNeeded();
                out.println("[run] " + text(event, "run_id"));
            }
            case "step.started" -> {
                newlineIfNeeded();
                out.println("[step " + text(event, "step") + "] planning...");
            }
            case "llm.token" -> {
                String current = text(event, "run_id");
                if (!tokenRun.isEmpty() && !tokenRun.equals(current)) {
                    newlineIfNeeded();
                    out.print("[run " + current + "] ");
                }
                tokenRun = current;
                out.print(text(event, "token"));
                out.flush();
                inline = true;
            }
            case "tool.call_started" -> {
                newlineIfNeeded();
                out.println("[tool] " + text(event, "tool_name") + " " + text(event, "params"));
            }
            case "tool.call_finished" -> {
                newlineIfNeeded();
                out.println("[tool] " + text(event, "tool_name") + " done (" + text(event, "elapsed_ms") + " ms)");
            }
            case "tool.call_failed" -> {
                newlineIfNeeded();
                error.println("[tool] " + text(event, "tool_name") + " failed: " + text(event, "error_message"));
            }
            case "context.usage" -> {
                newlineIfNeeded();
                JsonNode known = event.get("known");
                if (known != null && known.asBoolean()) {
                    out.println("[上下文] 最近请求 " + text(event, "input_tokens_total") + "/"
                            + text(event, "window_tokens") + " token，"
                            + String.format(java.util.Locale.ROOT, "%.1f%%", event.get("percentage").asDouble())
                            + "（窗口来源：" + text(event, "window_source") + "）");
                } else out.println("[上下文] 最近请求用量未知（窗口来源：" + text(event, "window_source") + "）");
            }
            case "context.compacted" -> {
                newlineIfNeeded();
                out.println("[上下文] " + ("manual".equals(text(event, "mode")) ? "手动" : "自动")
                        + "压缩完成，水位待下次请求统计");
            }
            case "context.compaction_failed" -> {
                newlineIfNeeded();
                error.println("[上下文] 压缩失败，保留原历史；后续请求仍可能超出窗口");
            }
            case "run.finished" -> {
                newlineIfNeeded();
                String status = text(event, "status");
                out.println("[run] " + status + " (" + text(event, "steps") + " steps)");
                if (!"success".equals(status)) {
                    String reason = text(event, "reason");
                    error.println("error: " + reason + explanation(reason));
                }
            }
            default -> { /* 不需要展示的事件仍会写入 JSONL。 */ }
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
