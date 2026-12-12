package com.rooot.agent.tool;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.ai.tool.definition.ToolDefinition;

/** 工具名到本地实现的注册表；同时向模型提供名称、说明和参数结构。 */
public final class ToolRegistry {
    private final Map<String, AgentTool> tools = new LinkedHashMap<>();

    public void register(AgentTool tool) {
        if (tools.putIfAbsent(tool.name(), tool) != null) {
            throw new IllegalArgumentException("重复的工具名称: " + tool.name());
        }
    }

    public AgentTool find(String name) {
        return tools.get(name);
    }

    /** 在向模型提供工具之前过滤，模型既看不到也无法调用白名单外的工具。 */
    public void retainAllowed(Set<String> allowed) {
        tools.keySet().retainAll(allowed);
    }

    public List<ToolDefinition> definitions() {
        List<ToolDefinition> definitions = new ArrayList<>();
        for (AgentTool tool : tools.values()) {
            definitions.add(ToolDefinition.builder().name(tool.name())
                    .description(tool.description()).inputSchema(tool.inputSchema()).build());
        }
        return List.copyOf(definitions);
    }
}
