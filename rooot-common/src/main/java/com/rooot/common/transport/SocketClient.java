package com.rooot.common.transport;

import com.rooot.common.protocol.JsonCodec;
import com.rooot.common.protocol.JsonRpcRequest;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * CLI 和 TUI 共用的客户端。一个读线程拆分两类消息：
 * JSON-RPC 响应按 id 找到等待它的 Future；事件则交给注册的监听器。
 */
public final class SocketClient implements AutoCloseable {
    private static final int MAX_LINE_CHARS = 1024 * 1024;
    private final Socket socket;
    private final BufferedReader reader;
    private final BufferedWriter writer;
    private final Object writeLock = new Object();
    private final Map<String, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<Consumer<JsonNode>> listeners = new CopyOnWriteArrayList<>();
    private final CompletableFuture<Void> disconnected = new CompletableFuture<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    private SocketClient(Socket socket) throws IOException {
        this.socket = socket;
        this.reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
        this.writer = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
        Thread.ofVirtual().name("rooot-ipc-reader").start(this::readLoop);
    }

    public static SocketClient connect(String host, int port) throws IOException {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(host, port), 3000);
            return new SocketClient(socket);
        } catch (IOException | RuntimeException e) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // 连接失败时尽力释放未使用的 socket。
            }
            throw e;
        }
    }

    public void onEvent(Consumer<JsonNode> listener) {
        listeners.add(listener);
    }

    public CompletableFuture<Void> disconnected() {
        return disconnected;
    }

    public JsonNode call(String method, Map<String, Object> params) throws IOException {
        return call(method, params, Duration.ofSeconds(15));
    }

    public JsonNode call(String method, Map<String, Object> params, Duration timeout) throws IOException {
        if (closed.get()) {
            throw new IOException("Core 连接已断开");
        }
        String id = UUID.randomUUID().toString();
        CompletableFuture<JsonNode> response = new CompletableFuture<>();
        pending.put(id, response);
        try {
            String line = JsonCodec.write(new JsonRpcRequest("2.0", id, method, params));
            synchronized (writeLock) {
                if (closed.get()) {
                    throw new IOException("Core 连接已断开");
                }
                writer.write(line);
                writer.write('\n');
                writer.flush();
            }
            // 会话请求可能运行很久；null 表示只等待完成、断线或线程中断，不影响普通请求的 15 秒超时。
            JsonNode envelope = timeout == null ? response.get() : response.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            JsonNode error = envelope.get("error");
            if (error != null && error.isObject()) {
                JsonNode code = error.get("code");
                JsonNode message = error.get("message");
                throw new RemoteRpcException(code == null ? -1 : code.asInt(),
                        message != null && message.isString() ? message.stringValue() : "Core 命令失败");
            }
            JsonNode result = envelope.get("result");
            if (result == null || error != null) {
                throw new IOException("Core 响应格式无效");
            }
            return result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("等待 Core 响应时被中断", e);
        } catch (TimeoutException e) {
            throw new IOException("等待 Core 响应超时", e);
        } catch (ExecutionException e) {
            throw new IOException("Core 连接已断开", e.getCause());
        } finally {
            pending.remove(id);
        }
    }

    public JsonNode callUntilComplete(String method, Map<String, Object> params) throws IOException {
        return call(method, params, null);
    }

    private void readLoop() {
        try {
            String line;
            while ((line = readLine()) != null) {
                JsonNode message = JsonCodec.readTree(line);
                if (message == null || !message.isObject()) {
                    throw new IOException("Core 消息格式无效");
                }
                JsonNode kind = message.get("kind");
                if (kind != null && kind.isString() && "event".equals(kind.stringValue())) {
                    JsonNode event = message.get("event");
                    if (event != null && event.isObject()) {
                        for (Consumer<JsonNode> listener : listeners) {
                            try {
                                listener.accept(event);
                            } catch (RuntimeException ignored) {
                                // 单个显示监听器失败不能中断 RPC 分发。
                            }
                        }
                    }
                    continue;
                }
                JsonNode version = message.get("jsonrpc");
                JsonNode id = message.get("id");
                if (version != null && version.isString() && "2.0".equals(version.stringValue())
                        && id != null && id.isString()) {
                    CompletableFuture<JsonNode> response = pending.get(id.stringValue());
                    if (response != null) {
                        response.complete(message);
                    }
                }
            }
        } catch (IOException | JacksonException ignored) {
            // 连接断开统一通过 disconnected 和待处理 Future 通知调用方。
        } finally {
            close();
        }
    }

    private String readLine() throws IOException {
        StringBuilder line = new StringBuilder();
        int c;
        while ((c = reader.read()) != -1) {
            if (c == '\n') {
                return line.toString();
            }
            if (line.length() >= MAX_LINE_CHARS) {
                throw new IOException("Core 消息过长");
            }
            line.append((char) c);
        }
        if (!line.isEmpty()) {
            throw new IOException("Core 消息未以换行结束");
        }
        return null;
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // 另一端可能已经断开。
            }
            IOException failure = new IOException("Core 连接已断开");
            pending.values().forEach(future -> future.completeExceptionally(failure));
            pending.clear();
            disconnected.complete(null);
        }
    }

    /** 服务端明确返回的业务错误，保留错误码以便客户端显示合适的提示。 */
    public static final class RemoteRpcException extends IOException {
        private final int code;

        public RemoteRpcException(int code, String message) {
            super(message);
            this.code = code;
        }

        public int code() {
            return code;
        }
    }
}
