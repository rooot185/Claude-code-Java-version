package com.rooot.core;

import static org.junit.jupiter.api.Assertions.*;

import com.rooot.agent.config.AgentConfig;
import com.rooot.agent.llm.LanguageModel;
import com.rooot.common.transport.SocketClient;
import com.rooot.common.trace.TraceSink;
import com.rooot.core.agent.AgentService;
import com.rooot.core.events.EventHub;
import com.rooot.core.rpc.RpcDispatcher;
import com.rooot.core.transport.SocketServer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.AssistantMessage;

class ContextCompactionIntegrationTest {
    @TempDir Path temp;

    @Test
    void manualCompactionIsLongRpcWithPerSessionLockAndRecoverableBackup() throws Exception {
        Path workspace = Files.createDirectory(temp.resolve("workspace"));
        Path sessions = temp.resolve("sessions");
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean failSummary = new AtomicBoolean();
        LanguageModel model = (messages, tools, text) -> {
            if (tools.isEmpty()) {
                if (failSummary.get()) return new LanguageModel.Response(new AssistantMessage(""), "end_turn", LanguageModel.Usage.empty());
                assertTrue(messages.getLast().getText().contains("特别关注路径"));
                started.countDown();
                if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("timeout");
                return new LanguageModel.Response(new AssistantMessage("六部分交接摘要"), "end_turn", LanguageModel.Usage.empty());
            }
            return new LanguageModel.Response(new AssistantMessage("普通回复"), "end_turn", LanguageModel.Usage.empty());
        };
        EventHub hub = new EventHub();
        AgentService service = new AgentService(hub,
                () -> new AgentConfig("test", "fake", "http://127.0.0.1", 2, 100L, 90, null, temp.resolve("home")),
                ignored -> model, TraceSink.NONE, false, false, sessions);
        RpcDispatcher dispatcher = new RpcDispatcher();
        dispatcher.register("core.ping", ignored -> Map.of("ok", true));
        dispatcher.register("session.create", service::create);
        dispatcher.register("session.send_message", service::send);
        dispatcher.register("session.compact", service::compact);
        dispatcher.register("session.get_history", service::history);
        dispatcher.register("session.close", service::closeSession);
        dispatcher.registerConnected("event.subscribe", hub::subscribe);
        SocketServer server = new SocketServer("127.0.0.1", 0, dispatcher, hub::unsubscribe);
        server.start();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor();
             SocketClient client = SocketClient.connect("127.0.0.1", server.localPort());
             SocketClient other = SocketClient.connect("127.0.0.1", server.localPort())) {
            String session = client.call("session.create", Map.of("workspace", workspace.toString())).get("session_id").stringValue();
            String another = other.call("session.create", Map.of("workspace", workspace.toString())).get("session_id").stringValue();
            client.callUntilComplete("session.send_message", Map.of("session_id", session, "content", "原问题"));
            Path thread = sessions.resolve(session).resolve("thread.jsonl");
            String original = Files.readString(thread);
            var pending = executor.submit(() -> client.callUntilComplete("session.compact",
                    Map.of("session_id", session, "focus", "特别关注路径")));
            assertTrue(started.await(8, TimeUnit.SECONDS));
            assertTrue(client.call("core.ping", Map.of()).get("ok").asBoolean());
            var busy = assertThrows(SocketClient.RemoteRpcException.class, () -> client.call("session.send_message",
                    Map.of("session_id", session, "content", "不能插入")));
            assertEquals(-32012, busy.code());
            other.callUntilComplete("session.send_message", Map.of("session_id", another, "content", "其他会话"));
            assertEquals(original, Files.readString(thread));
            release.countDown();
            var result = pending.get(10, TimeUnit.SECONDS);
            assertEquals("compacted", result.get("status").stringValue());
            Path backup = sessions.resolve(session).resolve(result.get("backup_file").stringValue());
            assertEquals(original, Files.readString(backup));
            assertTrue(Files.readString(thread).contains("六部分交接摘要"));
            assertEquals(2, client.call("session.get_history", Map.of("session_id", session)).get("messages").size());

            String beforeFailure = Files.readString(thread);
            failSummary.set(true);
            var failed = assertThrows(SocketClient.RemoteRpcException.class, () -> client.callUntilComplete(
                    "session.compact", Map.of("session_id", session)));
            assertEquals(-32016, failed.code());
            assertEquals(beforeFailure, Files.readString(thread));
        } finally { release.countDown(); server.stop(); service.close(); }
    }
}
