package com.rooot.agent.llm;

import static org.junit.jupiter.api.Assertions.*;

import com.rooot.common.protocol.JsonCodec;
import com.rooot.common.trace.TraceRecord;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.tool.definition.ToolDefinition;
import tools.jackson.databind.JsonNode;

class TracingLanguageModelTest {
    @Test
    void fullPayloadShowsToolResultWhileSummaryLeavesMessagesOut() throws Exception {
        List<Message> history = List.of(new UserMessage("目标"),
                AssistantMessage.builder().content("").toolCalls(List.of(
                        new AssistantMessage.ToolCall("c1", "function", "read_file", "{\"path\":\"a.txt\"}"))).build(),
                ToolResponseMessage.builder().responses(List.of(
                        new ToolResponseMessage.ToolResponse("c1", "read_file", "文件内容"))).build());
        List<ToolDefinition> tools = List.of(ToolDefinition.builder().name("read_file")
                .description("read").inputSchema("{\"type\":\"object\"}").build());
        LanguageModel inner = (messages, definitions, onText) -> {
            onText.accept("答案");
            return new LanguageModel.Response(new AssistantMessage("答案"), "end_turn",
                    new LanguageModel.Usage(4, 2, 0, 0));
        };
        List<TraceRecord> records = new ArrayList<>();
        StringBuilder streamed = new StringBuilder();
        new TracingLanguageModel(inner, records::add, "run-1", true)
                .chat(history, tools, streamed::append, 3);
        assertEquals("答案", streamed.toString());
        assertEquals(2, records.size());
        JsonNode call = JsonCodec.readTree(JsonCodec.write(records.getFirst()));
        assertEquals("CORE→LLM", call.get("direction").stringValue());
        assertEquals(3, call.get("step").intValue());
        assertEquals("文件内容", call.get("data").get("messages").get(2)
                .get("tool_results").get(0).get("content").stringValue());
        assertEquals("read_file", call.get("data").get("tool_schemas").get(0).get("name").stringValue());
        JsonNode response = JsonCodec.readTree(JsonCodec.write(records.getLast()));
        assertEquals("答案", response.get("data").get("response").get("content").stringValue());

        records.clear();
        new TracingLanguageModel(inner, records::add, "run-2", false).chat(history, tools, ignored -> { }, 1);
        String summary = JsonCodec.write(records);
        assertFalse(summary.contains("文件内容"));
        assertFalse(summary.contains("答案"));
        assertTrue(summary.contains("message_count"));
        assertTrue(summary.contains("end_turn"));
    }

    @Test
    void failureIsRecordedWithoutLeakingExceptionText() {
        List<TraceRecord> records = new ArrayList<>();
        LanguageModel inner = (messages, tools, onText) -> { throw new IllegalStateException("fake-api-key"); };
        TracingLanguageModel wrapper = new TracingLanguageModel(inner, records::add, "run-1", true);
        assertThrows(IllegalStateException.class,
                () -> wrapper.chat(List.of(new UserMessage("hello")), List.of(), ignored -> { }, 1));
        assertEquals("api_error", records.getLast().kind());
        assertFalse(JsonCodec.write(records).contains("fake-api-key"));
    }
}
