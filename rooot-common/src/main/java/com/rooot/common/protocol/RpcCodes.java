package com.rooot.common.protocol;

/** JSON-RPC 2.0 定义的常用错误码；业务逻辑不要散落硬编码数字。 */
public final class RpcCodes {
    public static final int PARSE_ERROR = -32700;
    public static final int INVALID_REQUEST = -32600;
    public static final int METHOD_NOT_FOUND = -32601;
    public static final int INVALID_PARAMS = -32602;
    public static final int INTERNAL_ERROR = -32603;

    private RpcCodes() {
    }
}
