package com.rooot.agent.tool;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.JsonNode;

/**
 * 用 Git Bash 执行非交互命令。工作目录只决定命令从哪里开始执行，
 * 并不能阻止命令访问其他目录、启动程序或访问网络。
 */
public final class BashTool implements AgentTool {
    private static final int DEFAULT_TIMEOUT_SECONDS = 60;
    private static final int MAX_TIMEOUT_SECONDS = 120;
    private static final int MAX_OUTPUT_BYTES = 64 * 1024;
    private final Path workspace;
    private final Path executable;

    public BashTool(Path workspace) throws IOException {
        this(workspace, findBash(System.getenv(), System.getProperty("os.name")));
    }

    /** 测试可注入可执行文件，无需修改全局 PATH 或用户配置。 */
    BashTool(Path workspace, Path executable) throws IOException {
        this.workspace = workspace.toRealPath();
        this.executable = executable;
    }

    @Override public String name() { return "bash"; }
    @Override public String description() {
        return "Run a non-interactive Git Bash command in the working directory; output is limited to 64 KiB. "
                + "Default timeout 60 seconds, maximum 120 seconds.";
    }
    @Override public String inputSchema() {
        return """
                {"type":"object","properties":{"command":{"type":"string","pattern":"\\\\S"},"timeout":{"type":["integer","null"],"minimum":1}},
                "required":["command"]}
                """;
    }
    @Override public Duration invocationTimeout(Duration defaultTimeout) {
        // 留出时间收集输出和清理进程；命令本身仍由下方 timeout 限制。
        return Duration.ofSeconds(MAX_TIMEOUT_SECONDS + 5L);
    }

    @Override public ToolResult execute(JsonNode args) throws InterruptedException {
        JsonNode command = args == null ? null : args.get("command");
        JsonNode requested = args == null ? null : args.get("timeout");
        if (command == null || !command.isString() || command.stringValue().isBlank()) {
            return ToolResult.failure("schema_error", "bash 的 command 必须是非空字符串");
        }
        if (requested != null && !requested.isNull()
                && (!requested.isIntegralNumber() || requested.longValue() <= 0)) {
            return ToolResult.failure("schema_error", "bash 的 timeout 必须是正整数");
        }
        int seconds = requested == null || requested.isNull() ? DEFAULT_TIMEOUT_SECONDS
                : (int) Math.min(requested.longValue(), MAX_TIMEOUT_SECONDS);
        if (executable == null || !Files.isRegularFile(executable)) {
            return ToolResult.failure("runtime_error", "未找到 Git for Windows 的 Git Bash，请检查 Git 安装和 PATH");
        }

        Process process = null;
        Thread reader = null;
        OutputCollector collector = new OutputCollector();
        try {
            ProcessBuilder builder = new ProcessBuilder(executable.toString(), "--noprofile", "--norc", "-c",
                    command.stringValue());
            builder.directory(workspace.toFile());
            builder.redirectErrorStream(true);
            builder.environment().put("LC_ALL", "C.UTF-8");
            process = builder.start();
            process.getOutputStream().close(); // 不等待交互输入。
            InputStream output = process.getInputStream();
            reader = Thread.ofVirtual().name("rooot-bash-output").start(() -> collector.read(output));
            if (!process.waitFor(seconds, TimeUnit.SECONDS)) {
                terminateTree(process);
                reader.join(2000);
                return ToolResult.failure("timeout", "命令超过 " + seconds + " 秒，已终止\n" + collector.text());
            }
            reader.join(2000);
            if (reader.isAlive()) {
                // 子进程可能继承输出管道，即使 Bash 已退出也不能一直等它关闭。
                output.close();
                reader.join(1000);
            }
            String text = collector.text();
            if (process.exitValue() != 0) {
                return ToolResult.failure("runtime_error", "[exit " + process.exitValue() + "]\n" + text);
            }
            return ToolResult.success(text.isBlank() ? "[no output]" : text);
        } catch (IOException e) {
            return ToolResult.failure("runtime_error", "无法启动或读取 Git Bash 命令");
        } finally {
            if (process != null && process.isAlive()) {
                terminateTree(process);
            }
            if (reader != null && reader.isAlive()) {
                reader.interrupt();
            }
        }
    }

    /** Windows 的 System32/bash.exe 是 WSL 入口，不能当成 Git Bash。 */
    static Path findBash(Map<String, String> environment, String osName) {
        String pathValue = environment.getOrDefault("PATH", environment.getOrDefault("Path", ""));
        boolean windows = osName.toLowerCase(Locale.ROOT).contains("win");
        String separator = windows ? ";" : ":";
        for (String item : pathValue.split(java.util.regex.Pattern.quote(separator))) {
            if (item.isBlank()) continue;
            try {
                Path directory = Path.of(item.replaceAll("^\"|\"$", ""));
                if (windows) {
                    if (!Files.isRegularFile(directory.resolve("git.exe"))) continue;
                    Path parent = directory.getParent();
                    if (parent == null) continue;
                    Path bash = parent.resolve("bin").resolve("bash.exe");
                    if (Files.isRegularFile(bash)) return bash.toAbsolutePath().normalize();
                    // 某些 Git 安装将 git.exe 置于 usr/bin。
                    Path grandparent = parent.getParent();
                    if (grandparent != null) {
                        bash = grandparent.resolve("bin").resolve("bash.exe");
                        if (Files.isRegularFile(bash)) return bash.toAbsolutePath().normalize();
                    }
                } else {
                    Path bash = directory.resolve("bash");
                    if (Files.isRegularFile(bash) && Files.isExecutable(bash)) return bash.toAbsolutePath().normalize();
                }
            } catch (IllegalArgumentException | SecurityException ignored) {
                // PATH 中其他无效目录不影响继续查找。
            }
        }
        return null;
    }

    private static void terminateTree(Process process) {
        // 先终止子进程，避免 Bash 退出后子进程变成难以关联的孤儿进程。
        List<ProcessHandle> children = process.descendants().toList();
        for (int i = children.size() - 1; i >= 0; i--) children.get(i).destroyForcibly();
        process.destroyForcibly();
        try {
            process.waitFor(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 即使超出上限仍持续读取并丢弃多余字节，防止子进程因为管道写满而卡住。 */
    private static final class OutputCollector {
        private final ByteArrayOutputStream kept = new ByteArrayOutputStream();
        private boolean truncated;

        void read(InputStream input) {
            try (input) {
                byte[] buffer = new byte[4096];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    synchronized (this) {
                        int remaining = Math.max(0, MAX_OUTPUT_BYTES - kept.size());
                        kept.write(buffer, 0, Math.min(remaining, count));
                        if (count > remaining) truncated = true;
                    }
                }
            } catch (IOException ignored) {
                // 超时或取消会主动关闭管道，已收到的部分仍可用于提示。
            }
        }

        synchronized String text() {
            String value = kept.toString(StandardCharsets.UTF_8);
            return truncated ? value + "\n[truncated]" : value;
        }
    }
}
