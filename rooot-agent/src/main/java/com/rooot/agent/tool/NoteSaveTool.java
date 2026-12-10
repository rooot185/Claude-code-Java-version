package com.rooot.agent.tool;

import com.rooot.agent.session.SessionStore;
import java.io.IOException;
import tools.jackson.databind.JsonNode;

/** 模型主动保存值得跨轮记住的信息；每个会话只能写自己的 notes.md。 */
public final class NoteSaveTool implements AgentTool {
    private final SessionStore store;
    public NoteSaveTool(SessionStore store) { this.store = store; }
    @Override public String name() { return "note_save"; }
    @Override public String description() { return "Append durable facts to the current session's notes."; }
    @Override public String inputSchema() {
        return "{\"type\":\"object\",\"properties\":{\"content\":{\"type\":\"string\",\"pattern\":\"\\\\S\"}},\"required\":[\"content\"]}";
    }
    @Override public ToolResult execute(JsonNode args) {
        JsonNode content = args == null ? null : args.get("content");
        if (content == null || !content.isString() || content.stringValue().isBlank()) {
            return ToolResult.failure("schema_error", "note_save 需要非空的 content");
        }
        if (content.stringValue().length() > 65536) return ToolResult.failure("runtime_error", "笔记超过长度限制");
        try {
            store.saveNote(content.stringValue());
            return ToolResult.success("note saved");
        } catch (IOException e) {
            return ToolResult.failure("runtime_error", "无法保存会话笔记");
        }
    }
}
