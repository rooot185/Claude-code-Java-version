package com.rooot.agent.tool;

import com.rooot.agent.event.AgentEvent;
import com.rooot.agent.event.EventBus;
import com.rooot.common.protocol.JsonCodec;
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
    private final ToolRegistry registry;
    private final EventBus bus;
    private final String runId;
    private final Duration timeout;

    public ToolInvoker(ToolRegistry registry, EventBus bus, String runId, Duration timeout) {
        this.registry = registry;
        this.bus = bus;
        this.runId = runId;
        this.timeout = timeout;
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
                "params", arguments == null ? Map.of() : arguments)));

        AgentTool tool = registry.find(call.name());
        if (tool == null) {
            return fail(call, "runtime_error", "未知工具: " + call.name(), started);
        }
        if (arguments == null || !arguments.isObject()) {
            return fail(call, "schema_error", "工具参数必须是 JSON 对象", started);
        }

        // 虚拟线程让阻塞的文件读取不占用平台线程；超时后尽力中断工具任务。
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        Future<ToolResult> future = null;
        try {
            JsonNode input = arguments;
            future = executor.submit(() -> tool.execute(input));
            ToolResult result = future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (result == null) {
                return fail(call, "runtime_error", "工具没有返回结果", started);
            }
            if (result.error()) {
                publishFailure(call, result, started);
            } else {
                bus.publish(AgentEvent.of("tool.call_finished", runId, Map.of(
                        "tool_use_id", call.id(), "tool_name", call.name(),
                        "elapsed_ms", elapsedMillis(started))));
            }
            return result;
        } catch (TimeoutException e) {
            return fail(call, "timeout", "工具执行超时", started);
        } catch (ExecutionException e) {
            return fail(call, "runtime_error", "工具执行失败", started);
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
                "error_type", result.errorType(), "error_message", result.content(),
                "elapsed_ms", elapsedMillis(started))));
    }

    private long elapsedMillis(long started) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }
}
