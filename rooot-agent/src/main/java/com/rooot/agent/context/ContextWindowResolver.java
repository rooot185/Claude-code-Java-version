package com.rooot.agent.context;

import com.rooot.agent.config.AgentConfig;
import com.rooot.common.protocol.JsonCodec;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.JsonNode;

/**
 * 负责回答“当前模型最多能接收多少 token”。模型服务不一定提供此信息，
 * 因此每个结果都附带来源；200,000 只是最后的估算，绝不是服务端承诺。
 */
public final class ContextWindowResolver {
    private static final long FALLBACK = 200_000;
    private static final long CACHE_NANOS = Duration.ofMinutes(5).toNanos();
    private static final int MAX_RESPONSE_BYTES = 1024 * 1024;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    public Window resolve(AgentConfig config) {
        if (config.contextWindow() != null && config.contextWindow() > 0)
            return new Window(config.contextWindow(), "configured");
        URI endpoint;
        try {
            URI base = URI.create(config.baseUrl());
            endpoint = config.modelsUrl() == null ? defaultEndpoint(base) : URI.create(config.modelsUrl());
            if (!sameOrigin(base, endpoint)) return fallback(config);
        } catch (IllegalArgumentException e) {
            return fallback(config);
        }
        String key = endpoint + "\n" + config.model(); // 不把密钥放进缓存键或日志。
        Cached cached = cache.get(key);
        if (cached != null && System.nanoTime() - cached.created() < CACHE_NANOS) return cached.window();
        Window result = query(endpoint, config);
        if (result == null) result = fallback(config);
        // 即使服务暂时不可用也短暂缓存回退，避免每一轮反复等待或请求服务。
        if (cache.size() >= 100) cache.clear();
        cache.put(key, new Cached(result, System.nanoTime()));
        return result;
    }

    private Window query(URI endpoint, AgentConfig config) {
        CompletableFuture<HttpResponse<byte[]>> pending = null;
        try {
            HttpRequest request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(3))
                    .header("Authorization", "Bearer " + config.apiKey()).header("Accept", "application/json")
                    .GET().build();
            // 整个响应（包括 body）有总超时及大小上限，避免模型目录接口占住运行线程。
            pending = client.sendAsync(request, ignored -> new LimitedBody());
            HttpResponse<byte[]> response = pending.get(4, TimeUnit.SECONDS);
            if (response.statusCode() != 200) return null;
            JsonNode root = JsonCodec.readTree(new String(response.body(), StandardCharsets.UTF_8));
            JsonNode items = root == null ? null : root.get("data");
            if (items == null || !items.isArray()) return null;
            for (JsonNode item : items) {
                JsonNode id = item.get("id");
                JsonNode window = item.get("context_window");
                if (id != null && id.isString() && config.model().equals(id.stringValue())
                        && window != null && window.isIntegralNumber() && window.canConvertToLong()
                        && window.asLong() > 0) return new Window(window.asLong(), "service");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
            // 第三方异常可能包含地址或认证信息；使用标明来源的回退值即可。
        } finally {
            if (pending != null && !pending.isDone()) pending.cancel(true);
        }
        return null;
    }

    /** HttpClient 的流式订阅者：服务响应超过上限时立即取消，不缓存无限大的 body。 */
    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private Flow.Subscription subscription;
        @Override public CompletionStage<byte[]> getBody() { return body; }
        @Override public void onSubscribe(Flow.Subscription value) { subscription = value; value.request(1); }
        @Override public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > MAX_RESPONSE_BYTES - bytes.size()) {
                    subscription.cancel();
                    body.completeExceptionally(new IllegalStateException("模型列表过大"));
                    return;
                }
                byte[] part = new byte[buffer.remaining()];
                buffer.get(part);
                bytes.writeBytes(part);
            }
            subscription.request(1);
        }
        @Override public void onError(Throwable error) { body.completeExceptionally(error); }
        @Override public void onComplete() { body.complete(bytes.toByteArray()); }
    }

    private static URI defaultEndpoint(URI base) {
        String path = base.getPath() == null ? "" : base.getPath().replaceAll("/+$", "");
        if (path.endsWith("/anthropic")) path = path.substring(0, path.length() - "/anthropic".length());
        return base.resolve(path + "/models");
    }

    private static boolean sameOrigin(URI base, URI target) {
        if (base.getScheme() == null || base.getHost() == null || target.getScheme() == null
                || target.getHost() == null || target.getUserInfo() != null || target.getFragment() != null)
            return false;
        String scheme = target.getScheme();
        return (scheme.equalsIgnoreCase("https") || scheme.equalsIgnoreCase("http"))
                && base.getScheme().equalsIgnoreCase(scheme)
                && base.getHost().equalsIgnoreCase(target.getHost()) && port(base) == port(target);
    }

    private static int port(URI uri) {
        return uri.getPort() >= 0 ? uri.getPort() : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private static Window fallback(AgentConfig config) {
        try {
            URI base = URI.create(config.baseUrl());
            // 已知值仅匹配 2026-12 核验过的同一官方服务和模型；服务升级后仍可能过时。
            if ("https".equalsIgnoreCase(base.getScheme()) && "api.deepseek.com".equalsIgnoreCase(base.getHost())
                    && port(base) == 443 && "deepseek-v4-pro".equals(config.model()))
                return new Window(1_048_576, "known_estimate");
        } catch (IllegalArgumentException ignored) { }
        return new Window(FALLBACK, "fallback_estimate");
    }

    public record Window(long tokens, String source) {
        public Window {
            if (tokens <= 0) throw new IllegalArgumentException("上下文窗口必须是正整数");
        }
    }
    private record Cached(Window window, long created) { }
}
