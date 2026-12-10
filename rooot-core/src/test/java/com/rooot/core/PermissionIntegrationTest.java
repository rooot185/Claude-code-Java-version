package com.rooot.core;

import static org.junit.jupiter.api.Assertions.*;

import com.rooot.agent.config.AgentConfig;
import com.rooot.agent.llm.LanguageModel;
import com.rooot.common.trace.TraceSink;
import com.rooot.common.transport.SocketClient;
import com.rooot.core.agent.AgentService;
import com.rooot.core.events.EventHub;
import com.rooot.core.rpc.RpcDispatcher;
import com.rooot.core.transport.SocketServer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.AssistantMessage;
import tools.jackson.databind.JsonNode;

/** 模型是假的，Socket、审批、工具执行和会话线程全部使用真实实现。 */
class PermissionIntegrationTest {
    @TempDir Path temp;

    @Test void callerCanApproveWhileLongRpcWaitsAndOtherClientCannot() throws Exception {
        Path workspace = Files.createDirectory(temp.resolve("workspace"));
        AtomicInteger calls = new AtomicInteger();
        LanguageModel model = (messages, tools, onText) -> {
            if (calls.getAndIncrement() == 0) {
                var call = new AssistantMessage.ToolCall("model-id", "function", "write_file",
                        "{\"path\":\"result.txt\",\"content\":\"approved\"}");
                return new LanguageModel.Response(AssistantMessage.builder().content("").toolCalls(List.of(call)).build(),
                        "tool_use", LanguageModel.Usage.empty());
            }
            return new LanguageModel.Response(new AssistantMessage("done"), "end_turn", LanguageModel.Usage.empty());
        };
        EventHub hub = new EventHub();
        AgentService service = new AgentService(hub,
                () -> new AgentConfig("fake", "fake", "http://localhost", 4), ignored -> model,
                TraceSink.NONE, false, false, temp.resolve("sessions"));
        RpcDispatcher dispatcher = new RpcDispatcher();
        dispatcher.registerConnected("session.create", service::create);
        dispatcher.registerConnected("session.send_message", service::send);
        dispatcher.registerConnected("permission.respond", service::respond);
        dispatcher.registerConnected("event.subscribe", hub::subscribe);
        SocketServer server = new SocketServer("127.0.0.1", 0, dispatcher, c -> {
            hub.unsubscribe(c); service.disconnect(c);
        });
        server.start();
        try (SocketClient first = SocketClient.connect("127.0.0.1", server.localPort());
             SocketClient foreign = SocketClient.connect("127.0.0.1", server.localPort());
             var workers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            String sid = first.call("session.create", Map.of("workspace", workspace.toString())).get("session_id").stringValue();
            LinkedBlockingQueue<JsonNode> events = new LinkedBlockingQueue<>();
            first.onEvent(events::offer);
            first.call("event.subscribe", Map.of("topics", List.of("*"), "scope", "session:" + sid));
            var run = workers.submit(() -> first.callUntilComplete("session.send_message", Map.of("session_id", sid, "content", "write")));
            JsonNode prompt = null;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (System.nanoTime() < deadline && prompt == null) {
                JsonNode event = events.poll(1, TimeUnit.SECONDS);
                if (event != null && "permission.requested".equals(event.get("type").stringValue())) prompt = event;
            }
            assertNotNull(prompt);
            assertFalse(Files.exists(workspace.resolve("result.txt")));
            Map<String, Object> answer = Map.of("session_id", sid, "request_id", prompt.get("request_id").stringValue(), "decision", "allow_once");
            assertThrows(SocketClient.RemoteRpcException.class, () -> foreign.call("permission.respond", answer));
            assertTrue(first.call("permission.respond", answer).get("accepted").asBoolean());
            run.get(10, TimeUnit.SECONDS);
            assertEquals("approved", Files.readString(workspace.resolve("result.txt")));
            assertThrows(SocketClient.RemoteRpcException.class, () -> first.call("permission.respond", answer));
        } finally { server.stop(); service.close(); }
    }
}
