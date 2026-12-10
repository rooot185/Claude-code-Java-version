package com.rooot.agent.tool;

import com.rooot.agent.event.EventBus;
import tools.jackson.databind.JsonNode;

/** 调用器只描述需要授权，不依赖 Core、Socket 或终端界面。 */
@FunctionalInterface
public interface ToolAuthorization {
    boolean allow(String runId, String toolUseId, String toolName, JsonNode arguments, EventBus bus)
            throws InterruptedException;

    /** 仅供不连接 Core 的旧测试和独立调用方使用；Core 显式注入真实审批器。 */
    ToolAuthorization ALLOW_ALL = (runId, toolUseId, toolName, arguments, bus) -> true;
}
