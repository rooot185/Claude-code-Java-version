package com.rooot.agent.subagent;

import com.rooot.agent.AgentRunner;
import com.rooot.agent.context.ContextWindowResolver.Window;
import com.rooot.agent.event.AgentEvent;
import com.rooot.agent.llm.LanguageModel;
import com.rooot.agent.tool.AgentTool;
import com.rooot.agent.tool.ToolAuthorization;
import com.rooot.agent.tool.ToolResult;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.function.Consumer;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;

/** 会话范围的后台任务表。每个子任务拥有独立模型、上下文和事件文件。 */
public final class SubagentManager implements AutoCloseable {
    // 一个实例只属于一个会话，因此其他会话即使知道 run_id 也不能查询这里的任务。
    private final Map<String, Future<AgentRunner.Result>> tasks = new ConcurrentHashMap<>();
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();

    public List<AgentTool> tools(String parentRunId, String sessionId, Path workspace, Path userHome,
                                 String modelName, int maxSteps, Window window, int compactPercent,
                                 Function<String, LanguageModel> models, ToolAuthorization authorization,
                                 Consumer<AgentEvent> listener, PrintStream error, Object publicationLock,
                                 Duration timeout) {
        return tools(parentRunId, sessionId, workspace, userHome, modelName, maxSteps, window, compactPercent,
                models, authorization, listener, error, publicationLock, timeout, 0, parentRunId);
    }

    private List<AgentTool> tools(String parentRunId, String sessionId, Path workspace, Path userHome,
                                  String modelName, int maxSteps, Window window, int compactPercent,
                                  Function<String, LanguageModel> models, ToolAuthorization authorization,
                                  Consumer<AgentEvent> listener, PrintStream error, Object publicationLock,
                                  Duration timeout, int depth, String rootRunId) {
        AgentTool spawn = new AgentTool() {
            @Override public String name() { return "spawn_agent"; }
            @Override public String description() { return "Run an isolated role-based sub-agent, optionally in the background."; }
            @Override public String inputSchema() {
                return """
                        {"type":"object","properties":{"description":{"type":"string"},"prompt":{"type":"string"},
                        "subagent_type":{"type":"string"},"run_in_background":{"type":"boolean"}},
                        "required":["description","prompt"]}
                        """;
            }
            @Override public Duration invocationTimeout(Duration ignored) { return timeout; }
            @Override public ToolResult execute(JsonNode arguments) throws Exception {
                if (depth >= 2) return ToolResult.failure("schema_error", "子 Agent 嵌套深度已达到上限");
                String role = arguments.path("subagent_type").asText("general");
                if (role.isBlank()) role = "general";
                AgentProfileLoader.Profile profile = new AgentProfileLoader().load(workspace, userHome, role);
                if (profile == null) return ToolResult.failure("schema_error", "未知子 Agent 角色: " + role);
                String prompt = arguments.path("prompt").asText();
                String childId = AgentRunner.newRunId();
                boolean background = arguments.path("run_in_background").asBoolean(false);
                String description = arguments.path("description").asText();
                FutureTask<AgentRunner.Result> task = new FutureTask<>(() -> {
                    publish(listener, "subagent.started", childId, parentRunId, rootRunId, sessionId, Map.of("description", description));
                    // 子任务可能比父任务活得更久，独立创建并关闭模型客户端，避免父任务结束时关闭它。
                    try (LanguageModel model = models.apply(childId)) {
                        AgentRunner runner = new AgentRunner(model, modelName, maxSteps, workspace, listener,
                                error, publicationLock, authorization, userHome, window, compactPercent)
                                .withRole(profile.prompt(), profile.allowedTools()).withParent(parentRunId).withRoot(rootRunId);
                        if (depth < 1) {
                            runner.withTools(tools(childId, sessionId, workspace, userHome, modelName, maxSteps,
                                    window, compactPercent, models, authorization, listener, error, publicationLock,
                                    timeout, depth + 1, rootRunId));
                        }
                        AgentRunner.Result result = runner.run(prompt, childId, null, sessionId);
                        publish(listener, "subagent.finished", childId, parentRunId, rootRunId, sessionId, Map.of("status", result.status()));
                        return result;
                    } catch (Exception e) {
                        publish(listener, "subagent.finished", childId, parentRunId, rootRunId, sessionId, Map.of("status", "failed"));
                        throw e;
                    }
                });
                if (background) {
                    // 先登记再提交，防止主 Agent 立即查询时任务尚未出现在表中。
                    tasks.put(childId, task);
                    workers.execute(task);
                    return ToolResult.success("Subagent started in background. run_id=" + childId);
                }
                // 前台任务运行在 ToolInvoker 的虚拟线程中，中断会传递给子任务。
                task.run();
                return toResult(task.get());
            }
        };
        AgentTool result = new AgentTool() {
            @Override public String name() { return "agent_result"; }
            @Override public String description() { return "Retrieve the status or result of a background sub-agent in this session."; }
            @Override public String inputSchema() { return "{\"type\":\"object\",\"properties\":{\"run_id\":{\"type\":\"string\"}},\"required\":[\"run_id\"]}"; }
            @Override public ToolResult execute(JsonNode arguments) throws Exception {
                Future<AgentRunner.Result> task = tasks.get(arguments.path("run_id").asText());
                if (task == null) return ToolResult.failure("schema_error", "未找到本会话中的后台任务");
                if (task.isCancelled()) return ToolResult.failure("runtime_error", "子任务已取消");
                // isDone 是非阻塞检查；只有已结束的任务才读取结果。
                if (!task.isDone()) return ToolResult.success("still running");
                return toResult(task.get());
            }
        };
        return List.of(spawn, result);
    }

    private static ToolResult toResult(AgentRunner.Result result) {
        if (!"success".equals(result.status())) return ToolResult.failure("runtime_error", "子任务失败: " + result.reason());
        return ToolResult.success(result.text() == null || result.text().isBlank() ? "子任务完成，无文本结果" : result.text());
    }

    private static void publish(Consumer<AgentEvent> listener, String type, String id, String parent, String root, String session,
                                Map<String, Object> extra) {
        Map<String, Object> fields = new LinkedHashMap<>(extra);
        fields.put("parent_run_id", parent);
        fields.put("root_run_id", root);
        if (session != null) fields.put("session_id", session);
        listener.accept(AgentEvent.of(type, id, fields));
    }

    @Override public void close() {
        tasks.values().forEach(task -> task.cancel(true));
        workers.shutdownNow();
    }
}
