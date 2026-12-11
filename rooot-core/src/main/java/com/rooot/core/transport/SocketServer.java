package com.rooot.core.transport;

import com.rooot.common.protocol.JsonCodec;
import com.rooot.common.protocol.JsonRpcFailure;
import com.rooot.common.protocol.RpcCodes;
import com.rooot.common.trace.TraceRecord;
import com.rooot.common.trace.TraceSink;
import com.rooot.core.rpc.RpcDispatcher;
import java.io.BufferedInputStream;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import tools.jackson.databind.JsonNode;

/**
 * TCP 服务端。一个平台线程负责接受连接，每个客户端由独立虚拟线程处理。
 * 平台线程保持 Core 进程存活；虚拟线程可以用顺序读写表达并发连接。
 */
public final class SocketServer implements SmartLifecycle {
    private static final Logger LOGGER = LoggerFactory.getLogger(SocketServer.class);
    private final String host;
    private final int port;
    private final RpcDispatcher dispatcher;
    private final Consumer<RpcDispatcher.Connection> onDisconnect;
    private final TraceSink trace;
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();

    private volatile boolean running;
    private ServerSocket listener;
    private ExecutorService workers;

    public SocketServer(String host, int port, RpcDispatcher dispatcher) {
        this(host, port, dispatcher, ignored -> { });
    }

    public SocketServer(String host, int port, RpcDispatcher dispatcher,
                        Consumer<RpcDispatcher.Connection> onDisconnect) {
        this(host, port, dispatcher, onDisconnect, TraceSink.NONE);
    }

    public SocketServer(String host, int port, RpcDispatcher dispatcher,
                        Consumer<RpcDispatcher.Connection> onDisconnect, TraceSink trace) {
        this.host = host;
        this.port = port;
        this.dispatcher = dispatcher;
        this.onDisconnect = onDisconnect;
        this.trace = trace;
    }

    /** Spring 容器启动时绑定端口，端口被占用时让启动明确失败。 */
    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        ServerSocket newListener = null;
        try {
            newListener = new ServerSocket();
            newListener.bind(new InetSocketAddress(host, port));
            listener = newListener;
            workers = Executors.newVirtualThreadPerTaskExecutor();
            running = true;
            Thread.ofPlatform().name("rooot-core-accept").daemon(false).start(this::acceptLoop);
            LOGGER.info("Rooot Core listening on {}:{}", host, listener.getLocalPort());
        } catch (IOException e) {
            if (newListener != null) {
                try {
                    newListener.close();
                } catch (IOException ignored) {
                    // 绑定失败时尽力释放尚未启动成功的 socket。
                }
            }
            throw new IllegalStateException("无法监听 " + host + ":" + port, e);
        }
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket client = listener.accept();
                if (!running) {
                    client.close();
                    break;
                }
                clients.add(client);
                try {
                    workers.submit(() -> handleClient(client));
                } catch (RejectedExecutionException e) {
                    clients.remove(client);
                    client.close();
                    if (running) {
                        LOGGER.warn("无法接收新的客户端连接", e);
                    }
                }
            } catch (SocketException e) {
                if (running) {
                    LOGGER.error("TCP 监听意外结束", e);
                }
                break;
            } catch (IOException e) {
                if (running) {
                    LOGGER.warn("接收客户端连接失败", e);
                }
            }
        }
    }

    private void handleClient(Socket client) {
        ClientConnection connection = null;
        try (client;
             BufferedInputStream input = new BufferedInputStream(client.getInputStream())) {
            connection = new ClientConnection(client, trace);
            NdjsonFrameReader reader = new NdjsonFrameReader(input);
            while (running && !client.isClosed()) {
                String frame;
                try {
                    frame = reader.readFrame();
                } catch (NdjsonFrameReader.FrameTooLargeException e) {
                    // 读循环即将退出，因此等错误行真正写出后再关闭连接。
                    connection.sendAndWait(JsonCodec.write(JsonRpcFailure.of(
                            null, RpcCodes.INVALID_REQUEST, "Request too large")));
                    return;
                }
                if (frame == null) {
                    return;
                }
                if (isLongSessionRequest(frame)) {
                    // 该 RPC 要等模型整轮结束；交给独立线程，读循环才能继续接收同连接的其他请求。
                    ClientConnection target = connection;
                    workers.submit(() -> target.send(dispatcher.dispatch(frame, target)));
                } else {
                    connection.send(dispatcher.dispatch(frame, connection));
                }
            }
        } catch (IOException e) {
            if (running) {
                LOGGER.debug("客户端连接结束: {}", e.getMessage());
            }
        } finally {
            if (connection != null) {
                onDisconnect.accept(connection);
                connection.close();
            }
            clients.remove(client);
        }
    }

    private static boolean isLongSessionRequest(String frame) {
        try {
            var root = JsonCodec.readTree(frame);
            var method = root == null ? null : root.get("method");
            return method != null && method.isString() && (method.stringValue().equals("session.send_message")
                    || method.stringValue().equals("session.compact"));
        } catch (RuntimeException e) {
            // 非法消息仍交给分发器，统一返回标准 JSON-RPC 错误。
            return false;
        }
    }

    /**
     * 一个连接只有一个写线程。RPC 响应与事件都排进同一队列，避免两个线程把 JSON 行写乱。
     * 队列有上限：客户端长期不读取时断开它，不能让整个 Agent 一直等待慢客户端。
     */
    private static final class ClientConnection implements RpcDispatcher.Connection {
        private static final int MAX_QUEUED_LINES = 16384;
        private final Socket socket;
        private final TraceSink trace;
        private final String clientId = "client-" + UUID.randomUUID().toString().substring(0, 8);
        private final BufferedWriter output;
        private final BlockingQueue<Frame> frames = new ArrayBlockingQueue<>(MAX_QUEUED_LINES);
        private final AtomicBoolean closed = new AtomicBoolean();
        private final Thread writer;

        private ClientConnection(Socket socket, TraceSink trace) throws IOException {
            this.socket = socket;
            this.trace = trace;
            this.output = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
            this.writer = Thread.ofVirtual().name("rooot-ipc-writer").unstarted(this::writeLoop);
            this.writer.start();
        }

        @Override
        public boolean send(String json) {
            return enqueue(new Frame(json, null));
        }

        @Override public String traceClientId() { return clientId; }

        private void sendAndWait(String json) {
            CompletableFuture<Void> sent = new CompletableFuture<>();
            if (enqueue(new Frame(json, sent))) {
                try {
                    sent.get(5, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                    // 对方已断开或不读取时，不让清理过程永久等待。
                }
            }
        }

        private boolean enqueue(Frame frame) {
            if (closed.get() || !frames.offer(frame)) {
                close();
                return false;
            }
            return true;
        }

        private void writeLoop() {
            try {
                while (!closed.get()) {
                    Frame frame = frames.take();
                    output.write(frame.json());
                    output.write('\n');
                    output.flush();
                    traceSent(frame.json());
                    if (frame.sent() != null) {
                        frame.sent().complete(null);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException ignored) {
                // 对方断开是正常情况，关闭 socket 会唤醒读取线程并清理订阅。
            } finally {
                close();
            }
        }

        /** 已经成功写入连接后再记录；不表示对方的业务代码已经处理消息。 */
        private void traceSent(String json) {
            try {
                JsonNode root = JsonCodec.readTree(json);
                if (root == null || !root.isObject()) return;
                if (root.get("kind") != null && "event".equals(root.get("kind").stringValue())) {
                    JsonNode event = root.get("event");
                    trace.emit(TraceRecord.of("CORE→CLIENT", "ipc", "push", text(event, "run_id"),
                            null, clientId, Map.of("event_type", text(event, "type"))));
                } else {
                    JsonNode result = root.get("result");
                    String runId = text(result, "run_id");
                    trace.emit(TraceRecord.of("CORE→CLIENT", "ipc", root.get("error") == null ? "response" : "error",
                            runId.isEmpty() ? null : runId, null, clientId, root));
                }
            } catch (RuntimeException ignored) {
                // trace 解析或写入不能改变已经成功发送的响应。
            }
        }

        private static String text(JsonNode node, String field) {
            JsonNode value = node == null ? null : node.get(field);
            return value == null || !value.isString() ? "" : value.stringValue();
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // socket 可能已由另一线程关闭。
                }
                writer.interrupt();
            }
        }

        private record Frame(String json, CompletableFuture<Void> sent) { }
    }

    /**
     * 先关闭监听和所有活动连接，再停止工作线程；被阻塞的读写会随 socket 关闭退出。
     * 多次调用 stop 是安全的，便于 Spring 关闭或测试清理。
     */
    @Override
    public synchronized void stop() {
        if (!running) {
            return;
        }
        running = false;
        try {
            listener.close();
        } catch (IOException e) {
            LOGGER.warn("关闭监听 socket 失败", e);
        }
        for (Socket client : clients) {
            try {
                client.close();
            } catch (IOException e) {
                LOGGER.debug("关闭客户端连接失败", e);
            }
        }
        workers.shutdownNow();
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** 返回实际绑定的端口；测试使用端口 0 时可通过它获取系统分配的端口。 */
    public int localPort() {
        if (!running || listener == null) {
            throw new IllegalStateException("Core 尚未启动");
        }
        return listener.getLocalPort();
    }
}
