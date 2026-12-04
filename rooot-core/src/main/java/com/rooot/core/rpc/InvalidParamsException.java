package com.rooot.core.rpc;

/** 业务处理函数用它报告参数问题，由分发器统一转换为 -32602。 */
public final class InvalidParamsException extends RuntimeException {
    public InvalidParamsException(String message) {
        super(message);
    }
}
