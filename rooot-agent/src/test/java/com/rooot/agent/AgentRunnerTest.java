package com.rooot.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rooot.agent.event.AgentEvent;
import com.rooot.agent.llm.LanguageModel;
import com.rooot.common.protocol.JsonCodec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.tool.definition.ToolDefinition;
import tools.jackson.databind.JsonNode;

class AgentRunnerTest {
    @TempDir
    Path workingDirectory;

    @Test
    void toolResultsAreAddedToHistoryAndEventsAreWritten() throws Exception {
        Files.writeString(workingDirectory.resolve("sample.txt"), "magic=7391", StandardCharsets.UTF_8);
        List<AgentEvent> events = new ArrayList<>();
        List<List<Message>> receivedHistory = new ArrayList<>();
        LanguageModel model = new LanguageModel() {
            @Override
            public Response chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> onText) {
                receivedHistory.add(List.copyOf(messages));
                if (receivedHistory.size() == 1) {
                    return toolCalls(
                            new AssistantMessage.ToolCall("one", "function", "read_file", "{\"path\":\"sample.txt\"}"),
                            new AssistantMessage.ToolCall("two", "function", "read_file", "{\"path\":\"missing.txt\"}"));
                }
                onText.accept("答案是 7391");
                return answer("答案是 7391");
            }
        };
        AgentRunner.Result result = new AgentRunner(model, "fake-model", 5, workingDirectory, events::add,
                System.err).run("读 sample.txt");
        assertEquals("success", result.status());
        assertEquals(2, result.steps());
        ToolResponseMessage toolResults = (ToolResponseMessage) receivedHistory.get(1)
                .get(receivedHistory.get(1).size() - 1);
        assertEquals(2, toolResults.getResponses().size());
        assertEquals("one", toolResults.getResponses().get(0).id());
        assertTrue(toolResults.getResponses().get(0).responseData().contains("7391"));
        assertEquals("two", toolResults.getResponses().get(1).id());
        assertTrue(toolResults.getResponses().get(1).responseData().startsWith("Error:"));
        assertTrue(events.stream().anyMatch(event -> event.type().equals("tool.call_failed")));
        assertTrue(events.stream().anyMatch(event -> event.type().equals("llm.token")));

        List<JsonNode> lines = Files.readAllLines(result.eventsPath(), StandardCharsets.UTF_8).stream()
                .map(JsonCodec::readTree).toList();
        assertEquals("run.started", lines.getFirst().get("type").stringValue());
        assertEquals("run.finished", lines.getLast().get("type").stringValue());
        assertTrue(lines.stream().allMatch(line -> result.runId().equals(line.get("run_id").stringValue())));
        assertTrue(lines.stream().anyMatch(line -> "tool.call_started".equals(line.get("type").stringValue())));
        assertTrue(lines.stream().anyMatch(line -> "tool.call_finished".equals(line.get("type").stringValue())));
        assertEquals("success", lines.getLast().get("status").stringValue());
    }

    @Test
    void stopsAtMaximumStepsInsteadOfLoopingForever() throws Exception {
        Files.writeString(workingDirectory.resolve("sample.txt"), "content", StandardCharsets.UTF_8);
        LanguageModel model = (messages, tools, onText) -> toolCalls(
                new AssistantMessage.ToolCall("one", "function", "read_file", "{\"path\":\"sample.txt\"}"));
        AgentRunner.Result result = new AgentRunner(model, "fake-model", 2, workingDirectory, ignored -> { },
                System.err).run("重复读取");
        assertEquals("failed", result.status());
        assertEquals("exceeded_max_steps", result.reason());
        assertEquals(2, result.steps());
    }

    @Test
    void modelFailureEndsRunWithoutLeakingExceptionText() throws Exception {
        LanguageModel model = (messages, tools, onText) -> { throw new IllegalStateException("test-only-key"); };
        AgentRunner.Result result = new AgentRunner(model, "fake-model", 5, workingDirectory, ignored -> { },
                System.err).run("测试失败");
        assertEquals("failed", result.status());
        assertEquals("llm_error", result.reason());
        String log = Files.readString(result.eventsPath(), StandardCharsets.UTF_8);
        assertFalse(log.contains("test-only-key"));
        assertTrue(log.contains("run.finished"));
    }

    @Test
    void truncatedModelResponseDoesNotBecomeASuccess() throws Exception {
        LanguageModel model = (messages, tools, onText) -> new LanguageModel.Response(
                new AssistantMessage("不完整的回答"), "max_tokens", LanguageModel.Usage.empty());
        AgentRunner.Result result = new AgentRunner(model, "fake-model", 5, workingDirectory, ignored -> { },
                System.err).run("测试截断");
        assertEquals("failed", result.status());
        assertEquals("llm_incomplete", result.reason());
    }

    private static LanguageModel.Response toolCalls(AssistantMessage.ToolCall... calls) {
        return new LanguageModel.Response(AssistantMessage.builder().content("").toolCalls(List.of(calls)).build(),
                "tool_use", LanguageModel.Usage.empty());
    }

    private static LanguageModel.Response answer(String text) {
        return new LanguageModel.Response(new AssistantMessage(text), "end_turn", LanguageModel.Usage.empty());
    }
}
