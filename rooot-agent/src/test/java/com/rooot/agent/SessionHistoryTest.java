package com.rooot.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.rooot.agent.llm.LanguageModel;
import com.rooot.agent.session.SessionStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;

class SessionHistoryTest {
    @TempDir Path temp;

    @Test
    void secondTurnReceivesPriorToolCallsResultsAndSavedNotes() throws Exception {
        Path workspace = Files.createDirectory(temp.resolve("work"));
        Files.writeString(workspace.resolve("sample.txt"), "编号=7391", StandardCharsets.UTF_8);
        SessionStore store = new SessionStore(temp.resolve("sessions/sess-test"));
        AtomicInteger count = new AtomicInteger();
        LanguageModel model = (messages, tools, onText) -> {
            int call = count.incrementAndGet();
            if (call == 1) {
                assertTrue(tools.stream().anyMatch(t -> t.name().equals("note_save")));
                return new LanguageModel.Response(AssistantMessage.builder().content("").toolCalls(List.of(
                        new AssistantMessage.ToolCall("read-1", "function", "read_file", "{\"path\":\"sample.txt\"}"),
                        new AssistantMessage.ToolCall("note-1", "function", "note_save", "{\"content\":\"编号是7391\"}")))
                        .build(), "tool_use", LanguageModel.Usage.empty());
            }
            if (call == 3) {
                assertInstanceOf(SystemMessage.class, messages.getFirst());
                assertTrue(messages.getFirst().getText().contains("编号是7391"));
                assertEquals("读取并记住", messages.get(1).getText());
                AssistantMessage assistant = (AssistantMessage) messages.get(2);
                assertEquals("read-1", assistant.getToolCalls().getFirst().id());
                assertEquals("{\"path\":\"sample.txt\"}", assistant.getToolCalls().getFirst().arguments());
                ToolResponseMessage results = (ToolResponseMessage) messages.get(3);
                assertEquals("read-1", results.getResponses().getFirst().id());
                assertTrue(results.getResponses().getFirst().responseData().contains("7391"));
                assertEquals("note-1", results.getResponses().getLast().id());
                assertEquals("还记得吗", messages.getLast().getText());
            }
            onText.accept("记得");
            return new LanguageModel.Response(new AssistantMessage("记得"), "end_turn", LanguageModel.Usage.empty());
        };
        AgentRunner runner = new AgentRunner(model, "fake", 4, workspace, ignored -> { }, System.err);
        assertEquals("success", runner.run("读取并记住", AgentRunner.newRunId(), store, "sess-123456789abc").status());
        assertEquals("success", runner.run("还记得吗", AgentRunner.newRunId(), store, "sess-123456789abc").status());
        assertEquals(3, count.get());
        List<Message> history = store.load();
        assertEquals(6, history.size());
        assertEquals("编号是7391", store.notes().strip());
        assertEquals("还记得吗", history.get(4).getText());
    }

    @Test
    void recoversOnlyTheIncompleteTailBeforeAppendingTheNewUser() throws Exception {
        SessionStore store = new SessionStore(temp.resolve("recover"));
        store.append(new UserMessage("旧消息"));
        store.append(AssistantMessage.builder().content("").toolCalls(List.of(
                new AssistantMessage.ToolCall("call", "function", "read_file", "{}"))).build());
        Files.writeString(store.directory().resolve("thread.jsonl"), "{\"role\":", StandardCharsets.UTF_8,
                StandardOpenOption.APPEND);
        List<Message> recovered = store.load();
        assertEquals(1, recovered.size());
        assertEquals("旧消息", recovered.getFirst().getText());
        store.append(new UserMessage("新消息"));
        assertEquals(List.of("旧消息", "新消息"), store.load().stream().map(Message::getText).toList());
    }

    @Test
    void rejectsMismatchedToolResultWithoutDiscardingLaterData() throws Exception {
        SessionStore store = new SessionStore(temp.resolve("mismatch"));
        store.append(new UserMessage("开始"));
        store.append(AssistantMessage.builder().content("").toolCalls(List.of(
                new AssistantMessage.ToolCall("expected", "function", "read_file", "{}"))).build());
        store.append(ToolResponseMessage.builder().responses(List.of(
                new ToolResponseMessage.ToolResponse("wrong", "read_file", "result"))).build());
        store.append(new UserMessage("不能丢"));
        String before = Files.readString(store.directory().resolve("thread.jsonl"));
        assertThrows(IOException.class, store::load);
        assertEquals(before, Files.readString(store.directory().resolve("thread.jsonl")));
    }

    @Test
    void historyIsNotLimitedToTheFrameworksDefaultTwentyMessages() throws Exception {
        Path workspace = Files.createDirectory(temp.resolve("long-work"));
        SessionStore store = new SessionStore(temp.resolve("long-session"));
        for (int i = 0; i < 15; i++) {
            store.append(new UserMessage("用户-" + i));
            store.append(new AssistantMessage("助手-" + i));
        }
        LanguageModel model = (messages, tools, onText) -> {
            // 系统提示 + 30 条历史 + 当前用户消息，头尾都必须存在。
            assertEquals(32, messages.size());
            assertEquals("用户-0", messages.get(1).getText());
            assertEquals("助手-14", messages.get(30).getText());
            assertEquals("新的问题", messages.getLast().getText());
            return new LanguageModel.Response(new AssistantMessage("完成"), "end_turn", LanguageModel.Usage.empty());
        };
        AgentRunner runner = new AgentRunner(model, "fake", 1, workspace, ignored -> { }, System.err);
        assertEquals("success", runner.run("新的问题", AgentRunner.newRunId(), store, "sess-123456789abc").status());
        assertEquals(32, store.load().size());
    }
}
