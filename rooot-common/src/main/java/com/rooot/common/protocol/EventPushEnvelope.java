package com.rooot.common.protocol;

import com.fasterxml.jackson.annotation.JsonProperty;

/** 教程使用的自定义事件信封；它不是 JSON-RPC 通知。 */
public record EventPushEnvelope(
        @JsonProperty(value = "kind", required = true) String kind,
        @JsonProperty(value = "event", required = true) Object event) {
    public static EventPushEnvelope of(Object event) {
        return new EventPushEnvelope("event", event);
    }
}
