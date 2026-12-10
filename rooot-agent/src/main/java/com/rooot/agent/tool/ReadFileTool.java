package com.rooot.agent.tool;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Arrays;
import tools.jackson.databind.JsonNode;

/**
 * S1 的第一个工具：读取启动目录里的 UTF-8 文件。
 * 路径检查是一层应用约束，不是操作系统级别的隔离沙箱。
 */
public final class ReadFileTool implements AgentTool {
    public static final int MAX_BYTES = 512 * 1024;
    private final Path realRoot;

    public ReadFileTool(Path workingDirectory) throws IOException {
        // toRealPath 同时把根目录中的符号链接解析为真实位置，便于后续比较。
        this.realRoot = workingDirectory.toRealPath();
    }

    @Override
    public String name() {
        return "read_file";
    }

    @Override
    public String description() {
        return "Read a UTF-8 file under the current working directory. "
                + "Use a relative path without ..; files over 512 KiB are truncated.";
    }

    @Override
    public String inputSchema() {
        return """
                {"type":"object","properties":{"path":{"type":"string","pattern":"\\\\S",
                "description":"Relative path under the current working directory"}},
                "required":["path"]}
                """;
    }

    @Override
    public ToolResult execute(JsonNode arguments) {
        JsonNode pathNode = arguments == null ? null : arguments.get("path");
        if (pathNode == null || !pathNode.isString() || pathNode.stringValue().isBlank()) {
            return ToolResult.failure("schema_error", "read_file 的 path 必须是非空字符串");
        }

        try {
            Path relative = Path.of(pathNode.stringValue());
            if (relative.isAbsolute() || relative.getRoot() != null) {
                return ToolResult.failure("path_error", "只允许相对于当前工作目录的路径");
            }
            for (Path part : relative) {
                if ("..".equals(part.toString())) {
                    return ToolResult.failure("path_error", "路径不能包含 ..");
                }
            }
            Path candidate = realRoot.resolve(relative).normalize();
            if (!candidate.startsWith(realRoot)) {
                return ToolResult.failure("path_error", "路径超出当前工作目录");
            }

            // 再解析目标自身的符号链接；单纯 normalize 无法发现指向外部的链接。
            Path actual = candidate.toRealPath();
            if (!actual.startsWith(realRoot)) {
                return ToolResult.failure("path_error", "文件链接指向当前工作目录之外");
            }
            if (!Files.isRegularFile(actual)) {
                return ToolResult.failure("path_error", "目标不是普通文件");
            }
            byte[] bytes;
            try (InputStream input = Files.newInputStream(actual)) {
                // 只多读一个字节用于判断是否截断，避免先把超大文件全部加载到内存。
                bytes = input.readNBytes(MAX_BYTES + 1);
            }
            boolean truncated = bytes.length > MAX_BYTES;
            byte[] content = truncated ? Arrays.copyOf(bytes, MAX_BYTES) : bytes;
            String text = new String(content, StandardCharsets.UTF_8);
            return ToolResult.success(truncated ? text + "\n[truncated]" : text);
        } catch (InvalidPathException e) {
            return ToolResult.failure("path_error", "文件路径无效");
        } catch (IOException | SecurityException e) {
            return ToolResult.failure("runtime_error", "无法读取文件，请检查路径和权限");
        }
    }
}
