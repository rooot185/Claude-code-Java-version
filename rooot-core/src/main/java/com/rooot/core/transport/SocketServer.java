package com.rooot.core.transport;

import com.rooot.common.protocol.JsonCodec;
import com.rooot.common.protocol.JsonRpcFailure;
import com.rooot.common.protocol.RpcCodes;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * TCP 服务端。一个平台线程负责接受连接，每个客户端由独立虚拟线程处理。
 * 平台线程保持 Core 进程存活；虚拟线程可以用顺序读写表达并发连接。
 */
public final class SocketServer implements SmartLifecycle {
    private static final Logger LOGGER = LoggerFactory.getLogger(SocketServer.class);
    private final String host;
    private final int port;
    private final RpcDispatcher dispatcher;
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();

    private volatile boolean running;
    private ServerSocket listener;
    private ExecutorService workers;

    public SocketServer(String host, int port, RpcDispatcher dispatcher) {
        this.host = host;
        this.port = port;
        this.dispatcher = dispatcher;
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
        try (client;
             BufferedInputStream input = new BufferedInputStream(client.getInputStream());
             BufferedWriter output = new BufferedWriter(
                     new OutputStreamWriter(client.getOutputStream(), StandardCharsets.UTF_8))) {
            NdjsonFrameReader reader = new NdjsonFrameReader(input);
            while (running && !client.isClosed()) {
                String frame;
                try {
                    frame = reader.readFrame();
                } catch (NdjsonFrameReader.FrameTooLargeException e) {
                    writeLine(output, JsonCodec.write(JsonRpcFailure.of(
                            null, RpcCodes.INVALID_REQUEST, "Request too large")));
                    return;
                }
                if (frame == null) {
                    return;
                }
                writeLine(output, dispatcher.dispatch(frame));
            }
        } catch (IOException e) {
            if (running) {
                LOGGER.debug("客户端连接结束: {}", e.getMessage());
            }
        } finally {
            clients.remove(client);
        }
    }

    private void writeLine(BufferedWriter output, String json) throws IOException {
        output.write(json);
        output.write('\n');
        output.flush();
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
