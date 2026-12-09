package com.rooot.cli;

import com.rooot.common.RoootVersion;
import com.rooot.common.config.ConfigException;
import com.rooot.common.config.ConfigLoader;
import com.rooot.common.config.RoootConfig;
import com.rooot.common.protocol.JsonCodec;
import com.rooot.common.protocol.JsonRpcRequest;
import com.rooot.common.transport.SocketClient;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * 独立的普通 Java 命令行入口，不启动 Spring 容器。
 * ping 和 run 通过 TCP 与 Core 交互；CLI 不使用模型密钥，也不通过 IPC 传递它。
 */
public final class RoootCli {
    private static final String REQUEST_ID = "cli-1";
    private static final int CONNECT_TIMEOUT_MS = 3000;
    private static final int RESPONSE_TIMEOUT_MS = 10000;

    private RoootCli() {
    }

    public static void main(String[] args) {
        // 明确使用 UTF-8，避免 Windows 的 GBK 默认输出与 PowerShell、管道接收方不一致。
        // 如果使用老式 CMD 并且其代码页不是 UTF-8，可先执行 chcp 65001。
        PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        PrintStream err = new PrintStream(System.err, true, StandardCharsets.UTF_8);
        System.exit(run(args, out, err));
    }

    /** 解析子命令；返回值就是进程退出码，0 表示成功。 */
    static int run(String[] args, PrintStream out, PrintStream err) {
        return run(args, System.in, out, err);
    }

    static int run(String[] args, InputStream in, PrintStream out, PrintStream err) {
        if (args.length == 1 && "--version".equals(args[0])) {
            out.println("RoootClaude " + RoootVersion.VERSION);
            return 0;
        }
        if (args.length >= 1 && "trace".equals(args[0])) {
            try {
                return TraceCommand.run(args, ConfigLoader.load(), out, err);
            } catch (ConfigException e) {
                err.println("error: " + e.getMessage());
                return 1;
            }
        }
        if (args.length == 1 && "ping".equals(args[0])) {
            try {
                return ping(ConfigLoader.load(), out, err);
            } catch (ConfigException e) {
                err.println("error: " + e.getMessage());
                return 1;
            }
        }
        if (args.length == 2 && "core".equals(args[0])) {
            try {
                return new CoreProcessManager(ConfigLoader.load(), out, err).execute(args[1]);
            } catch (ConfigException e) {
                err.println("error: " + e.getMessage());
                return 1;
            }
        }
        if (args.length == 3 && "run".equals(args[0]) && "--goal".equals(args[1])
                && !args[2].isBlank()) {
            return runAgent(args[2], out, err);
        }
        if (args.length == 1 && "chat".equals(args[0])) {
            return chat(in, out, err);
        }
        err.println("Usage: rooot ping | rooot --version | rooot core start|status|stop | "
                + "rooot run --goal \"<目标>\" | rooot chat | rooot trace [run_id] [--layer <层>] [--direction <方向>] [--raw] [--follow]");
        return 1;
    }

    /** 一个 chat 只创建一个会话；等待同步 RPC 时，SocketClient 的读线程仍负责实时显示事件。 */
    private static int chat(InputStream input, PrintStream out, PrintStream err) {
        try {
            RoootConfig config = ConfigLoader.load();
            try (SocketClient client = SocketClient.connect(config.host(), config.port())) {
                String workspace = Path.of("").toAbsolutePath().normalize().toString();
                JsonNode created = client.call("session.create", Map.of("workspace", workspace));
                String sessionId = StdoutPrinter.text(created, "session_id");
                if (sessionId.isBlank()) throw new IOException("Core 未返回会话 ID");
                try {
                    StdoutPrinter printer = new StdoutPrinter(out, err);
                    client.onEvent(printer);
                    client.call("event.subscribe", Map.of("topics", List.of("*"), "scope", "session:" + sessionId));
                    out.println("[session] " + sessionId + "（输入 /exit 或 Ctrl+Z 结束）");
                    BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
                    while (true) {
                        out.print("> ");
                        out.flush();
                        String line = reader.readLine();
                        if (line == null || line.strip().equals("/exit") || line.strip().equals("/quit")) break;
                        if (line.isBlank()) continue;
                        client.callUntilComplete("session.send_message", Map.of("session_id", sessionId, "content", line));
                    }
                } finally {
                    if (!client.disconnected().isDone()) client.call("session.close", Map.of("session_id", sessionId));
                }
                return 0;
            }
        } catch (ConnectException e) {
            err.println("error: core not running");
        } catch (ConfigException | IOException e) {
            err.println("error: " + e.getMessage());
        }
        return 1;
    }

    /** 先订阅再发起运行，防止 run.started 早于 CLI 建立监听而丢失。 */
    private static int runAgent(String goal, PrintStream out, PrintStream err) {
        try {
            RoootConfig config = ConfigLoader.load();
            try (SocketClient client = SocketClient.connect(config.host(), config.port())) {
                BlockingQueue<JsonNode> events = new ArrayBlockingQueue<>(16384);
                AtomicBoolean overflow = new AtomicBoolean();
                client.onEvent(event -> {
                    if (!events.offer(event)) {
                        overflow.set(true);
                        client.close();
                    }
                });
                client.call("event.subscribe", Map.of("topics", List.of("run.*", "step.*", "tool.*", "llm.*", "log.*"),
                        "scope", "global"));
                String workspace = Path.of("").toAbsolutePath().normalize().toString();
                JsonNode result = client.call("agent.run", Map.of("goal", goal, "workspace", workspace));
                JsonNode id = result.get("run_id");
                if (id == null || !id.isString() || id.stringValue().isBlank()) {
                    throw new IOException("Core 未返回有效运行 ID");
                }
                String runId = id.stringValue();
                StdoutPrinter printer = new StdoutPrinter(out, err);
                while (true) {
                    // 命令响应到达之前产生的事件已经放进队列，因此不会丢失。
                    JsonNode event = events.poll(250, TimeUnit.MILLISECONDS);
                    if (event == null) {
                        if (client.disconnected().isDone()) {
                            throw new IOException(overflow.get() ? "事件太多，客户端无法及时处理" : "Core 连接已断开");
                        }
                        continue;
                    }
                    if (!runId.equals(StdoutPrinter.text(event, "run_id"))) {
                        continue;
                    }
                    printer.accept(event);
                    if ("run.finished".equals(StdoutPrinter.text(event, "type"))) {
                        return "success".equals(StdoutPrinter.text(event, "status")) ? 0 : 1;
                    }
                }
            }
        } catch (ConfigException e) {
            err.println("error: " + e.getMessage());
            return 1;
        } catch (SocketClient.RemoteRpcException e) {
            err.println("error: " + e.getMessage());
            return 1;
        } catch (ConnectException e) {
            err.println("error: core not running");
            return 1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            err.println("error: 运行被中断");
            return 1;
        } catch (IOException e) {
            err.println("error: " + e.getMessage());
            return 1;
        } catch (RuntimeException e) {
            err.println("error: 无法与 Core 完成运行");
            return 1;
        }
    }

    /** 连接、发送一行请求、读取一行响应；耗时由客户端在本地计算。 */
    private static int ping(RoootConfig config, PrintStream out, PrintStream err) {
        long startedAtNanos = System.nanoTime();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(config.host(), config.port()), CONNECT_TIMEOUT_MS);
            socket.setSoTimeout(RESPONSE_TIMEOUT_MS);
            try (BufferedWriter writer = new BufferedWriter(
                         new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
                 BufferedReader reader = new BufferedReader(
                         new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))) {
                JsonRpcRequest request = new JsonRpcRequest(
                        "2.0", REQUEST_ID, "core.ping",
                        Map.of("client", "rooot-cli/" + RoootVersion.VERSION));
                writer.write(JsonCodec.write(request));
                writer.write('\n');
                writer.flush();

                String line = reader.readLine();
                long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos);
                return displayResponse(line, latencyMs, out, err);
            }
        } catch (ConnectException e) {
            err.println("error: core not running (" + config.address() + ")");
            return 1;
        } catch (SocketTimeoutException e) {
            err.println("error: core connection timed out (" + config.address() + ")");
            return 1;
        } catch (IOException e) {
            err.println("error: cannot communicate with core (" + config.address() + ")");
            return 1;
        }
    }

    /** 收到响应后仍需验证协议边界，不能假定另一端一定发送了正确的数据。 */
    private static int displayResponse(String line, long latencyMs, PrintStream out, PrintStream err) {
        try {
            if (line == null) {
                throw new IllegalArgumentException("missing response");
            }
            JsonNode response = JsonCodec.readTree(line);
            JsonNode version = response == null ? null : response.get("jsonrpc");
            JsonNode id = response == null ? null : response.get("id");
            if (response == null || !response.isObject()
                    || version == null || !version.isString() || !"2.0".equals(version.stringValue())
                    || id == null || !id.isString() || !REQUEST_ID.equals(id.stringValue())) {
                throw new IllegalArgumentException("invalid response envelope");
            }

            JsonNode error = response.get("error");
            JsonNode result = response.get("result");
            if (error != null && result == null && error.isObject()) {
                JsonNode code = error.get("code");
                JsonNode message = error.get("message");
                if (code == null || !code.isIntegralNumber() || message == null || !message.isString()) {
                    throw new IllegalArgumentException("invalid error");
                }
                err.println("error: " + code.asInt() + " " + message.stringValue());
                return 1;
            }
            if (error != null || result == null || !result.isObject()) {
                throw new IllegalArgumentException("invalid result");
            }
            JsonNode serverVersion = result.get("server_version");
            JsonNode uptime = result.get("uptime_ms");
            JsonNode receivedAt = result.get("received_at");
            if (serverVersion == null || !serverVersion.isString()
                    || uptime == null || !uptime.isIntegralNumber() || uptime.longValue() < 0
                    || receivedAt == null || !receivedAt.isString()) {
                throw new IllegalArgumentException("invalid pong result");
            }
            Instant.parse(receivedAt.stringValue());
            out.println("pong server=" + serverVersion.stringValue()
                    + " uptime=" + uptime.longValue() + "ms latency=" + latencyMs + "ms");
            return 0;
        } catch (JacksonException | IllegalArgumentException | DateTimeParseException e) {
            err.println("error: invalid response from core");
            return 1;
        }
    }
}
