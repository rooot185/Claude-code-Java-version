package com.rooot.common.trace;

import com.rooot.common.protocol.JsonCodec;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 把多处产生的 trace 放进同一个队列，由专门线程按入队顺序追加到 JSONL。
 * 与教程一致，队列无界；写入长期跟不上生产速度时，内存会持续增长。
 */
public final class TraceWriter implements TraceSink, AutoCloseable {
    private record Entry(String json, boolean stop) { }
    private static final Entry STOP = new Entry("", true);
    private final BlockingQueue<Entry> queue = new LinkedBlockingQueue<>();
    private final boolean enabled;
    private final PrintStream error;
    private final Thread writer;
    private volatile boolean failed;
    private boolean closed;

    public TraceWriter(Path file, boolean enabled, PrintStream error) {
        this.enabled = enabled;
        this.error = error;
        if (enabled) {
            Path output = file.toAbsolutePath().normalize();
            writer = Thread.ofPlatform().daemon().name("rooot-trace-writer")
                    .start(() -> drain(output));
        } else {
            writer = null; // 禁用时既不创建线程，也不创建任何文件。
        }
    }

    @Override
    public synchronized void emit(TraceRecord record) {
        if (!enabled || closed || failed) return;
        try {
            // 入队前序列化，固定当时的数据快照，避免另一个线程随后修改消息对象。
            queue.offer(new Entry(JsonCodec.write(record), false));
        } catch (RuntimeException e) {
            // 异常内容可能包含用户数据，不将堆栈或消息写入日志。
            error.println("error: 无法编码一条 trace 记录");
        }
    }

    private void drain(Path file) {
        try {
            Path parent = file.getParent();
            if (parent != null) Files.createDirectories(parent);
            try (BufferedWriter output = Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                while (true) {
                    Entry entry = queue.take();
                    if (entry.stop()) break;
                    output.write(entry.json());
                    output.newLine();
                    output.flush();
                }
            }
        } catch (IOException e) {
            failed = true;
            error.println("error: trace 写入失败，请检查文件路径和权限");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            failed = true;
            error.println("error: trace 写入线程被中断");
        }
    }

    @Override
    public void close() {
        synchronized (this) {
            if (!enabled || closed) return;
            closed = true;
            if (!failed) queue.offer(STOP); // 结束标记排在已经提交的记录之后。
        }
        try {
            writer.join(TimeUnit.SECONDS.toMillis(10));
            if (writer.isAlive()) {
                error.println("error: trace 关闭超时，可能有记录尚未写入");
                writer.interrupt();
            }
        } catch (InterruptedException e) {
            writer.interrupt();
            Thread.currentThread().interrupt();
        }
    }
}
