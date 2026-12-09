package com.rooot.common.protocol;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import java.util.List;

/** topics 使用 * / ? 通配；回放时同时提供运行 ID 和原项目目录。 */
public record EventSubscribeCommand(
        @JsonProperty(value = "topics", required = true) List<String> topics,
        @JsonProperty("scope") @JsonPropertyDescription("global、run:<run_id> 或 session:<session_id>") String scope,
        @JsonProperty("replay_from_run") String replayFromRun,
        @JsonProperty("workspace") String workspace) { }
