package com.rooot.common;

/** 所有进程使用相同的产品版本，避免 CLI 和 Core 各自写一份。 */
public final class RoootVersion {
    public static final String VERSION = "0.0.1";

    private RoootVersion() {
        // 工具类只提供常量，不需要创建实例。
    }
}
