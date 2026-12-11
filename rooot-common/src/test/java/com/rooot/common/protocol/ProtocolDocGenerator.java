package com.rooot.common.protocol;

import com.github.victools.jsonschema.generator.OptionPreset;
import com.github.victools.jsonschema.generator.SchemaGenerator;
import com.github.victools.jsonschema.generator.SchemaGeneratorConfigBuilder;
import com.github.victools.jsonschema.generator.SchemaVersion;
import com.github.victools.jsonschema.module.jackson.JacksonOption;
import com.github.victools.jsonschema.module.jackson.JacksonSchemaModule;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * 协议文档生成器只存在于测试/开发类路径，不增加 CLI 和 Core 的运行时依赖。
 * 字段结构由 Java 模型生成；传输规则、错误码和示例由这里统一拼装。
 */
public final class ProtocolDocGenerator {
    private ProtocolDocGenerator() {
    }

    /** 使用 --write 明确写文件；平时测试只比较，不会偷偷修改文档。 */
    public static void main(String[] args) throws IOException {
        if (args.length != 1 || !"--write".equals(args[0])) {
            throw new IllegalArgumentException("请使用 --write 更新协议文档");
        }
        Path output = projectRoot().resolve("WIRE_PROTOCOL.md");
        Files.writeString(output, render(), StandardCharsets.UTF_8);
        System.out.println("Generated " + output);
    }

    /** 从相同的模型和固定说明生成稳定内容，供写文件和一致性测试共同使用。 */
    public static String render() {
        JsonRpcRequest request = new JsonRpcRequest("2.0", "u-1", "core.ping",
                Map.of("client", "rooot-cli/" + com.rooot.common.RoootVersion.VERSION));
        JsonRpcSuccess<PongResult> response = JsonRpcSuccess.of("u-1",
                new PongResult(com.rooot.common.RoootVersion.VERSION, 12, "2026-01-01T00:00:00Z"));
        // Map.of 的遍历顺序可能随 JVM 进程变化；文档示例必须使用固定顺序。
        Map<String, Object> exampleEvent = new LinkedHashMap<>();
        exampleEvent.put("type", "run.started");
        exampleEvent.put("run_id", "20261208-120000-abcdef01");

        StringBuilder doc = new StringBuilder();
        doc.append("# Rooot 线路协议（S6）\n\n")
                .append("> 此文件由协议模型和生成器生成，请运行生成命令更新。\n\n")
                .append("## 传输与范围\n\n")
                .append("- TCP 默认监听 `127.0.0.1:7437`，使用 UTF-8。\n")
                .append("- 每条 JSON 消息以换行符结束；单条请求最多 1 MiB。\n")
                .append("- 命令使用 JSON-RPC 请求/响应，支持字符串 ID 和按名称组织的参数；")
                .append("批量请求与 JSON-RPC 通知不在本阶段范围。\n")
                .append("- 事件以 `{\"kind\":\"event\",\"event\":{...}}` 推送；事件信封不是 JSON-RPC 通知。\n")
                .append("- 同一连接可能交错收到响应和事件，客户端应按 ID 分发响应。\n\n")
                .append("## 请求示例\n\n```json\n")
                .append(JsonCodec.write(request))
                .append("\n```\n\n## 成功响应示例\n\n```json\n")
                .append(JsonCodec.write(response))
                .append("\n```\n\n## 事件推送示例\n\n```json\n")
                .append(JsonCodec.write(EventPushEnvelope.of(exampleEvent)))
                .append("\n```\n\n## 运行、会话和订阅命令\n\n")
                .append("- `agent.run` 参数为 `goal` 和客户端绝对工作目录 `workspace`，立即返回 `run_id` 和 `session_id`；一次性会话结束后自动关闭。\n")
                .append("- `session.create` 接收绝对路径 `workspace` 和可选 `title`，返回 `session_id`、`status`。\n")
                .append("- `session.send_message` 接收 `session_id`、`content`，等本轮完成后返回 `run_id`；等待期间仍推送事件。不同会话可并行，同一会话忙时拒绝新消息。\n")
                .append("- `session.get_history` 接收 `session_id`，返回 `messages`；历史超过单条响应大小时返回 -32013，完整文件仍在本地。\n")
                .append("- `session.compact` 接收 `session_id` 和可选字符串 `focus`；长请求成功后返回 `status=compacted` 与 `backup_file`。同一会话忙时返回 -32012，其他请求和会话可以继续。\n")
                .append("- `context.usage` 描述最近一次请求的总输入用量、水位、窗口和来源；用量未知时 `known=false`。`context.compacted` 与 `context.compaction_failed` 描述自动或手动压缩结果。\n")
                .append("- `session.close` 接收 `session_id`，返回 `status`；Core 重启后 S4 暂不恢复旧会话。\n")
                .append("- `permission.requested` 事件包含 `request_id`、`session_id`、`tool_use_id`、`tool_name`、`params`、`outside_cwd`；`permission.resolved` 包含请求 ID 和最终决定。\n")
                .append("- `permission.respond` 接收 `session_id`、`request_id`、`decision`；决定为 `allow_once`、`deny_once`、`always_allow` 或 `always_deny`。只接受发起本轮请求的连接回复，过期或重复答复无效。\n")
                .append("- `event.subscribe` 使用 `topics`（支持 `*`、`?`）和 `scope`（`global`、`run:<run_id>` 或 `session:<session_id>`）筛选事件。\n")
                .append("- 会话事件包括 `session.created`、`session.message_received`、`session.resumed`、`session.waiting_for_input` 和 `session.closed`；关联事件包含 `session_id`。\n")
                .append("- 指定 `replay_from_run` 时还需提供原项目 `workspace`；从文件开头回放后继续实时订阅。\n")
                .append("- 历史回放与实时订阅的切换在连接正常、事件已落盘时不会遗漏；断线后从头回放可能重复。\n")
                .append("\n## 错误码\n\n")
                .append("| 错误码 | 含义 |\n| --- | --- |\n")
                .append("| -32700 | JSON 解析失败 |\n")
                .append("| -32600 | 请求信封无效或消息超出上限 |\n")
                .append("| -32601 | 方法不存在 |\n")
                .append("| -32602 | 方法参数无效 |\n")
                .append("| -32603 | 处理函数内部错误 |\n")
                .append("| -32002 | 模型配置无效或缺少密钥 |\n")
                .append("| -32003 | 运行记录或 Core 状态错误 |\n")
                .append("| -32010 | 会话不存在 |\n")
                .append("| -32011 | 会话已关闭 |\n")
                .append("| -32012 | 同一会话正在处理消息 |\n")
                .append("| -32013 | 会话历史超过单条响应上限 |\n")
                .append("| -32015 | 审批无效、已结束或不属于当前连接 |\n")
                .append("| -32016 | 会话摘要或压缩失败，原历史或备份仍保留 |\n\n")
                .append("## 协议模型及 JSON Schema\n\n")
                .append("Schema 描述数据结构；运行时仍会独立验证输入。\n\n");

        for (Class<?> type : List.of(JsonRpcRequest.class, PingCommand.class,
                PongResult.class, CoreStartedEvent.class, AgentRunCommand.class, AgentRunResult.class,
                EventSubscribeCommand.class, EventSubscribeResult.class, EventPushEnvelope.class)) {
            doc.append("### ").append(type.getSimpleName()).append("\n\n```json\n")
                    // JSON pretty printer 会跟随操作系统换行，统一为 LF 才能跨平台比较。
                    .append(schemaFor(type).toPrettyString().replace("\r\n", "\n"))
                    .append("\n```\n\n");
        }
        // 文件末尾只保留一个换行，避免生成内容产生无意义的空白差异。
        return doc.toString().stripTrailing() + "\n";
    }

    /** 读取 Jackson 的字段名和 required 标记，保证生成的 Schema 对应实际模型。 */
    static JsonNode schemaFor(Class<?> type) {
        SchemaGeneratorConfigBuilder builder = new SchemaGeneratorConfigBuilder(
                SchemaVersion.DRAFT_2020_12, OptionPreset.PLAIN_JSON)
                .with(new JacksonSchemaModule(JacksonOption.RESPECT_JSONPROPERTY_REQUIRED));
        // 排序让不同机器上生成的文档稳定，避免无意义的 Git 差异。
        builder.forTypesInGeneral().withPropertySorter(
                Comparator.comparing(member -> member.getSchemaPropertyName()));
        return new SchemaGenerator(builder.build()).generateSchema(type);
    }

    static Path projectRoot() {
        Path current = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (current != null) {
            if (Files.isRegularFile(current.resolve("pom.xml"))
                    && Files.isDirectory(current.resolve("rooot-common"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("找不到 RoootClaude 项目根目录");
    }
}
