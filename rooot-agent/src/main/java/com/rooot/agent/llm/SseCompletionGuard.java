package com.rooot.agent.llm;

import java.io.IOException;
import java.util.Locale;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSource;
import okio.ForwardingSource;
import okio.Okio;

/**
 * 检查流式响应是否真正收到 message_stop。
 *
 * <p>Spring AI 负责解析 SSE；这个小型拦截器只观察结束标记，不负责解析模型内容。
 * 如果连接在 message_delta 之后、message_stop 之前断开，不能把部分回复当成成功。
 * 逐块检查并原样转发字节，不把整个模型响应缓存到内存。</p>
 */
final class SseCompletionGuard implements Interceptor {
    @Override
    public Response intercept(Chain chain) throws IOException {
        Response response = chain.proceed(chain.request());
        ResponseBody original = response.body();
        String contentType = response.header("Content-Type", "").toLowerCase(Locale.ROOT);
        if (!response.isSuccessful() || original == null || !contentType.startsWith("text/event-stream")) {
            return response;
        }
        EndMarker marker = new EndMarker();
        BufferedSource monitored = Okio.buffer(new ForwardingSource(original.source()) {
            @Override
            public long read(Buffer sink, long byteCount) throws IOException {
                long before = sink.size();
                long count = super.read(sink, byteCount);
                if (count == -1) {
                    if (!marker.completed()) {
                        throw new IOException("模型响应在 message_stop 之前中断");
                    }
                    return -1;
                }
                // copyTo 不会消费 sink 中的字节；SDK 随后仍会按原样读取并解析。
                Buffer copy = new Buffer();
                sink.copyTo(copy, before, count);
                while (!copy.exhausted()) {
                    marker.accept(copy.readByte());
                }
                return count;
            }
        });
        ResponseBody guarded = new ResponseBody() {
            @Override public MediaType contentType() { return original.contentType(); }
            @Override public long contentLength() { return original.contentLength(); }
            @Override public BufferedSource source() { return monitored; }
        };
        return response.newBuilder().body(guarded).build();
    }

    /** SSE 用空行分隔事件；只保留行首少量字符，不保存用户内容。 */
    private static final class EndMarker {
        private static final int LINE_LIMIT = 128;
        private final StringBuilder line = new StringBuilder();
        private boolean lineTooLong;
        private String eventName = "";
        private boolean hasData;
        private boolean completed;

        void accept(byte value) {
            if (value == '\n') {
                String text = line.toString();
                if (text.endsWith("\r")) {
                    text = text.substring(0, text.length() - 1);
                }
                if (text.isEmpty() && !lineTooLong) {
                    if ("message_stop".equals(eventName) && hasData) {
                        completed = true;
                    }
                    eventName = "";
                    hasData = false;
                } else if (text.startsWith("event:") && !lineTooLong) {
                    eventName = text.substring("event:".length()).trim();
                } else if (text.startsWith("data:")) {
                    hasData = true;
                }
                line.setLength(0);
                lineTooLong = false;
            } else if (line.length() < LINE_LIMIT) {
                line.append((char) (value & 0xff));
            } else {
                lineTooLong = true;
            }
        }

        boolean completed() {
            return completed;
        }
    }
}
