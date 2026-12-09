package com.rooot.core.events;

import com.rooot.agent.AgentRunner;
import com.rooot.agent.event.AgentEvent;
import com.rooot.common.protocol.JsonCodec;
import com.rooot.common.protocol.EventPushEnvelope;
import com.rooot.common.trace.TraceRecord;
import com.rooot.common.trace.TraceSink;
import com.rooot.core.rpc.InvalidParamsException;
import com.rooot.core.rpc.RpcDispatcher;
import com.rooot.core.rpc.RpcException;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * Core 的事件出口。一个锁同时保护“事件落盘后广播”和“历史回放后注册订阅”。
 * 客户端写入只进入连接队列，不在这个锁里等待网络发送。
 */
public final class EventHub {
    private final Object lock = new Object();
    private final List<Subscription> subscriptions = new ArrayList<>();
    private final TraceSink trace;

    public EventHub() { this(TraceSink.NONE); }

    public EventHub(TraceSink trace) { this.trace = trace; }

    public Object publicationLock() {
        return lock;
    }

    /** AgentRunner 已在相同的 lock 内先写完文件，再调用这里。 */
    public void publish(AgentEvent event) {
        synchronized (lock) {
            Map<String, Object> data = event.toMap();
            trace.emit(TraceRecord.of("CORE", "event", "event", event.runId(), null, null, data));
            String frame = JsonCodec.write(EventPushEnvelope.of(data));
            Object session = event.fields().get("session_id");
            String sessionId = session instanceof String value ? value : null;
            subscriptions.removeIf(sub -> sub.matches(event.type(), event.runId(), sessionId)
                    && !sub.connection().send(frame));
        }
    }

    /** 先回放已落盘的事件，再注册实时订阅，整个过程与发布互斥。 */
    public Map<String, Object> subscribe(JsonNode params, RpcDispatcher.Connection connection) {
        if (connection == null || params == null || !params.isObject()) {
            throw new InvalidParamsException("需要连接和订阅参数");
        }
        JsonNode topicsNode = params.get("topics");
        if (topicsNode == null || !topicsNode.isArray() || topicsNode.isEmpty() || topicsNode.size() > 32) {
            throw new InvalidParamsException("topics 必须是非空数组");
        }
        List<Pattern> topics = new ArrayList<>();
        for (JsonNode topic : topicsNode) {
            if (!topic.isString() || topic.stringValue().isBlank() || topic.stringValue().length() > 128) {
                throw new InvalidParamsException("事件类型模式无效");
            }
            topics.add(glob(topic.stringValue()));
        }
        String scope = optionalText(params, "scope", "global");
        boolean validRun = scope.startsWith("run:") && AgentRunner.isValidRunId(scope.substring(4));
        boolean validSession = scope.startsWith("session:") && scope.substring(8).matches("sess-[0-9a-f]{12}");
        if (!scope.equals("global") && !validRun && !validSession) {
            throw new InvalidParamsException("scope 无效");
        }
        String replayId = optionalText(params, "replay_from_run", null);
        Path workspace = null;
        if (replayId != null) {
            if (!AgentRunner.isValidRunId(replayId)) {
                throw new InvalidParamsException("运行 ID 无效");
            }
            workspace = checkedWorkspace(requiredText(params, "workspace"));
        }
        String id = "sub-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Subscription subscription = new Subscription(id, connection, List.copyOf(topics), scope);
        synchronized (lock) {
            int count = replayId == null ? 0 : replay(workspace, replayId, subscription);
            subscriptions.add(subscription);
            return Map.of("subscription_id", id, "replayed_count", count);
        }
    }

    public void unsubscribe(RpcDispatcher.Connection connection) {
        synchronized (lock) {
            subscriptions.removeIf(sub -> sub.connection() == connection);
        }
    }

    private int replay(Path workspace, String runId, Subscription subscription) {
        Path file = workspace.resolve("runs").resolve(runId).resolve("events.jsonl");
        if (!Files.exists(file)) {
            return 0;
        }
        try {
            // 不让 runs 或 events.jsonl 的符号链接把回放范围带到项目之外。
            Path actual = file.toRealPath();
            if (!actual.startsWith(workspace) || !Files.isRegularFile(actual)) {
                throw new InvalidParamsException("运行记录超出项目目录");
            }
            int count = 0;
            try (BufferedReader reader = Files.newBufferedReader(actual, StandardCharsets.UTF_8)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    JsonNode event;
                    try {
                        event = JsonCodec.readTree(line);
                    } catch (JacksonException e) {
                        // 强制终止可能留下不完整的末行，跳过它并继续读取其他完整行。
                        continue;
                    }
                    if (event == null || !event.isObject() || !textEquals(event.get("run_id"), runId)) {
                        continue;
                    }
                    JsonNode type = event.get("type");
                    JsonNode session = event.get("session_id");
                    String sessionId = session != null && session.isString() ? session.stringValue() : null;
                    if (type != null && type.isString() && subscription.matches(type.stringValue(), runId, sessionId)) {
                        if (!subscription.connection().send(JsonCodec.write(EventPushEnvelope.of(event)))) {
                            throw new RpcException(-32003, "客户端无法接收回放事件");
                        }
                        count++;
                    }
                }
            }
            return count;
        } catch (IOException e) {
            throw new RpcException(-32003, "无法读取运行记录");
        }
    }

    public static Path checkedWorkspace(String value) {
        try {
            Path path = Path.of(value);
            if (!path.isAbsolute()) {
                throw new InvalidParamsException("工作目录必须是绝对路径");
            }
            Path actual = path.toRealPath();
            if (!Files.isDirectory(actual)) {
                throw new InvalidParamsException("工作目录不存在");
            }
            return actual;
        } catch (IOException | InvalidPathException | SecurityException e) {
            throw new InvalidParamsException("工作目录无效");
        }
    }

    public static String requiredText(JsonNode params, String name) {
        JsonNode value = params == null ? null : params.get(name);
        if (value == null || !value.isString() || value.stringValue().isBlank()) {
            throw new InvalidParamsException(name + " 必须是非空字符串");
        }
        return value.stringValue();
    }

    private static String optionalText(JsonNode params, String name, String fallback) {
        JsonNode value = params.get(name);
        if (value == null || value.isNull()) {
            return fallback;
        }
        if (!value.isString() || value.stringValue().isBlank()) {
            throw new InvalidParamsException(name + " 必须是非空字符串");
        }
        return value.stringValue();
    }

    private static boolean textEquals(JsonNode value, String text) {
        return value != null && value.isString() && text.equals(value.stringValue());
    }

    /** 事件类型不是文件路径：只约定 * 和 ?，其余字符都按普通字符处理。 */
    private static Pattern glob(String pattern) {
        StringBuilder regex = new StringBuilder("^");
        for (char c : pattern.toCharArray()) {
            if (c == '*') {
                regex.append(".*");
            } else if (c == '?') {
                regex.append('.');
            } else {
                regex.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return Pattern.compile(regex.append('$').toString());
    }

    private record Subscription(String id, RpcDispatcher.Connection connection, List<Pattern> topics, String scope) {
        boolean matches(String type, String runId, String sessionId) {
            boolean matchingScope = scope.equals("global") || scope.equals("run:" + runId)
                    || scope.equals("session:" + sessionId);
            return matchingScope && topics.stream().anyMatch(topic -> topic.matcher(type).matches());
        }
    }
}
