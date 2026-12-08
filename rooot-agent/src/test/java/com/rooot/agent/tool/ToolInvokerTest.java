package com.rooot.agent.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rooot.agent.event.AgentEvent;
import com.rooot.agent.event.EventBus;
import com.rooot.common.protocol.JsonCodec;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import tools.jackson.databind.JsonNode;

class ToolInvokerTest {
    @Test
    void timeoutBecomesAResultAndFailureEvent() throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.register(new AgentTool() {
            @Override public String name() { return "slow"; }
            @Override public String description() { return "测试超时"; }
            @Override public String inputSchema() { return "{\"type\":\"object\"}"; }
            @Override public ToolResult execute(JsonNode arguments) throws Exception {
                Thread.sleep(5_000);
                return ToolResult.success("不应等到这里");
            }
        });
        EventBus bus = new EventBus();
        List<AgentEvent> events = new ArrayList<>();
        bus.subscribe(events::add);
        ToolResult result = new ToolInvoker(registry, bus, "run-test", Duration.ofMillis(50))
                .invoke(new ToolCall("call-1", "function", "slow", "{}"));
        assertTrue(result.error());
        assertEquals("timeout", result.errorType());
        assertTrue(result.content().startsWith("Error:"));
        assertEquals("tool.call_failed", events.getLast().type());
    }

    @Test
    void largeEventFieldsAreTruncatedWithoutChangingToolInputOrResult() throws Exception {
        String large = "\u0000".repeat(100_000);
        ToolRegistry registry = new ToolRegistry();
        java.util.concurrent.atomic.AtomicReference<String> received = new java.util.concurrent.atomic.AtomicReference<>();
        registry.register(new AgentTool() {
            @Override public String name() { return "large"; }
            @Override public String description() { return "测试大内容"; }
            @Override public String inputSchema() { return "{\"type\":\"object\"}"; }
            @Override public ToolResult execute(JsonNode args) {
                received.set(args.get("content").stringValue());
                return ToolResult.success(large);
            }
        });
        EventBus bus = new EventBus();
        List<AgentEvent> events = new ArrayList<>();
        bus.subscribe(events::add);
        ToolResult result = new ToolInvoker(registry, bus, "run-test", Duration.ofSeconds(5))
                .invoke(new ToolCall("c", "function", "large", JsonCodec.write(java.util.Map.of("content", large))));
        assertEquals(large, received.get());
        assertEquals(large, result.content());
        assertTrue(JsonCodec.write(events.getFirst().toMap()).contains("truncated"));
        assertTrue(JsonCodec.write(events.getLast().toMap()).contains("truncated in event"));
        assertTrue(JsonCodec.write(events.getFirst().toMap()).length() < 1024 * 1024);
        assertTrue(JsonCodec.write(events.getLast().toMap()).length() < 1024 * 1024);
    }
}
