package com.rooot.common.protocol;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;

/** core.ping 的业务参数：client 用来标识发送请求的客户端。 */
public record PingCommand(
        @JsonProperty(value = "client", required = true)
        @JsonPropertyDescription("发送请求的客户端标识") String client) {
}
