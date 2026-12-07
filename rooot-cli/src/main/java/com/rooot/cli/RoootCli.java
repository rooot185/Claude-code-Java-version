package com.rooot.cli;

import com.rooot.agent.AgentRunner;
import com.rooot.agent.config.AgentConfig;
import com.rooot.agent.config.AgentConfigLoader;
import com.rooot.agent.llm.SpringAiLanguageModel;
import com.rooot.common.RoootVersion;
import com.rooot.common.config.ConfigException;
import com.rooot.common.config.ConfigLoader;
import com.rooot.common.config.RoootConfig;
import com.rooot.common.protocol.JsonCodec;
import com.rooot.common.protocol.JsonRpcRequest;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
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
import java.util.concurrent.TimeUnit;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * 独立的普通 Java 命令行入口，不启动 Spring 容器。
 * ping 通过 TCP 与 Core 交互；S1 的 run 暂时在 CLI 自己的进程里运行 Agent。
 */
public final class RoootCli {
    private static final String REQUEST_ID = "cli-1";
    private static final int CONNECT_TIMEOUT_MS = 3000;
    private static final int RESPONSE_TIMEOUT_MS = 10000;

    private RoootCli() {
    }

    public static void main(String[] args) {
        // Windows 的 Java 可能把重定向输出按 GBK 编码，而接收方按 UTF-8 解码。
        // 真实交互终端保留其原有编码；管道或文件输出统一使用 UTF-8。
        PrintStream out = System.console() == null ? new PrintStream(System.out, true, StandardCharsets.UTF_8)
                : System.out;
        PrintStream err = System.console() == null ? new PrintStream(System.err, true, StandardCharsets.UTF_8)
                : System.err;
        System.exit(run(args, out, err));
    }

    /** 解析子命令；返回值就是进程退出码，0 表示成功。 */
    static int run(String[] args, PrintStream out, PrintStream err) {
        if (args.length == 1 && "--version".equals(args[0])) {
            out.println("RoootClaude " + RoootVersion.VERSION);
            return 0;
        }
        if (args.length == 1 && "ping".equals(args[0])) {
            try {
                return ping(ConfigLoader.load(), out, err);
            } catch (ConfigException e) {
                err.println("error: " + e.getMessage());
                return 1;
            }
        }
        if (args.length == 3 && "run".equals(args[0]) && "--goal".equals(args[1])
                && !args[2].isBlank()) {
            return runAgent(args[2], out, err);
        }
        err.println("Usage: rooot ping | rooot --version | rooot run --goal \"<目标>\"");
        return 1;
    }

    /** 只有 run 需要读取 API Key；ping 和 --version 在没有密钥时仍然可用。 */
    private static int runAgent(String goal, PrintStream out, PrintStream err) {
        try {
            AgentConfig config = AgentConfigLoader.load();
            try (SpringAiLanguageModel model = new SpringAiLanguageModel(config)) {
                Path workingDirectory = Path.of("").toAbsolutePath().normalize();
                AgentRunner runner = new AgentRunner(model, config.model(), config.maxSteps(), workingDirectory,
                        new StdoutPrinter(out, err), err);
                AgentRunner.Result result = runner.run(goal);
                return "success".equals(result.status()) ? 0 : 1;
            }
        } catch (ConfigException e) {
            err.println("error: " + e.getMessage());
            return 1;
        } catch (IOException e) {
            err.println("error: 无法创建运行记录或访问当前工作目录");
            return 1;
        } catch (RuntimeException e) {
            // 不直接打印底层客户端异常，避免把认证信息写到终端或日志。
            err.println("error: 无法启动 Agent，请检查模型配置和运行环境");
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
