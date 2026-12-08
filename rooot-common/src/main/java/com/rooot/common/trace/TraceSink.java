package com.rooot.common.trace;

/** 业务组件只管提交记录，不需要了解后台文件线程的实现。 */
@FunctionalInterface
public interface TraceSink {
    TraceSink NONE = record -> { };

    void emit(TraceRecord record);
}
