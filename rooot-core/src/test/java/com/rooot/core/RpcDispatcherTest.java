package com.rooot.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rooot.common.protocol.JsonCodec;
import com.rooot.core.rpc.RpcDispatcher;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class RpcDispatcherTest {
    private final RpcDispatcher dispatcher = new RoootCoreApplication().rpcDispatcher();

    // 功能：合法 ping 返回原请求 ID、版本、非负运行时长和接收时间。
    // 设计：直接检查真实序列化后的响应，验证协议与业务结果一起工作。
    @Test
    void validPingReturnsPongFields() {
        JsonNode response = dispatch("{\"jsonrpc\":\"2.0\",\"id\":\"test-1\","
                + "\"method\":\"core.ping\",\"params\":{\"client\":\"test\"}}");
        assertEquals("2.0", response.get("jsonrpc").stringValue());
        assertEquals("test-1", response.get("id").stringValue());
        JsonNode result = response.get("result");
        assertEquals("0.0.1", result.get("server_version").stringValue());
        assertTrue(result.get("uptime_ms").longValue() >= 0);
        assertDoesNotThrow(() -> Instant.parse(result.get("received_at").stringValue()));
    }

    // 功能：非法 JSON、无效请求信封和未知方法分别返回对应错误码。
    // 设计：每种输入只改变一个边界条件，便于区分语法错误、信封错误和路由错误。
    @Test
    void malformedRequestsHaveDistinctErrorCodes() {
        assertEquals(-32700, code(dispatch("{bad json")));
        assertEquals(-32600, code(dispatch("{\"jsonrpc\":\"1.0\",\"id\":\"x\","
                + "\"method\":\"core.ping\"}")));
        assertEquals(-32600, code(dispatch("{\"jsonrpc\":\"2.0\",\"id\":\"x\"}")));
        assertEquals(-32601, code(dispatch("{\"jsonrpc\":\"2.0\",\"id\":\"x\","
                + "\"method\":\"core.unknown\"}")));
    }

    // 功能：client 缺失或不是字符串时返回参数错误。
    // 设计：覆盖字段不存在和字段存在但类型错误，避免只验证其中一种情况。
    @Test
    void invalidClientReturnsInvalidParams() {
        assertEquals(-32602, code(dispatch("{\"jsonrpc\":\"2.0\",\"id\":\"x\","
                + "\"method\":\"core.ping\",\"params\":{}}")));
        assertEquals(-32602, code(dispatch("{\"jsonrpc\":\"2.0\",\"id\":\"x\","
                + "\"method\":\"core.ping\",\"params\":{\"client\":42}}")));
    }

    // 功能：业务处理函数意外抛错时，客户端收到内部错误码。
    // 设计：注册一个故意失败的处理函数，不依赖网络或操作系统制造偶发异常。
    @Test
    void handlerExceptionReturnsInternalError() {
        dispatcher.register("core.fail", params -> {
            throw new IllegalStateException("test failure");
        });
        assertEquals(-32603, code(dispatch("{\"jsonrpc\":\"2.0\",\"id\":\"x\","
                + "\"method\":\"core.fail\",\"params\":{}}")));
    }

    private JsonNode dispatch(String request) {
        return JsonCodec.readTree(dispatcher.dispatch(request));
    }

    private int code(JsonNode response) {
        return response.get("error").get("code").asInt();
    }
}
