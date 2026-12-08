package com.rooot.common.protocol;

import com.fasterxml.jackson.annotation.JsonProperty;

/** 订阅响应中的回放数量只计算通过类型和范围筛选的历史事件。 */
public record EventSubscribeResult(
        @JsonProperty(value = "subscription_id", required = true) String subscriptionId,
        @JsonProperty(value = "replayed_count", required = true) int replayedCount) { }
