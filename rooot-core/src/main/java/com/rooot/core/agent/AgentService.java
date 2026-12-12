package com.rooot.core.agent;

import com.rooot.agent.AgentRunner;
import com.rooot.agent.config.AgentConfig;
import com.rooot.agent.config.AgentConfigLoader;
import com.rooot.agent.context.ContextCompactor;
import com.rooot.agent.context.ContextHistory;
import com.rooot.agent.context.ContextWindowResolver;
import com.rooot.agent.event.AgentEvent;
import com.rooot.agent.llm.LanguageModel;
import com.rooot.agent.llm.SpringAiLanguageModel;
import com.rooot.agent.llm.TracingLanguageModel;
import com.rooot.agent.session.SessionStore;
import com.rooot.agent.tool.PermissionManager;
import com.rooot.agent.tool.ToolAuthorization;
import com.rooot.agent.subagent.SubagentManager;
import com.rooot.agent.tool.AgentTool;
import com.rooot.agent.skill.SkillLoader;
import com.rooot.common.config.ConfigException;
import com.rooot.common.protocol.JsonCodec;
import com.rooot.common.trace.TraceSink;
import com.rooot.core.events.EventHub;
import com.rooot.core.rpc.InvalidParamsException;
import com.rooot.core.rpc.RpcException;
import com.rooot.core.rpc.RpcDispatcher;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;
import tools.jackson.databind.JsonNode;

/** 管理会话与 run：不同会话可并行，同一会话用自己的锁保护状态。 */
public final class AgentService implements AutoCloseable {
    private final EventHub hub;
    private final Supplier<AgentConfig> configuration;
    private final Function<AgentConfig, LanguageModel> models;
    private final TraceSink trace;
    private final boolean traceEnabled;
    private final boolean includePayload;
    private final Path sessionsRoot;
    private final PermissionManager permissions;
    private final ContextWindowResolver windows = new ContextWindowResolver();
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private List<AgentTool> externalTools = List.of();

    public AgentService withExternalTools(List<AgentTool> tools) {
        this.externalTools = List.copyOf(tools);
        return this;
    }

    public AgentService(EventHub hub) {
        this(hub, AgentConfigLoader::load, SpringAiLanguageModel::new, TraceSink.NONE, false, false, defaultRoot(), defaultPolicy());
    }
    public AgentService(EventHub hub, TraceSink trace, boolean traceEnabled, boolean includePayload) {
        this(hub, AgentConfigLoader::load, SpringAiLanguageModel::new, trace, traceEnabled, includePayload, defaultRoot(), defaultPolicy());
    }
    public AgentService(EventHub hub, Supplier<AgentConfig> configuration, Function<AgentConfig, LanguageModel> models) {
        this(hub, configuration, models, TraceSink.NONE, false, false, defaultRoot(), defaultPolicy());
    }
    public AgentService(EventHub hub, Supplier<AgentConfig> configuration, Function<AgentConfig, LanguageModel> models,
                        TraceSink trace, boolean traceEnabled, boolean includePayload) {
        this(hub, configuration, models, trace, traceEnabled, includePayload, defaultRoot(), defaultPolicy());
    }
    /** 测试可注入临时目录、模型和配置，不接触真实用户数据。 */
    public AgentService(EventHub hub, Supplier<AgentConfig> configuration, Function<AgentConfig, LanguageModel> models,
                        TraceSink trace, boolean traceEnabled, boolean includePayload, Path sessionsRoot) {
        this(hub, configuration, models, trace, traceEnabled, includePayload, sessionsRoot,
                sessionsRoot.toAbsolutePath().normalize().getParent().resolve("policy.properties"));
    }
    private AgentService(EventHub hub, Supplier<AgentConfig> configuration, Function<AgentConfig, LanguageModel> models,
                         TraceSink trace, boolean traceEnabled, boolean includePayload, Path sessionsRoot, Path policyFile) {
        this.hub = hub;
        this.configuration = configuration;
        this.models = models;
        this.trace = trace;
        this.traceEnabled = traceEnabled;
        this.includePayload = includePayload;
        this.sessionsRoot = sessionsRoot.toAbsolutePath().normalize();
        try {
            int timeout = AgentConfigLoader.permissionTimeoutSeconds(Path.of(System.getProperty("user.home")), System.getenv());
            this.permissions = new PermissionManager(policyFile, Duration.ofSeconds(timeout));
        } catch (IOException e) {
            throw new IllegalStateException("无法读取权限策略", e);
        }
    }

    private static Path defaultRoot() {
        String override = System.getenv("ROOOT_SESSIONS_DIR");
        return override == null || override.isBlank()
                ? Path.of(System.getProperty("user.home"), ".rooot", "sessions") : Path.of(override);
    }

    private static Path defaultPolicy() {
        return Path.of(System.getProperty("user.home"), ".rooot", "policy.properties");
    }

    public Map<String, Object> create(JsonNode params) {
        return create(params, null);
    }

    public Map<String, Object> skills(JsonNode params) {
        requireObject(params);
        Path workspace = EventHub.checkedWorkspace(EventHub.requiredText(params, "workspace"));
        try {
            return Map.of("skills", new SkillLoader(workspace, Path.of(System.getProperty("user.home"))).listNames());
        } catch (IOException e) {
            throw new RpcException(-32003, "无法读取 Skill 目录");
        }
    }

    public Map<String, Object> create(JsonNode params, RpcDispatcher.Connection connection) {
        requireObject(params);
        Path workspace = EventHub.checkedWorkspace(EventHub.requiredText(params, "workspace"));
        String title = optionalText(params, "title", "");
        Session session = createSession(workspace, "chat", title);
        session.owner = connection;
        permissions.bind(session.id, connection);
        return Map.of("session_id", session.id, "status", session.status);
    }

    /** 兼容 S2：立即返回 run ID；内部为这次运行创建用完即关闭的会话。 */
    public Map<String, Object> start(JsonNode params) {
        return start(params, null);
    }

    public Map<String, Object> start(JsonNode params, RpcDispatcher.Connection connection) {
        requireObject(params);
        String goal = EventHub.requiredText(params, "goal");
        Path workspace = EventHub.checkedWorkspace(EventHub.requiredText(params, "workspace"));
        AgentConfig config = loadConfig();
        Session session = createSession(workspace, "one_shot", "");
        session.owner = connection;
        permissions.bind(session.id, connection);
        String runId = begin(session, goal, connection);
        try {
            workers.submit(() -> execute(session, goal, runId, config));
        } catch (RejectedExecutionException e) {
            finish(session, runId);
            throw new RpcException(-32003, "Core 正在关闭");
        }
        return Map.of("run_id", runId, "session_id", session.id);
    }

    /** 这个 RPC 等待本轮完成；SocketServer 让它在独立虚拟线程中执行。 */
    public Map<String, Object> send(JsonNode params) {
        return send(params, null);
    }

    public Map<String, Object> send(JsonNode params, RpcDispatcher.Connection connection) {
        requireObject(params);
        Session session = lookup(EventHub.requiredText(params, "session_id"));
        String content = EventHub.requiredText(params, "content");
        String runId = begin(session, content, connection);
        AgentConfig config;
        try {
            config = loadConfig();
        } catch (RuntimeException e) {
            finish(session, runId);
            throw e;
        }
        execute(session, content, runId, config);
        return Map.of("run_id", runId);
    }

    public Map<String, Object> history(JsonNode params) {
        requireObject(params);
        Session session = lookup(EventHub.requiredText(params, "session_id"));
        synchronized (session) {
            if (session.busy) throw new RpcException(-32012, "会话正在处理消息");
            try {
                List<Map<String, Object>> messages = session.store.load().stream().map(SessionStore::encode).toList();
                // 客户端对单行有 1 MiB 限制；保留原始文件并返回明确错误，不能静默断线。
                if (JsonCodec.write(messages).length() > 900_000) throw new RpcException(-32013, "会话历史过长，请查看 thread.jsonl");
                return Map.of("messages", messages);
            } catch (IOException e) {
                throw new RpcException(-32003, "无法读取会话历史");
            }
        }
    }

    /** 手动摘要是长请求；整个过程独占该会话，但不阻塞其他会话及同连接的事件。 */
    public Map<String, Object> compact(JsonNode params) {
        requireObject(params);
        Session session = lookup(EventHub.requiredText(params, "session_id"));
        String focus = optionalText(params, "focus", "");
        if (focus.length() > 4000) throw new InvalidParamsException("focus 不能超过 4000 个字符");
        synchronized (session) {
            if (session.busy) throw new RpcException(-32012, "会话正在处理消息");
            if (session.status.equals("closed")) throw new RpcException(-32011, "会话已关闭");
            session.busy = true;
        }
        try {
            AgentConfig config = loadConfig();
            List<org.springframework.ai.chat.messages.Message> history =
                    ContextHistory.prepare(session.store.loadForCompaction());
            if (history.isEmpty()) throw new RpcException(-32016, "没有可压缩的会话历史");
            publish("context.compaction_started", session, null, Map.of("mode", "manual"));
            try (LanguageModel actual = models.apply(config)) {
                LanguageModel model = traceEnabled ? new TracingLanguageModel(actual, trace, null, includePayload) : actual;
                String summary = new ContextCompactor().summarize(model, history, focus);
                Path backup = session.store.replaceWithSummary(ContextCompactor.messages(summary));
                publish("context.compacted", session, null,
                        Map.of("mode", "manual", "backup_file", backup.getFileName().toString()));
                return Map.of("status", "compacted", "backup_file", backup.getFileName().toString());
            }
        } catch (RpcException e) {
            throw e;
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            publish("context.compaction_failed", session, null,
                    Map.of("mode", "manual", "reason", "summary_or_save_failed"));
            throw new RpcException(-32016, "会话压缩失败，原始历史或备份仍保留");
        } finally {
            synchronized (session) { session.busy = false; }
        }
    }

    public Map<String, Object> closeSession(JsonNode params) {
        requireObject(params);
        Session session = lookup(EventHub.requiredText(params, "session_id"));
        synchronized (session) {
            if (session.busy) throw new RpcException(-32012, "会话正在处理消息");
            if (!session.status.equals("closed")) {
                session.subagents.close();
                session.status = "closed";
                save(session);
                publish("session.closed", session, null, Map.of());
            }
            return Map.of("status", "closed");
        }
    }

    private Session createSession(Path workspace, String mode, String title) {
        String id = "sess-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try {
            Session session = new Session(id, workspace, mode, title, new SessionStore(sessionsRoot.resolve(id)));
            save(session);
            sessions.put(id, session);
            publish("session.created", session, null, Map.of("mode", mode));
            return session;
        } catch (IOException e) {
            throw new RpcException(-32003, "无法创建会话目录");
        }
    }

    public Map<String, Object> respond(JsonNode params, RpcDispatcher.Connection connection) {
        requireObject(params);
        String session = EventHub.requiredText(params, "session_id");
        String request = EventHub.requiredText(params, "request_id");
        String decision = EventHub.requiredText(params, "decision");
        if (!permissions.respond(request, session, decision, connection))
            throw new RpcException(-32015, "审批无效、已结束或不属于当前连接");
        return Map.of("accepted", true);
    }

    public void disconnect(RpcDispatcher.Connection connection) { permissions.disconnect(connection); }

    /** 先在锁内占用会话，再启动模型；第二个请求不会进入模型或排队修改历史。 */
    private String begin(Session session, String content, RpcDispatcher.Connection connection) {
        synchronized (session) {
            if (session.busy) throw new RpcException(-32012, "会话正在处理消息");
            if (session.status.equals("closed")) throw new RpcException(-32011, "会话已关闭");
            // 原有协议允许其他客户端发送下一轮；审批只属于发起本轮的连接。
            if (connection != null) {
                session.owner = connection;
                permissions.bind(session.id, connection);
            }
            boolean resumed = session.status.equals("waiting_for_input");
            session.busy = true;
            session.status = "active";
            if (session.title.isBlank()) session.title = content.substring(0, Math.min(content.length(), 40));
            String runId = AgentRunner.newRunId();
            session.runs.add(runId);
            try {
                save(session);
            } catch (RuntimeException e) {
                session.busy = false;
                throw e;
            }
            if (resumed) publish("session.resumed", session, runId, Map.of());
            publish("session.message_received", session, runId, Map.of("content", content));
            return runId;
        }
    }

    private void execute(Session session, String goal, String runId, AgentConfig config) {
        AtomicBoolean finished = new AtomicBoolean();
        try (LanguageModel actual = models.apply(config)) {
            LanguageModel model = traceEnabled ? new TracingLanguageModel(actual, trace, runId, includePayload) : actual;
            var window = windows.resolve(config);
            AgentRunner runner = new AgentRunner(model, config.model(), config.maxSteps(), session.workspace, event -> {
                if (event.type().equals("run.finished") && runId.equals(event.runId())) finished.set(true);
                hub.publish(event);
            }, System.err, hub.publicationLock(), session.owner == null
                    ? ToolAuthorization.ALLOW_ALL : permissions.forSession(session.id),
                    config.userHome(), window, config.autoCompactPercent());
            ToolAuthorization authorization = session.owner == null ? ToolAuthorization.ALLOW_ALL : permissions.forSession(session.id);
            Path configHome = config.userHome() == null ? Path.of(System.getProperty("user.home")) : config.userHome();
            int timeout = AgentConfigLoader.subagentTimeoutSeconds(configHome, System.getenv());
            List<AgentTool> allTools = new ArrayList<>(externalTools);
            allTools.addAll(session.subagents.tools(runId, session.id, session.workspace, config.userHome(),
                    config.model(), config.maxSteps(), window, config.autoCompactPercent(),
                    childId -> {
                        LanguageModel child = models.apply(config);
                        return traceEnabled ? new TracingLanguageModel(child, trace, childId, includePayload) : child;
                    }, authorization, hub::publish, System.err, hub.publicationLock(),
                    Duration.ofSeconds(timeout)));
            runner.withTools(allTools);
            runner.run(goal, runId, session.store, session.id);
        } catch (Exception e) {
            // 第三方异常可能含凭据；事件只发送稳定错误原因。
            if (!finished.get()) publish("run.finished", session, runId,
                    Map.of("status", "failed", "reason", "internal_error", "steps", 0));
        } finally {
            finish(session, runId);
        }
    }

    private void finish(Session session, String runId) {
        synchronized (session) {
            session.busy = false;
            session.status = session.mode.equals("one_shot") ? "closed" : "waiting_for_input";
            if (session.status.equals("closed")) session.subagents.close();
            try {
                save(session);
            } catch (RuntimeException e) {
                System.err.println("无法更新会话状态");
            }
            publish(session.status.equals("closed") ? "session.closed" : "session.waiting_for_input",
                    session, runId, Map.of("last_run_id", runId));
        }
    }

    private void publish(String type, Session session, String runId, Map<String, Object> fields) {
        Map<String, Object> data = new LinkedHashMap<>(fields);
        data.put("session_id", session.id);
        hub.publish(AgentEvent.of(type, runId, data));
    }

    private void save(Session session) {
        try {
            session.store.saveMeta(Map.of("session_id", session.id, "workspace", session.workspace.toString(),
                    "mode", session.mode, "status", session.status, "title", session.title,
                    "created_at", session.createdAt, "updated_at", Instant.now().toString(),
                    "run_ids", List.copyOf(session.runs)));
        } catch (IOException e) {
            throw new RpcException(-32003, "无法保存会话状态");
        }
    }

    private Session lookup(String id) {
        if (!id.matches("sess-[0-9a-f]{12}")) throw new InvalidParamsException("会话 ID 无效");
        Session session = sessions.get(id);
        if (session == null) throw new RpcException(-32010, "会话不存在");
        return session;
    }
    private AgentConfig loadConfig() {
        try { return configuration.get(); }
        catch (ConfigException e) { throw new RpcException(-32002, e.getMessage()); }
    }
    private static void requireObject(JsonNode params) {
        if (params == null || !params.isObject()) throw new InvalidParamsException("需要参数对象");
    }
    private static String optionalText(JsonNode params, String name, String fallback) {
        JsonNode node = params.get(name);
        if (node == null || node.isNull()) return fallback;
        if (!node.isString()) throw new InvalidParamsException(name + " 必须是字符串");
        return node.stringValue();
    }

    @Override public void close() {
        sessions.values().forEach(session -> session.subagents.close());
        workers.shutdownNow();
        try { workers.awaitTermination(5, TimeUnit.SECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static final class Session {
        final String id;
        final Path workspace;
        final String mode;
        final SessionStore store;
        final String createdAt = Instant.now().toString();
        final List<String> runs = new ArrayList<>();
        final SubagentManager subagents = new SubagentManager();
        String title;
        String status = "active";
        boolean busy;
        volatile RpcDispatcher.Connection owner;
        Session(String id, Path workspace, String mode, String title, SessionStore store) {
            this.id = id; this.workspace = workspace; this.mode = mode; this.title = title; this.store = store;
        }
    }
}
