package com.rooot.agent.session;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;

class SessionCompactionStorageTest {
    @TempDir Path temp;

    @Test
    void backupsAreUniqueAndEachPreservesTheExactPreviousHistory() throws Exception {
        SessionStore store = new SessionStore(temp.resolve("session"));
        store.append(new UserMessage("原始问题"));
        store.append(new AssistantMessage("原始回答"));
        String original = Files.readString(store.directory().resolve("thread.jsonl"));
        Path first = store.replaceWithSummary(List.of(new UserMessage("第一次摘要"), new AssistantMessage("收到")));
        assertEquals(original, Files.readString(first));
        String firstSummary = Files.readString(store.directory().resolve("thread.jsonl"));
        Path second = store.replaceWithSummary(List.of(new UserMessage("第二次摘要"), new AssistantMessage("收到")));
        assertNotEquals(first, second);
        assertEquals(firstSummary, Files.readString(second));
        assertEquals("第二次摘要", store.load().getFirst().getText());
    }

    @Test
    void backupFailureAndPartialReplacementFailureKeepRecoverableOriginal() throws Exception {
        SessionStore store = new SessionStore(temp.resolve("failures"));
        store.append(new UserMessage("不能丢"));
        Path thread = store.directory().resolve("thread.jsonl");
        String original = Files.readString(thread);
        List<org.springframework.ai.chat.messages.Message> summary = List.of(new UserMessage("摘要"));
        assertThrows(IOException.class, () -> store.replaceWithSummary(summary,
                (source, target) -> { throw new IOException("backup failed"); },
                (target, content) -> fail("备份失败时不能替换")));
        assertEquals(original, Files.readString(thread));
        assertThrows(IOException.class, () -> store.replaceWithSummary(summary,
                (source, target) -> Files.copy(source, target), (target, content) -> {
                    Files.writeString(target, "partial");
                    throw new IOException("replacement failed");
                }));
        assertEquals(original, Files.readString(thread));
        try (var paths = Files.list(store.directory())) {
            Path backup = paths.filter(p -> p.toString().endsWith(".bak")).findFirst().orElseThrow();
            assertEquals(original, Files.readString(backup));
        }
    }

    @Test
    void strictManualReadDoesNotRepairPartialHistoryBeforeCompaction() throws Exception {
        SessionStore store = new SessionStore(temp.resolve("partial"));
        store.append(new UserMessage("有效消息"));
        Path thread = store.directory().resolve("thread.jsonl");
        Files.writeString(thread, "{\"role\":", java.nio.file.StandardOpenOption.APPEND);
        String before = Files.readString(thread);
        assertThrows(IOException.class, store::loadForCompaction);
        assertEquals(before, Files.readString(thread));
    }
}
