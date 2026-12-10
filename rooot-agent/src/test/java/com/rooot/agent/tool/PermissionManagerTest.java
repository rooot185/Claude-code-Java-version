package com.rooot.agent.tool;

import static org.junit.jupiter.api.Assertions.*;

import com.rooot.agent.event.AgentEvent;
import com.rooot.agent.event.EventBus;
import com.rooot.common.protocol.JsonCodec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PermissionManagerTest {
    @TempDir Path directory;

    @Test void persistAllowButOutsideWorkspaceMustAskAgain() throws Exception {
        Path policy = directory.resolve("policy.properties");
        PermissionManager manager = new PermissionManager(policy, Duration.ofSeconds(2));
        Object owner = new Object();
        manager.bind("session", owner);
        ArrayBlockingQueue<AgentEvent> events = new ArrayBlockingQueue<>(10);
        EventBus bus = new EventBus();
        bus.subscribe(events::add);
        var first = request(manager, bus, "session", "bash", "echo hello");
        AgentEvent prompted = events.poll(1, TimeUnit.SECONDS);
        assertEquals("permission.requested", prompted.type());
        String id = (String) prompted.fields().get("request_id");
        assertFalse(manager.respond(id, "session", "always_allow", new Object()));
        assertTrue(manager.respond(id, "session", "always_allow", owner));
        assertTrue(first.get(2, TimeUnit.SECONDS));
        assertFalse(manager.respond(id, "session", "allow_once", owner));
        events.clear();
        PermissionManager restarted = new PermissionManager(policy, Duration.ofSeconds(2));
        restarted.bind("new-session", owner);
        assertTrue(restarted.forSession("new-session").allow("r", "c", "bash",
                JsonCodec.readTree("{\"command\":\"echo hello\"}"), bus));
        assertTrue(events.isEmpty());
        var outside = request(restarted, bus, "new-session", "bash", "cat ~/secret");
        AgentEvent second = events.poll(1, TimeUnit.SECONDS);
        assertNotNull(second);
        assertEquals(true, second.fields().get("outside_cwd"));
        assertTrue(restarted.respond((String) second.fields().get("request_id"), "new-session", "deny_once", owner));
        assertFalse(outside.get(2, TimeUnit.SECONDS));
    }

    @Test void disconnectRejectsPendingAndLateReplies() throws Exception {
        PermissionManager manager = new PermissionManager(directory.resolve("policy.properties"), Duration.ofSeconds(3));
        Object owner = new Object();
        manager.bind("session", owner);
        ArrayBlockingQueue<AgentEvent> events = new ArrayBlockingQueue<>(10);
        EventBus bus = new EventBus(); bus.subscribe(events::add);
        var result = request(manager, bus, "session", "write_file", "unused");
        AgentEvent event = events.poll(1, TimeUnit.SECONDS);
        manager.disconnect(owner);
        assertFalse(result.get(2, TimeUnit.SECONDS));
        assertFalse(manager.respond((String) event.fields().get("request_id"), "session", "allow_once", owner));
    }

    @Test void timeoutAndFailedPersistenceRejectWithoutGranting() throws Exception {
        Path invalidParent = directory.resolve("not-a-directory");
        Files.writeString(invalidParent, "x");
        PermissionManager manager = new PermissionManager(invalidParent.resolve("policy.properties"), Duration.ofMillis(80));
        Object owner = new Object(); manager.bind("s", owner);
        ArrayBlockingQueue<AgentEvent> events = new ArrayBlockingQueue<>(10);
        EventBus bus = new EventBus(); bus.subscribe(events::add);
        var timeout = request(manager, bus, "s", "bash", "echo ok");
        AgentEvent first = events.poll(1, TimeUnit.SECONDS);
        assertFalse(timeout.get(1, TimeUnit.SECONDS));
        assertFalse(manager.respond((String) first.fields().get("request_id"), "s", "allow_once", owner));
        events.clear();
        var result = request(manager, bus, "s", "bash", "echo ok");
        AgentEvent second = events.poll(1, TimeUnit.SECONDS);
        assertTrue(manager.respond((String) second.fields().get("request_id"), "s", "always_allow", owner));
        assertFalse(result.get(2, TimeUnit.SECONDS));
        assertFalse(Files.exists(invalidParent.resolve("policy.properties")));
    }

    @Test void denyRuleAndOutsideWorkspaceHavePriorityOverAllowRules() throws Exception {
        Path policy = directory.resolve("rules.properties");
        Files.writeString(policy, "bash=allow\n");
        PermissionManager manager = new PermissionManager(policy, Duration.ofSeconds(2),
                java.util.List.of(java.util.regex.Pattern.compile("forbidden")),
                java.util.List.of(java.util.regex.Pattern.compile(".*")));
        Object owner = new Object(); manager.bind("s", owner);
        ArrayBlockingQueue<AgentEvent> events = new ArrayBlockingQueue<>(10);
        EventBus bus = new EventBus(); bus.subscribe(events::add);
        assertFalse(manager.forSession("s").allow("r", "c", "bash",
                JsonCodec.readTree("{\"command\":\"echo forbidden\"}"), bus));
        assertTrue(events.isEmpty());
        var outside = request(manager, bus, "s", "bash", "cat ~/file");
        AgentEvent event = events.poll(1, TimeUnit.SECONDS);
        assertNotNull(event);
        assertTrue(manager.respond((String) event.fields().get("request_id"), "s", "deny_once", owner));
        assertFalse(outside.get(2, TimeUnit.SECONDS));
    }

    @Test void readIsAllowedAndTaskToolsAskByDefault() throws Exception {
        PermissionManager manager = new PermissionManager(directory.resolve("default-policy.properties"), Duration.ofSeconds(2));
        Object owner = new Object(); manager.bind("s", owner);
        ArrayBlockingQueue<AgentEvent> events = new ArrayBlockingQueue<>(10);
        EventBus bus = new EventBus(); bus.subscribe(events::add);
        assertTrue(manager.forSession("s").allow("r", "c", "read_file", JsonCodec.readTree("{}"), bus));
        assertTrue(events.isEmpty());
        var task = request(manager, bus, "s", "task_list", "unused");
        AgentEvent event = events.poll(1, TimeUnit.SECONDS);
        assertNotNull(event);
        assertTrue(manager.respond((String) event.fields().get("request_id"), "s", "deny_once", owner));
        assertFalse(task.get(2, TimeUnit.SECONDS));
    }

    @Test void alwaysDenySurvivesRestart() throws Exception {
        Path policy = directory.resolve("deny.properties");
        PermissionManager manager = new PermissionManager(policy, Duration.ofSeconds(2));
        Object owner = new Object(); manager.bind("s", owner);
        ArrayBlockingQueue<AgentEvent> events = new ArrayBlockingQueue<>(10);
        EventBus bus = new EventBus(); bus.subscribe(events::add);
        var first = request(manager, bus, "s", "write_file", "unused");
        AgentEvent event = events.poll(1, TimeUnit.SECONDS);
        assertTrue(manager.respond((String) event.fields().get("request_id"), "s", "always_deny", owner));
        assertFalse(first.get(2, TimeUnit.SECONDS));
        events.clear();
        PermissionManager restarted = new PermissionManager(policy, Duration.ofSeconds(2));
        assertFalse(restarted.forSession("s").allow("r", "c", "write_file", JsonCodec.readTree("{}"), bus));
        assertTrue(events.isEmpty());
    }

    private CompletableFuture<Boolean> request(PermissionManager manager, EventBus bus, String session,
                                               String tool, String command) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return manager.forSession(session).allow("run", "call", tool,
                        JsonCodec.readTree(JsonCodec.write(Map.of("command", command))), bus);
            } catch (InterruptedException e) { throw new RuntimeException(e); }
        });
    }
}
