package com.rooot.agent.llm;

import com.rooot.common.protocol.JsonCodec;
import com.rooot.common.trace.TraceRecord;
import com.rooot.common.trace.TraceSink;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.tool.definition.ToolDefinition;

/**
 * 装饰器：对外仍是 LanguageModel，内部委托真实模型，并在调用前后添加观察点。
 * 它观察的是 Agent 交给 Spring AI 的模型对象，而不是底层 HTTP 报文。
 */
public final class TracingLanguageModel implements LanguageModel {
    private final LanguageModel inner;
    private final TraceSink trace;
    private final String runId;
    private final boolean includePayload;

    public TracingLanguageModel(LanguageModel inner, TraceSink trace, String runId, boolean includePayload) {
        this.inner = inner;
        this.trace = trace;
        this.runId = runId;
        this.includePayload = includePayload;
    }

    @Override
    public Response chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> onText)
            throws Exception {
        return chat(messages, tools, onText, 0);
    }

    @Override
    public Response chat(List<Message> messages, List<ToolDefinition> tools,
                         Consumer<String> onText, int step) throws Exception {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("message_count", messages.size());
        request.put("tool_count", tools.size());
        if (includePayload) {
            request.put("messages", messages.stream().map(TracingLanguageModel::message).toList());
            request.put("tool_schemas", tools.stream().map(TracingLanguageModel::tool).toList());
        }
        trace.emit(TraceRecord.of("CORE→LLM", "llm", "api_call", runId, step, null, request));
        long started = System.nanoTime();
        try {
            Response response = inner.chat(messages, tools, onText, step);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("stop_reason", safe(response.stopReason()));
            result.put("latency_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            Usage usage = response.usage() == null ? Usage.empty() : response.usage();
            result.put("usage", Map.of("input_tokens", usage.inputTokens(), "output_tokens", usage.outputTokens(),
                    "cache_read_input_tokens", usage.cacheReadInputTokens(),
                    "cache_creation_input_tokens", usage.cacheCreationInputTokens()));
            if (includePayload) result.put("response", message(response.message()));
            trace.emit(TraceRecord.of("LLM→CORE", "llm", "api_response", runId, step, null, result));
            return response;
        } catch (Exception e) {
            // 第三方异常可能含认证头或用户内容，只记录稳定的类别和耗时。
            trace.emit(TraceRecord.of("LLM→CORE", "llm", "api_error", runId, step, null,
                    Map.of("error_type", e instanceof InterruptedException ? "interrupted" : "model_error",
                            "latency_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))));
            throw e;
        }
    }

    private static Map<String, Object> message(Message message) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("role", message.getMessageType().name().toLowerCase(Locale.ROOT));
        result.put("content", safe(message.getText()));
        if (message instanceof AssistantMessage assistant && !assistant.getToolCalls().isEmpty()) {
            List<Map<String, Object>> calls = new ArrayList<>();
            for (AssistantMessage.ToolCall call : assistant.getToolCalls()) {
                calls.add(Map.of("id", safe(call.id()), "type", safe(call.type()),
                        "name", safe(call.name()), "arguments", safe(call.arguments())));
            }
            result.put("tool_calls", calls);
        }
        if (message instanceof ToolResponseMessage response) {
            List<Map<String, Object>> results = new ArrayList<>();
            for (ToolResponseMessage.ToolResponse item : response.getResponses()) {
                results.add(Map.of("id", safe(item.id()), "name", safe(item.name()),
                        "content", safe(item.responseData())));
            }
            result.put("tool_results", results);
        }
        return result;
    }

    private static Map<String, Object> tool(ToolDefinition definition) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("name", safe(definition.name()));
        value.put("description", safe(definition.description()));
        try {
            value.put("input_schema", JsonCodec.readTree(definition.inputSchema()));
        } catch (RuntimeException e) {
            value.put("input_schema", safe(definition.inputSchema()));
        }
        return value;
    }

    private static String safe(String value) { return value == null ? "" : value; }

    @Override public void close() { inner.close(); }
}
