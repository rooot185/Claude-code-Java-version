package com.rooot.common.protocol;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;

/** 发起一次 Agent 运行；workspace 是客户端发起命令时的绝对工作目录。 */
public record AgentRunCommand(
        @JsonProperty(value = "goal", required = true) @JsonPropertyDescription("用户目标") String goal,
        @JsonProperty(value = "workspace", required = true) @JsonPropertyDescription("客户端工作目录") String workspace) { }
