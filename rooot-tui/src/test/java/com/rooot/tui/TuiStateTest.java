package com.rooot.tui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.googlecode.lanterna.TerminalSize;
import com.googlecode.lanterna.input.DefaultKeyDecodingProfile;
import com.googlecode.lanterna.input.InputDecoder;
import com.googlecode.lanterna.input.KeyType;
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
    void contextStatusShowsLastUsageAndInvalidatesItAfterCompaction() {
        TuiState state = new TuiState();
        state.status("connected");
        state.event(JsonCodec.readTree("{\"type\":\"context.usage\",\"known\":true,\"percentage\":91.25,\"window_source\":\"service\"}"));
        assertTrue(state.view(10).status().contains("91.3%"));
        state.event(JsonCodec.readTree("{\"type\":\"context.compacted\",\"mode\":\"auto\"}"));
        assertTrue(state.view(10).status().contains("待下次请求统计"));
        assertTrue(state.view(10).lines().stream().anyMatch(line -> line.contains("压缩完成")));
        state.event(JsonCodec.readTree("{\"type\":\"context.usage\",\"known\":false,\"window_source\":\"fallback_estimate\"}"));
        assertTrue(state.view(10).status().contains("用量未知"));
    }
    @Test
    void permissionCardTracksChoiceAndResolution() {
        TuiState state = new TuiState();
        state.event(JsonCodec.readTree("{\"type\":\"permission.requested\",\"run_id\":\"r\",\"request_id\":\"p\",\"tool_name\":\"bash\",\"params\":{\"command\":\"echo hi\"}}"));
        assertEquals("p", state.approval().get("request_id").stringValue());
        assertTrue(state.view(10).lines().stream().anyMatch(line -> line.contains("echo hi")));
        state.moveApproval(1);
        assertEquals("always_allow", state.approvalDecision());
        state.event(JsonCodec.readTree("{\"type\":\"permission.resolved\",\"run_id\":\"r\",\"request_id\":\"p\",\"decision\":\"allow_once\"}"));
        assertEquals(null, state.approval());
        assertTrue(state.view(10).lines().stream().anyMatch(line -> line.contains("allow_once")));
        state.event(JsonCodec.readTree("{\"type\":\"permission.requested\",\"run_id\":\"r\",\"request_id\":\"p2\",\"tool_name\":\"bash\",\"params\":{}}"));
        state.event(JsonCodec.readTree("{\"type\":\"run.finished\",\"run_id\":\"r\",\"status\":\"failed\",\"steps\":1}"));
        assertEquals(null, state.approval());
    }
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

    @Test
    void streamsRawTextAndTogglesToolDetailsByKeyboardOrRow() {
        TuiState state = new TuiState();
        state.event(JsonCodec.readTree("{\"type\":\"llm.token\",\"token\":\"Hello\"}"));
        state.event(JsonCodec.readTree("{\"type\":\"llm.token\",\"token\":\" world **原文**\"}"));
        assertTrue(state.view(20).lines().contains("Hello world **原文**"));
        state.event(JsonCodec.readTree("{\"type\":\"step.started\",\"step\":2}"));
        state.event(JsonCodec.readTree("{\"type\":\"llm.token\",\"token\":\"第二块\"}"));
        assertTrue(state.view(20).lines().contains("Hello world 原文"));
        assertTrue(state.view(20).lines().contains("第二块"));

        state.event(JsonCodec.readTree("{\"type\":\"tool.call_started\",\"run_id\":\"r\","
                + "\"tool_use_id\":\"c1\",\"tool_name\":\"read_file\",\"params\":{\"path\":\"a.txt\"}}"));
        state.event(JsonCodec.readTree("{\"type\":\"tool.call_finished\",\"run_id\":\"r\","
                + "\"tool_use_id\":\"c1\",\"output\":\"文件内容\",\"elapsed_ms\":5}"));
        assertTrue(state.view(20).lines().stream().noneMatch(line -> line.contains("文件内容")));
        state.toggleSelected();
        assertTrue(state.view(20).lines().stream().anyMatch(line -> line.contains("文件内容")));
        TuiState.View expanded = state.view(20);
        int toolRow = java.util.stream.IntStream.range(0, expanded.lines().size())
                .filter(i -> expanded.lines().get(i).contains("tool read_file")).findFirst().orElseThrow();
        state.toggleRow(toolRow);
        assertTrue(state.view(20).lines().stream().noneMatch(line -> line.contains("文件内容")));
    }

    @Test
    void enterKeyAcceptsWindowsCrAndOtherCommonLineEndings() throws Exception {
        for (String input : List.of("\r", "\n", "\r\n")) {
            InputDecoder decoder = new InputDecoder(new java.io.StringReader(input));
            decoder.addProfile(new DefaultKeyDecodingProfile());
            RoootTui.configureEnterKey(decoder);
            assertEquals(KeyType.Enter, decoder.getNextCharacter(true).getKeyType());
            assertEquals(KeyType.EOF, decoder.getNextCharacter(true).getKeyType());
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
