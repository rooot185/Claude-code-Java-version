package com.rooot.common.protocol;

import com.fasterxml.jackson.annotation.JsonProperty;

/** 请求失败时只返回 error；无法识别请求 ID 时 id 为 null。 */
public record JsonRpcFailure(
        @JsonProperty(value = "jsonrpc", required = true) String jsonrpc,
        @JsonProperty(value = "id", required = true) String id,
        @JsonProperty(value = "error", required = true) ErrorDetail error) {

    public static JsonRpcFailure of(String id, int code, String message) {
        return new JsonRpcFailure("2.0", id, new ErrorDetail(code, message));
    }

    /** 稳定的错误码给程序判断，简短消息帮助人阅读。 */
    public record ErrorDetail(
            @JsonProperty(value = "code", required = true) int code,
            @JsonProperty(value = "message", required = true) String message) {
    }
}
