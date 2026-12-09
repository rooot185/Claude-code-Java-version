package com.rooot.common.protocol;

import com.fasterxml.jackson.annotation.JsonProperty;

/** Core 接受任务后立即返回 ID，后续状态通过事件获得。 */
public record AgentRunResult(@JsonProperty(value = "run_id", required = true) String runId,
                             @JsonProperty(value = "session_id", required = true) String sessionId) { }
