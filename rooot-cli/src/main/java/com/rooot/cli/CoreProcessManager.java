package com.rooot.cli;

import com.rooot.common.RoootVersion;
import com.rooot.common.config.RoootConfig;
import com.rooot.common.protocol.JsonCodec;
import com.rooot.common.transport.SocketClient;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/** 只管理本命令启动且身份可验证的 Core，避免过期 PID 指向其他程序。 */
final class CoreProcessManager {
    private final RoootConfig config;
    private final PrintStream out;
    private final PrintStream error;
    private final Path home = Path.of(System.getProperty("user.home"));
    private final Path state = home.resolve(".rooot/core-process.json");

    CoreProcessManager(RoootConfig config, PrintStream out, PrintStream error) {
        this.config = config;
        this.out = out;
        this.error = error;
    }

    int execute(String action) {
        return switch (action) {
            case "start" -> start();
            case "status" -> status();
            case "stop" -> stop();
            default -> {
                error.println("error: 用法为 rooot core start|status|stop");
                yield 1;
            }
        };
    }

    private int status() {
        if (responds()) {
            out.println("running (" + config.address() + ")");
        } else {
            out.println("not running (" + config.address() + ")");
        }
        return 0;
    }

    private int start() {
        if (responds()) {
            out.println("already running (" + config.address() + ")");
            return 0;
        }
        Process child = null;
        try {
            Path coreJar = findCoreJar();
            if (!Files.isRegularFile(coreJar)) {
                error.println("error: 找不到 Core JAR，请先运行 mvn verify：" + coreJar);
                return 1;
            }
            Path logs = Files.createDirectories(home.resolve(".rooot/logs"));
            String javaName = System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java";
            Path java = Path.of(System.getProperty("java.home"), "bin", javaName);
            ProcessBuilder builder = new ProcessBuilder(java.toString(), "-Duser.home=" + home,
                    "-jar", coreJar.toString());
            builder.redirectErrorStream(true);
            builder.redirectOutput(ProcessBuilder.Redirect.appendTo(logs.resolve("daemon-console.log").toFile()));
            child = builder.start();
            Instant started = child.info().startInstant().orElseThrow(
                    () -> new IOException("无法确认新 Core 的启动时间"));
            long deadline = System.nanoTime() + Duration.ofSeconds(25).toNanos();
            while (System.nanoTime() < deadline && child.isAlive()) {
                if (responds()) {
                    writeState(child.pid(), started);
                    out.println("started pid=" + child.pid() + " (" + config.address() + ")");
                    return 0;
                }
                Thread.sleep(100);
            }
            error.println("error: Core 启动失败，请检查端口和 .rooot/logs/daemon-console.log");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            error.println("error: 等待 Core 启动时被中断");
        } catch (IOException | RuntimeException e) {
            error.println("error: 无法启动或记录 Core 进程");
        }
        // 这里只操作刚由本方法创建的子进程，不按 PID 猜测其他进程。
        if (child != null && child.isAlive()) {
            child.destroy();
        }
        return 1;
    }

    private int stop() {
        try {
            if (!Files.isRegularFile(state)) {
                if (responds()) {
                    error.println("error: 无法确认 Core 进程身份，请在启动它的终端使用 Ctrl+C");
                    return 1;
                }
                out.println("not running");
                return 0;
            }
            JsonNode data = JsonCodec.readTree(Files.readString(state, StandardCharsets.UTF_8));
            JsonNode pid = data == null ? null : data.get("pid");
            JsonNode started = data == null ? null : data.get("started_at");
            JsonNode host = data == null ? null : data.get("host");
            JsonNode port = data == null ? null : data.get("port");
            if (pid == null || !pid.isIntegralNumber() || pid.longValue() <= 0
                    || started == null || !started.isString() || host == null || !host.isString()
                    || port == null || !port.isIntegralNumber()
                    || !config.host().equals(host.stringValue()) || config.port() != port.asInt()) {
                throw new IOException("状态文件无效");
            }
            Instant expected = Instant.parse(started.stringValue());
            Optional<ProcessHandle> candidate = ProcessHandle.of(pid.longValue());
            if (candidate.isEmpty() || !candidate.get().isAlive()) {
                Files.deleteIfExists(state);
                if (responds()) {
                    error.println("error: 状态已过期，不能停止身份不明的 Core");
                    return 1;
                }
                out.println("not running");
                return 0;
            }
            ProcessHandle handle = candidate.get();
            if (handle.info().startInstant().filter(expected::equals).isEmpty()) {
                error.println("error: Core 进程身份不匹配，未停止任何进程");
                return 1;
            }
            if (!handle.destroy()) {
                throw new IOException("进程拒绝停止");
            }
            handle.onExit().get(10, TimeUnit.SECONDS);
            Files.deleteIfExists(state);
            out.println("stopped pid=" + pid.longValue());
            return 0;
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            error.println("error: 无法确认或停止 Core 进程");
            return 1;
        }
    }

    private boolean responds() {
        try (SocketClient client = SocketClient.connect(config.host(), config.port())) {
            JsonNode result = client.call("core.ping", Map.of("client", "rooot-cli/" + RoootVersion.VERSION),
                    Duration.ofSeconds(2));
            JsonNode version = result.get("server_version");
            return version != null && version.isString();
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private void writeState(long pid, Instant started) throws IOException {
        Files.createDirectories(state.getParent());
        Path temporary = Files.createTempFile(state.getParent(), "core-process-", ".tmp");
        try {
            Files.writeString(temporary, JsonCodec.write(Map.of("pid", pid, "started_at", started.toString(),
                    "host", config.host(), "port", config.port())), StandardCharsets.UTF_8);
            try {
                Files.move(temporary, state, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, state, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private Path findCoreJar() {
        // java -jar 时 class.path 就是 CLI 的 JAR；从 target 向上两级回到项目根。
        String classPath = System.getProperty("java.class.path", "");
        for (String entry : classPath.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator))) {
            Path path = Path.of(entry).toAbsolutePath().normalize();
            if (path.getFileName().toString().startsWith("rooot-cli-") && path.toString().endsWith(".jar")) {
                Path root = path.getParent().getParent().getParent();
                return root.resolve("rooot-core/target/rooot-core-" + RoootVersion.VERSION + ".jar");
            }
        }
        return Path.of("rooot-core/target/rooot-core-" + RoootVersion.VERSION + ".jar").toAbsolutePath();
    }
}
