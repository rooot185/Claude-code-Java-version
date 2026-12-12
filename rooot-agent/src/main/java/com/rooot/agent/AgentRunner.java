package com.rooot.agent;

import com.rooot.agent.event.AgentEvent;
import com.rooot.agent.event.EventBus;
import com.rooot.agent.event.EventWriter;
import com.rooot.agent.context.ContextWindowResolver.Window;
import com.rooot.agent.llm.LanguageModel;
import com.rooot.agent.session.SessionStore;
import com.rooot.agent.tool.NoteSaveTool;
import com.rooot.agent.tool.ReadFileTool;
import com.rooot.agent.tool.WriteFileTool;
import com.rooot.agent.tool.ListDirTool;
import com.rooot.agent.tool.BashTool;
import com.rooot.agent.tool.TaskTools;
import com.rooot.agent.tool.ToolRegistry;
import com.rooot.agent.tool.ToolAuthorization;
import com.rooot.agent.task.TaskManager;
import com.rooot.agent.skill.SkillLoader;
import com.rooot.agent.skill.SkillLoader.Skill;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.nio.file.Files;
import java.time.Clock;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.Set;
import com.rooot.agent.tool.AgentTool;
import java.util.UUID;
import java.util.function.Consumer;

/** 组装一次运行所需的依赖，并负责 run.started / run.finished 和事件文件的生命周期。 */
public final class AgentRunner {
    private static final DateTimeFormatter RUN_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
            .withZone(ZoneOffset.UTC);
    private final LanguageModel model;
    private final String modelName;
    private final int maxSteps;
    private final Path workingDirectory;
    private final Consumer<AgentEvent> listener;
    private final PrintStream error;
    private final Object publicationLock;
    private final ToolAuthorization authorization;
    private final Path userHome;
    private final Window window;
    private final int autoCompactPercent;
    private List<AgentTool> extraTools = List.of();
    private String rolePrompt;
    private Set<String> roleTools;
    private String parentRunId;
    private String rootRunId;

    public AgentRunner(LanguageModel model, String modelName, int maxSteps, Path workingDirectory,
                       Consumer<AgentEvent> listener, PrintStream error) {
        this(model, modelName, maxSteps, workingDirectory, listener, error, new Object());
    }

    /**
     * publicationLock 与 Core 的回放/订阅共享：事件先落盘再广播，
     * 回放读文件并注册实时订阅的过程中不能插入一条新事件。
     */
    public AgentRunner(LanguageModel model, String modelName, int maxSteps, Path workingDirectory,
                       Consumer<AgentEvent> listener, PrintStream error, Object publicationLock) {
        this(model, modelName, maxSteps, workingDirectory, listener, error, publicationLock, ToolAuthorization.ALLOW_ALL);
    }

    public AgentRunner(LanguageModel model, String modelName, int maxSteps, Path workingDirectory,
                       Consumer<AgentEvent> listener, PrintStream error, Object publicationLock,
                       ToolAuthorization authorization) {
        this(model, modelName, maxSteps, workingDirectory, listener, error, publicationLock, authorization,
                null, new Window(200_000, "fallback_estimate"), 90);
    }

    public AgentRunner(LanguageModel model, String modelName, int maxSteps, Path workingDirectory,
                       Consumer<AgentEvent> listener, PrintStream error, Object publicationLock,
                       ToolAuthorization authorization, Path userHome, Window window, int autoCompactPercent) {
        this.model = model;
        this.modelName = modelName;
        this.maxSteps = maxSteps;
        this.workingDirectory = workingDirectory;
        this.listener = listener;
        this.error = error;
        this.publicationLock = java.util.Objects.requireNonNull(publicationLock);
        this.authorization = java.util.Objects.requireNonNull(authorization);
        this.userHome = userHome;
        this.window = java.util.Objects.requireNonNull(window);
        this.autoCompactPercent = autoCompactPercent;
    }

    public Result run(String goal) throws IOException {
        return run(goal, newRunId());
    }

    /** Core 需要先返回运行 ID，因此允许调用方预先生成并传入。 */
    public Result run(String goal, String runId) throws IOException {
        return run(goal, runId, null, null);
    }

    /** 会话模式沿用每次 run 的事件目录，但复用同一份 thread 和 notes。 */
    public Result run(String goal, String runId, SessionStore store, String sessionId) throws IOException {
        if (goal == null || goal.isBlank()) {
            throw new IllegalArgumentException("goal 不能为空");
        }
        if (!isValidRunId(runId)) {
            throw new IllegalArgumentException("runId 格式无效");
        }
        Path realRoot = workingDirectory.toRealPath();
        Path runs = realRoot.resolve("runs");
        Files.createDirectories(runs);
        if (!runs.toRealPath().startsWith(realRoot)) {
            throw new IOException("运行记录目录超出工作目录");
        }
        Path runDirectory = runs.resolve(runId);
        Files.createDirectories(runDirectory);
        if (!runDirectory.toRealPath().startsWith(realRoot)) {
            throw new IOException("运行记录目录超出工作目录");
        }
        Path eventsPath = runDirectory.resolve("events.jsonl");
        ToolRegistry registry = new ToolRegistry();
        registry.register(new ReadFileTool(workingDirectory));
        registry.register(new WriteFileTool(workingDirectory));
        registry.register(new ListDirTool(workingDirectory));
        registry.register(new BashTool(workingDirectory));
        TaskTools.register(registry, new TaskManager(runDirectory));
        if (store != null) registry.register(new NoteSaveTool(store));
        for (AgentTool tool : extraTools) registry.register(tool);
        if (roleTools != null) registry.retainAllowed(roleTools);
        Skill skill = null;
        String skillArguments = "";
        if (goal.startsWith("/")) {
            String[] parts = goal.substring(1).split("\\s+", 2);
            skill = new SkillLoader(realRoot, userHome).resolve(parts[0]);
            if (skill != null) {
                skillArguments = parts.length > 1 ? parts[1] : "";
                if (!skill.allowedTools().isEmpty()) registry.retainAllowed(skill.allowedTools());
            }
        }
        EventBus bus = new EventBus();
        try (EventWriter writer = new EventWriter(eventsPath, error)) {
            bus.subscribe(event -> {
                synchronized (publicationLock) {
                    // 顺序不能交换：回放只能看到已经写完的一整行。
                    AgentEvent published = event;
                    if (sessionId != null || parentRunId != null) {
                        Map<String, Object> fields = new LinkedHashMap<>(event.fields());
                        if (sessionId != null) fields.put("session_id", sessionId);
                        if (parentRunId != null) fields.put("parent_run_id", parentRunId);
                        if (rootRunId != null) fields.put("root_run_id", rootRunId);
                        published = new AgentEvent(event.type(), event.runId(), event.timestamp(), fields);
                    }
                    writer.accept(published);
                    listener.accept(published);
                }
            });
            bus.publish(AgentEvent.of("run.started", runId, Map.of("goal", goal)));
            if (skill != null) {
                bus.publish(AgentEvent.of("skill.invoked", runId,
                        Map.of("skill_name", skill.name(), "arguments", skillArguments)));
            }
            AgentLoop.Outcome outcome;
            try {
                outcome = new AgentLoop(model, modelName, registry, bus, runId, maxSteps, authorization,
                        userHome, realRoot, window, autoCompactPercent)
                        .run(goal, store, skill == null ? rolePrompt : skill.render(skillArguments), rolePrompt != null);
            } catch (RuntimeException e) {
                // 不把底层异常内容直接写到事件文件，避免意外记录认证信息。
                outcome = new AgentLoop.Outcome("failed", "internal_error", 0);
            }
            Map<String, Object> finished = new LinkedHashMap<>();
            finished.put("status", outcome.status());
            finished.put("steps", outcome.steps());
            if (!outcome.reason().isEmpty()) {
                finished.put("reason", outcome.reason());
            }
            bus.publish(AgentEvent.of("run.finished", runId, finished));
            return new Result(runId, outcome.status(), outcome.reason(), outcome.steps(), eventsPath, outcome.text());
        }
    }

    public static String newRunId() {
        return RUN_TIME.format(Clock.systemUTC().instant()) + "-"
                + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    public static boolean isValidRunId(String runId) {
        return runId != null && runId.matches("[0-9]{8}-[0-9]{6}-[0-9a-f]{8}");
    }

    /** 由 Core 在每次运行前注入外部及子 Agent 工具。 */
    public AgentRunner withTools(List<AgentTool> tools) {
        this.extraTools = List.copyOf(tools);
        return this;
    }

    /** 子 Agent 从全新上下文开始，只注册角色允许的工具。 */
    public AgentRunner withRole(String prompt, Set<String> tools) {
        this.rolePrompt = prompt;
        this.roleTools = Set.copyOf(tools);
        return this;
    }

    public AgentRunner withParent(String parentRunId) {
        this.parentRunId = parentRunId;
        return this;
    }

    public AgentRunner withRoot(String rootRunId) {
        this.rootRunId = rootRunId;
        return this;
    }

    public record Result(String runId, String status, String reason, int steps, Path eventsPath, String text) {
    }
}
