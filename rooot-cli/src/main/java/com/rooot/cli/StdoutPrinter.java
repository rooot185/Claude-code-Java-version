package com.rooot.cli;

import com.rooot.agent.event.AgentEvent;
import java.io.PrintStream;
import java.util.Map;
import java.util.function.Consumer;

/** 终端只是事件的一个订阅者，AgentLoop 不需要知道如何排版。 */
final class StdoutPrinter implements Consumer<AgentEvent> {
    private final PrintStream out;
    private final PrintStream error;
    private boolean inline;

    StdoutPrinter(PrintStream out, PrintStream error) {
        this.out = out;
        this.error = error;
    }

    @Override
    public void accept(AgentEvent event) {
        Map<String, Object> fields = event.fields();
        switch (event.type()) {
            case "run.started" -> out.println("[run] " + event.runId());
            case "step.started" -> {
                newlineIfNeeded();
                out.println("[step " + fields.get("step") + "] planning...");
            }
            case "llm.token" -> {
                out.print(fields.get("token"));
                out.flush();
                inline = true;
            }
            case "tool.call_started" -> {
                newlineIfNeeded();
                out.println("[tool] " + fields.get("tool_name") + " " + fields.get("params"));
            }
            case "tool.call_finished" -> out.println("[tool] " + fields.get("tool_name")
                    + " done (" + fields.get("elapsed_ms") + " ms)");
            case "tool.call_failed" -> error.println("[tool] " + fields.get("tool_name")
                    + " failed: " + fields.get("error_message"));
            case "run.finished" -> {
                newlineIfNeeded();
                String status = String.valueOf(fields.get("status"));
                out.println("[run] " + status + " (" + fields.get("steps") + " steps)");
                if (!"success".equals(status)) {
                    String reason = String.valueOf(fields.getOrDefault("reason", "unknown"));
                    error.println("error: " + reason + explanation(reason));
                }
            }
            default -> {
                // 部分事件只写入 JSONL，避免在终端重复显示用量等信息。
            }
        }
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
