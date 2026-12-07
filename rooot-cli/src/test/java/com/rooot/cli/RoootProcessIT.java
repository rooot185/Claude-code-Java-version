package com.rooot.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.rooot.common.protocol.JsonCodec;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/** 在单独 JVM 中运行已打包的 Core 和 CLI，覆盖真正的跨进程链路。 */
class RoootProcessIT {
    @TempDir
    Path temporaryHome;

    // 功能：启动后台进程后，独立的 CLI 能显示版本、运行时长和往返耗时。
    // 设计：用操作系统分配的临时端口和临时用户目录，既验证真实 TCP，也不改用户配置。
    @Test
    void separateProcessesCompletePing() throws Exception {
        int port = unusedPort();
        Path log = temporaryHome.resolve("core.log");
        Process core = coreProcess(port, log).start();
        try {
            waitUntilListening(core, port, log);
            ProcessResult cli = runCli(port, "ping");
            assertEquals(0, cli.exitCode(), cli.output());
            assertTrue(cli.output().matches("(?s).*pong server=0\\.0\\.1 uptime=\\d+ms latency=\\d+ms.*"),
                    cli.output());

            // 默认 INFO 文本同时出现在控制台和用户目录中的文件。
            Path defaultLog = temporaryHome.resolve(".rooot/logs/core.log");
            String fileText = waitForText(defaultLog, "Rooot Core listening");
            String consoleText = waitForText(log, "Rooot Core listening");
            assertTrue(fileText.contains(" INFO "), fileText);
            assertTrue(consoleText.contains(" INFO "), consoleText);
        } finally {
            stopProcess(core);
        }
    }

    // 功能：目标端口没有 Core 时，CLI 给出明确提示并返回非零退出码。
    // 设计：只启动 CLI，让连接真实失败，而不是模拟 Socket 异常。
    @Test
    void missingCoreProducesUsefulFailure() throws Exception {
        ProcessResult cli = runCli(unusedPort(), "ping");
        assertNotEquals(0, cli.exitCode());
        assertTrue(cli.output().contains("core not running"), cli.output());
    }

    // 功能：版本命令输出产品名和 S0 版本号。
    // 设计：使用真实 CLI JAR 运行，确认无需启动 Core 也能查询版本。
    @Test
    void versionCanBePrintedWithoutCore() throws Exception {
        ProcessResult cli = runCli(unusedPort(), "--version");
        assertEquals(0, cli.exitCode(), cli.output());
        assertEquals("RoootClaude 0.0.1", cli.output().trim());
    }

    // 功能：没有模型密钥或缺少目标时，run 给出清楚错误；其他命令不依赖密钥。
    @Test
    void runReportsMissingGoalOrKey() throws Exception {
        ProcessResult noGoal = runCli(unusedPort(), "run", "--goal");
        assertNotEquals(0, noGoal.exitCode());
        assertTrue(noGoal.output().contains("--goal"), noGoal.output());
        ProcessResult noKey = runCli(unusedPort(), "run", "--goal", "hello");
        assertNotEquals(0, noKey.exitCode());
        assertTrue(noKey.output().contains("缺少 llm.api-key"), noKey.output());
    }

    // 功能：不启动 Core，真实 CLI 进程也能显示模型流和工具事件，并生成 JSONL。
    // 设计：模型服务是监听本机随机端口的模拟服务，密钥和用户目录都使用测试数据。
    @Test
    void runUsesLocalModelAndPrintsToolProgressWithoutCore() throws Exception {
        Path work = Files.createDirectory(temporaryHome.resolve("work"));
        Files.writeString(work.resolve("sample.txt"), "magic=7391", StandardCharsets.UTF_8);
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> respondToModel(exchange, requests));
        server.start();
        try {
            Path configDirectory = Files.createDirectories(temporaryHome.resolve(".rooot"));
            Files.writeString(configDirectory.resolve("config.properties"),
                    "llm.api-key=test-only-key\nllm.base-url=http://127.0.0.1:"
                            + server.getAddress().getPort() + "/anthropic\n", StandardCharsets.UTF_8);
            ProcessBuilder builder = javaProcess(root().resolve("rooot-cli/target/rooot-cli-0.0.1.jar"),
                    unusedPort(), "run", "--goal", "读取 sample.txt");
            builder.directory(work.toFile());
            builder.redirectErrorStream(true);
            Process process = builder.start();
            try {
                if (!process.waitFor(30, TimeUnit.SECONDS)) {
                    fail("Agent CLI 在 30 秒内未退出");
                }
                String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                assertEquals(0, process.exitValue(), output);
                assertTrue(output.contains("[tool] read_file"), output);
                assertTrue(output.contains("答案：7391"), output);
                assertTrue(output.contains("[run] success"), output);
                assertTrue(!output.contains("test-only-key"), output);
                assertEquals(2, requests.size());
                try (var files = Files.walk(work.resolve("runs"))) {
                    Path events = files.filter(path -> path.getFileName().toString().equals("events.jsonl"))
                            .findFirst().orElseThrow();
                    List<JsonNode> lines = Files.readAllLines(events, StandardCharsets.UTF_8).stream()
                            .map(JsonCodec::readTree).toList();
                    assertEquals("run.started", lines.getFirst().get("type").stringValue());
                    assertEquals("run.finished", lines.getLast().get("type").stringValue());
                }
            } finally {
                stopProcess(process);
            }
        } finally {
            server.stop(0);
        }
    }

    // 功能：日志的环境变量覆盖属性文件，JSON 同时输出到控制台和指定文件。
    // 设计：文件设为 ERROR/text/旧路径，环境变量改为 INFO/json/新路径；只有全部覆盖正确才能找到 INFO JSON。
    @Test
    void loggingEnvironmentOverridesFileAndWritesJson() throws Exception {
        Path configDirectory = Files.createDirectories(temporaryHome.resolve(".rooot"));
        Files.writeString(configDirectory.resolve("config.properties"),
                "log.level=ERROR\nlog.file=~/file-config.log\nlog.format=text\n", StandardCharsets.UTF_8);
        Path configuredLog = temporaryHome.resolve("custom/structured.log");
        Path consoleLog = temporaryHome.resolve("console-json.log");
        int port = unusedPort();
        ProcessBuilder builder = coreProcess(port, consoleLog);
        builder.environment().put("ROOOT_LOG_LEVEL", "INFO");
        builder.environment().put("ROOOT_LOG_FILE", configuredLog.toString());
        builder.environment().put("ROOOT_LOG_FORMAT", "json");
        Process core = builder.start();
        try {
            waitUntilListening(core, port, consoleLog);
            String fileText = waitForText(configuredLog, "Rooot Core listening");
            String consoleText = waitForText(consoleLog, "Rooot Core listening");
            assertJsonListeningLine(fileText);
            assertJsonListeningLine(consoleText);
        } finally {
            stopProcess(core);
        }
    }

    // 功能：日志文件超过 10 MiB 后，在后续日志写入时产生滚动归档。
    // 设计：先在临时目录准备一个超限文件，再启动真实 Core，无需影响用户目录或生成大量请求。
    @Test
    void oversizedLogFileIsRolled() throws Exception {
        Path logDirectory = Files.createDirectories(temporaryHome.resolve(".rooot/logs"));
        Path activeLog = logDirectory.resolve("core.log");
        try (RandomAccessFile file = new RandomAccessFile(activeLog.toFile(), "rw")) {
            file.setLength(10L * 1024 * 1024 + 1);
        }
        int port = unusedPort();
        Path consoleLog = temporaryHome.resolve("rotation-console.log");
        Process core = coreProcess(port, consoleLog).start();
        try {
            waitUntilListening(core, port, consoleLog);
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (System.nanoTime() < deadline) {
                try (var files = Files.list(logDirectory)) {
                    List<Path> archives = files.filter(path -> path.getFileName().toString().startsWith("core.log.")
                            && path.getFileName().toString().endsWith(".gz")).toList();
                    for (Path archive : archives) {
                        try (GZIPInputStream gzip = new GZIPInputStream(Files.newInputStream(archive))) {
                            // 完整解压同时检查压缩校验值，避免只看到尚未写完的归档文件就误判通过。
                            if (gzip.transferTo(OutputStream.nullOutputStream()) >= 10L * 1024 * 1024 + 1) {
                                return;
                            }
                        } catch (IOException ignored) {
                            // Logback 可能正在后台压缩；稍后再次检查。
                        }
                    }
                }
                Thread.sleep(100);
            }
            fail("日志超出 10 MiB 后未发现归档：" + Files.readString(consoleLog));
        } finally {
            stopProcess(core);
        }
    }

    private ProcessBuilder coreProcess(int port, Path log) {
        ProcessBuilder builder = javaProcess(root().resolve("rooot-core/target/rooot-core-0.0.1.jar"), port);
        builder.redirectErrorStream(true);
        builder.redirectOutput(log.toFile());
        return builder;
    }

    private ProcessResult runCli(int port, String... args) throws Exception {
        ProcessBuilder builder = javaProcess(root().resolve("rooot-cli/target/rooot-cli-0.0.1.jar"), port, args);
        builder.redirectErrorStream(true);
        Process process = builder.start();
        try {
            if (!process.waitFor(20, TimeUnit.SECONDS)) {
                fail("CLI 在 20 秒内未退出");
            }
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return new ProcessResult(process.exitValue(), output);
        } finally {
            stopProcess(process);
        }
    }

    private ProcessBuilder javaProcess(Path jar, int port, String... args) {
        String executable = System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java";
        Path java = Path.of(System.getProperty("java.home"), "bin", executable);
        List<String> command = new ArrayList<>();
        command.add(java.toString());
        command.add("-Duser.home=" + temporaryHome);
        command.add("-jar");
        command.add(jar.toString());
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command);
        // 避免测试继承用户机器上已有的 Rooot 日志设置，确保使用临时用户目录。
        builder.environment().remove("ROOOT_LOG_LEVEL");
        builder.environment().remove("ROOOT_LOG_FILE");
        builder.environment().remove("ROOOT_LOG_FORMAT");
        builder.environment().remove("ROOOT_LLM_MODEL");
        builder.environment().remove("ROOOT_LLM_BASE_URL");
        builder.environment().remove("ROOOT_AGENT_MAX_STEPS");
        builder.environment().put("ROOOT_HOST", "127.0.0.1");
        builder.environment().put("ROOOT_PORT", Integer.toString(port));
        return builder;
    }

    private void respondToModel(HttpExchange exchange, List<JsonNode> requests) throws IOException {
        requests.add(JsonCodec.readTree(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
        String response = mockStream(requests.size() == 1);
        byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.sendResponseHeaders(200, bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    private String mockStream(boolean toolCall) {
        String start = event("message_start", Map.of("type", "message_start", "message", Map.of(
                "id", "msg-test", "type", "message", "role", "assistant", "content", List.of(),
                "model", "deepseek-v4-pro", "usage", Map.of("input_tokens", 10, "output_tokens", 0))));
        String block = toolCall
                ? event("content_block_start", Map.of("type", "content_block_start", "index", 0,
                        "content_block", Map.of("type", "tool_use", "id", "call-1", "name", "read_file",
                                "input", Map.of())))
                        + event("content_block_delta", Map.of("type", "content_block_delta", "index", 0,
                                "delta", Map.of("type", "input_json_delta", "partial_json",
                                        "{\"path\":\"sample.txt\"}")))
                : event("content_block_start", Map.of("type", "content_block_start", "index", 0,
                        "content_block", Map.of("type", "text", "text", "")))
                        + event("content_block_delta", Map.of("type", "content_block_delta", "index", 0,
                                "delta", Map.of("type", "text_delta", "text", "答案：7391")));
        return start + block + event("content_block_stop", Map.of("type", "content_block_stop", "index", 0))
                + event("message_delta", Map.of("type", "message_delta", "delta", Map.of("stop_reason",
                        toolCall ? "tool_use" : "end_turn"), "usage", Map.of("output_tokens", 5)))
                + event("message_stop", Map.of("type", "message_stop"));
    }

    private String event(String type, Map<String, Object> fields) {
        return "event: " + type + "\ndata: " + JsonCodec.write(fields) + "\n\n";
    }

    private void waitUntilListening(Process core, int port, Path log) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(25).toNanos();
        while (System.nanoTime() < deadline) {
            if (!core.isAlive()) {
                fail("Core 提前退出：" + Files.readString(log));
            }
            try (Socket ignored = new Socket("127.0.0.1", port)) {
                return;
            } catch (IOException ignored) {
                Thread.sleep(100);
            }
        }
        fail("Core 未能在规定时间内启动：" + Files.readString(log));
    }

    private String waitForText(Path file, String expected) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            if (Files.exists(file)) {
                String text = Files.readString(file, StandardCharsets.UTF_8);
                if (text.contains(expected)) {
                    return text;
                }
            }
            Thread.sleep(100);
        }
        fail("日志未出现预期内容：" + file);
        return "";
    }

    private void assertJsonListeningLine(String text) {
        String line = text.lines().filter(value -> value.contains("Rooot Core listening"))
                .findFirst().orElseThrow();
        JsonNode record = JsonCodec.readTree(line);
        assertEquals("INFO", record.get("level").stringValue());
        assertTrue(record.get("message").stringValue().contains("Rooot Core listening"));
    }

    private int unusedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            return socket.getLocalPort();
        }
    }

    private void stopProcess(Process process) throws InterruptedException {
        if (process.isAlive()) {
            process.destroy();
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }

    private Path root() {
        Path current = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (current != null) {
            if (Files.isDirectory(current.resolve("rooot-cli"))
                    && Files.isDirectory(current.resolve("rooot-core"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("找不到项目根目录");
    }

    private record ProcessResult(int exitCode, String output) {
    }
}
