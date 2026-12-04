package com.rooot.core.transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rooot.common.protocol.JsonCodec;
import com.rooot.core.rpc.RpcDispatcher;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SocketServerTest {
    private SocketServer server;

    @BeforeEach
    void startServer() {
        RpcDispatcher dispatcher = new RpcDispatcher();
        dispatcher.register("core.ping", params -> "pong");
        // 端口 0 让操作系统选择空闲端口，不与用户正在运行的服务争用 7437。
        server = new SocketServer("127.0.0.1", 0, dispatcher);
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop();
    }

    // 功能：一个客户端迟迟不发送换行时，另一个客户端仍能得到响应。
    // 设计：第一条连接停留在半帧，第二条连接必须独立完成，验证连接间不会互相阻塞。
    @Test
    void stalledConnectionDoesNotBlockAnotherClient() throws Exception {
        try (Socket stalled = new Socket("127.0.0.1", server.localPort());
             Socket active = new Socket("127.0.0.1", server.localPort())) {
            stalled.getOutputStream().write("{\"jsonrpc\":".getBytes(StandardCharsets.UTF_8));
            stalled.getOutputStream().flush();

            active.setSoTimeout(5000);
            active.getOutputStream().write(("{\"jsonrpc\":\"2.0\",\"id\":\"two\","
                    + "\"method\":\"core.ping\",\"params\":{}}\n").getBytes(StandardCharsets.UTF_8));
            active.getOutputStream().flush();
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(active.getInputStream(), StandardCharsets.UTF_8));
            assertEquals("pong", JsonCodec.readTree(reader.readLine()).get("result").stringValue());
        }
    }

    // 功能：超出 1 MiB 的单条消息被拒绝。
    // 设计：发送超过上限的字节且不提前发送换行，检查服务端不会无限累积整行数据。
    @Test
    void oversizedFrameIsRejected() throws Exception {
        try (Socket client = new Socket("127.0.0.1", server.localPort())) {
            client.setSoTimeout(10000);
            byte[] bytes = new byte[NdjsonFrameReader.MAX_FRAME_BYTES + 1];
            Arrays.fill(bytes, (byte) 'x');
            client.getOutputStream().write(bytes);
            client.getOutputStream().flush();
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
            String response = reader.readLine();
            assertTrue(response != null);
            assertEquals(-32600, JsonCodec.readTree(response).get("error").get("code").asInt());
        }
    }
}
