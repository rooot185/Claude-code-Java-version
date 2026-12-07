package com.rooot.agent.event;

import com.rooot.common.protocol.JsonCodec;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.function.Consumer;

/** 将事件逐条写入 JSONL；每写一行就刷新，尽量保留已发生的过程。 */
public final class EventWriter implements Consumer<AgentEvent>, AutoCloseable {
    private final BufferedWriter writer;
    private final PrintStream error;
    private boolean failed;

    public EventWriter(Path path, PrintStream error) throws IOException {
        Files.createDirectories(path.getParent());
        this.writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        this.error = error;
    }

    @Override
    public synchronized void accept(AgentEvent event) {
        if (failed) {
            return;
        }
        try {
            writer.write(JsonCodec.write(event.toMap()));
            writer.newLine();
            writer.flush();
        } catch (IOException e) {
            // 记录失败不能让已经开始的 Agent 任务悄悄中断；只提示一次。
            failed = true;
            error.println("warning: 无法继续写入运行事件文件");
        }
    }

    @Override
    public synchronized void close() throws IOException {
        writer.close();
    }
}
