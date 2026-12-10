package com.rooot.agent.tool;

import tools.jackson.databind.JsonNode;
import java.time.Duration;

/** 描述一个可以给模型看的工具；执行仍然由本地 Java 程序完成。 */
public interface AgentTool {
    String name();

    String description();

    /** 同一份 JSON Schema 用于告诉模型参数结构，也用于调用前的基础校验。 */
    String inputSchema();

    /** 普通工具使用调用器的默认超时；需要较长时间的工具可以单独声明上限。 */
    default Duration invocationTimeout(Duration defaultTimeout) {
        return defaultTimeout;
    }

    ToolResult execute(JsonNode arguments) throws Exception;
}
