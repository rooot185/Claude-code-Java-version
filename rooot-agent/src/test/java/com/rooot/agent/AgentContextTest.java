package com.rooot.agent;

import static org.junit.jupiter.api.Assertions.*;

import com.rooot.agent.context.ContextHistory;
import com.rooot.agent.context.ContextWindowResolver.Window;
import com.rooot.agent.event.AgentEvent;
import com.rooot.agent.llm.LanguageModel;
import com.rooot.agent.session.SessionStore;
import com.rooot.agent.tool.ToolAuthorization;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;

class AgentContextTest {
    @TempDir Path temp;

    @Test
    void memoryComesFromUserHomeActualWorkspaceAndCurrentSessionInOrder() throws Exception {
        Path home = Files.createDirectories(temp.resolve("home/.rooot"));
        Path workspace = Files.createDirectories(temp.resolve("project/.rooot"));
        Files.writeString(home.resolve("context.md"), "全局记忆", StandardCharsets.UTF_8);
        Files.writeString(workspace.resolve("context.md"), "项目记忆", StandardCharsets.UTF_8);
        SessionStore store = new SessionStore(temp.resolve("different-session-root/session"));
        store.saveNote("会话笔记");
        LanguageModel model = (messages, tools, onText) -> {
            String system = messages.getFirst().getText();
            assertTrue(system.indexOf("全局记忆") < system.indexOf("项目记忆"));
            assertTrue(system.indexOf("项目记忆") < system.indexOf("会话笔记"));
            assertEquals(system.indexOf("项目记忆"), system.lastIndexOf("项目记忆"));
            return answer("完成", LanguageModel.Usage.empty());
        };
        assertEquals("success", runner(model, workspace.getParent(), home.getParent(), ignored -> { }, 90)
                .run("你好", AgentRunner.newRunId(), store, "sess-123456789abc").status());
        Files.delete(home.resolve("context.md"));
        Files.delete(workspace.resolve("context.md"));
        assertDoesNotThrow(() -> com.rooot.agent.context.ContextMemory.appendTo("base", home.getParent(),
                workspace.getParent(), store));
    }

    @Test
    void truncatesOnlyHistoryCopyAtUnicodeBoundaries() throws Exception {
        SessionStore store = new SessionStore(temp.resolve("session"));
        store.append(new UserMessage("读取"));
        store.append(toolCall("a", "file.txt"));
        String exact = "字".repeat(8_000);
        String longText = "字".repeat(3_999) + "😀" + "后".repeat(4_001);
        var source = ToolResponseMessage.builder().responses(List.of(
                new ToolResponseMessage.ToolResponse("a", "read_file", longText))).build();
        store.append(source);
        String raw = Files.readString(store.directory().resolve("thread.jsonl"));
        var prepared = ContextHistory.prepare(store.load());
        String truncated = ((ToolResponseMessage) prepared.getLast()).getResponses().getFirst().responseData();
        assertTrue(truncated.startsWith("字".repeat(3_999) + "😀\n[工具结果已省略"));
        assertFalse(truncated.contains("后"));
        assertEquals(raw, Files.readString(store.directory().resolve("thread.jsonl")));
        assertEquals(longText, ((ToolResponseMessage) store.load().getLast()).getResponses().getFirst().responseData());
        var boundary = ToolResponseMessage.builder().responses(List.of(
                new ToolResponseMessage.ToolResponse("b", "read_file", exact))).build();
        assertEquals(exact, ((ToolResponseMessage) ContextHistory.prepare(List.of(boundary)).getFirst())
                .getResponses().getFirst().responseData());
    }

    @Test
    void automaticCompactionCountsCacheAndLeavesEveryOriginalMessageForNextTurn() throws Exception {
        Path workspace = Files.createDirectory(temp.resolve("work"));
        Files.writeString(workspace.resolve("file.txt"), "中".repeat(8_001));
        Files.writeString(workspace.resolve("other.txt"), "other");
        SessionStore store = new SessionStore(temp.resolve("sessions/sess"));
        List<AgentEvent> events = new ArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        List<List<Message>> received = new ArrayList<>();
        LanguageModel model = (messages, tools, onText) -> {
            received.add(List.copyOf(messages));
            int call = calls.incrementAndGet();
            if (call == 1) return new LanguageModel.Response(AssistantMessage.builder().content("").toolCalls(List.of(
                    new AssistantMessage.ToolCall("a", "function", "read_file", "{\"path\":\"file.txt\"}"),
                    new AssistantMessage.ToolCall("b", "function", "read_file", "{\"path\":\"other.txt\"}"))).build(), "tool_use",
                    new LanguageModel.Usage(30, 1, 40, 20));
            if (call == 2) {
                assertTrue(tools.isEmpty());
                assertTrue(messages.getLast().getText().contains("file.txt"));
                assertTrue(messages.getLast().getText().contains("other.txt"));
                return answer("目标和重要文件的摘要", LanguageModel.Usage.empty());
            }
            assertInstanceOf(UserMessage.class, messages.getLast());
            assertTrue(messages.getLast().getText().contains("目标和重要文件的摘要"));
            assertTrue(messages.getLast().getText().contains("继续完成用户的原始请求"));
            return answer("本轮完成", new LanguageModel.Usage(20, 2, 0, 0));
        };
        assertEquals("success", runner(model, workspace, null, events::add, 90)
                .run("读取文件", AgentRunner.newRunId(), store, "sess-123456789abc").status());
        assertEquals(3, calls.get());
        var usage = events.stream().filter(e -> e.type().equals("context.usage")).findFirst().orElseThrow();
        assertEquals(90L, usage.fields().get("input_tokens_total"));
        assertEquals(90.0, usage.fields().get("percentage"));
        assertTrue(events.stream().anyMatch(e -> e.type().equals("context.compacted")));
        try (var files = Files.list(store.directory())) {
            assertEquals(1, files.filter(p -> p.getFileName().toString().startsWith("summary_")).count());
        }
        List<Message> raw = store.load();
        assertEquals(4, raw.size());
        assertEquals("中".repeat(8_001), ((ToolResponseMessage) raw.get(2)).getResponses().getFirst().responseData());
        assertEquals("b", ((ToolResponseMessage) raw.get(2)).getResponses().get(1).id());
        LanguageModel next = (messages, tools, onText) -> {
            assertEquals("a", ((AssistantMessage) messages.get(2)).getToolCalls().getFirst().id());
            assertEquals("b", ((AssistantMessage) messages.get(2)).getToolCalls().get(1).id());
            assertEquals("other", ((ToolResponseMessage) messages.get(3)).getResponses().get(1).responseData());
            String tool = ((ToolResponseMessage) messages.get(3)).getResponses().getFirst().responseData();
            assertTrue(tool.startsWith("中".repeat(4_000) + "\n[工具结果已省略"));
            assertTrue(messages.stream().noneMatch(m -> m.getText() != null && m.getText().contains("目标和重要文件的摘要")));
            return answer("下一轮", LanguageModel.Usage.empty());
        };
        assertEquals("success", runner(next, workspace, null, ignored -> { }, 90)
                .run("继续", AgentRunner.newRunId(), store, "sess-123456789abc").status());
        assertEquals(6, store.load().size());
        assertEquals("中".repeat(8_001), ((ToolResponseMessage) store.load().get(2)).getResponses().getFirst().responseData());
    }

    @Test
    void belowThresholdOrDisabledKeepsFreshToolResultUntruncated() throws Exception {
        for (int threshold : List.of(90, 0)) {
            Path workspace = Files.createDirectory(temp.resolve("work-" + threshold));
            Files.writeString(workspace.resolve("file.txt"), "x".repeat(8_001));
            SessionStore store = new SessionStore(temp.resolve("session-" + threshold));
            AtomicInteger calls = new AtomicInteger();
            LanguageModel model = (messages, tools, onText) -> {
                assertFalse(tools.isEmpty(), "本例不应触发摘要请求");
                if (calls.incrementAndGet() == 1) return new LanguageModel.Response(toolCall("a", "file.txt"),
                        "tool_use", new LanguageModel.Usage(threshold == 0 ? 100 : 89, 0, 0, 0));
                assertEquals("x".repeat(8_001), ((ToolResponseMessage) messages.getLast())
                        .getResponses().getFirst().responseData());
                return answer("ok", LanguageModel.Usage.empty());
            };
            assertEquals("success", runner(model, workspace, null, ignored -> { }, threshold)
                    .run("读", AgentRunner.newRunId(), store, "sess-123456789abc").status());
            assertEquals(2, calls.get());
        }
    }

    @Test
    void failedOrIncompleteSummaryKeepsContextAndWarnsWithoutLeakingException() throws Exception {
        for (String failure : List.of("exception", "empty", "incomplete")) {
            Path workspace = Files.createDirectory(temp.resolve("work-" + failure));
            Files.writeString(workspace.resolve("file.txt"), "kept");
            SessionStore store = new SessionStore(temp.resolve("session-" + failure));
            List<AgentEvent> events = new ArrayList<>();
            AtomicInteger calls = new AtomicInteger();
            LanguageModel model = (messages, tools, onText) -> {
                int call = calls.incrementAndGet();
                if (call == 1) return new LanguageModel.Response(toolCall("a", "file.txt"), "tool_use",
                        new LanguageModel.Usage(90, 0, 0, 0));
                if (call == 2) {
                    if (failure.equals("exception")) throw new IllegalStateException("private-key");
                    return new LanguageModel.Response(new AssistantMessage(failure.equals("empty") ? "" : "partial"),
                            failure.equals("incomplete") ? "max_tokens" : "end_turn", LanguageModel.Usage.empty());
                }
                assertInstanceOf(ToolResponseMessage.class, messages.getLast());
                return answer("ok", LanguageModel.Usage.empty());
            };
            assertEquals("success", runner(model, workspace, null, events::add, 90)
                    .run("读", AgentRunner.newRunId(), store, "sess-123456789abc").status());
            assertTrue(events.stream().anyMatch(e -> e.type().equals("context.compaction_failed")));
            assertFalse(events.toString().contains("private-key"));
            assertEquals(4, store.load().size());
        }
    }

    @Test
    void failedSummaryFileWriteContinuesWithOriginalHistory() throws Exception {
        Path workspace = Files.createDirectory(temp.resolve("write-failure-work"));
        Files.writeString(workspace.resolve("file.txt"), "original");
        Path directory = temp.resolve("write-failure-session");
        Path moved = temp.resolve("temporarily-moved-session");
        SessionStore store = new SessionStore(directory);
        AtomicInteger calls = new AtomicInteger();
        List<AgentEvent> events = new ArrayList<>();
        LanguageModel model = (messages, tools, onText) -> {
            int call = calls.incrementAndGet();
            if (call == 1) return new LanguageModel.Response(toolCall("a", "file.txt"), "tool_use",
                    new LanguageModel.Usage(90, 0, 0, 0));
            if (call == 2) {
                // 临时让摘要目录变成普通文件，逼出文件写入失败；事件监听器会立即恢复目录。
                Files.move(directory, moved);
                Files.writeString(directory, "blocking file");
                return answer("非空摘要", LanguageModel.Usage.empty());
            }
            assertInstanceOf(ToolResponseMessage.class, messages.getLast());
            return answer("继续成功", LanguageModel.Usage.empty());
        };
        var listener = (java.util.function.Consumer<AgentEvent>) event -> {
            events.add(event);
            if (event.type().equals("context.compaction_failed")) {
                try { Files.delete(directory); Files.move(moved, directory); }
                catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
            }
        };
        assertEquals("success", runner(model, workspace, null, listener, 90)
                .run("读取", AgentRunner.newRunId(), store, "sess-123456789abc").status());
        assertTrue(events.stream().anyMatch(e -> e.type().equals("context.compaction_failed")));
        assertEquals(4, store.load().size());
        assertEquals("original", ((ToolResponseMessage) store.load().get(2)).getResponses().getFirst().responseData());
    }

    @Test
    void missingUsageIsUnknownRatherThanInventedZeroPercent() throws Exception {
        Path workspace = Files.createDirectory(temp.resolve("unknown-work"));
        List<AgentEvent> events = new ArrayList<>();
        LanguageModel model = (messages, tools, onText) -> answer("ok", LanguageModel.Usage.empty());
        runner(model, workspace, null, events::add, 90).run("hello");
        AgentEvent usage = events.stream().filter(e -> e.type().equals("context.usage")).findFirst().orElseThrow();
        assertEquals(false, usage.fields().get("known"));
        assertFalse(usage.fields().containsKey("percentage"));
    }

    private AgentRunner runner(LanguageModel model, Path workspace, Path home,
                               java.util.function.Consumer<AgentEvent> events, int threshold) {
        return new AgentRunner(model, "fake", 2, workspace, events, System.err, new Object(),
                ToolAuthorization.ALLOW_ALL, home, new Window(100, "configured"), threshold);
    }
    private static AssistantMessage toolCall(String id, String path) {
        return AssistantMessage.builder().content("").toolCalls(List.of(
                new AssistantMessage.ToolCall(id, "function", "read_file", "{\"path\":\"" + path + "\"}"))).build();
    }
    private static LanguageModel.Response answer(String text, LanguageModel.Usage usage) {
        return new LanguageModel.Response(new AssistantMessage(text), "end_turn", usage);
    }
}
