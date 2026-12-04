package com.rooot.common.protocol;

import com.fasterxml.jackson.annotation.JsonProperty;

/** Core 对 ping 的业务结果；字段名与线路上的 JSON 保持一致。 */
public record PongResult(
        @JsonProperty(value = "server_version", required = true) String serverVersion,
        @JsonProperty(value = "uptime_ms", required = true) long uptimeMs,
        @JsonProperty(value = "received_at", required = true) String receivedAt) {
}
