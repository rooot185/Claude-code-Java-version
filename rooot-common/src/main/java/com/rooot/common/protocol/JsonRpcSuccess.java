package com.rooot.common.protocol;

import com.fasterxml.jackson.annotation.JsonProperty;

/** 请求成功时只返回 result，不包含 error。 */
public record JsonRpcSuccess<T>(
        @JsonProperty(value = "jsonrpc", required = true) String jsonrpc,
        @JsonProperty(value = "id", required = true) String id,
        @JsonProperty(value = "result", required = true) T result) {

    public static <T> JsonRpcSuccess<T> of(String id, T result) {
        return new JsonRpcSuccess<>("2.0", id, result);
    }
}
