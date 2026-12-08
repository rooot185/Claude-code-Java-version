package com.rooot.core.agent;

import com.rooot.agent.AgentRunner;
import com.rooot.agent.config.AgentConfig;
import com.rooot.agent.config.AgentConfigLoader;
import com.rooot.agent.event.AgentEvent;
import com.rooot.agent.llm.LanguageModel;
import com.rooot.agent.llm.SpringAiLanguageModel;
import com.rooot.agent.llm.TracingLanguageModel;
import com.rooot.common.trace.TraceSink;
import com.rooot.common.config.ConfigException;
import com.rooot.core.events.EventHub;
import com.rooot.core.rpc.InvalidParamsException;
import com.rooot.core.rpc.RpcException;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;
import tools.jackson.databind.JsonNode;

/** 接收一次运行请求，维护“同一时间只运行一个 Agent”的状态。 */
public final class AgentService implements AutoCloseable {
    private final EventHub hub;
    private final Supplier<AgentConfig> configuration;
    private final Function<AgentConfig, LanguageModel> models;
    private final TraceSink trace;
    private final boolean traceEnabled;
    private final boolean includePayload;
    private final AtomicReference<String> activeRun = new AtomicReference<>();
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();

    public AgentService(EventHub hub) {
        this(hub, AgentConfigLoader::load, SpringAiLanguageModel::new, TraceSink.NONE, false, false);
    }

    public AgentService(EventHub hub, TraceSink trace, boolean traceEnabled, boolean includePayload) {
        this(hub, AgentConfigLoader::load, SpringAiLanguageModel::new, trace, traceEnabled, includePayload);
    }

    /** 注入模型和配置便于隔离测试；生产环境不在客户端传递密钥。 */
    public AgentService(EventHub hub, Supplier<AgentConfig> configuration,
                        Function<AgentConfig, LanguageModel> models) {
        this(hub, configuration, models, TraceSink.NONE, false, false);
    }

    public AgentService(EventHub hub, Supplier<AgentConfig> configuration,
                        Function<AgentConfig, LanguageModel> models, TraceSink trace,
                        boolean traceEnabled, boolean includePayload) {
        this.hub = hub;
        this.configuration = configuration;
        this.models = models;
        this.trace = trace;
        this.traceEnabled = traceEnabled;
        this.includePayload = includePayload;
    }

    public Map<String, Object> start(JsonNode params) {
        if (params == null || !params.isObject()) {
            throw new InvalidParamsException("需要运行参数");
        }
        String goal = EventHub.requiredText(params, "goal");
        Path workspace = EventHub.checkedWorkspace(EventHub.requiredText(params, "workspace"));
        String runId = AgentRunner.newRunId();
        if (!activeRun.compareAndSet(null, runId)) {
            throw new RpcException(-32001, "已有任务正在运行");
        }
        try {
            // 每次 run 读取用户文件；System.getenv() 是 Core 进程启动时继承的环境。
            AgentConfig config = configuration.get();
            workers.submit(() -> execute(goal, workspace, runId, config));
            return Map.of("run_id", runId);
        } catch (ConfigException e) {
            activeRun.compareAndSet(runId, null);
            throw new RpcException(-32002, e.getMessage());
        } catch (RejectedExecutionException e) {
            activeRun.compareAndSet(runId, null);
            throw new RpcException(-32003, "Core 正在关闭");
        } catch (RuntimeException e) {
            activeRun.compareAndSet(runId, null);
            throw e;
        }
    }

    private void execute(String goal, Path workspace, String runId, AgentConfig config) {
        AtomicBoolean finished = new AtomicBoolean();
        try (LanguageModel actual = models.apply(config)) {
            LanguageModel model = traceEnabled ? new TracingLanguageModel(actual, trace, runId, includePayload) : actual;
            AgentRunner runner = new AgentRunner(model, config.model(), config.maxSteps(), workspace, event -> {
                if (event.type().equals("run.finished")) {
                    finished.set(true);
                    // 完成事件发出后，新任务可以启动；CAS 防止旧任务清理新的运行状态。
                    activeRun.compareAndSet(runId, null);
                }
                hub.publish(event);
            }, System.err, hub.publicationLock());
            runner.run(goal, runId);
        } catch (Exception e) {
            // 不把第三方异常写入日志或事件，异常文本可能含 API Key。
            activeRun.compareAndSet(runId, null);
            if (!finished.get()) {
                synchronized (hub.publicationLock()) {
                    hub.publish(AgentEvent.of("run.finished", runId,
                            Map.of("status", "failed", "reason", "internal_error", "steps", 0)));
                }
            }
        } finally {
            activeRun.compareAndSet(runId, null);
        }
    }

    @Override
    public void close() {
        workers.shutdownNow();
        try {
            workers.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
