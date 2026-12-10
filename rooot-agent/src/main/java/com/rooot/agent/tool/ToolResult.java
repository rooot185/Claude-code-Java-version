package com.rooot.agent.tool;

/** 工具无论成功还是失败都返回结果，Agent 才能把它交给模型继续处理。 */
public record ToolResult(String content, boolean error, String errorType) {
    public static ToolResult success(String content) {
        return new ToolResult(content, false, "");
    }

    public static ToolResult failure(String type, String message) {
        // DeepSeek 的 Anthropic 兼容接口会忽略 is_error，因此错误要写进内容本身。
        return new ToolResult("Error: [" + type + "] " + message, true, type);
    }
}
