package com.rooot.agent.event;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * 简单的进程内广播：发布者不需要知道事件会显示在终端还是写入文件。
 * 同一次运行按注册顺序同步通知订阅者，方便阅读和测试事件顺序。
 */
public final class EventBus {
    private final List<Consumer<AgentEvent>> subscribers = new ArrayList<>();

    public void subscribe(Consumer<AgentEvent> subscriber) {
        subscribers.add(subscriber);
    }

    public void publish(AgentEvent event) {
        for (Consumer<AgentEvent> subscriber : subscribers) {
            subscriber.accept(event);
        }
    }
}
