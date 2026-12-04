package com.rooot.common.config;

/** 配置不能读取或不合法时使用；入口负责把消息展示给用户。 */
public final class ConfigException extends RuntimeException {
    public ConfigException(String message) {
        super(message);
    }

    public ConfigException(String message, Throwable cause) {
        super(message, cause);
    }
}
