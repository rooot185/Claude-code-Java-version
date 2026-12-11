package com.rooot.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.rooot.common.protocol.JsonCodec;
import com.rooot.common.transport.SocketClient;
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
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/** 在单独 JVM 中运行已打包的 Core 和 CLI，覆盖真正的跨进程链路。 */
class RoootProcessIT {
    @TempDir
    Path temporaryHome;

    @Test
    void runAndChatApproveToolInSeparateProcesses() throws Exception {
        Path work = Files.createDirectory(temporaryHome.resolve("approval-work"));
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        HttpServer model = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        model.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            boolean tool = calls.getAndIncrement() % 2 == 0;
            byte[] bytes = mockStream(tool, "write_file", "{\"path\":\"approved.txt\",\"content\":\"yes\"}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var output = exchange.getResponseBody()) { output.write(bytes); }
        });
        model.start();
        Path config = Files.createDirectories(temporaryHome.resolve(".rooot")).resolve("config.properties");
        Files.writeString(config, "llm.api-key=fake\nllm.base-url=http://127.0.0.1:"
                + model.getAddress().getPort() + "/anthropic\n");
        int port = unusedPort();
        Path log = temporaryHome.resolve("approval-core.log");
        ProcessBuilder approvalCore = coreProcess(port, log);
        approvalCore.environment().put("ROOOT_SESSIONS_DIR", temporaryHome.resolve("custom/sessions").toString());
        Process core = approvalCore.start();
        try {
            waitUntilListening(core, port, log);
            for (String mode : List.of("run", "chat", "persist")) {
                Files.deleteIfExists(work.resolve("approved.txt"));
                String[] args = "chat".equals(mode) ? new String[]{"chat"} : new String[]{"run", "--goal", "write"};
                ProcessBuilder builder = javaProcess(root().resolve("rooot-cli/target/rooot-cli-0.0.1.jar"), port, args);
                builder.directory(work.toFile());
                builder.redirectErrorStream(true);
                Process cli = builder.start();
                try {
                    String input = "chat".equals(mode) ? "write\ny\n/exit\n" : "persist".equals(mode) ? "a\n" : "y\n";
                    cli.getOutputStream().write(input.getBytes(StandardCharsets.UTF_8));
                    cli.getOutputStream().close();
                    assertTrue(cli.waitFor(45, TimeUnit.SECONDS), mode + " 未及时退出");
                    String output = new String(cli.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                    assertEquals(0, cli.exitValue(), output);
                    assertTrue(output.contains("[审批]"), output);
                    assertEquals("yes", Files.readString(work.resolve("approved.txt")), output);
                    if ("persist".equals(mode)) {
                        assertTrue(Files.exists(temporaryHome.resolve(".rooot/policy.properties")));
                        assertFalse(Files.exists(temporaryHome.resolve("custom/policy.properties")));
                    }
                } finally { stopProcess(cli); }
            }
        } finally { stopProcess(core); model.stop(0); }
    }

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
        ProcessResult run = runCli(unusedPort(), "run", "--goal", "hello");
        assertNotEquals(0, run.exitCode());
        assertTrue(run.output().contains("core not running"), run.output());
    }

    // 两条连接同时观察一个真实 Core 进程；控制模型返回时机以验证并发和回放。
    @Test
    void twoSubscribersReceiveEventsAndReplaySurvivesRestart() throws Exception {
        Path work = Files.createDirectory(temporaryHome.resolve("subscriber-work"));
        Files.writeString(work.resolve("sample.txt"), "magic=7391", StandardCharsets.UTF_8);
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        CountDownLatch modelStarted = new CountDownLatch(1);
        CountDownLatch releaseModel = new CountDownLatch(1);
        HttpServer model = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        model.createContext("/", exchange -> {
            modelStarted.countDown();
            try {
                if (!releaseModel.await(20, TimeUnit.SECONDS)) {
                    exchange.close();
                    return;
                }
                respondToModel(exchange, requests);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                exchange.close();
            }
        });
        model.start();
        Path configDirectory = Files.createDirectories(temporaryHome.resolve(".rooot"));
        Files.writeString(configDirectory.resolve("config.properties"),
                "llm.api-key=test-only-key\nllm.base-url=http://127.0.0.1:"
                        + model.getAddress().getPort() + "/anthropic\n", StandardCharsets.UTF_8);
        int port = unusedPort();
        Path log = temporaryHome.resolve("subscribers-core.log");
        Process core = coreProcess(port, log).start();
        String runId;
        try {
            waitUntilListening(core, port, log);
            try (SocketClient first = SocketClient.connect("127.0.0.1", port);
                 SocketClient second = SocketClient.connect("127.0.0.1", port);
                 SocketClient filtered = SocketClient.connect("127.0.0.1", port)) {
                BlockingQueue<JsonNode> firstEvents = new LinkedBlockingQueue<>();
                BlockingQueue<JsonNode> secondEvents = new LinkedBlockingQueue<>();
                BlockingQueue<JsonNode> filteredEvents = new LinkedBlockingQueue<>();
                first.onEvent(firstEvents::offer);
                second.onEvent(secondEvents::offer);
                filtered.onEvent(filteredEvents::offer);
                Map<String, Object> subscription = Map.of("topics", List.of("run.*", "tool.*"), "scope", "global");
                first.call("event.subscribe", subscription);
                second.call("event.subscribe", subscription);
                filtered.call("event.subscribe", Map.of("topics", List.of("*"),
                        "scope", "run:20261208-120000-abcdef02"));
                runId = first.call("agent.run", Map.of("goal", "读取 sample.txt", "workspace", work.toString()))
                        .get("run_id").stringValue();
                assertTrue(modelStarted.await(20, TimeUnit.SECONDS));
                assertEquals("0.0.1", second.call("core.ping", Map.of("client", "observer"))
                        .get("server_version").stringValue());
                // S4 已允许不同的一次性会话并行；S2 的全局 busy 断言在此更新。
                String parallelRun = second.call("agent.run", Map.of("goal", "second", "workspace", work.toString()))
                        .get("run_id").stringValue();
                assertNotEquals(runId, parallelRun);
                releaseModel.countDown();
                List<JsonNode> one = waitForRun(firstEvents, runId);
                List<JsonNode> two = waitForRun(secondEvents, runId);
                assertTrue(one.stream().anyMatch(e -> "tool.call_started".equals(e.get("type").stringValue())));
                assertEquals(one.stream().map(e -> e.get("type").stringValue()).toList(),
                        two.stream().map(e -> e.get("type").stringValue()).toList());
                assertTrue(filteredEvents.poll(250, TimeUnit.MILLISECONDS) == null);
                // 第一条连接关闭后，另一条仍可接收下一次运行。
                first.close();
                String next = second.call("agent.run", Map.of("goal", "再次运行", "workspace", work.toString()))
                        .get("run_id").stringValue();
                assertFalse(waitForRun(secondEvents, next).isEmpty());
            }
        } finally {
            releaseModel.countDown();
            stopProcess(core);
            model.stop(0);
        }

        int restartedPort = unusedPort();
        Path restartedLog = temporaryHome.resolve("restarted-core.log");
        Process restarted = coreProcess(restartedPort, restartedLog).start();
        try {
            waitUntilListening(restarted, restartedPort, restartedLog);
            try (SocketClient replay = SocketClient.connect("127.0.0.1", restartedPort)) {
                BlockingQueue<JsonNode> history = new LinkedBlockingQueue<>();
                replay.onEvent(history::offer);
                JsonNode result = replay.call("event.subscribe", Map.of("topics", List.of("tool.*"),
                        "scope", "run:" + runId, "replay_from_run", runId, "workspace", work.toString()));
                int count = result.get("replayed_count").asInt();
                assertTrue(count >= 2);
                for (int i = 0; i < count; i++) {
                    JsonNode event = history.poll(5, TimeUnit.SECONDS);
                    assertTrue(event != null && event.get("type").stringValue().startsWith("tool."));
                }
            }
        } finally {
            stopProcess(restarted);
        }
    }

    @Test
    void managedCoreLifecycleAndStalePidAreSafe() throws Exception {
        int port = unusedPort();
        try {
            ProcessResult started = runCli(port, "core", "start");
            assertEquals(0, started.exitCode(), started.output());
            assertTrue(started.output().contains("started pid="), started.output());
            assertTrue(runCli(port, "core", "status").output().startsWith("running"));
            assertEquals(0, runCli(port, "ping").exitCode());
            ProcessResult stopped = runCli(port, "core", "stop");
            assertEquals(0, stopped.exitCode(), stopped.output());
            assertTrue(stopped.output().contains("stopped pid="), stopped.output());
            assertTrue(runCli(port, "core", "status").output().startsWith("not running"));
        } finally {
            runCli(port, "core", "stop");
        }
        Path state = Files.createDirectories(temporaryHome.resolve(".rooot")).resolve("core-process.json");
        Files.writeString(state, JsonCodec.write(Map.of("pid", ProcessHandle.current().pid(),
                "started_at", "2000-01-01T00:00:00Z", "host", "127.0.0.1", "port", port)));
        ProcessResult stale = runCli(port, "core", "stop");
        assertNotEquals(0, stale.exitCode());
        assertTrue(stale.output().contains("身份不匹配"), stale.output());
        assertTrue(ProcessHandle.current().isAlive());
    }

    // 模型配置在 Core 中读取：Core 的环境变量覆盖文件，另一个 CLI 的环境变量不改变它。
    @Test
    void coreEnvironmentControlsModelConfiguration() throws Exception {
        Path work = Files.createDirectory(temporaryHome.resolve("config-work"));
        Files.writeString(work.resolve("sample.txt"), "magic=7391");
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        HttpServer model = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        model.createContext("/", exchange -> respondToModel(exchange, requests));
        model.start();
        Path directory = Files.createDirectories(temporaryHome.resolve(".rooot"));
        Files.writeString(directory.resolve("config.properties"),
                "llm.api-key=test-only-key\nagent.max-steps=20\nllm.base-url=http://127.0.0.1:"
                        + model.getAddress().getPort() + "/anthropic\n", StandardCharsets.UTF_8);
        try {
            int firstPort = unusedPort();
            Path firstLog = temporaryHome.resolve("env-core-one.log");
            ProcessBuilder firstBuilder = coreProcess(firstPort, firstLog);
            firstBuilder.environment().put("ROOOT_AGENT_MAX_STEPS", "1");
            Process first = firstBuilder.start();
            try {
                waitUntilListening(first, firstPort, firstLog);
                ProcessResult result = runCliIn(work, firstPort, "5", "run", "--goal", "读取 sample.txt");
                assertNotEquals(0, result.exitCode(), result.output());
                assertTrue(result.output().contains("exceeded_max_steps"), result.output());
                assertEquals(1, requests.size());
            } finally {
                stopProcess(first);
            }
            requests.clear();
            int secondPort = unusedPort();
            Path secondLog = temporaryHome.resolve("env-core-two.log");
            ProcessBuilder secondBuilder = coreProcess(secondPort, secondLog);
            secondBuilder.environment().put("ROOOT_AGENT_MAX_STEPS", "2");
            Process second = secondBuilder.start();
            try {
                waitUntilListening(second, secondPort, secondLog);
                ProcessResult result = runCliIn(work, secondPort, "1", "run", "--goal", "读取 sample.txt");
                assertEquals(0, result.exitCode(), result.output());
                assertTrue(result.output().contains("[run] success"), result.output());
                assertEquals(2, requests.size());
            } finally {
                stopProcess(second);
            }
        } finally {
            model.stop(0);
        }
    }

    // 同一个长期运行的 Core 在下一次任务开始前重新读取用户配置文件。
    @Test
    void coreReloadsModelFileBetweenRuns() throws Exception {
        Path work = Files.createDirectory(temporaryHome.resolve("reload-work"));
        Files.writeString(work.resolve("sample.txt"), "magic=7391");
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        HttpServer model = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        model.createContext("/", exchange -> respondToModel(exchange, requests));
        model.start();
        Path config = Files.createDirectories(temporaryHome.resolve(".rooot")).resolve("config.properties");
        String base = "llm.api-key=test-only-key\nllm.base-url=http://127.0.0.1:"
                + model.getAddress().getPort() + "/anthropic\n";
        Files.writeString(config, base + "agent.max-steps=1\n", StandardCharsets.UTF_8);
        int port = unusedPort();
        Path log = temporaryHome.resolve("reload-core.log");
        Process core = coreProcess(port, log).start();
        try {
            waitUntilListening(core, port, log);
            ProcessResult first = runCliIn(work, port, "99", "run", "--goal", "读取 sample.txt");
            assertNotEquals(0, first.exitCode(), first.output());
            assertTrue(first.output().contains("exceeded_max_steps"), first.output());
            requests.clear();
            Files.writeString(config, base + "agent.max-steps=2\n", StandardCharsets.UTF_8);
            ProcessResult second = runCliIn(work, port, "99", "run", "--goal", "读取 sample.txt");
            assertEquals(0, second.exitCode(), second.output());
            assertTrue(second.output().contains("[run] success"), second.output());
            assertEquals(2, requests.size());
        } finally {
            stopProcess(core);
            model.stop(0);
        }
    }

    private ProcessResult runCliIn(Path work, int port, String maxSteps, String... args) throws Exception {
        ProcessBuilder builder = javaProcess(root().resolve("rooot-cli/target/rooot-cli-0.0.1.jar"), port, args);
        builder.directory(work.toFile());
        builder.environment().put("ROOOT_AGENT_MAX_STEPS", maxSteps);
        builder.redirectErrorStream(true);
        Process process = builder.start();
        try {
            if (!process.waitFor(45, TimeUnit.SECONDS)) {
                fail("CLI 在 45 秒内未退出");
            }
            return new ProcessResult(process.exitValue(),
                    new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        } finally {
            stopProcess(process);
        }
    }

    private List<JsonNode> waitForRun(BlockingQueue<JsonNode> queue, String runId) throws Exception {
        List<JsonNode> events = new ArrayList<>();
        long deadline = System.nanoTime() + Duration.ofSeconds(35).toNanos();
        while (System.nanoTime() < deadline) {
            JsonNode event = queue.poll(1, TimeUnit.SECONDS);
            if (event == null || !runId.equals(event.get("run_id").stringValue())) {
                continue;
            }
            events.add(event);
            if ("run.finished".equals(event.get("type").stringValue())) {
                assertEquals("success", event.get("status").stringValue());
                return events;
            }
        }
        fail("未在规定时间收到 run.finished: " + runId);
        return events;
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
        int port = unusedPort();
        Path log = temporaryHome.resolve("missing-key-core.log");
        Process core = coreProcess(port, log).start();
        try {
            waitUntilListening(core, port, log);
            ProcessResult noKey = runCli(port, "run", "--goal", "hello");
            assertNotEquals(0, noKey.exitCode());
            assertTrue(noKey.output().contains("缺少 llm.api-key"), noKey.output());
        } finally {
            stopProcess(core);
        }
    }

    // 功能：Core 与 CLI 是不同进程，CLI 显示模型流和工具事件，记录写入 CLI 的工作目录。
    // 设计：模型服务使用本机随机端口，密钥和用户目录均为测试数据。
    @Test
    void runUsesCoreAndLocalModelAcrossProcesses() throws Exception {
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
            int port = unusedPort();
            Path coreLog = temporaryHome.resolve("agent-core.log");
            Process core = coreProcess(port, coreLog).start();
            try {
                waitUntilListening(core, port, coreLog);
                ProcessBuilder builder = javaProcess(root().resolve("rooot-cli/target/rooot-cli-0.0.1.jar"),
                        port, "run", "--goal", "读取 sample.txt");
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
                stopProcess(core);
            }
        } finally {
            server.stop(0);
        }
    }

    /** 跨真实 Core、CLI 和本机模拟模型运行两轮；断言第二轮 HTTP 请求确实包含上一轮工具结果。 */
    @Test
    void chatSendsTwoTurnsAndClosesSessionOnExit() throws Exception {
        Path work = Files.createDirectory(temporaryHome.resolve("chat-work"));
        Files.writeString(work.resolve("sample.txt"), "magic=7391", StandardCharsets.UTF_8);
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        HttpServer model = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        model.createContext("/", exchange -> respondToModel(exchange, requests));
        model.start();
        Path directory = Files.createDirectories(temporaryHome.resolve(".rooot"));
        Files.writeString(directory.resolve("config.properties"),
                "llm.api-key=test-only-key\nllm.base-url=http://127.0.0.1:"
                        + model.getAddress().getPort() + "/anthropic\n", StandardCharsets.UTF_8);
        int port = unusedPort();
        Path log = temporaryHome.resolve("chat-core.log");
        Process core = coreProcess(port, log).start();
        try {
            waitUntilListening(core, port, log);
            ProcessBuilder builder = javaProcess(root().resolve("rooot-cli/target/rooot-cli-0.0.1.jar"), port, "chat");
            builder.directory(work.toFile());
            builder.redirectErrorStream(true);
            Process cli = builder.start();
            try {
                cli.getOutputStream().write("第一轮读文件\n第二轮还记得吗\n/exit\n".getBytes(StandardCharsets.UTF_8));
                cli.getOutputStream().close();
                assertTrue(cli.waitFor(30, TimeUnit.SECONDS));
                String output = new String(cli.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                assertEquals(0, cli.exitValue(), output);
                assertTrue(output.contains("答案：7391"), output);
                assertFalse(output.contains("test-only-key"), output);
                assertEquals(3, requests.size());
                String secondTurn = requests.get(2).toString();
                assertTrue(secondTurn.contains("第一轮读文件"), secondTurn);
                assertTrue(secondTurn.contains("第二轮还记得吗"), secondTurn);
                assertTrue(secondTurn.contains("7391"), secondTurn);
                Path sessions = directory.resolve("sessions");
                try (var entries = Files.list(sessions)) {
                    Path session = entries.findFirst().orElseThrow();
                    assertEquals("closed", JsonCodec.readTree(Files.readString(session.resolve("meta.json")))
                            .get("status").stringValue());
                    assertTrue(Files.readString(session.resolve("thread.jsonl")).contains("第二轮还记得吗"));
                }
            } finally {
                stopProcess(cli);
            }
        } finally {
            stopProcess(core);
            model.stop(0);
        }
    }

    /** 独立进程 + 模拟 HTTP 模型，验证 CLI 自动及手动压缩确实经过完整协议。 */
    @Test
    void chatRunsAutomaticAndManualCompactionAcrossProcesses() throws Exception {
        Path work = Files.createDirectory(temporaryHome.resolve("compact-work"));
        Files.writeString(work.resolve("sample.txt"), "magic=7391", StandardCharsets.UTF_8);
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        HttpServer model = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        model.createContext("/", exchange -> respondToModel(exchange, requests));
        model.start();
        Path directory = Files.createDirectories(temporaryHome.resolve(".rooot"));
        Files.writeString(directory.resolve("config.properties"),
                "llm.api-key=test-only-key\nllm.base-url=http://127.0.0.1:"
                        + model.getAddress().getPort() + "/anthropic\nagent.max-steps=2\n", StandardCharsets.UTF_8);
        int port = unusedPort();
        Path log = temporaryHome.resolve("compact-core.log");
        ProcessBuilder coreBuilder = coreProcess(port, log);
        coreBuilder.environment().put("ROOOT_CONTEXT_WINDOW_TOKENS", "1");
        Process core = coreBuilder.start();
        try {
            waitUntilListening(core, port, log);
            ProcessBuilder builder = javaProcess(root().resolve("rooot-cli/target/rooot-cli-0.0.1.jar"), port, "chat");
            builder.directory(work.toFile()); builder.redirectErrorStream(true);
            Process cli = builder.start();
            try {
                cli.getOutputStream().write("读取文件\n/compact keep-file\n/exit\n".getBytes(StandardCharsets.UTF_8));
                cli.getOutputStream().close();
                assertTrue(cli.waitFor(45, TimeUnit.SECONDS), "CLI 没有及时退出");
                String output = new String(cli.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                assertEquals(0, cli.exitValue(), output);
                assertEquals(4, requests.size(), output);
                assertTrue(requests.get(1).toString().contains("sample.txt"));
                assertTrue(requests.get(3).toString().contains("keep-file"));
                for (int i : List.of(1, 3)) {
                    JsonNode tools = requests.get(i).get("tools");
                    assertTrue(tools == null || tools.isEmpty(), "摘要请求不应携带工具");
                }
                try (var entries = Files.list(directory.resolve("sessions"))) {
                    Path session = entries.findFirst().orElseThrow();
                    try (var files = Files.list(session)) {
                        List<Path> paths = files.toList();
                        Path backup = paths.stream().filter(p -> p.toString().endsWith(".bak")).findFirst().orElseThrow();
                        assertTrue(Files.readString(backup).contains("magic=7391"));
                        assertTrue(paths.stream().anyMatch(p -> p.getFileName().toString().startsWith("summary_")));
                    }
                    assertTrue(Files.readString(session.resolve("thread.jsonl")).contains("答案：7391"));
                }
            } finally { stopProcess(cli); }
        } finally { stopProcess(core); model.stop(0); }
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
            if (!process.waitFor(45, TimeUnit.SECONDS)) {
                fail("CLI 在 45 秒内未退出");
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
        builder.environment().remove("ROOOT_SESSIONS_DIR");
        builder.environment().remove("ROOOT_TRACE_ENABLED");
        builder.environment().remove("ROOOT_TRACE_FILE");
        builder.environment().remove("ROOOT_TRACE_INCLUDE_LLM_PAYLOAD");
        // 模拟服务只处理对话，固定窗口可避免模型目录 GET 被它误当成一次模型回复。
        builder.environment().put("ROOOT_CONTEXT_WINDOW_TOKENS", "200000");
        builder.environment().remove("ROOOT_CONTEXT_AUTO_COMPACT_PERCENT");
        builder.environment().remove("ROOOT_LLM_MODELS_URL");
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
        return mockStream(toolCall, "read_file", "{\"path\":\"sample.txt\"}");
    }

    private String mockStream(boolean toolCall, String toolName, String toolArguments) {
        String start = event("message_start", Map.of("type", "message_start", "message", Map.of(
                "id", "msg-test", "type", "message", "role", "assistant", "content", List.of(),
                "model", "deepseek-v4-pro", "usage", Map.of("input_tokens", 10, "output_tokens", 0))));
        String block = toolCall
                ? event("content_block_start", Map.of("type", "content_block_start", "index", 0,
                        "content_block", Map.of("type", "tool_use", "id", "call-1", "name", toolName,
                                "input", Map.of())))
                        + event("content_block_delta", Map.of("type", "content_block_delta", "index", 0,
                                "delta", Map.of("type", "input_json_delta", "partial_json",
                                        toolArguments)))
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
