package com.rooot.agent.tool;

import com.rooot.agent.task.TaskManager;
import com.rooot.common.protocol.JsonCodec;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;

/** 四个工具只是 TaskManager 的入口；它们共享本次运行的同一个管理器。 */
public final class TaskTools {
    private TaskTools() { }

    public static void register(ToolRegistry registry, TaskManager manager) {
        registry.register(new Create(manager));
        registry.register(new Get(manager));
        registry.register(new ListTasks(manager));
        registry.register(new Update(manager));
    }

    private abstract static class TaskTool implements AgentTool {
        final TaskManager manager;

        TaskTool(TaskManager manager) {
            this.manager = manager;
        }

        /** 不向模型暴露底层文件路径或异常堆栈。 */
        ToolResult failure(Exception e) {
            if (e instanceof IllegalArgumentException) {
                return ToolResult.failure("schema_error", e.getMessage());
            }
            return ToolResult.failure("runtime_error", "无法读写本次运行的任务文件");
        }
    }

    public static final class Create extends TaskTool {
        public Create(TaskManager manager) { super(manager); }
        @Override public String name() { return "task_create"; }
        @Override public String description() {
            return "Create a task for a complex goal. blocked_by lists existing prerequisite task IDs.";
        }
        @Override public String inputSchema() {
            return """
                    {"type":"object","properties":{"subject":{"type":"string","pattern":"\\\\S"},
                    "description":{"type":["string","null"]},"blocked_by":{"type":["array","null"],
                    "items":{"type":"integer","minimum":1,"maximum":2147483647}}},"required":["subject"]}
                    """;
        }
        @Override public ToolResult execute(JsonNode args) {
            try {
                String subject = requiredText(args, "subject");
                String description = optionalText(args, "description");
                return ToolResult.success(JsonCodec.write(manager.create(subject, description, ids(args, "blocked_by")).toMap()));
            } catch (IllegalArgumentException | IOException e) {
                return failure(e);
            }
        }
    }

    public static final class Get extends TaskTool {
        public Get(TaskManager manager) { super(manager); }
        @Override public String name() { return "task_get"; }
        @Override public String description() { return "Get a task and its current dependencies by integer ID."; }
        @Override public String inputSchema() {
            return """
                    {"type":"object","properties":{"task_id":{"type":"integer","minimum":1,"maximum":2147483647}},"required":["task_id"]}
                    """;
        }
        @Override public ToolResult execute(JsonNode args) {
            try {
                return ToolResult.success(JsonCodec.write(manager.get(requiredId(args, "task_id")).toMap()));
            } catch (IllegalArgumentException | IOException e) {
                return failure(e);
            }
        }
    }

    public static final class ListTasks extends TaskTool {
        public ListTasks(TaskManager manager) { super(manager); }
        @Override public String name() { return "task_list"; }
        @Override public String description() { return "List tasks, their states, and any blocking task IDs."; }
        @Override public String inputSchema() { return "{\"type\":\"object\",\"properties\":{}}"; }
        @Override public ToolResult execute(JsonNode args) {
            try {
                return ToolResult.success(manager.formatList());
            } catch (IOException e) {
                return failure(e);
            }
        }
    }

    public static final class Update extends TaskTool {
        public Update(TaskManager manager) { super(manager); }
        @Override public String name() { return "task_update"; }
        @Override public String description() {
            return "Update a task's state or dependencies. Completing it clears that dependency from other tasks.";
        }
        @Override public String inputSchema() {
            return """
                    {"type":"object","properties":{"task_id":{"type":"integer","minimum":1,"maximum":2147483647},
                    "status":{"type":["string","null"],"enum":["pending","in_progress","completed",null]},
                    "add_blocked_by":{"type":["array","null"],"items":{"type":"integer","minimum":1,"maximum":2147483647}},
                    "remove_blocked_by":{"type":["array","null"],"items":{"type":"integer","minimum":1,"maximum":2147483647}}},
                    "required":["task_id"]}
                    """;
        }
        @Override public ToolResult execute(JsonNode args) {
            try {
                int taskId = requiredId(args, "task_id");
                String status = optionalText(args, "status");
                return ToolResult.success(JsonCodec.write(manager.update(taskId, status,
                        ids(args, "add_blocked_by"), ids(args, "remove_blocked_by")).toMap()));
            } catch (IllegalArgumentException | IOException e) {
                return failure(e);
            }
        }
    }

    private static String requiredText(JsonNode args, String name) {
        String value = optionalText(args, name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " 必须是非空字符串");
        }
        return value;
    }

    private static String optionalText(JsonNode args, String name) {
        JsonNode value = args == null ? null : args.get(name);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isString()) {
            throw new IllegalArgumentException(name + " 必须是字符串");
        }
        return value.stringValue();
    }

    private static int requiredId(JsonNode args, String name) {
        JsonNode value = args == null ? null : args.get(name);
        return positiveId(value, name);
    }

    private static int positiveId(JsonNode value, String name) {
        if (value == null || !value.isIntegralNumber() || value.longValue() <= 0
                || value.longValue() > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(name + " 必须是正整数");
        }
        return value.intValue();
    }

    private static List<Integer> ids(JsonNode args, String name) {
        JsonNode value = args == null ? null : args.get(name);
        if (value == null || value.isNull()) {
            return List.of();
        }
        if (!value.isArray()) {
            throw new IllegalArgumentException(name + " 必须是整数数组");
        }
        List<Integer> ids = new ArrayList<>();
        for (JsonNode item : value) {
            ids.add(positiveId(item, name));
        }
        return ids;
    }
}
