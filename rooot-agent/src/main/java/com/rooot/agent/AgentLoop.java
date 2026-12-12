package com.rooot.agent;

import com.rooot.agent.event.AgentEvent;
import com.rooot.agent.event.EventBus;
import com.rooot.agent.context.ContextCompactor;
import com.rooot.agent.context.ContextHistory;
import com.rooot.agent.context.ContextMemory;
import com.rooot.agent.context.ContextWindowResolver.Window;
import com.rooot.agent.llm.LanguageModel;
import com.rooot.agent.session.SessionStore;
import com.rooot.agent.tool.ToolInvoker;
import com.rooot.agent.tool.ToolRegistry;
import com.rooot.agent.tool.ToolResult;
import com.rooot.agent.tool.ToolAuthorization;
import java.io.IOException;
import java.nio.file.Path;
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
    private final Path userHome;
    private final Path workspace;
    private final Window window;
    private final int autoCompactPercent;

    public AgentLoop(LanguageModel model, String modelName, ToolRegistry registry,
                     EventBus bus, String runId, int maxSteps) {
        this(model, modelName, registry, bus, runId, maxSteps, ToolAuthorization.ALLOW_ALL);
    }

    public AgentLoop(LanguageModel model, String modelName, ToolRegistry registry,
                     EventBus bus, String runId, int maxSteps, ToolAuthorization authorization) {
        this(model, modelName, registry, bus, runId, maxSteps, authorization, null, null,
                new Window(200_000, "fallback_estimate"), 90);
    }

    public AgentLoop(LanguageModel model, String modelName, ToolRegistry registry, EventBus bus, String runId,
                     int maxSteps, ToolAuthorization authorization, Path userHome, Path workspace,
                     Window window, int autoCompactPercent) {
        this.model = model;
        this.modelName = modelName;
        this.registry = registry;
        this.bus = bus;
        this.runId = runId;
        this.maxSteps = maxSteps;
        this.authorization = authorization;
        this.userHome = userHome;
        this.workspace = workspace;
        this.window = window;
        this.autoCompactPercent = autoCompactPercent;
    }

    public Outcome run(String goal) throws IOException {
        return run(goal, null);
    }

    /** 每轮先恢复有效历史，再保存本轮输入；系统提示每次按当前笔记重新构造。 */
    public Outcome run(String goal, SessionStore store) throws IOException {
        return run(goal, store, null);
    }

    /** Skill 或角色可替换默认身份，历史仍然记录用户原始输入。 */
    public Outcome run(String goal, SessionStore store, String systemPromptOverride) throws IOException {
        return run(goal, store, systemPromptOverride, false);
    }

    public Outcome run(String goal, SessionStore store, String systemPromptOverride, boolean isolated) throws IOException {
        List<Message> history = new ArrayList<>();
        List<Message> previous = store == null ? List.of() : ContextHistory.prepare(store.load());
        String prompt = systemPromptOverride == null ? SYSTEM_PROMPT : systemPromptOverride;
        String system = isolated ? prompt : ContextMemory.appendTo(prompt, userHome, workspace, store);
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
            LanguageModel.Usage usage = response.usage() == null ? LanguageModel.Usage.empty() : response.usage();
            bus.publish(AgentEvent.of("llm.usage", runId, Map.of(
                    "input_tokens", usage.inputTokens(), "output_tokens", usage.outputTokens(),
                    "cache_read_input_tokens", usage.cacheReadInputTokens(),
                    "cache_creation_input_tokens", usage.cacheCreationInputTokens(), "available", usage.available())));
            Double percent = publishContextUsage(usage);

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
                return new Outcome("success", "", step, assistant.getText());
            }
            if (!reason.contains("tool_use")) {
                // 例如 max_tokens 表示回答被截断，不能错误地宣布任务成功。
                return new Outcome("failed", "llm_incomplete", step);
            }
            // 只在 tool_use/result 已完整配对、且还有下一步时压缩，避免破坏模型协议。
            if (store != null && step < maxSteps && autoCompactPercent > 0
                    && percent != null && percent >= autoCompactPercent) {
                try {
                    String summary = new ContextCompactor().summarize(model, history, "");
                    Path summaryFile = store.saveSummary(summary);
                    // 原始新消息已经逐条写入 thread；这里只替换本轮内存，不改变持久化历史。
                    history.clear();
                    history.add(new SystemMessage(system));
                    history.addAll(ContextCompactor.resumeMessages(summary));
                    bus.publish(AgentEvent.of("context.compacted", runId,
                            Map.of("mode", "auto", "summary_file", summaryFile.getFileName().toString())));
                } catch (Exception e) {
                    if (e instanceof InterruptedException || Thread.currentThread().isInterrupted()) {
                        Thread.currentThread().interrupt();
                        return new Outcome("failed", "cancelled", step);
                    }
                    // 不把第三方异常原文写进事件，防止包含用户数据或认证信息。
                    bus.publish(AgentEvent.of("context.compaction_failed", runId,
                            Map.of("mode", "auto", "reason", "summary_or_save_failed")));
                }
            }
        }
        return new Outcome("failed", "exceeded_max_steps", maxSteps);
    }

    private Double publishContextUsage(LanguageModel.Usage usage) {
        Map<String, Object> fields = new java.util.LinkedHashMap<>();
        fields.put("window_tokens", window.tokens());
        fields.put("window_source", window.source());
        boolean known = usage.available() && usage.inputTokens() >= 0 && usage.cacheReadInputTokens() >= 0
                && usage.cacheCreationInputTokens() >= 0;
        fields.put("known", known);
        Double percentage = null;
        if (known) {
            long total;
            try {
                total = Math.addExact(Math.addExact((long) usage.inputTokens(), usage.cacheReadInputTokens()),
                        usage.cacheCreationInputTokens());
            } catch (ArithmeticException e) {
                total = Long.MAX_VALUE;
            }
            percentage = total * 100.0 / window.tokens();
            fields.put("input_tokens_total", total);
            fields.put("percentage", percentage);
        }
        bus.publish(AgentEvent.of("context.usage", runId, fields));
        return percentage;
    }

    public record Outcome(String status, String reason, int steps, String text) {
        public Outcome(String status, String reason, int steps) {
            this(status, reason, steps, "");
        }
    }
}
