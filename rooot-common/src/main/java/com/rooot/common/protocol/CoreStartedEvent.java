package com.rooot.common.protocol;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 先定义 Core 启动事件的数据形状，为后续阶段提供明确的扩展点。
 * S0 只建立模型；事件订阅和推送会在后续阶段实现。
 */
public record CoreStartedEvent(
        @JsonProperty(value = "type", required = true) String type,
        @JsonProperty(value = "listen_addr", required = true) String listenAddress,
        @JsonProperty(value = "version", required = true) String version) {
}
