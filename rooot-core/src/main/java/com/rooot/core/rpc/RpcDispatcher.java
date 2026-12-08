package com.rooot.core.rpc;

import com.rooot.common.protocol.JsonCodec;
import com.rooot.common.protocol.JsonRpcFailure;
import com.rooot.common.protocol.JsonRpcSuccess;
import com.rooot.common.protocol.RpcCodes;
import com.rooot.common.trace.TraceRecord;
import com.rooot.common.trace.TraceSink;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * 把一行 JSON 变为请求，按 method 找到处理函数，再编码成功或失败响应。
 * S0 只支持本项目需要的请求/响应子集：字符串 id 和一个 JSON 对象请求。
 */
public final class RpcDispatcher {
    private static final Logger LOGGER = LoggerFactory.getLogger(RpcDispatcher.class);
    private final Map<String, ConnectedHandler> handlers = new ConcurrentHashMap<>();
    private final TraceSink trace;

    public RpcDispatcher() { this(TraceSink.NONE); }

    public RpcDispatcher(TraceSink trace) { this.trace = trace; }

    @FunctionalInterface
    public interface Handler {
        Object handle(JsonNode params);
    }

    /** 连接只暴露“发送一整行消息”，不让业务代码直接操作 socket。 */
    public interface Connection {
        boolean send(String json);
        void close();
        default String traceClientId() { return null; }
    }

    @FunctionalInterface
    public interface ConnectedHandler {
        Object handle(JsonNode params, Connection connection);
    }

    /** 显式注册路由，使网络传输代码不必知道具体的业务方法。 */
    public void register(String method, Handler handler) {
        handlers.put(method, (params, connection) -> handler.handle(params));
    }

    public void registerConnected(String method, ConnectedHandler handler) {
        handlers.put(method, handler);
    }

    /** 按 JSON 语法、请求信封、方法路由、业务参数四层依次处理。 */
    public String dispatch(String line) {
        return dispatch(line, null);
    }

    public String dispatch(String line, Connection connection) {
        if (line.isBlank()) {
            return failure(null, RpcCodes.PARSE_ERROR, "Parse error");
        }
        JsonNode root;
        try {
            root = JsonCodec.readTree(line);
        } catch (JacksonException e) {
            return failure(null, RpcCodes.PARSE_ERROR, "Parse error");
        }

        // 不能直接把任意 JSON 转成 Java 对象：边界上的字段和类型都需要检查。
        if (root == null || !root.isObject()) {
            return failure(null, RpcCodes.INVALID_REQUEST, "Invalid Request");
        }
        JsonNode version = root.get("jsonrpc");
        JsonNode idNode = root.get("id");
        JsonNode methodNode = root.get("method");
        if (version == null || !version.isString() || !"2.0".equals(version.stringValue())
                || idNode == null || !idNode.isString()
                || methodNode == null || !methodNode.isString()) {
            return failure(null, RpcCodes.INVALID_REQUEST, "Invalid Request");
        }

        String id = idNode.stringValue();
        String method = methodNode.stringValue();
        // 只有信封合法时才算一个命令；此时 agent.run 还没有生成 run ID。
        trace.emit(TraceRecord.of("CLIENT→CORE", "ipc", "command", null, null,
                connection == null ? null : connection.traceClientId(), root));
        ConnectedHandler handler = handlers.get(method);
        if (handler == null) {
            return failure(id, RpcCodes.METHOD_NOT_FOUND, "Method not found");
        }

        JsonNode params = root.get("params");
        try {
            Object result = handler.handle(params, connection);
            return JsonCodec.write(JsonRpcSuccess.of(id, result));
        } catch (InvalidParamsException e) {
            return failure(id, RpcCodes.INVALID_PARAMS, "Invalid params");
        } catch (RpcException e) {
            return failure(id, e.code(), e.getMessage());
        } catch (Exception e) {
            // 详细堆栈留在 Core 日志中；客户端只得到稳定的错误码和简短消息。
            LOGGER.error("RPC method {} failed", method, e);
            return failure(id, RpcCodes.INTERNAL_ERROR, "Internal error");
        }
    }

    private String failure(String id, int code, String message) {
        return JsonCodec.write(JsonRpcFailure.of(id, code, message));
    }
}
