package com.rooot.agent.tool;

import tools.jackson.databind.JsonNode;

/** 描述一个可以给模型看的工具；执行仍然由本地 Java 程序完成。 */
public interface AgentTool {
    String name();

    String description();

    /** JSON Schema 用于告诉模型参数结构；运行时仍需自己检查参数。 */
    String inputSchema();

    ToolResult execute(JsonNode arguments) throws Exception;
}
