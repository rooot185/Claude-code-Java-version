package com.rooot.agent.task;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 一次 Agent 运行中的规划记录；它不是操作系统线程，也不会自行执行。 */
public record Task(int id, String subject, String description, String status,
                   List<Integer> blockedBy, String createdAt, String updatedAt) {
    public Task {
        // 防止调用方拿到列表后，在没有保存文件的情况下悄悄修改任务依赖。
        blockedBy = List.copyOf(blockedBy);
    }

    /** 使用教程里的字段名，便于直接打开 JSON 文件理解任务内容。 */
    public Map<String, Object> toMap() {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("id", id);
        value.put("subject", subject);
        value.put("description", description);
        value.put("status", status);
        value.put("blocked_by", blockedBy);
        value.put("created_at", createdAt);
        value.put("updated_at", updatedAt);
        return value;
    }
}
