package com.rooot.agent.tool;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import tools.jackson.databind.JsonNode;

/** 用有上限的树形列表给 Agent 提供目录概览。 */
public final class ListDirTool implements AgentTool {
    private static final int MAX_DEPTH = 4;
    private static final int MAX_ENTRIES = 200;
    private final FileToolPaths paths;

    public ListDirTool(Path workspace) throws IOException { paths = new FileToolPaths(workspace); }
    @Override public String name() { return "list_dir"; }
    @Override public String description() {
        return "List a relative directory tree, including hidden entries; default depth 2, max depth 4 and 200 entries.";
    }
    @Override public String inputSchema() {
        return """
                {"type":"object","properties":{"path":{"type":["string","null"]},"max_depth":{"type":["integer","null"],"minimum":1}}}
                """;
    }
    @Override public ToolResult execute(JsonNode args) {
        JsonNode value = args == null ? null : args.get("path");
        JsonNode depth = args == null ? null : args.get("max_depth");
        if (value != null && !value.isNull() && !value.isString()) {
            return ToolResult.failure("schema_error", "list_dir 的 path 必须是字符串");
        }
        if (depth != null && !depth.isNull()
                && (!depth.isIntegralNumber() || depth.longValue() < 1)) {
            return ToolResult.failure("schema_error", "max_depth 必须是正整数");
        }
        String path = value == null || value.isNull() || value.stringValue().isBlank() ? "." : value.stringValue();
        int maxDepth = depth == null || depth.isNull() ? 2 : (int) Math.min(depth.longValue(), MAX_DEPTH);
        try {
            Path directory = paths.existing(path);
            if (!Files.isDirectory(directory)) {
                return ToolResult.failure("path_error", "目标不是目录");
            }
            StringBuilder output = new StringBuilder(path).append("/\n");
            int[] count = {0};
            append(directory, 1, maxDepth, "", count, output);
            return ToolResult.success(output.toString().stripTrailing());
        } catch (IllegalArgumentException e) {
            return ToolResult.failure("path_error", e.getMessage());
        } catch (IOException | SecurityException e) {
            return ToolResult.failure("runtime_error", "无法读取目录，请检查路径和权限");
        }
    }

    private void append(Path directory, int depth, int maxDepth, String prefix,
                        int[] count, StringBuilder output) throws IOException {
        List<Path> entries;
        try (Stream<Path> stream = Files.list(directory)) {
            entries = stream.sorted(Comparator.comparing((Path p) -> !Files.isDirectory(p))
                    .thenComparing(p -> p.getFileName().toString())).toList();
        }
        for (int i = 0; i < entries.size(); i++) {
            if (count[0] >= MAX_ENTRIES) {
                output.append(prefix).append("... (truncated)\n");
                return;
            }
            Path entry = entries.get(i);
            boolean last = i == entries.size() - 1;
            boolean dir = Files.isDirectory(entry);
            boolean outside;
            try {
                outside = !entry.toRealPath().startsWith(paths.root());
            } catch (IOException e) {
                outside = true; // 悬空链接也不跟随。
            }
            output.append(prefix).append(last ? "└── " : "├── ").append(entry.getFileName());
            output.append(outside ? " [outside workspace]" : dir ? "/" : "").append('\n');
            count[0]++;
            if (dir && !outside && depth < maxDepth) {
                append(entry, depth + 1, maxDepth, prefix + (last ? "    " : "│   "), count, output);
            }
        }
    }
}
