package com.rooot.core;

import static org.junit.jupiter.api.Assertions.*;

import com.rooot.agent.config.AgentConfig;
import com.rooot.agent.llm.LanguageModel;
import com.rooot.agent.session.SessionStore;
import com.rooot.common.protocol.JsonCodec;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;

class SessionIntegrationTest {
    @TempDir Path temp;

    @Test
    void invalidIdsAndOversizedHistoryProduceExplicitErrors() throws Exception {
        Path workspace = Files.createDirectory(temp.resolve("validation-work"));
        Path root = temp.resolve("validation-sessions");
        LanguageModel model = (messages, tools, onText) -> new LanguageModel.Response(
                new AssistantMessage("ok"), "end_turn", LanguageModel.Usage.empty());
        try (AgentService service = new AgentService(new EventHub(),
                () -> new AgentConfig("fake", "fake", "http://localhost", 4), ignored -> model,
                TraceSink.NONE, false, false, root)) {
            assertThrows(com.rooot.core.rpc.InvalidParamsException.class, () -> service.create(
                    JsonCodec.readTree("{\"workspace\":\"relative\"}")));
            var created = service.create(JsonCodec.readTree(JsonCodec.write(Map.of("workspace", workspace.toString()))));
            String sid = (String) created.get("session_id");
            assertEquals("active", created.get("status"));
            assertThrows(com.rooot.core.rpc.InvalidParamsException.class, () -> service.history(
                    JsonCodec.readTree("{\"session_id\":\"../bad\"}")));
            SessionStore store = new SessionStore(root.resolve(sid));
            store.append(new UserMessage("x".repeat(910_000)));
            var error = assertThrows(com.rooot.core.rpc.RpcException.class, () -> service.history(
                    JsonCodec.readTree(JsonCodec.write(Map.of("session_id", sid)))));
            assertEquals(-32013, error.code());
            assertTrue(Files.size(root.resolve(sid).resolve("thread.jsonl")) > 900_000);
        }
    }

    /** 真实 Socket + 模拟模型：验证长 RPC、同连接拒绝并发和会话过滤。 */
    @Test
    void sessionsAreIndependentAndLongRequestKeepsStreaming() throws Exception {
        Path workspace = Files.createDirectory(temp.resolve("work"));
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        LanguageModel model = (messages, tools, onText) -> {
            String goal = messages.getLast().getText();
            onText.accept("流:" + goal);
            if (goal.equals("slow")) {
                started.countDown();
                if (!release.await(35, TimeUnit.SECONDS)) throw new IllegalStateException("test timed out");
            }
            return new LanguageModel.Response(new AssistantMessage("回答:" + goal), "end_turn", LanguageModel.Usage.empty());
        };
        EventHub hub = new EventHub();
        AgentService service = new AgentService(hub, () -> new AgentConfig("fake", "fake", "http://localhost", 4),
                ignored -> model, TraceSink.NONE, false, false, temp.resolve("sessions"));
        RpcDispatcher dispatcher = new RpcDispatcher();
        dispatcher.register("core.ping", ignored -> Map.of("ok", true));
        dispatcher.register("agent.run", service::start);
        dispatcher.register("session.create", service::create);
        dispatcher.register("session.send_message", service::send);
        dispatcher.register("session.get_history", service::history);
        dispatcher.register("session.close", service::closeSession);
        dispatcher.registerConnected("event.subscribe", hub::subscribe);
        SocketServer server = new SocketServer("127.0.0.1", 0, dispatcher, hub::unsubscribe);
        server.start();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor();
             SocketClient first = SocketClient.connect("127.0.0.1", server.localPort());
             SocketClient second = SocketClient.connect("127.0.0.1", server.localPort())) {
            String sid1 = first.call("session.create", Map.of("workspace", workspace.toString())).get("session_id").stringValue();
            String sid2 = first.call("session.create", Map.of("workspace", workspace.toString())).get("session_id").stringValue();
            LinkedBlockingQueue<tools.jackson.databind.JsonNode> firstEvents = new LinkedBlockingQueue<>();
            LinkedBlockingQueue<tools.jackson.databind.JsonNode> secondEvents = new LinkedBlockingQueue<>();
            first.onEvent(firstEvents::offer);
            second.onEvent(secondEvents::offer);
            first.call("event.subscribe", Map.of("topics", List.of("*"), "scope", "session:" + sid1));
            second.call("event.subscribe", Map.of("topics", List.of("*"), "scope", "session:" + sid2));

            var slow = executor.submit(() -> first.callUntilComplete("session.send_message",
                    Map.of("session_id", sid1, "content", "slow")));
            assertTrue(started.await(10, TimeUnit.SECONDS));
            var sameConnection = assertThrows(SocketClient.RemoteRpcException.class, () -> first.call(
                    "session.send_message", Map.of("session_id", sid1, "content", "blocked")));
            assertEquals(-32012, sameConnection.code());
            var otherConnection = assertThrows(SocketClient.RemoteRpcException.class, () -> second.call(
                    "session.send_message", Map.of("session_id", sid1, "content", "blocked")));
            assertEquals(-32012, otherConnection.code());
            assertTrue(first.call("core.ping", Map.of()).get("ok").asBoolean());
            var other = second.callUntilComplete("session.send_message", Map.of("session_id", sid2, "content", "other"));
            String otherRun = other.get("run_id").stringValue();
            String oneShot = first.call("agent.run", Map.of("goal", "parallel", "workspace", workspace.toString()))
                    .get("run_id").stringValue();
            assertNotEquals(otherRun, oneShot);

            // 原客户端 15 秒即超时；这里确实跨过该时间，且流式 token 已经到达。
            boolean sawToken = false;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline && !sawToken) {
                var event = firstEvents.poll(1, TimeUnit.SECONDS);
                sawToken = event != null && event.get("type").stringValue().equals("llm.token");
            }
            assertTrue(sawToken);
            Thread.sleep(16_000);
            assertFalse(slow.isDone());
            assertTrue(secondEvents.stream().allMatch(event -> sid2.equals(event.get("session_id").stringValue())));
            release.countDown();
            String slowRun = slow.get(10, TimeUnit.SECONDS).get("run_id").stringValue();
            assertTrue(Files.isRegularFile(workspace.resolve("runs").resolve(slowRun).resolve("events.jsonl")));
            var history = first.call("session.get_history", Map.of("session_id", sid1)).get("messages");
            assertEquals(2, history.size());
            assertEquals("slow", history.get(0).get("content").stringValue());
            assertEquals("closed", first.call("session.close", Map.of("session_id", sid1)).get("status").stringValue());
            var closed = assertThrows(SocketClient.RemoteRpcException.class, () -> first.callUntilComplete(
                    "session.send_message", Map.of("session_id", sid1, "content", "later")));
            assertEquals(-32011, closed.code());
            assertTrue(Files.isRegularFile(temp.resolve("sessions").resolve(sid1).resolve("thread.jsonl")));
            try (AgentService restarted = new AgentService(new EventHub(),
                    () -> new AgentConfig("fake", "fake", "http://localhost", 4), ignored -> model,
                    TraceSink.NONE, false, false, temp.resolve("sessions"))) {
                var lost = assertThrows(com.rooot.core.rpc.RpcException.class, () -> restarted.history(
                        JsonCodec.readTree(JsonCodec.write(Map.of("session_id", sid1)))));
                assertEquals(-32010, lost.code());
            }
        } finally {
            release.countDown();
            server.stop();
            service.close();
        }
    }
}
