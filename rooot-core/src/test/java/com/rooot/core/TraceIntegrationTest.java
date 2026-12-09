package com.rooot.core;

import static org.junit.jupiter.api.Assertions.*;

import com.rooot.agent.config.AgentConfig;
import com.rooot.agent.llm.LanguageModel;
import com.rooot.common.protocol.JsonCodec;
import com.rooot.common.trace.TraceWriter;
import com.rooot.common.transport.SocketClient;
import com.rooot.core.agent.AgentService;
import com.rooot.core.events.EventHub;
import com.rooot.core.rpc.RpcDispatcher;
import com.rooot.core.transport.SocketServer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.AssistantMessage;
import tools.jackson.databind.JsonNode;

/** 模拟模型不联网，但 Core、Socket、Agent 和 trace 都走真实代码路径。 */
class TraceIntegrationTest {
    @TempDir Path temp;

    @Test
    void recordsFiveDirectionsAndExecutesPlanningToolsAcrossSocket() throws Exception {
        Path workspace = Files.createDirectory(temp.resolve("workspace"));
        Files.writeString(workspace.resolve("input.txt"), "来自文件的内容", StandardCharsets.UTF_8);
        Path traceFile = temp.resolve("traces/daemon.jsonl");
        TraceWriter trace = new TraceWriter(traceFile, true, System.err);
        EventHub hub = new EventHub(trace);
        RpcDispatcher dispatcher = new RpcDispatcher(trace);
        AtomicInteger calls = new AtomicInteger();
        LanguageModel model = (messages, tools, onText) -> {
            if (calls.getAndIncrement() == 0) {
                return new LanguageModel.Response(AssistantMessage.builder().content("").toolCalls(List.of(
                        call("1", "task_create", "{\"subject\":\"读文件\"}"),
                        call("2", "task_create", "{\"subject\":\"写报告\",\"blocked_by\":[1]}"),
                        call("3", "task_get", "{\"task_id\":2}"),
                        call("4", "task_list", "{}"),
                        call("5", "task_update", "{\"task_id\":1,\"status\":\"completed\"}"),
                        call("6", "read_file", "{\"path\":\"input.txt\"}"),
                        call("7", "write_file", "{\"path\":\"report.txt\",\"content\":\"完成\"}"),
                        call("8", "bash", "{\"command\":\"printf safe-command\",\"timeout\":3}")))
                        .build(), "tool_use", LanguageModel.Usage.empty());
            }
            onText.accept("完成");
            return new LanguageModel.Response(new AssistantMessage("完成"), "end_turn", LanguageModel.Usage.empty());
        };
        AgentService agent = new AgentService(hub,
                () -> new AgentConfig("fake-api-key", "fake-model", "https://example.invalid", 8),
                ignored -> model, trace, true, true, temp.resolve("sessions"));
        dispatcher.register("agent.run", agent::start);
        dispatcher.registerConnected("event.subscribe", hub::subscribe);
        SocketServer server = new SocketServer("127.0.0.1", 0, dispatcher, hub::unsubscribe, trace);
        server.start();
        String runId;
        List<JsonNode> events = new ArrayList<>();
        try (SocketClient client = SocketClient.connect("127.0.0.1", server.localPort())) {
            LinkedBlockingQueue<JsonNode> received = new LinkedBlockingQueue<>();
            client.onEvent(received::offer);
            client.call("event.subscribe", Map.of("topics", List.of("run.*", "step.*", "tool.*", "llm.*"),
                    "scope", "global"));
            runId = client.call("agent.run", Map.of("goal", "规划并处理文件", "workspace", workspace.toString()))
                    .get("run_id").stringValue();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (System.nanoTime() < deadline) {
                JsonNode event = received.poll(1, TimeUnit.SECONDS);
                if (event == null || !runId.equals(event.get("run_id").stringValue())) continue;
                events.add(event);
                if ("run.finished".equals(event.get("type").stringValue())) break;
            }
            assertFalse(events.isEmpty());
            assertEquals("run.finished", events.getLast().get("type").stringValue());
            assertEquals("success", events.getLast().get("status").stringValue());
            assertTrue(events.stream().anyMatch(event -> "tool.call_finished".equals(event.get("type").stringValue())
                    && event.get("output") != null && event.get("output").stringValue().contains("safe-command")));
            assertTrue(events.stream().anyMatch(event -> "tool.call_finished".equals(event.get("type").stringValue())
                    && "task_get".equals(event.get("tool_name").stringValue())
                    && event.get("output").stringValue().contains("写报告")));
            assertTrue(events.stream().anyMatch(event -> "tool.call_finished".equals(event.get("type").stringValue())
                    && "task_list".equals(event.get("tool_name").stringValue())
                    && event.get("output").stringValue().contains("blocked by: [1]")));
            assertEquals("完成", Files.readString(workspace.resolve("report.txt")));
            JsonNode task2 = JsonCodec.readTree(Files.readString(workspace.resolve("runs").resolve(runId)
                    .resolve(".tasks/task_2.json")));
            assertTrue(task2.get("blocked_by").isEmpty());
        } finally {
            server.stop();
            agent.close();
            trace.close();
        }
        String all = Files.readString(traceFile, StandardCharsets.UTF_8);
        List<JsonNode> records = all.lines().map(JsonCodec::readTree).toList();
        assertEquals(Set.of("CLIENT→CORE", "CORE→CLIENT", "CORE", "CORE→LLM", "LLM→CORE"),
                records.stream().map(record -> record.get("direction").stringValue()).collect(java.util.stream.Collectors.toSet()));
        assertEquals(Set.of("ipc", "event", "llm"),
                records.stream().map(record -> record.get("layer").stringValue()).collect(java.util.stream.Collectors.toSet()));
        assertTrue(records.stream().anyMatch(record -> "command".equals(record.get("kind").stringValue())
                && record.get("run_id").isNull()));
        assertTrue(records.stream().anyMatch(record -> "api_call".equals(record.get("kind").stringValue())
                && runId.equals(record.get("run_id").stringValue())
                && JsonCodec.write(record).contains("来自文件的内容")));
        assertFalse(all.contains("fake-api-key"));
    }

    private static AssistantMessage.ToolCall call(String id, String name, String args) {
        return new AssistantMessage.ToolCall(id, "function", name, args);
    }
}
