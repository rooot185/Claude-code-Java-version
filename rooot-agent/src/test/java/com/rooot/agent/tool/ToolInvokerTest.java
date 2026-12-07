package com.rooot.agent.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rooot.agent.event.AgentEvent;
import com.rooot.agent.event.EventBus;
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
}
