package com.rooot.common.protocol;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Jackson 3 的共享入口：只负责 JSON 编解码，不负责业务参数验证。 */
public final class JsonCodec {
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private JsonCodec() {
    }

    /** 把一条 JSON 文本解析成树，便于在边界处检查字段和类型。 */
    public static JsonNode readTree(String json) {
        return MAPPER.readTree(json);
    }

    /** 将请求、响应或事件编码成紧凑的单行 JSON。 */
    public static String write(Object value) {
        return MAPPER.writeValueAsString(value);
    }
}
