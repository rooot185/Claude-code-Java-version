package com.rooot.agent.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rooot.agent.AgentRunner;
import com.rooot.agent.config.AgentConfig;
import com.rooot.agent.event.AgentEvent;
import com.rooot.common.protocol.JsonCodec;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/**
 * 不使用网络上的模型服务：本地服务器模拟 DeepSeek 的两轮 SSE，
 * 同时检查 Spring AI 真正发出的 HTTP 请求，而不是只模拟我们自己的接口。
 */
class SpringAiDeepSeekProtocolTest {
    @TempDir
    Path workingDirectory;

    @Test
    void streamsToolRequestAndSendsToolResultBack() throws Exception {
        Files.writeString(workingDirectory.resolve("sample.txt"), "magic=7391", StandardCharsets.UTF_8);
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        List<String> paths = new CopyOnWriteArrayList<>();
        List<String> keys = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> respond(exchange, requests, paths, keys));
        server.start();
        List<AgentEvent> events = new ArrayList<>();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/anthropic";
            AgentConfig config = new AgentConfig("test-only-key", "deepseek-v4-pro", baseUrl, 5);
            AgentRunner.Result result;
            try (SpringAiLanguageModel model = new SpringAiLanguageModel(config)) {
                result = new AgentRunner(model, config.model(), config.maxSteps(), workingDirectory,
                        events::add, System.err).run("使用 read_file 读取 sample.txt");
            }
            assertEquals("success", result.status(), "本地模拟 API 应完成两轮调用");
            assertEquals(2, requests.size());
            assertEquals(List.of("/anthropic/v1/messages", "/anthropic/v1/messages"), paths);
            assertEquals(List.of("test-only-key", "test-only-key"), keys);

            JsonNode first = requests.getFirst();
            assertEquals("deepseek-v4-pro", first.get("model").stringValue());
            assertTrue(first.get("stream").asBoolean());
            assertEquals("disabled", first.get("thinking").get("type").stringValue());
            assertEquals("read_file", first.get("tools").get(0).get("name").stringValue());
            // DeepSeek 的兼容接口要求客户端工具不要发送 type=custom。
            assertTrue(first.get("tools").get(0).get("type") == null);

            JsonNode messages = requests.getLast().get("messages");
            JsonNode assistant = messages.get(messages.size() - 2);
            JsonNode user = messages.get(messages.size() - 1);
            assertEquals("assistant", assistant.get("role").stringValue());
            assertEquals("tool_use", assistant.get("content").get(0).get("type").stringValue());
            assertEquals("call-1", assistant.get("content").get(0).get("id").stringValue());
            assertEquals("user", user.get("role").stringValue());
            assertEquals("tool_result", user.get("content").get(0).get("type").stringValue());
            assertEquals("call-1", user.get("content").get(0).get("tool_use_id").stringValue());
            assertTrue(user.get("content").get(0).get("content").toString().contains("7391"));
            assertTrue(events.stream().anyMatch(event -> event.type().equals("llm.token")
                    && event.fields().get("token").toString().contains("7391")));
            assertTrue(events.stream().anyMatch(event -> event.type().equals("tool.call_finished")));
            AgentEvent usage = events.stream().filter(event -> event.type().equals("llm.usage"))
                    .findFirst().orElseThrow();
            assertEquals(10, usage.fields().get("input_tokens"));
            assertEquals(2L, usage.fields().get("cache_read_input_tokens"));
            assertFalse(Files.readString(result.eventsPath(), StandardCharsets.UTF_8).contains("test-only-key"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void streamClosedBeforeMessageStopIsNotReportedAsSuccess() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            String incomplete = answerStream().replace(sse("message_stop", Map.of("type", "message_stop")), "");
            byte[] bytes = incomplete.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        server.start();
        try {
            AgentConfig config = new AgentConfig("test-only-key", "deepseek-v4-pro",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/anthropic", 5);
            try (SpringAiLanguageModel model = new SpringAiLanguageModel(config)) {
                AgentRunner.Result result = new AgentRunner(model, config.model(), config.maxSteps(),
                        workingDirectory, ignored -> { }, System.err).run("测试流中断");
                assertEquals("failed", result.status());
                assertEquals("llm_error", result.reason());
            }
        } finally {
            server.stop(0);
        }
    }

    private void respond(HttpExchange exchange, List<JsonNode> requests, List<String> paths, List<String> keys)
            throws IOException {
        paths.add(exchange.getRequestURI().getPath());
        keys.add(exchange.getRequestHeaders().getFirst("x-api-key"));
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        requests.add(JsonCodec.readTree(body));
        String content = requests.size() == 1 ? toolStream() : answerStream();
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.sendResponseHeaders(200, bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    private String toolStream() {
        return start()
                + sse("content_block_start", Map.of("type", "content_block_start", "index", 0,
                        "content_block", Map.of("type", "tool_use", "id", "call-1", "name", "read_file",
                                "input", Map.of())))
                + sse("content_block_delta", Map.of("type", "content_block_delta", "index", 0,
                        "delta", Map.of("type", "input_json_delta", "partial_json", "{\"path\":\"sample.txt\"}")))
                + sse("content_block_stop", Map.of("type", "content_block_stop", "index", 0))
                + finish("tool_use");
    }

    private String answerStream() {
        return start()
                + sse("content_block_start", Map.of("type", "content_block_start", "index", 0,
                        "content_block", Map.of("type", "text", "text", "")))
                + sse("content_block_delta", Map.of("type", "content_block_delta", "index", 0,
                        "delta", Map.of("type", "text_delta", "text", "答案：7391")))
                + sse("content_block_stop", Map.of("type", "content_block_stop", "index", 0))
                + finish("end_turn");
    }

    private String start() {
        return sse("message_start", Map.of("type", "message_start", "message", Map.of(
                "id", "msg-test", "type", "message", "role", "assistant", "content", List.of(),
                "model", "deepseek-v4-pro", "usage", Map.of("input_tokens", 10, "output_tokens", 0))));
    }

    private String finish(String reason) {
        return sse("message_delta", Map.of("type", "message_delta", "delta", Map.of("stop_reason", reason),
                "usage", Map.of("input_tokens", 10, "output_tokens", 5,
                        "cache_read_input_tokens", 2, "cache_creation_input_tokens", 0)))
                + sse("message_stop", Map.of("type", "message_stop"));
    }

    private String sse(String type, Map<String, Object> value) {
        return "event: " + type + "\ndata: " + JsonCodec.write(value) + "\n\n";
    }
}
