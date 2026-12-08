package com.rooot.tui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.googlecode.lanterna.TerminalSize;
import com.googlecode.lanterna.screen.TerminalScreen;
import com.googlecode.lanterna.terminal.virtual.DefaultVirtualTerminal;
import com.rooot.common.config.RoootConfig;
import com.rooot.common.protocol.JsonCodec;
import com.rooot.common.transport.SocketClient;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class TuiStateTest {
    @Test
    void virtualTerminalShowsStatusEventsAndScrolls() throws Exception {
        TuiState state = new TuiState();
        state.status("connected");
        state.event(JsonCodec.readTree("{\"type\":\"run.started\",\"run_id\":\"r1\",\"goal\":\"hello\"}"));
        state.event(JsonCodec.readTree("{\"type\":\"llm.token\",\"token\":\"中文回答\"}"));
        assertTrue(state.view(10).lines().contains("中文回答"));
        state.event(JsonCodec.readTree("{\"type\":\"run.finished\",\"status\":\"success\",\"steps\":1}"));
        assertTrue(state.view(1).lines().getFirst().contains("success"));
        state.scroll(1);
        assertEquals("中文回答", state.view(1).lines().getFirst());

        DefaultVirtualTerminal terminal = new DefaultVirtualTerminal(new TerminalSize(60, 5));
        TerminalScreen screen = new TerminalScreen(terminal);
        screen.startScreen();
        try {
            RoootTui.render(screen, state);
            assertEquals('c', terminal.getCharacter(0, 0).getCharacter());
            String line = java.util.stream.IntStream.range(0, 40)
                    .mapToObj(x -> terminal.getCharacter(x, 1).getCharacterString())
                    .reduce("", String::concat);
            assertTrue(line.contains("run"), line);
        } finally {
            screen.stopScreen();
        }
    }

    // 服务器第一次订阅后主动断开；连接循环应在约 2 秒后重新订阅。
    @Test
    void reconnectsAndSubscribesAgain() throws Exception {
        try (ServerSocket server = new ServerSocket(0);
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            CountDownLatch secondConnection = new CountDownLatch(1);
            var serverTask = executor.submit(() -> {
                for (int attempt = 0; attempt < 2; attempt++) {
                    try (var peer = server.accept();
                         var in = new BufferedReader(new InputStreamReader(peer.getInputStream(), StandardCharsets.UTF_8));
                         var out = new BufferedWriter(new OutputStreamWriter(peer.getOutputStream(), StandardCharsets.UTF_8))) {
                        var request = JsonCodec.readTree(in.readLine());
                        assertEquals("event.subscribe", request.get("method").stringValue());
                        String id = request.get("id").stringValue();
                        out.write(JsonCodec.write(Map.of("jsonrpc", "2.0", "id", id,
                                "result", Map.of("subscription_id", "sub-test", "replayed_count", 0))));
                        out.newLine();
                        out.flush();
                        if (attempt == 1) {
                            secondConnection.countDown();
                            in.readLine();
                        }
                    }
                }
                return null;
            });
            RoootConfig config = new RoootConfig("127.0.0.1", server.getLocalPort(), RoootConfig.LogLevel.INFO,
                    Path.of("test.log"), RoootConfig.LogFormat.TEXT);
            TuiState state = new TuiState();
            AtomicBoolean stopping = new AtomicBoolean();
            AtomicReference<SocketClient> current = new AtomicReference<>();
            Thread network = Thread.ofVirtual().start(() -> RoootTui.connectionLoop(config, null,
                    Path.of("").toAbsolutePath(), state, stopping, current));
            try {
                assertTrue(secondConnection.await(10, TimeUnit.SECONDS));
            } finally {
                stopping.set(true);
                SocketClient client = current.get();
                if (client != null) {
                    client.close();
                }
                network.interrupt();
                network.join(5000);
            }
            serverTask.get(5, TimeUnit.SECONDS);
        }
    }
}
