package com.rooot.core.rpc;

/** 可以安全告知客户端的业务错误；不要把模型密钥或底层异常放入 message。 */
public final class RpcException extends RuntimeException {
    private final int code;

    public RpcException(int code, String message) {
        super(message);
        this.code = code;
    }

    public int code() {
        return code;
    }
}
