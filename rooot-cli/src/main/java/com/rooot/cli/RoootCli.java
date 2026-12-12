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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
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
            return runAgent(args[2], in, out, err);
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
                    BlockingQueue<JsonNode> events = new ArrayBlockingQueue<>(16384);
                    client.onEvent(event -> { if (!events.offer(event)) client.close(); });
                    client.call("event.subscribe", Map.of("topics", List.of("*"), "scope", "session:" + sessionId));
                    out.println("[session] " + sessionId + "（/compact [重点] 压缩；/exit 或 Ctrl+Z 结束）");
                    InputLines lines = new InputLines(input);
                    while (true) {
                        out.print("> ");
                        out.flush();
                        // 等待下一条消息时仍处理后台子 Agent 的输出和审批。
                        String line = null;
                        while (line == null) {
                            if (!events.isEmpty()) processEvents(client, events, lines, printer, out, null, new AtomicBoolean(true));
                            line = lines.poll();
                            if (InputLines.EOF.equals(line)) { line = null; break; }
                            if (line == null) {
                                if (client.disconnected().isDone()) throw new IOException("Core 连接已断开");
                                Thread.sleep(50);
                            }
                        }
                        if (line == null || line.strip().equals("/exit") || line.strip().equals("/quit")) break;
                        if (line.isBlank()) continue;
                        String command = line.strip();
                        boolean compact = command.equals("/compact") || command.startsWith("/compact ");
                        String focus = compact ? command.substring("/compact".length()).strip() : "";
                        String method = compact ? "session.compact" : "session.send_message";
                        Map<String, Object> request = compact
                                ? Map.of("session_id", sessionId, "focus", focus)
                                : Map.of("session_id", sessionId, "content", line);
                        AtomicBoolean done = new AtomicBoolean();
                        AtomicReference<IOException> failure = new AtomicReference<>();
                        Thread.ofVirtual().name("rooot-cli-send").start(() -> {
                            try { client.callUntilComplete(method, request); }
                            catch (IOException e) { failure.set(e); }
                            finally { done.set(true); }
                        });
                        processEvents(client, events, lines, printer, out, null, done);
                        if (failure.get() != null) {
                            if (!compact || client.disconnected().isDone()) throw failure.get();
                            err.println("error: " + failure.get().getMessage());
                        }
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
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            err.println("error: 会话已中断");
        }
        return 1;
    }

    /** 先订阅再发起运行，防止 run.started 早于 CLI 建立监听而丢失。 */
    private static int runAgent(String goal, InputStream input, PrintStream out, PrintStream err) {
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
                client.call("event.subscribe", Map.of("topics", List.of("run.*", "step.*", "tool.*", "llm.*", "context.*", "log.*", "permission.*", "skill.*", "subagent.*"),
                        "scope", "global"));
                String workspace = Path.of("").toAbsolutePath().normalize().toString();
                JsonNode result = client.call("agent.run", Map.of("goal", goal, "workspace", workspace));
                JsonNode id = result.get("run_id");
                if (id == null || !id.isString() || id.stringValue().isBlank()) {
                    throw new IOException("Core 未返回有效运行 ID");
                }
                String runId = id.stringValue();
                StdoutPrinter printer = new StdoutPrinter(out, err);
                String status = processEvents(client, events, new InputLines(input), printer, out, runId, null);
                if (overflow.get()) throw new IOException("事件太多，客户端无法及时处理");
                return "success".equals(status) ? 0 : 1;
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

    /** 事件读线程绝不读终端；主线程可同时处理审批、运行完成和断连。 */
    private static String processEvents(SocketClient client, BlockingQueue<JsonNode> events, InputLines input,
                                        StdoutPrinter printer, PrintStream out, String runId, AtomicBoolean done)
            throws IOException, InterruptedException {
        Map<String, JsonNode> approvals = new LinkedHashMap<>();
        boolean eof = false;
        String status = "";
        while (done == null || !done.get() || !events.isEmpty() || !approvals.isEmpty()) {
            JsonNode event = events.poll(100, TimeUnit.MILLISECONDS);
            if (event != null && (runId == null || runId.equals(StdoutPrinter.text(event, "run_id"))
                    || runId.equals(StdoutPrinter.text(event, "parent_run_id"))
                    || runId.equals(StdoutPrinter.text(event, "root_run_id")))) {
                String type = StdoutPrinter.text(event, "type");
                printer.accept(event);
                if ("run.finished".equals(type) && !approvals.isEmpty()) {
                    String first = approvals.keySet().iterator().next();
                    String finishedRun = StdoutPrinter.text(event, "run_id");
                    approvals.values().removeIf(request -> finishedRun.equals(StdoutPrinter.text(request, "run_id")));
                    if (!approvals.containsKey(first) && !approvals.isEmpty()) {
                        showApproval(out, approvals.values().iterator().next());
                    }
                }
                if ("permission.requested".equals(type)) {
                    approvals.put(StdoutPrinter.text(event, "request_id"), event);
                    if (approvals.size() == 1) showApproval(out, event);
                } else if ("permission.resolved".equals(type)) {
                    boolean first = !approvals.isEmpty() && approvals.keySet().iterator().next()
                            .equals(StdoutPrinter.text(event, "request_id"));
                    approvals.remove(StdoutPrinter.text(event, "request_id"));
                    if (first && !approvals.isEmpty()) showApproval(out, approvals.values().iterator().next());
                } else if ("run.finished".equals(type)
                        && (runId == null || runId.equals(StdoutPrinter.text(event, "run_id")))) {
                    status = StdoutPrinter.text(event, "status");
                    if (done == null) return status;
                }
            }
            if (!approvals.isEmpty()) {
                JsonNode approval = approvals.values().iterator().next();
                String answer = eof ? InputLines.EOF : input.poll();
                if (answer != null) {
                    if (InputLines.EOF.equals(answer)) eof = true;
                    String decision = switch (answer.strip().toLowerCase()) {
                        case "y" -> "allow_once";
                        case "a" -> "always_allow";
                        case "d" -> "always_deny";
                        default -> "deny_once";
                    };
                    try {
                        client.call("permission.respond", Map.of("request_id", StdoutPrinter.text(approval, "request_id"),
                                "session_id", StdoutPrinter.text(approval, "session_id"), "decision", decision));
                    } catch (SocketClient.RemoteRpcException ignored) { /* 审批可能刚好超时。 */ }
                    approvals.remove(StdoutPrinter.text(approval, "request_id"));
                    if (!approvals.isEmpty()) showApproval(out, approvals.values().iterator().next());
                }
            }
            if (client.disconnected().isDone()) throw new IOException("Core 连接已断开");
        }
        return status;
    }

    private static void showApproval(PrintStream out, JsonNode event) {
        out.println("\n[审批] " + StdoutPrinter.text(event, "tool_name") + " " + event.get("params"));
        out.print("y=允许一次 a=始终允许 n=拒绝一次 d=始终拒绝 > ");
        out.flush();
    }

    /** 唯一读取 stdin 的线程，避免多个审批和聊天输入争抢同一个流。 */
    private static final class InputLines {
        private static final String EOF = "\u0000";
        private final BlockingQueue<String> lines = new java.util.concurrent.LinkedBlockingQueue<>();
        private volatile boolean ended;
        InputLines(InputStream input) {
            Thread.ofVirtual().name("rooot-cli-input").start(() -> {
                try {
                    BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
                    String line;
                    while ((line = reader.readLine()) != null) lines.put(line);
                } catch (IOException ignored) {
                } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                finally { ended = true; lines.offer(EOF); }
            });
        }
        String take() throws InterruptedException { String s = lines.take(); return EOF.equals(s) ? null : s; }
        String poll() { String s = lines.poll(); return s == null && ended ? EOF : s; }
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
