package com.rooot.agent.task;

import com.rooot.common.protocol.JsonCodec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import tools.jackson.databind.JsonNode;

/**
 * 一次运行独享的任务存储：每个任务对应一个 JSON 文件。
 * Agent 的工具共享同一个管理器，因此创建后立刻可以查询和更新。
 */
public final class TaskManager {
    private static final Set<String> STATUSES = Set.of("pending", "in_progress", "completed");
    private final Path directory;
    private int nextId;

    public TaskManager(Path runDirectory) throws IOException {
        Path realRun = runDirectory.toRealPath();
        Path tasks = realRun.resolve(".tasks");
        Files.createDirectories(tasks);
        this.directory = tasks.toRealPath();
        if (!directory.startsWith(realRun)) {
            throw new IOException("任务目录超出本次运行目录");
        }
        this.nextId = listAll().stream().mapToInt(Task::id).max().orElse(0) + 1;
    }

    public synchronized Task create(String subject, String description, List<Integer> blockedBy) throws IOException {
        if (subject == null || subject.isBlank()) {
            throw new IllegalArgumentException("subject 不能为空");
        }
        List<Integer> dependencies = List.copyOf(new LinkedHashSet<>(blockedBy));
        for (int id : dependencies) {
            get(id); // 创建时检查依赖任务是否存在。
        }
        String now = Instant.now().toString();
        Task task = new Task(nextId, subject, description == null ? "" : description,
                "pending", dependencies, now, now);
        save(task);
        nextId++;
        return task;
    }

    public synchronized Task get(int id) throws IOException {
        if (id <= 0) {
            throw new IllegalArgumentException("task_id 必须是正整数");
        }
        Path file = directory.resolve("task_" + id + ".json");
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("任务不存在: " + id);
        }
        // 读取前解析符号链接，避免被事先放置的链接带到任务目录之外。
        Path actual = file.toRealPath();
        if (!actual.startsWith(directory) || !Files.isRegularFile(actual)) {
            throw new IOException("任务文件无效");
        }
        try {
            JsonNode node = JsonCodec.readTree(Files.readString(actual, StandardCharsets.UTF_8));
            if (node == null || !node.isObject() || node.get("id") == null
                    || !node.get("id").isIntegralNumber() || node.get("id").intValue() != id
                    || node.get("subject") == null || !node.get("subject").isString()
                    || node.get("status") == null || !node.get("status").isString()
                    || !STATUSES.contains(node.get("status").stringValue())
                    || node.get("blocked_by") == null || !node.get("blocked_by").isArray()) {
                throw new IOException("任务文件格式无效: " + id);
            }
            List<Integer> blocked = new ArrayList<>();
            for (JsonNode dependency : node.get("blocked_by")) {
                if (!dependency.isIntegralNumber() || dependency.longValue() <= 0
                        || dependency.longValue() > Integer.MAX_VALUE) {
                    throw new IOException("任务依赖格式无效: " + id);
                }
                blocked.add(dependency.intValue());
            }
            return new Task(id, node.get("subject").stringValue(), text(node, "description"),
                    node.get("status").stringValue(), blocked, text(node, "created_at"), text(node, "updated_at"));
        } catch (tools.jackson.core.JacksonException e) {
            throw new IOException("任务文件格式无效: " + id, e);
        }
    }

    public synchronized Task update(int id, String status, List<Integer> add, List<Integer> remove)
            throws IOException {
        Task old = get(id);
        if (status != null && !STATUSES.contains(status)) {
            throw new IllegalArgumentException("无效的任务状态: " + status);
        }
        LinkedHashSet<Integer> dependencies = new LinkedHashSet<>(old.blockedBy());
        // 依赖仅作为模型规划的提示；这里并不拦截模型调用其他执行工具。
        dependencies.addAll(add);
        dependencies.removeAll(remove);
        String nextStatus = status == null ? old.status() : status;
        Task changed = new Task(old.id(), old.subject(), old.description(), nextStatus,
                List.copyOf(dependencies), old.createdAt(), Instant.now().toString());
        save(changed);
        if ("completed".equals(nextStatus)) {
            clearDependency(id);
        }
        return changed;
    }

    public synchronized List<Task> listAll() throws IOException {
        List<Integer> ids = new ArrayList<>();
        try (Stream<Path> files = Files.list(directory)) {
            files.forEach(file -> {
                String name = file.getFileName().toString();
                if (name.matches("task_[1-9][0-9]*\\.json")) {
                    try {
                        ids.add(Integer.parseInt(name.substring(5, name.length() - 5)));
                    } catch (NumberFormatException ignored) {
                        // 文件名中的超大数字不是本任务管理器生成的 ID。
                    }
                }
            });
        }
        ids.sort(Comparator.naturalOrder());
        List<Task> result = new ArrayList<>();
        for (int id : ids) {
            result.add(get(id));
        }
        return List.copyOf(result);
    }

    public synchronized String formatList() throws IOException {
        List<Task> tasks = listAll();
        if (tasks.isEmpty()) {
            return "No tasks.";
        }
        List<String> lines = new ArrayList<>();
        for (Task task : tasks) {
            String mark = switch (task.status()) {
                case "pending" -> "[ ]";
                case "in_progress" -> "[>]";
                case "completed" -> "[x]";
                default -> "[?]";
            };
            String blocked = task.blockedBy().isEmpty() ? "" : " (blocked by: " + task.blockedBy() + ")";
            lines.add(mark + " #" + task.id() + ": " + task.subject() + blocked);
        }
        return String.join("\n", lines);
    }

    private void clearDependency(int completedId) throws IOException {
        for (Task task : listAll()) {
            if (task.id() == completedId || !task.blockedBy().contains(completedId)) {
                continue;
            }
            List<Integer> remaining = task.blockedBy().stream().filter(id -> id != completedId).toList();
            save(new Task(task.id(), task.subject(), task.description(), task.status(), remaining,
                    task.createdAt(), Instant.now().toString()));
        }
    }

    private void save(Task task) throws IOException {
        Path target = directory.resolve("task_" + task.id() + ".json");
        // 先写临时文件，再替换目标，减少写入中断留下半个 JSON 的机会。
        Path temporary = Files.createTempFile(directory, ".task-", ".tmp");
        try {
            Files.writeString(temporary, JsonCodec.write(task.toMap()) + "\n", StandardCharsets.UTF_8);
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || !value.isString() ? "" : value.stringValue();
    }
}
