package com.rooot.agent.llm;

import com.rooot.agent.config.AgentConfig;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.MessageAggregator;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import reactor.core.publisher.Flux;

/**
 * 使用 Spring AI 的 Anthropic 消息格式连接 DeepSeek。
 * 这里只发送消息并接收响应；工具执行和下一轮请求仍由 AgentLoop 决定。
 */
public final class SpringAiLanguageModel implements LanguageModel {
    private final AnthropicChatOptions defaultOptions;
    private final AnthropicChatModel model;

    public SpringAiLanguageModel(AgentConfig config) {
        this.defaultOptions = AnthropicChatOptions.builder()
                .baseUrl(config.baseUrl())
                .apiKey(config.apiKey())
                .model(config.model())
                .maxTokens(4096)
                .thinkingDisabled()
                .timeout(Duration.ofSeconds(120))
                .maxRetries(0)
                .build();
        this.model = AnthropicChatModel.builder().options(defaultOptions)
                .httpClientBuilderCustomizer(builder -> builder.interceptor(new SseCompletionGuard()))
                .build();
    }

    @Override
    public Response chat(List<Message> messages, List<ToolDefinition> tools, Consumer<String> onText) {
        List<ToolCallback> callbacks = new ArrayList<>();
        for (ToolDefinition tool : tools) {
            callbacks.add(definitionOnly(tool));
        }
        // 每次请求都从完整的默认选项派生，保留模型、关闭思考模式和工具清单。
        AnthropicChatOptions options = defaultOptions.mutate().toolCallbacks(callbacks).build();
        AtomicReference<ChatResponse> complete = new AtomicReference<>();
        AtomicReference<org.springframework.ai.chat.metadata.Usage> finalUsage = new AtomicReference<>();

        Flux<ChatResponse> stream = model.stream(new Prompt(List.copyOf(messages), options))
                .doOnNext(chunk -> {
                    if (chunk.getResult() == null) {
                        return;
                    }
                    String text = chunk.getResult().getOutput().getText();
                    if (text != null && !text.isEmpty()) {
                        onText.accept(text);
                    }
                    String reason = chunk.getResult().getMetadata().getFinishReason();
                    if (reason != null && !reason.isBlank()) {
                        // 最后一个消息片段保留服务端原始缓存计数；通用聚合器可能只保留总数。
                        finalUsage.set(chunk.getMetadata().getUsage());
                    }
                });
        new MessageAggregator().aggregate(stream, complete::set).blockLast();

        ChatResponse response = complete.get();
        if (response == null || response.getResult() == null) {
            throw new IllegalStateException("模型没有返回完整响应");
        }
        String reason = response.getResult().getMetadata().getFinishReason();
        if (reason == null || reason.isBlank()) {
            throw new IllegalStateException("模型流在结束前中断");
        }
        org.springframework.ai.chat.metadata.Usage usage = finalUsage.get();
        LanguageModel.Usage counts = LanguageModel.Usage.empty();
        if (usage != null && usage.getPromptTokens() != null) {
            long cacheRead = number(usage.getCacheReadInputTokens());
            long cacheWrite = number(usage.getCacheWriteInputTokens());
            // Spring AI 的 promptTokens 包含缓存命中部分，而 DeepSeek 的 input_tokens 不包含。
            // 减去缓存计数后，事件字段才能与服务端的用量口径保持一致。
            int uncachedInput = (int) Math.max(0, number(usage.getPromptTokens()) - cacheRead - cacheWrite);
            counts = new LanguageModel.Usage(uncachedInput, number(usage.getCompletionTokens()),
                    cacheRead, cacheWrite);
        }
        return new Response(response.getResult().getOutput(), reason, counts);
    }

    /**
     * Spring AI 需要 ToolCallback 才能生成工具 schema，但我们只交给它定义。
     * 如果框架意外尝试直接执行，这里会报错，避免悄悄跳过我们自己的 AgentLoop。
     */
    private static ToolCallback definitionOnly(ToolDefinition definition) {
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return definition;
            }

            @Override
            public String call(String input) {
                throw new IllegalStateException("工具必须由 Rooot AgentLoop 调度");
            }
        };
    }

    private static int number(Integer value) {
        return value == null ? 0 : value;
    }

    private static long number(Long value) {
        return value == null ? 0 : value;
    }

    @Override
    public void close() {
        model.getAnthropicClient().close();
        model.getAnthropicClientAsync().close();
    }
}
