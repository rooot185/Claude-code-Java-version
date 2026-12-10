package com.rooot.agent;

import com.rooot.agent.event.AgentEvent;
import com.rooot.agent.event.EventBus;
import com.rooot.agent.llm.LanguageModel;
import com.rooot.agent.session.SessionStore;
import com.rooot.agent.tool.ToolInvoker;
import com.rooot.agent.tool.ToolRegistry;
import com.rooot.agent.tool.ToolResult;
import com.rooot.agent.tool.ToolAuthorization;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;

/**
 * Agent 的核心循环：请求模型 → 把回复加入历史 → 执行工具 → 把结果加入历史。
 * 终端输出和事件文件不在这里处理，而是通过 EventBus 交给订阅者。
 */
public final class AgentLoop {
    private static final String SYSTEM_PROMPT = "You are Rooot, a helpful coding assistant. "
            + "Use available tools when needed to complete the user's goal. "
            + "For a multi-step goal, consider creating and updating tasks to plan and track progress. "
            + "Task dependencies are planning hints; use task_list to inspect the plan when useful. "
            + "When the goal is complete, respond with a final answer.";
    private final LanguageModel model;
    private final String modelName;
    private final ToolRegistry registry;
    private final EventBus bus;
    private final String runId;
    private final int maxSteps;
    private final ToolAuthorization authorization;

    public AgentLoop(LanguageModel model, String modelName, ToolRegistry registry,
                     EventBus bus, String runId, int maxSteps) {
        this(model, modelName, registry, bus, runId, maxSteps, ToolAuthorization.ALLOW_ALL);
    }

    public AgentLoop(LanguageModel model, String modelName, ToolRegistry registry,
                     EventBus bus, String runId, int maxSteps, ToolAuthorization authorization) {
        this.model = model;
        this.modelName = modelName;
        this.registry = registry;
        this.bus = bus;
        this.runId = runId;
        this.maxSteps = maxSteps;
        this.authorization = authorization;
    }

    public Outcome run(String goal) throws IOException {
        return run(goal, null);
    }

    /** 每轮先恢复有效历史，再保存本轮输入；系统提示每次按当前笔记重新构造。 */
    public Outcome run(String goal, SessionStore store) throws IOException {
        List<Message> history = new ArrayList<>();
        List<Message> previous = store == null ? List.of() : store.load();
        String notes = store == null ? "" : store.notes();
        String system = SYSTEM_PROMPT + (store == null ? "" :
                " Remember important durable facts by calling note_save.\n\nSession notes:\n" + notes);
        history.add(new SystemMessage(system));
        history.addAll(previous);
        UserMessage user = new UserMessage(goal);
        if (store != null) store.append(user);
        history.add(user);
        ToolInvoker invoker = new ToolInvoker(registry, bus, runId, Duration.ofSeconds(10), authorization);

        for (int step = 1; step <= maxSteps; step++) {
            bus.publish(AgentEvent.of("step.started", runId, Map.of("step", step)));
            bus.publish(AgentEvent.of("llm.model_selected", runId,
                    Map.of("model", modelName, "strategy", "static")));
            LanguageModel.Response response;
            try {
                response = model.chat(List.copyOf(history), registry.definitions(),
                        text -> bus.publish(AgentEvent.of("llm.token", runId, Map.of("token", text))), step);
            } catch (Exception e) {
                // 服务端错误可能包含请求内容或凭据，只记录稳定的失败原因。
                if (Thread.currentThread().isInterrupted() || e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                    return new Outcome("failed", "cancelled", step);
                }
                return new Outcome("failed", "llm_error", step);
            }
            LanguageModel.Usage usage = response.usage();
            bus.publish(AgentEvent.of("llm.usage", runId, Map.of(
                    "input_tokens", usage.inputTokens(), "output_tokens", usage.outputTokens(),
                    "cache_read_input_tokens", usage.cacheReadInputTokens(),
                    "cache_creation_input_tokens", usage.cacheCreationInputTokens())));

            AssistantMessage assistant = response.message();
            // Anthropic 格式要求先记录 assistant 的 tool_use，再紧跟对应的 tool_result。
            if (store != null) store.append(assistant);
            history.add(assistant);
            List<AssistantMessage.ToolCall> calls = assistant.getToolCalls();
            String reason = response.stopReason().toLowerCase(Locale.ROOT);
            if (!calls.isEmpty() && reason.contains("tool_use")) {
                List<ToolResponseMessage.ToolResponse> results = new ArrayList<>();
                for (AssistantMessage.ToolCall call : calls) {
                    try {
                        ToolResult result = invoker.invoke(call);
                        results.add(new ToolResponseMessage.ToolResponse(call.id(), call.name(), result.content()));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return new Outcome("failed", "cancelled", step);
                    }
                }
                // 同一轮的多个工具结果需要合并到一条工具结果消息中。
                ToolResponseMessage toolMessage = ToolResponseMessage.builder().responses(results).build();
                if (store != null) store.append(toolMessage);
                history.add(toolMessage);
            } else if (!calls.isEmpty() || reason.contains("tool_use")) {
                return new Outcome("failed", "invalid_tool_response", step);
            }

            bus.publish(AgentEvent.of("step.finished", runId, Map.of("step", step)));
            if (reason.contains("end_turn")) {
                return new Outcome("success", "", step);
            }
            if (!reason.contains("tool_use")) {
                // 例如 max_tokens 表示回答被截断，不能错误地宣布任务成功。
                return new Outcome("failed", "llm_incomplete", step);
            }
        }
        return new Outcome("failed", "exceeded_max_steps", maxSteps);
    }

    public record Outcome(String status, String reason, int steps) {
    }
}
