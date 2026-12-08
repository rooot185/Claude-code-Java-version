package com.rooot.common.config;

import java.nio.file.Path;

/**
 * 两个进程共享的最终配置。
 * record 适合保存不可变数据：创建后地址和端口不会被其他线程悄悄修改。
 */
public record RoootConfig(String host, int port, LogLevel logLevel, Path logFile, LogFormat logFormat,
                          boolean traceEnabled, Path traceFile, boolean traceIncludeLlmPayload) {
    public static final String DEFAULT_HOST = "127.0.0.1";
    public static final int DEFAULT_PORT = 7437;
    public static final LogLevel DEFAULT_LOG_LEVEL = LogLevel.INFO;
    public static final LogFormat DEFAULT_LOG_FORMAT = LogFormat.TEXT;

    /** 保留已有调用方式；新配置默认打开并记录完整模型内容。 */
    public RoootConfig(String host, int port, LogLevel logLevel, Path logFile, LogFormat logFormat) {
        this(host, port, logLevel, logFile, logFormat, true,
                defaultTraceFile(Path.of(System.getProperty("user.home"))), true);
    }

    /** Core 支持的日志级别；级别越高，输出的消息通常越少。 */
    public enum LogLevel {
        TRACE, DEBUG, INFO, WARN, ERROR, OFF
    }

    /** text 便于人阅读，json 便于程序逐行处理。 */
    public enum LogFormat {
        TEXT, JSON
    }

    /** 默认日志位于用户目录，避免依赖程序从哪个工作目录启动。 */
    public static Path defaultLogFile(Path userHome) {
        return userHome.resolve(".rooot").resolve("logs").resolve("core.log");
    }

    /** trace 跨运行共享，因此不放进某一次 run 的 events.jsonl 中。 */
    public static Path defaultTraceFile(Path userHome) {
        return userHome.resolve(".rooot").resolve("traces").resolve("daemon.jsonl");
    }

    /** 返回方便写入日志和错误提示的地址。 */
    public String address() {
        return host + ":" + port;
    }
}
