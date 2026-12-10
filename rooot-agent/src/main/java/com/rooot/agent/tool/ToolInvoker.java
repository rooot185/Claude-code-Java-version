package com.rooot.agent.tool;

import com.rooot.agent.event.AgentEvent;
import com.rooot.agent.event.EventBus;
import com.rooot.common.protocol.JsonCodec;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/** 统一完成参数解析、超时、事件记录和错误转换，不让工具异常打断整个循环。 */
public final class ToolInvoker {
    private static final int MAX_EVENT_FIELD_JSON_CHARS = 256 * 1024;
    private final ToolRegistry registry;
    private final EventBus bus;
    private final String runId;
    private final Duration timeout;
    private final ToolAuthorization authorization;
    private static final SchemaRegistry SCHEMAS = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);

    public ToolInvoker(ToolRegistry registry, EventBus bus, String runId, Duration timeout) {
        this(registry, bus, runId, timeout, ToolAuthorization.ALLOW_ALL);
    }

    public ToolInvoker(ToolRegistry registry, EventBus bus, String runId, Duration timeout,
                       ToolAuthorization authorization) {
        this.registry = registry;
        this.bus = bus;
        this.runId = runId;
        this.timeout = timeout;
        this.authorization = java.util.Objects.requireNonNull(authorization);
    }

    public ToolResult invoke(ToolCall call) throws InterruptedException {
        long started = System.nanoTime();
        JsonNode arguments;
        try {
            arguments = JsonCodec.readTree(call.arguments());
        } catch (JacksonException | IllegalArgumentException e) {
            arguments = null;
        }
        bus.publish(AgentEvent.of("tool.call_started", runId, Map.of(
                "tool_use_id", call.id(), "tool_name", call.name(),
                "params", eventParams(arguments))));

        AgentTool tool = registry.find(call.name());
        if (tool == null) {
            return fail(call, "runtime_error", "未知工具: " + call.name(), started);
        }
        if (arguments == null || !arguments.isObject()) {
            return fail(call, "schema_error", "工具参数必须是 JSON 对象", started);
        }

        // 先检查参数再询问：让模型修复格式错误，不把无法执行的请求交给用户判断。
        var errors = SCHEMAS.getSchema(JsonCodec.readTree(tool.inputSchema())).validate(arguments);
        if (!errors.isEmpty()) {
            return fail(call, "schema_error", "工具参数不符合 JSON Schema: " + errors.getFirst(), started);
        }
        if (!authorization.allow(runId, call.id(), call.name(), arguments, bus)) {
            return fail(call, "permission_denied", "用户拒绝或审批已超时", started);
        }

        ToolResult result = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            result = execute(tool, arguments);
            if (!result.error() || !("runtime_error".equals(result.errorType())
                    || "rate_limited".equals(result.errorType())) || attempt == 2) break;
            // 用户选择参考实现的行为：有副作用的工具也可能重复执行。
            Thread.sleep((attempt + 1L) * 2000L);
        }
        if (result.error()) {
            publishFailure(call, result, started);
        } else {
            bus.publish(AgentEvent.of("tool.call_finished", runId, Map.of(
                    "tool_use_id", call.id(), "tool_name", call.name(),
                    "output", eventText(result.content(), MAX_EVENT_FIELD_JSON_CHARS),
                    "elapsed_ms", elapsedMillis(started))));
        }
        return result;
    }

    private ToolResult execute(AgentTool tool, JsonNode arguments) throws InterruptedException {
        // 虚拟线程让阻塞的文件读取不占用平台线程；超时后尽力中断工具任务。
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        Future<ToolResult> future = null;
        try {
            future = executor.submit(() -> tool.execute(arguments));
            ToolResult result = future.get(tool.invocationTimeout(timeout).toMillis(), TimeUnit.MILLISECONDS);
            if (result == null) {
                return ToolResult.failure("runtime_error", "工具没有返回结果");
            }
            return result;
        } catch (TimeoutException e) {
            return ToolResult.failure("timeout", "工具执行超时");
        } catch (ExecutionException e) {
            return ToolResult.failure("runtime_error", "工具执行失败");
        } finally {
            if (future != null && !future.isDone()) {
                future.cancel(true);
            }
            executor.shutdownNow();
        }
    }

    private ToolResult fail(ToolCall call, String type, String message, long started) {
        ToolResult result = ToolResult.failure(type, message);
        publishFailure(call, result, started);
        return result;
    }

    private void publishFailure(ToolCall call, ToolResult result, long started) {
        bus.publish(AgentEvent.of("tool.call_failed", runId, Map.of(
                "tool_use_id", call.id(), "tool_name", call.name(),
                "error_type", result.errorType(), "error_message", eventText(result.content(), MAX_EVENT_FIELD_JSON_CHARS),
                "elapsed_ms", elapsedMillis(started))));
    }

    private static Object eventParams(JsonNode arguments) {
        if (arguments == null) return Map.of();
        String json = JsonCodec.write(arguments);
        if (json.length() <= MAX_EVENT_FIELD_JSON_CHARS) return arguments;
        // 事件的单行上限小于工具参数可能达到的大小；实际工具仍收到原始参数。
        return Map.of("truncated", true, "preview", eventText(json, MAX_EVENT_FIELD_JSON_CHARS / 2));
    }

    private static String eventText(String value, int maxJsonChars) {
        if (JsonCodec.write(value).length() <= maxJsonChars) return value;
        String suffix = "\n[truncated in event; full value remains available to the agent]";
        int low = 0;
        int high = value.length();
        while (low < high) {
            int middle = (low + high + 1) / 2;
            if (JsonCodec.write(value.substring(0, middle) + suffix).length() <= maxJsonChars) low = middle;
            else high = middle - 1;
        }
        // 不在 UTF-16 代理对的中间截断，避免把一个字符拆成无效片段。
        if (low > 0 && low < value.length() && Character.isHighSurrogate(value.charAt(low - 1))) low--;
        return value.substring(0, low) + suffix;
    }

    private long elapsedMillis(long started) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }
}
