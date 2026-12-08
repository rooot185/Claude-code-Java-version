package com.rooot.agent.task;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TaskManagerTest {
    @TempDir Path temp;

    @Test
    void persistsTasksPerRunAndClearsCompletedDependencies() throws Exception {
        Path run = Files.createDirectory(temp.resolve("run-a"));
        TaskManager manager = new TaskManager(run);
        Task first = manager.create("阅读目录", "先了解结构", List.of());
        Task second = manager.create("写报告", "总结", List.of(first.id()));
        assertEquals(1, first.id());
        assertEquals(2, second.id());
        assertEquals("pending", second.status());
        assertEquals(List.of(1), second.blockedBy());
        assertTrue(Files.readString(run.resolve(".tasks/task_2.json")).contains("blocked_by"));
        assertTrue(manager.formatList().contains("[ ] #2: 写报告 (blocked by: [1])"));

        manager.update(2, "in_progress", List.of(), List.of()); // 依赖是提示，不阻止状态更新。
        manager.update(1, "completed", List.of(), List.of());
        assertEquals(List.of(), manager.get(2).blockedBy());
        assertEquals("in_progress", manager.get(2).status());
        assertTrue(manager.formatList().contains("[x] #1: 阅读目录"));
        assertEquals(3, new TaskManager(run).create("后续", "", List.of()).id());

        TaskManager other = new TaskManager(Files.createDirectory(temp.resolve("run-b")));
        assertEquals(1, other.create("独立运行", "", List.of()).id());
        assertEquals(3, manager.listAll().size());
        assertEquals(1, other.listAll().size());
    }

    @Test
    void reportsInvalidInputsAndSortsByNumericId() throws Exception {
        TaskManager manager = new TaskManager(temp);
        assertThrows(IllegalArgumentException.class, () -> manager.create("", "", List.of()));
        assertThrows(IllegalArgumentException.class, () -> manager.create("依赖", "", List.of(99)));
        assertThrows(IllegalArgumentException.class, () -> manager.get(99));
        for (int i = 0; i < 12; i++) manager.create("任务 " + i, "", List.of());
        assertEquals(List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12),
                manager.listAll().stream().map(Task::id).toList());
        assertThrows(IllegalArgumentException.class, () -> manager.update(1, "paused", List.of(), List.of()));
    }
}
