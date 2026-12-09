package com.rooot.common.transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rooot.common.protocol.JsonCodec;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class SocketClientTest {
    // 服务器故意先推送事件再响应请求；事件与对应的 Future 都必须收到正确内容。
    @Test
    void dispatchesEventBeforeMatchingResponse() throws Exception {
        try (ServerSocket server = new ServerSocket(0);
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var serverTask = executor.submit(() -> {
                try (var peer = server.accept();
                     var input = new BufferedReader(new InputStreamReader(peer.getInputStream(), StandardCharsets.UTF_8));
                     var output = new BufferedWriter(new OutputStreamWriter(peer.getOutputStream(), StandardCharsets.UTF_8))) {
                    String id = JsonCodec.readTree(input.readLine()).get("id").stringValue();
                    output.write(JsonCodec.write(Map.of("kind", "event", "event",
                            Map.of("type", "run.started", "run_id", "sample"))));
                    output.newLine();
                    output.write(JsonCodec.write(Map.of("jsonrpc", "2.0", "id", id,
                            "result", Map.of("run_id", "sample"))));
                    output.newLine();
                    output.flush();
                }
                return null;
            });
            try (SocketClient client = SocketClient.connect("127.0.0.1", server.getLocalPort())) {
                CountDownLatch event = new CountDownLatch(1);
                client.onEvent(value -> {
                    if ("run.started".equals(value.get("type").stringValue())) {
                        event.countDown();
                    }
                });
                assertEquals("sample", client.call("agent.run", Map.of()).get("run_id").stringValue());
                assertTrue(event.await(2, TimeUnit.SECONDS));
            }
            serverTask.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void disconnectCompletesPendingCalls() throws Exception {
        try (ServerSocket server = new ServerSocket(0);
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var serverTask = executor.submit(() -> {
                try (var peer = server.accept();
                     var input = new BufferedReader(new InputStreamReader(peer.getInputStream(), StandardCharsets.UTF_8))) {
                    input.readLine();
                }
                return null;
            });
            try (SocketClient client = SocketClient.connect("127.0.0.1", server.getLocalPort())) {
                assertThrows(java.io.IOException.class,
                        () -> client.call("core.ping", Map.of(), Duration.ofSeconds(5)));
                assertTrue(client.disconnected().isDone());
            }
            serverTask.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void longWaitEndsWhenConnectionClosesOrCallingThreadIsInterrupted() throws Exception {
        try (ServerSocket server = new ServerSocket(0);
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            CountDownLatch requestRead = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            var serverTask = executor.submit(() -> {
                try (var peer = server.accept();
                     var input = new BufferedReader(new InputStreamReader(peer.getInputStream(), StandardCharsets.UTF_8))) {
                    input.readLine();
                    requestRead.countDown();
                    release.await(5, TimeUnit.SECONDS);
                }
                return null;
            });
            try (SocketClient client = SocketClient.connect("127.0.0.1", server.getLocalPort())) {
                var observed = new java.util.concurrent.atomic.AtomicBoolean();
                Thread waiting = Thread.ofVirtual().start(() -> {
                    try { client.callUntilComplete("session.send_message", Map.of()); }
                    catch (java.io.IOException e) { observed.set(Thread.currentThread().isInterrupted()); }
                });
                assertTrue(requestRead.await(5, TimeUnit.SECONDS));
                waiting.interrupt();
                waiting.join(5000);
                assertTrue(observed.get());
                assertTrue(!waiting.isAlive());
            } finally {
                release.countDown();
            }
            serverTask.get(5, TimeUnit.SECONDS);
        }
        try (ServerSocket server = new ServerSocket(0);
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var serverTask = executor.submit(() -> {
                try (var peer = server.accept();
                     var input = new BufferedReader(new InputStreamReader(peer.getInputStream(), StandardCharsets.UTF_8))) {
                    input.readLine();
                }
                return null;
            });
            try (SocketClient client = SocketClient.connect("127.0.0.1", server.getLocalPort())) {
                assertThrows(java.io.IOException.class, () -> client.callUntilComplete("session.send_message", Map.of()));
            }
            serverTask.get(5, TimeUnit.SECONDS);
        }
    }
}
