package com.rooot.core.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rooot.agent.event.AgentEvent;
import com.rooot.common.protocol.JsonCodec;
import com.rooot.core.rpc.InvalidParamsException;
import com.rooot.core.rpc.RpcDispatcher;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

class EventHubTest {
    private static final String RUN = "20261208-120000-abcdef01";
    @TempDir Path workspace;

    // 回放尚未注册实时订阅时，故意同时发布新事件；新事件必须等到订阅注册后再广播。
    @Test
    void replayAndLiveSubscriptionHaveNoGapOrDuplicate() throws Exception {
        EventHub hub = new EventHub();
        Path file = Files.createDirectories(workspace.resolve("runs").resolve(RUN)).resolve("events.jsonl");
        AgentEvent first = AgentEvent.of("step.started", RUN, Map.of("step", 1));
        AgentEvent second = AgentEvent.of("step.started", RUN, Map.of("step", 2));
        Files.writeString(file, JsonCodec.write(first.toMap()) + "\n", StandardCharsets.UTF_8);
        CountDownLatch replaySending = new CountDownLatch(1);
        CountDownLatch allowReplay = new CountDownLatch(1);
        CountDownLatch publishing = new CountDownLatch(1);
        List<JsonNode> received = new CopyOnWriteArrayList<>();
        RpcDispatcher.Connection connection = new RpcDispatcher.Connection() {
            @Override public boolean send(String json) {
                received.add(JsonCodec.readTree(json).get("event"));
                if (received.size() == 1) {
                    replaySending.countDown();
                    try {
                        assertTrue(allowReplay.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
                return true;
            }
            @Override public void close() { }
        };
        JsonNode params = JsonCodec.readTree(JsonCodec.write(Map.of("topics", List.of("step.*"),
                "scope", "run:" + RUN, "replay_from_run", RUN, "workspace", workspace.toAbsolutePath().toString())));
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var subscribing = executor.submit(() -> hub.subscribe(params, connection));
            assertTrue(replaySending.await(5, TimeUnit.SECONDS));
            var publishingTask = executor.submit(() -> {
                publishing.countDown();
                synchronized (hub.publicationLock()) {
                    Files.writeString(file, JsonCodec.write(second.toMap()) + "\n", StandardCharsets.UTF_8,
                            StandardOpenOption.APPEND);
                    hub.publish(second);
                }
                return null;
            });
            assertTrue(publishing.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> publishingTask.get(150, TimeUnit.MILLISECONDS));
            allowReplay.countDown();
            assertEquals(1, subscribing.get(5, TimeUnit.SECONDS).get("replayed_count"));
            publishingTask.get(5, TimeUnit.SECONDS);
        } finally {
            allowReplay.countDown();
        }
        assertEquals(List.of(1, 2), received.stream().map(event -> event.get("step").asInt()).toList());
    }

    @Test
    void replayAppliesBothTopicAndScopeAndValidatesPaths() throws Exception {
        Path file = Files.createDirectories(workspace.resolve("runs").resolve(RUN)).resolve("events.jsonl");
        AgentEvent run = AgentEvent.of("run.started", RUN, Map.of("goal", "demo"));
        AgentEvent tool = AgentEvent.of("tool.call_started", RUN, Map.of("tool_name", "read_file"));
        Files.writeString(file, JsonCodec.write(run.toMap()) + "\n" + JsonCodec.write(tool.toMap()) + "\n");
        EventHub hub = new EventHub();
        List<JsonNode> received = new CopyOnWriteArrayList<>();
        RpcDispatcher.Connection connection = new RpcDispatcher.Connection() {
            @Override public boolean send(String json) {
                received.add(JsonCodec.readTree(json).get("event"));
                return true;
            }
            @Override public void close() { }
        };
        JsonNode params = JsonCodec.readTree(JsonCodec.write(Map.of("topics", List.of("tool.*"),
                "scope", "run:" + RUN, "replay_from_run", RUN, "workspace", workspace.toString())));
        assertEquals(1, hub.subscribe(params, connection).get("replayed_count"));
        assertEquals("tool.call_started", received.getFirst().get("type").stringValue());
        JsonNode differentScope = JsonCodec.readTree(JsonCodec.write(Map.of("topics", List.of("*"),
                "scope", "run:20261208-120000-abcdef02", "replay_from_run", RUN, "workspace", workspace.toString())));
        assertEquals(0, hub.subscribe(differentScope, connection).get("replayed_count"));
        JsonNode missing = JsonCodec.readTree(JsonCodec.write(Map.of("topics", List.of("*"),
                "replay_from_run", "20261208-120000-abcdef03", "workspace", workspace.toString())));
        assertEquals(0, hub.subscribe(missing, connection).get("replayed_count"));
        JsonNode traversal = JsonCodec.readTree(JsonCodec.write(Map.of("topics", List.of("*"),
                "replay_from_run", "../other", "workspace", workspace.toString())));
        assertThrows(InvalidParamsException.class, () -> hub.subscribe(traversal, connection));
    }
}
