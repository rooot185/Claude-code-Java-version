package com.rooot.agent;

import com.rooot.agent.event.AgentEvent;
import com.rooot.agent.event.EventBus;
import com.rooot.agent.event.EventWriter;
import com.rooot.agent.llm.LanguageModel;
import com.rooot.agent.tool.ReadFileTool;
import com.rooot.agent.tool.ToolRegistry;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Clock;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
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

    public AgentRunner(LanguageModel model, String modelName, int maxSteps, Path workingDirectory,
                       Consumer<AgentEvent> listener, PrintStream error) {
        this.model = model;
        this.modelName = modelName;
        this.maxSteps = maxSteps;
        this.workingDirectory = workingDirectory;
        this.listener = listener;
        this.error = error;
    }

    public Result run(String goal) throws IOException {
        if (goal == null || goal.isBlank()) {
            throw new IllegalArgumentException("goal 不能为空");
        }
        String runId = RUN_TIME.format(Clock.systemUTC().instant()) + "-"
                + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        Path eventsPath = workingDirectory.resolve("runs").resolve(runId).resolve("events.jsonl");
        ToolRegistry registry = new ToolRegistry();
        registry.register(new ReadFileTool(workingDirectory));
        EventBus bus = new EventBus();
        bus.subscribe(listener);

        try (EventWriter writer = new EventWriter(eventsPath, error)) {
            bus.subscribe(writer);
            bus.publish(AgentEvent.of("run.started", runId, Map.of("goal", goal)));
            AgentLoop.Outcome outcome;
            try {
                outcome = new AgentLoop(model, modelName, registry, bus, runId, maxSteps).run(goal);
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
            return new Result(runId, outcome.status(), outcome.reason(), outcome.steps(), eventsPath);
        }
    }

    public record Result(String runId, String status, String reason, int steps, Path eventsPath) {
    }
}
