package com.rooot.agent.llm;

import java.util.List;
import java.util.function.Consumer;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.tool.definition.ToolDefinition;

/** Agent 只依赖这个接口；测试时可以换成不联网、按脚本回答的模型。 */
public interface LanguageModel extends AutoCloseable {
    Response chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> onText) throws Exception;

    /** 默认实现保持旧模型兼容；追踪包装器可以使用步骤编号关联一轮调用。 */
    default Response chat(List<Message> messages, List<ToolDefinition> tools,
                          Consumer<String> onText, int step) throws Exception {
        return chat(messages, tools, onText);
    }

    @Override
    default void close() {
        // 模拟模型通常没有需要释放的资源。
    }

    /** 保存一次模型请求结束后的完整回复和用量，而不是只保存流中的最后一个片段。 */
    record Response(AssistantMessage message, String stopReason, Usage usage) {
    }

    record Usage(int inputTokens, int outputTokens, long cacheReadInputTokens, long cacheCreationInputTokens,
                 boolean available) {
        public Usage(int inputTokens, int outputTokens, long cacheReadInputTokens, long cacheCreationInputTokens) {
            this(inputTokens, outputTokens, cacheReadInputTokens, cacheCreationInputTokens, true);
        }

        public static Usage empty() {
            return new Usage(0, 0, 0, 0, false);
        }
    }
}
