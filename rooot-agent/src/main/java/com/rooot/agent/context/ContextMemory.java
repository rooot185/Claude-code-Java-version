package com.rooot.agent.context;

import com.rooot.agent.session.SessionStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** 全局、项目、会话三层记忆分别由用户文件和 note_save 提供。 */
public final class ContextMemory {
    private ContextMemory() { }

    public static String appendTo(String systemPrompt, Path home, Path workspace, SessionStore store) throws IOException {
        StringBuilder result = new StringBuilder(systemPrompt);
        if (store != null) result.append(" Remember important durable facts by calling note_save.");
        if (home != null) append(result, "Global context", read(home.resolve(".rooot").resolve("context.md")));
        if (workspace != null) append(result, "Project context", read(workspace.resolve(".rooot").resolve("context.md")));
        if (store != null) append(result, "Session notes", store.notes());
        return result.toString();
    }

    private static String read(Path path) throws IOException {
        return Files.exists(path) ? Files.readString(path, StandardCharsets.UTF_8) : "";
    }
    private static void append(StringBuilder target, String title, String content) {
        if (!content.isBlank()) target.append("\n\n").append(title).append(":\n").append(content);
    }
}
