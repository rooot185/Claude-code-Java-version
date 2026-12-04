package com.rooot.core.transport;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * 从 TCP 字节流中读取一条以换行结束的 UTF-8 消息。
 * TCP 本身没有“消息”的概念，必须明确分隔符和长度上限。
 */
final class NdjsonFrameReader {
    static final int MAX_FRAME_BYTES = 1024 * 1024;
    private final InputStream input;

    NdjsonFrameReader(InputStream input) {
        this.input = input;
    }

    /** 返回一条不含换行符的消息；连接结束时返回 null。 */
    String readFrame() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        while (true) {
            int next = input.read();
            if (next == -1) {
                // 未以换行结束的残缺帧不作为完整请求处理。
                return null;
            }
            if (next == '\n') {
                return bytes.toString(StandardCharsets.UTF_8);
            }
            if (bytes.size() >= MAX_FRAME_BYTES) {
                throw new FrameTooLargeException();
            }
            bytes.write(next);
        }
    }

    /** 告知连接处理函数：应发送错误并关闭该连接，不能继续累积内存。 */
    static final class FrameTooLargeException extends IOException {
    }
}
