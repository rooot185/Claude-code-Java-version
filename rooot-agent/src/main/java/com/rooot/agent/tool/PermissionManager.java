package com.rooot.agent.tool;

import com.rooot.agent.event.AgentEvent;
import com.rooot.agent.event.EventBus;
import com.rooot.common.protocol.JsonCodec;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Map;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * 一个 Core 共享一份策略。等待的对象是 CompletableFuture：只挂起当前工具线程，
 * Socket 线程仍可接收 permission.respond，其他会话也不受影响。
 */
public final class PermissionManager {
    private static final Set<String> DEFAULT_ALLOW = Set.of("read_file", "list_dir", "note_save");
    private static final Set<String> DECISIONS = Set.of("allow_once", "deny_once", "always_allow", "always_deny");
    private static final Pattern OUTSIDE = Pattern.compile(
            "(^|\\s)/[^\\s]|(^|\\s)~|(^|\\s)\\.\\.(/|$|\\s)|\\$\\{?(HOME|PWD)\\b|(^|\\s|;|&&|\\|\\|)cd(\\s|$)");
    private final Path policyFile;
    private final Duration timeout;
    private final List<Pattern> denyPatterns;
    private final List<Pattern> allowPatterns;
    private final Map<String, String> persisted = new ConcurrentHashMap<>();
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private final Map<String, Object> owners = new ConcurrentHashMap<>();
    private final Set<String> disconnected = ConcurrentHashMap.newKeySet();
    private final Set<Object> closedOwners = java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());

    public PermissionManager(Path policyFile, Duration timeout) throws IOException {
        this(policyFile, timeout, List.of(), List.of());
    }

    /** 默认无命令模式；调用方可注入规则，供程序扩展和验证优先级。 */
    public PermissionManager(Path policyFile, Duration timeout, List<Pattern> denyPatterns,
                             List<Pattern> allowPatterns) throws IOException {
        if (timeout == null || timeout.isZero() || timeout.isNegative()) throw new IllegalArgumentException("审批超时必须为正数");
        this.policyFile = policyFile;
        this.timeout = timeout;
        this.denyPatterns = List.copyOf(denyPatterns);
        this.allowPatterns = List.copyOf(allowPatterns);
        if (Files.exists(policyFile)) {
            Properties values = new Properties();
            try (Reader reader = Files.newBufferedReader(policyFile, StandardCharsets.UTF_8)) { values.load(reader); }
            for (String key : values.stringPropertyNames()) {
                String value = values.getProperty(key);
                if ("allow".equals(value) || "deny".equals(value)) persisted.put(key, value);
            }
        }
    }

    /** 将会话关联到发起请求的连接；仅该连接能回复本会话的审批。 */
    public synchronized void bind(String sessionId, Object owner) {
        if (owner != null) {
            if (closedOwners.contains(owner)) {
                owners.remove(sessionId);
                disconnected.add(sessionId);
            } else {
                owners.put(sessionId, owner);
                disconnected.remove(sessionId);
            }
        }
    }

    public ToolAuthorization forSession(String sessionId) {
        return (runId, toolUseId, toolName, args, bus) -> check(sessionId, runId, toolUseId, toolName, args, bus);
    }

    private boolean check(String sessionId, String runId, String toolUseId, String toolName,
                          JsonNode args, EventBus bus) throws InterruptedException {
        if (disconnected.contains(sessionId)) return false;
        JsonNode command = args.get("command");
        String text = "bash".equals(toolName) && command != null && command.isString() ? command.stringValue() : "";
        // 显式拒绝规则优先于所有缓存；它与外部路径特征一样只对 Bash 生效。
        if (!text.isEmpty() && denyPatterns.stream().anyMatch(pattern -> pattern.matcher(text).find())) return false;
        boolean outside = "bash".equals(toolName) && command != null && command.isString()
                && OUTSIDE.matcher(text).find();
        String saved = persisted.get(toolName);
        if (!outside && saved != null) return "allow".equals(saved);
        if (!outside && !text.isEmpty() && allowPatterns.stream().anyMatch(pattern -> pattern.matcher(text).find())) return true;
        if (!outside && DEFAULT_ALLOW.contains(toolName)) return true;
        // IPC 单条消息有大小上限。审批信息放不下时拒绝，不能只展示截断后的命令却执行完整命令。
        if (JsonCodec.write(args).length() > 256 * 1024) return false;
        String requestId = UUID.randomUUID().toString();
        Pending request = new Pending(sessionId, toolName, new CompletableFuture<>());
        pending.put(requestId, request);
        try {
            // 先登记，再发布事件；避免快速回复早于 pending 记录产生竞态。
            if (disconnected.contains(sessionId)) return false;
            bus.publish(AgentEvent.of("permission.requested", runId, Map.of(
                    "request_id", requestId, "tool_use_id", toolUseId, "tool_name", toolName,
                    "params", args, "outside_cwd", outside)));
            String decision;
            try {
                decision = request.decision().get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                // 和并发到达的回复竞争完成 Future；任何时刻只有一个结果生效。
                request.decision().complete("deny_once");
                decision = request.decision().getNow("deny_once");
            } catch (ExecutionException e) {
                decision = "deny_once";
            }
            boolean allowed = "allow_once".equals(decision) || "always_allow".equals(decision);
            if (decision.startsWith("always_")) {
                try {
                    save(toolName, allowed ? "allow" : "deny");
                } catch (IOException e) {
                    // 保存失败时不能假装长期规则已生效，也不执行这次工具。
                    allowed = false;
                    decision = "persistence_failed";
                }
            }
            bus.publish(AgentEvent.of("permission.resolved", runId, Map.of(
                    "request_id", requestId, "tool_use_id", toolUseId, "decision", decision)));
            return allowed;
        } finally {
            pending.remove(requestId, request);
        }
    }

    public boolean respond(String requestId, String sessionId, String decision, Object owner) {
        if (!DECISIONS.contains(decision) || owner == null || owners.get(sessionId) != owner) return false;
        Pending request = pending.get(requestId);
        return request != null && request.sessionId().equals(sessionId) && request.decision().complete(decision);
    }

    public synchronized void disconnect(Object owner) {
        closedOwners.add(owner);
        owners.forEach((session, current) -> {
            if (current == owner && owners.remove(session, current)) {
                disconnected.add(session);
                pending.values().stream().filter(p -> p.sessionId().equals(session))
                        .forEach(p -> p.decision().complete("deny_once"));
            }
        });
    }

    private synchronized void save(String toolName, String decision) throws IOException {
        Properties values = new Properties();
        values.putAll(persisted);
        values.setProperty(toolName, decision);
        Path parent = policyFile.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        Path temporary = Files.createTempFile(parent, "rooot-policy-", ".tmp");
        try {
            try (Writer writer = Files.newBufferedWriter(temporary, StandardCharsets.UTF_8)) {
                values.store(writer, "Rooot tool permissions");
            }
            try { Files.move(temporary, policyFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(temporary, policyFile, StandardCopyOption.REPLACE_EXISTING); }
            persisted.put(toolName, decision);
        } finally { Files.deleteIfExists(temporary); }
    }

    private record Pending(String sessionId, String toolName, CompletableFuture<String> decision) { }
}
