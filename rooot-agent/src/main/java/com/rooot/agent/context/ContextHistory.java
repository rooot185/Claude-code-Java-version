package com.rooot.agent.context;

import java.util.ArrayList;
import java.util.List;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;

/** 只处理发送给模型的历史副本，永远不在这里改写 thread.jsonl。 */
public final class ContextHistory {
    public static final int DEFAULT_LIMIT = 8_000;
    public static final int DEFAULT_KEEP = 4_000;
    private ContextHistory() { }

    public static List<Message> prepare(List<Message> original) {
        List<Message> copy = new ArrayList<>();
        for (Message message : original) {
            if (!(message instanceof ToolResponseMessage tool)) {
                copy.add(message);
                continue;
            }
            List<ToolResponseMessage.ToolResponse> results = new ArrayList<>();
            for (var result : tool.getResponses()) {
                String content = result.responseData() == null ? "" : result.responseData();
                int characters = content.codePointCount(0, content.length());
                if (characters > DEFAULT_LIMIT) {
                    // Java 字符串以 UTF-16 保存；按 code point 截取不会把 emoji 切成半个字符。
                    int end = content.offsetByCodePoints(0, DEFAULT_KEEP);
                    content = content.substring(0, end) + "\n[工具结果已省略 " + (characters - DEFAULT_KEEP) + " 个字符]";
                }
                results.add(new ToolResponseMessage.ToolResponse(result.id(), result.name(), content));
            }
            copy.add(ToolResponseMessage.builder().responses(results).build());
        }
        return copy;
    }
}
