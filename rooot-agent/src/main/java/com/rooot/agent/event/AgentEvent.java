package com.rooot.agent.event;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** 一个可观察的运行事件；type 和 run_id 让不同订阅者都能识别它。 */
public record AgentEvent(String type, String runId, String timestamp, Map<String, Object> fields) {
    public AgentEvent {
        fields = Map.copyOf(fields);
    }

    public static AgentEvent of(String type, String runId, Map<String, Object> fields) {
        return new AgentEvent(type, runId, Instant.now().toString(), fields);
    }

    /** 事件字段展开成一层 JSON，便于后续 S2 客户端按 type 分发。 */
    public Map<String, Object> toMap() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", type);
        result.put("run_id", runId);
        result.put("ts", timestamp);
        result.putAll(fields);
        return result;
    }
}
