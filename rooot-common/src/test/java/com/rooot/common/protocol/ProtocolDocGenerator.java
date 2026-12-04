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

        StringBuilder doc = new StringBuilder();
        doc.append("# Rooot 线路协议（S0）\n\n")
                .append("> 此文件由协议模型和生成器生成，请运行生成命令更新。\n\n")
                .append("## 传输与范围\n\n")
                .append("- TCP 默认监听 `127.0.0.1:7437`，使用 UTF-8。\n")
                .append("- 每条 JSON 消息以换行符结束；单条请求最多 1 MiB。\n")
                .append("- S0 仅支持单个请求/响应、字符串 ID 和按名称组织的参数；")
                .append("批量请求与通知不在本阶段范围。\n\n")
                .append("## 请求示例\n\n```json\n")
                .append(JsonCodec.write(request))
                .append("\n```\n\n## 成功响应示例\n\n```json\n")
                .append(JsonCodec.write(response))
                .append("\n```\n\n## 错误码\n\n")
                .append("| 错误码 | 含义 |\n| --- | --- |\n")
                .append("| -32700 | JSON 解析失败 |\n")
                .append("| -32600 | 请求信封无效或消息超出上限 |\n")
                .append("| -32601 | 方法不存在 |\n")
                .append("| -32602 | 方法参数无效 |\n")
                .append("| -32603 | 处理函数内部错误 |\n\n")
                .append("## 协议模型及 JSON Schema\n\n")
                .append("Schema 描述数据结构；运行时仍会独立验证输入。\n\n");

        for (Class<?> type : List.of(JsonRpcRequest.class, PingCommand.class,
                PongResult.class, CoreStartedEvent.class)) {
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
