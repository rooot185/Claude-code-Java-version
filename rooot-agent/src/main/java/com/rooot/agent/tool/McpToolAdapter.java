package com.rooot.agent.tool;

import com.rooot.common.protocol.JsonCodec;
import org.springframework.ai.tool.ToolCallback;
import tools.jackson.databind.JsonNode;

/** 把框架提供的回调适配为本项目工具，调用前仍由 ToolInvoker 校验和审批。 */
public final class McpToolAdapter implements AgentTool {
    private final ToolCallback callback;

    public McpToolAdapter(ToolCallback callback) {
        this.callback = callback;
    }

    @Override public String name() { return callback.getToolDefinition().name(); }
    @Override public String description() { return callback.getToolDefinition().description(); }
    @Override public String inputSchema() { return callback.getToolDefinition().inputSchema(); }
    @Override public ToolResult execute(JsonNode arguments) {
        return ToolResult.success(callback.call(JsonCodec.write(arguments)));
    }
}
