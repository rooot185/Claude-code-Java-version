package com.rooot.agent.subagent;

import static org.junit.jupiter.api.Assertions.*;

import com.rooot.agent.context.ContextWindowResolver.Window;
import com.rooot.agent.event.AgentEvent;
import com.rooot.agent.llm.LanguageModel;
import com.rooot.agent.tool.ToolAuthorization;
import com.rooot.common.protocol.JsonCodec;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.AssistantMessage;

class SubagentManagerTest {
    @TempDir Path workspace;

    @Test
    void backgroundResultSurvivesParentTurnAndIsIsolatedBySession() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        var events = new CopyOnWriteArrayList<AgentEvent>();
        var names = new AtomicReference<List<String>>();
        LanguageModel model = (messages, tools, onText) -> {
            names.set(tools.stream().map(t -> t.name()).toList());
            assertEquals(2, messages.size());
            release.await(5, TimeUnit.SECONDS);
            return new LanguageModel.Response(new AssistantMessage("审查完成"), "end_turn", LanguageModel.Usage.empty());
        };
        try (SubagentManager manager = new SubagentManager(); SubagentManager other = new SubagentManager()) {
            var listener = (java.util.function.Consumer<AgentEvent>) event -> {
                events.add(event);
                if (event.type().equals("subagent.finished")) finished.countDown();
            };
            var tools = manager.tools("parent", "session", workspace, null, "fake", 2,
                    new Window(200_000, "test"), 90, childId -> model, ToolAuthorization.ALLOW_ALL,
                    listener, System.err, new Object(), Duration.ofSeconds(2));
            var started = tools.getFirst().execute(JsonCodec.readTree("""
                    {"description":"审查","prompt":"检查代码","subagent_type":"reviewer","run_in_background":true}
                    """));
            String id = started.content().substring(started.content().indexOf("run_id=") + 7);
            var input = JsonCodec.readTree("{\"run_id\":\"" + id + "\"}");
            assertEquals("still running", tools.get(1).execute(input).content());
            var otherTools = other.tools("parent2", "other", workspace, null, "fake", 2,
                    new Window(200_000, "test"), 90, childId -> model, ToolAuthorization.ALLOW_ALL,
                    listener, System.err, new Object(), Duration.ofSeconds(2));
            assertTrue(otherTools.get(1).execute(input).error());
            release.countDown();
            assertTrue(finished.await(10, TimeUnit.SECONDS));
            assertEquals("审查完成", tools.get(1).execute(input).content());
            assertTrue(names.get().contains("bash"));
            assertFalse(names.get().contains("write_file"));
            assertTrue(events.stream().anyMatch(event -> event.type().equals("subagent.started")));
        }
    }
}
