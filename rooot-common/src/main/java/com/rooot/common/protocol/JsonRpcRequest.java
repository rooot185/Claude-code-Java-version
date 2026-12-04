package com.rooot.common.protocol;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Map;

/**
 * S0 使用的请求信封：id 用于把响应对应回请求，method 用于选择处理函数。
 * S0 暂只约定字符串 id 和按名称组织的参数，后续可按需要扩展。
 */
public record JsonRpcRequest(
        @JsonProperty(value = "jsonrpc", required = true) String jsonrpc,
        @JsonProperty(value = "id", required = true) String id,
        @JsonProperty(value = "method", required = true) String method,
        @JsonProperty("params") Map<String, Object> params) {
}
