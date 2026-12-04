package com.rooot.common.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class ProtocolDocumentationTest {
    // 功能：ping 模型生成的 Schema 标明 client 必填，且类型为字符串。
    // 设计：独立检查生成模型的关键约束，不把 Markdown 文本比较误当成约束验证。
    @Test
    void pingSchemaRequiresStringClient() {
        JsonNode schema = ProtocolDocGenerator.schemaFor(PingCommand.class);
        assertEquals("string", schema.get("properties").get("client").get("type").stringValue());
        assertTrue(schema.get("required").toString().contains("\"client\""));
    }

    // 功能：仓库中的协议文档与当前模型生成结果一致。
    // 设计：测试只读取并比较；字段变化后必须显式执行生成命令更新文档。
    @Test
    void checkedInDocumentMatchesGeneratedContent() throws Exception {
        String actual = Files.readString(ProtocolDocGenerator.projectRoot().resolve("WIRE_PROTOCOL.md"),
                StandardCharsets.UTF_8);
        assertEquals(ProtocolDocGenerator.render(), actual,
                "协议文档已过期，请运行 scripts/generate-protocol.cmd");
    }
}
