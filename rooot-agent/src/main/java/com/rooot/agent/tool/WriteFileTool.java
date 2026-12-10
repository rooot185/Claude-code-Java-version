package com.rooot.agent.tool;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import tools.jackson.databind.JsonNode;

/** 将 UTF-8 文本写进工作目录；已有文件会被覆盖。 */
public final class WriteFileTool implements AgentTool {
    private static final int MAX_BYTES = 1024 * 1024;
    private final FileToolPaths paths;

    public WriteFileTool(Path workspace) throws IOException { paths = new FileToolPaths(workspace); }
    @Override public String name() { return "write_file"; }
    @Override public String description() {
        return "Write UTF-8 text to a relative file in the working directory, creating parents; overwrites files, max 1 MiB.";
    }
    @Override public String inputSchema() {
        return """
                {"type":"object","properties":{"path":{"type":"string","pattern":"\\\\S"},"content":{"type":"string"}},
                "required":["path","content"]}
                """;
    }
    @Override public ToolResult execute(JsonNode args) {
        JsonNode path = args == null ? null : args.get("path");
        JsonNode content = args == null ? null : args.get("content");
        if (path == null || !path.isString() || path.stringValue().isBlank()
                || content == null || !content.isString()) {
            return ToolResult.failure("schema_error", "write_file 需要字符串 path 和 content");
        }
        byte[] bytes = content.stringValue().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) {
            return ToolResult.failure("runtime_error", "写入内容超过 1 MiB");
        }
        try {
            Path file = paths.writableFile(path.stringValue());
            Files.write(file, bytes);
            return ToolResult.success("wrote " + bytes.length + " bytes to " + path.stringValue());
        } catch (IllegalArgumentException e) {
            return ToolResult.failure("path_error", e.getMessage());
        } catch (IOException | SecurityException e) {
            return ToolResult.failure("runtime_error", "无法写入文件，请检查路径和权限");
        }
    }
}
