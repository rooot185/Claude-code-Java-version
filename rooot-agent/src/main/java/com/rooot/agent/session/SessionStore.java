package com.rooot.agent.session;

import com.rooot.common.protocol.JsonCodec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.time.Instant;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import tools.jackson.databind.JsonNode;

/**
 * 一个会话一份存储。thread 每行是一条消息，notes 是单独的长期笔记。
 * 调用方保证同一会话不会同时执行两轮，因此这里不需要跨会话的全局锁。
 */
public final class SessionStore {
    private final Path directory;
    private final Path thread;
    private final Path notes;

    public SessionStore(Path directory) throws IOException {
        this.directory = directory;
        Files.createDirectories(directory);
        this.thread = directory.resolve("thread.jsonl");
        this.notes = directory.resolve("notes.md");
    }

    public Path directory() { return directory; }

    /** 一行一条消息，JSON 会转义消息内部换行。 */
    public void append(Message message) throws IOException {
        Files.writeString(thread, JsonCodec.write(encode(message)) + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    public String notes() throws IOException {
        return Files.exists(notes) ? Files.readString(notes, StandardCharsets.UTF_8) : "";
    }

    public void saveNote(String content) throws IOException {
        Files.writeString(notes, content.strip() + "\n\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    public void saveMeta(Map<String, Object> metadata) throws IOException {
        replace(directory.resolve("meta.json"), JsonCodec.write(metadata) + "\n");
    }

    /**
     * 恢复前先检查 tool_use 与 tool_result 是否配对。只自动修复文件尾的半行或
     * 尚无结果的最后一次调用；中间损坏或结果不匹配直接报错，避免悄悄丢失后续消息。
     * 必须在追加新的用户消息之前调用，以免把新消息当作损坏的尾部一起删除。
     */
    public List<Message> load() throws IOException {
        return load(true);
    }

    /** 手动压缩必须先只读检查，不能在摘要失败之前悄悄修复或改写原文件。 */
    public List<Message> loadForCompaction() throws IOException {
        return load(false);
    }

    private List<Message> load(boolean allowRepair) throws IOException {
        if (!Files.exists(thread)) return new ArrayList<>();
        List<String> lines = Files.readAllLines(thread, StandardCharsets.UTF_8);
        List<Message> messages = new ArrayList<>();
        boolean repair = false;
        for (int i = 0; i < lines.size(); i++) {
            try {
                messages.add(decode(JsonCodec.readTree(lines.get(i))));
            } catch (RuntimeException | IOException e) {
                if (i != lines.size() - 1) throw new IOException("会话历史中间存在损坏记录", e);
                repair = true;
            }
        }
        for (int i = 0; i < messages.size(); i++) {
            Message message = messages.get(i);
            if (message instanceof AssistantMessage assistant && !assistant.getToolCalls().isEmpty()) {
                if (i + 1 == messages.size()) {
                    messages.removeLast();
                    repair = true;
                    break;
                }
                if (!(messages.get(i + 1) instanceof ToolResponseMessage response)
                        || assistant.getToolCalls().size() != response.getResponses().size()) {
                    throw new IOException("会话历史的工具调用缺少对应结果");
                }
                for (int j = 0; j < assistant.getToolCalls().size(); j++) {
                    var call = assistant.getToolCalls().get(j);
                    var result = response.getResponses().get(j);
                    if (!call.id().equals(result.id()) || !call.name().equals(result.name())) {
                        throw new IOException("会话历史的工具调用与结果不匹配");
                    }
                }
                i++;
            } else if (message instanceof ToolResponseMessage) {
                throw new IOException("会话历史包含孤立的工具结果");
            }
        }
        if (repair) {
            if (!allowRepair) throw new IOException("会话历史尾部不完整，暂不能手动压缩");
            StringBuilder safe = new StringBuilder();
            for (Message message : messages) safe.append(JsonCodec.write(encode(message))).append('\n');
            replace(thread, safe.toString());
        }
        return messages;
    }

    /** 自动压缩的摘要单独保存；成功落盘后调用方才替换内存消息。 */
    public Path saveSummary(String summary) throws IOException {
        // createTempFile 先原子创建唯一文件；失败清理时绝不能删除别人的同名摘要。
        Path target = Files.createTempFile(directory, "summary_" + Instant.now().toEpochMilli() + "_", ".md");
        try {
            Files.writeString(target, summary + "\n", StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING);
            return target;
        } catch (IOException e) {
            try { Files.deleteIfExists(target); } catch (IOException ignored) { }
            throw e;
        }
    }

    /**
     * 先留原始备份，再用临时文件替换 thread；即使替换和恢复都失败，备份仍保留。
     * 会话锁由 Core 持有，期间不会有另一条消息追加到这个文件。
     */
    public Path replaceWithSummary(List<Message> summaryMessages) throws IOException {
        return replaceWithSummary(summaryMessages, (source, target) -> Files.copy(source, target), SessionStore::replace);
    }

    // 把文件操作作为参数便于测试真实的备份失败和替换失败；正常调用始终使用 JDK 文件操作。
    Path replaceWithSummary(List<Message> summaryMessages, Backup backupOperation, Replacement replacement) throws IOException {
        if (!Files.isRegularFile(thread)) throw new IOException("没有可备份的会话历史");
        StringBuilder content = new StringBuilder();
        for (Message message : summaryMessages) content.append(JsonCodec.write(encode(message))).append('\n');
        Path backup = directory.resolve("thread_" + Instant.now().toEpochMilli() + "_"
                + UUID.randomUUID().toString().substring(0, 8) + ".jsonl.bak");
        backupOperation.copy(thread, backup);
        try {
            replacement.write(thread, content.toString());
        } catch (IOException e) {
            try { Files.copy(backup, thread, StandardCopyOption.REPLACE_EXISTING); }
            catch (IOException restoreFailure) { e.addSuppressed(restoreFailure); }
            throw e;
        }
        return backup;
    }

    @FunctionalInterface interface Backup { void copy(Path source, Path target) throws IOException; }
    @FunctionalInterface interface Replacement { void write(Path target, String content) throws IOException; }

    /** 对外返回明确的字段，不依赖 Spring AI 内部对象的 JSON 形状。 */
    public static Map<String, Object> encode(Message message) {
        Map<String, Object> row = new LinkedHashMap<>();
        if (message instanceof UserMessage) {
            row.put("role", "user");
            row.put("content", text(message.getText()));
        } else if (message instanceof AssistantMessage assistant) {
            row.put("role", "assistant");
            row.put("content", text(assistant.getText()));
            row.put("tool_calls", assistant.getToolCalls().stream().map(call -> Map.of(
                    "id", call.id(), "type", call.type(), "name", call.name(), "arguments", call.arguments())).toList());
        } else if (message instanceof ToolResponseMessage response) {
            row.put("role", "tool");
            row.put("results", response.getResponses().stream().map(result -> Map.of(
                    "id", result.id(), "name", result.name(), "content", text(result.responseData()))).toList());
        } else {
            throw new IllegalArgumentException("不支持保存这种消息类型");
        }
        return row;
    }

    private static Message decode(JsonNode node) throws IOException {
        String role = field(node, "role");
        if (role.equals("user")) return new UserMessage(field(node, "content"));
        if (role.equals("assistant")) {
            JsonNode calls = node.get("tool_calls");
            if (calls == null || !calls.isArray()) throw new IOException("工具调用格式无效");
            List<AssistantMessage.ToolCall> result = new ArrayList<>();
            for (JsonNode call : calls) result.add(new AssistantMessage.ToolCall(
                    field(call, "id"), field(call, "type"), field(call, "name"), field(call, "arguments")));
            return AssistantMessage.builder().content(field(node, "content")).toolCalls(result).build();
        }
        if (role.equals("tool")) {
            JsonNode results = node.get("results");
            if (results == null || !results.isArray() || results.isEmpty()) throw new IOException("工具结果格式无效");
            List<ToolResponseMessage.ToolResponse> response = new ArrayList<>();
            for (JsonNode result : results) response.add(new ToolResponseMessage.ToolResponse(
                    field(result, "id"), field(result, "name"), field(result, "content")));
            return ToolResponseMessage.builder().responses(response).build();
        }
        throw new IOException("未知会话消息类型");
    }

    private static String field(JsonNode node, String name) throws IOException {
        JsonNode value = node == null ? null : node.get(name);
        if (value == null || !value.isString()) throw new IOException("会话消息字段无效");
        return value.stringValue();
    }

    private static String text(String value) { return value == null ? "" : value; }

    private static void replace(Path target, String content) throws IOException {
        Path temp = Files.createTempFile(target.getParent(), ".rooot-", ".tmp");
        try {
            Files.writeString(temp, content, StandardCharsets.UTF_8);
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
