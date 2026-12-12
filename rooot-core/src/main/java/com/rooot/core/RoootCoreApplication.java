package com.rooot.core;

import com.rooot.common.RoootVersion;
import com.rooot.common.config.ConfigException;
import com.rooot.common.config.ConfigLoader;
import com.rooot.common.config.RoootConfig;
import com.rooot.common.protocol.PongResult;
import com.rooot.common.trace.TraceWriter;
import com.rooot.common.trace.TraceSink;
import com.rooot.core.logging.CoreLoggingListener;
import com.rooot.core.agent.AgentService;
import com.rooot.core.events.EventHub;
import com.rooot.core.rpc.InvalidParamsException;
import com.rooot.core.rpc.RpcDispatcher;
import com.rooot.core.transport.SocketServer;
import com.rooot.agent.tool.AgentTool;
import com.rooot.agent.tool.McpToolAdapter;
import io.modelcontextprotocol.client.McpSyncClient;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.ai.mcp.SyncMcpToolCallbackProvider;
import org.springframework.beans.factory.ObjectProvider;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.Banner;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import tools.jackson.databind.JsonNode;

/**
 * Core 的 Spring Boot 入口。
 * 这里使用 Spring 管理对象与生命周期，但通信协议仍是自定义的 TCP，而不是 HTTP。
 */
@SpringBootApplication
public class RoootCoreApplication {
    public static void main(String[] args) {
        // 日志比 Spring Bean 更早初始化，所以先读取一次配置供日志与后续 Bean 共用。
        RoootConfig config;
        try {
            config = ConfigLoader.load();
        } catch (ConfigException e) {
            System.err.println("error: " + e.getMessage());
            System.exit(1);
            return;
        }
        SpringApplication application = new SpringApplication(RoootCoreApplication.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.setBannerMode(Banner.Mode.OFF);
        // 逐个初始化连接，单个 MCP 服务失败时仍可启动 Core。
        application.setDefaultProperties(Map.of("spring.ai.mcp.client.initialized", "false",
                "spring.config.import", "optional:file:${user.home}/.rooot/mcp.properties"));
        application.addListeners(new CoreLoggingListener(config));
        application.addInitializers(context -> context.getBeanFactory().registerSingleton("roootConfig", config));
        application.run(args);
    }

    /**
     * 注册 S0 唯一的业务方法。传输层不关心 client 的含义，
     * 业务处理函数负责验证自己的参数并构造结果。
     */
    @Bean
    RpcDispatcher rpcDispatcher(TraceWriter trace) {
        return createDispatcher(trace);
    }

    /** 无 Spring 容器的协议测试仍可直接构造不启用 trace 的分发器。 */
    RpcDispatcher rpcDispatcher() {
        return createDispatcher(TraceSink.NONE);
    }

    private RpcDispatcher createDispatcher(TraceSink trace) {
        long startedAtNanos = System.nanoTime();
        RpcDispatcher dispatcher = new RpcDispatcher(trace);
        dispatcher.register("core.ping", params -> {
            JsonNode client = params == null ? null : params.get("client");
            if (params == null || !params.isObject() || client == null || !client.isString()) {
                throw new InvalidParamsException("client 必须是字符串");
            }

            // nanoTime 只用于计算经过的时间，不受系统时钟被手工调整的影响。
            long uptimeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos);
            return new PongResult(RoootVersion.VERSION, uptimeMs, Instant.now().toString());
        });
        return dispatcher;
    }

    @Bean
    EventHub eventHub(TraceWriter trace) {
        return new EventHub(trace);
    }

    @Bean(destroyMethod = "close")
    TraceWriter traceWriter(RoootConfig config) {
        return new TraceWriter(config.traceFile(), config.traceEnabled(), System.err);
    }

    @Bean(destroyMethod = "close")
    AgentService agentService(EventHub hub, TraceWriter trace, RoootConfig config,
                              ObjectProvider<List<McpSyncClient>> clients) {
        List<AgentTool> tools = new ArrayList<>();
        for (McpSyncClient client : clients.getIfAvailable(List::of)) {
            try {
                // Starter 构造客户端，本项目逐个初始化并发现工具；一个服务失败不影响其他服务。
                if (client.getCurrentInitializationResult() == null) client.initialize();
                var provider = SyncMcpToolCallbackProvider.builder().mcpClients(client)
                        .toolNamePrefixGenerator((connection, tool) ->
                                connection.clientInfo().title().replaceAll("[^a-zA-Z0-9_-]", "_")
                                        + "__" + tool.name().replaceAll("[^a-zA-Z0-9_-]", "_"))
                        .build();
                var callbacks = provider.getToolCallbacks();
                for (var callback : callbacks) tools.add(new McpToolAdapter(callback));
                System.err.println("MCP 服务已连接，发现 " + callbacks.length + " 个工具");
            } catch (RuntimeException e) {
                // 第三方异常可能包含凭据，只记录稳定提示。
                System.err.println("warning: MCP 服务连接或工具发现失败，已跳过");
                client.close();
            }
        }
        return new AgentService(hub, trace, config.traceEnabled(), config.traceIncludeLlmPayload())
                .withExternalTools(tools);
    }

    /** Spring 启动和关闭时，会分别调用 SocketServer 的生命周期方法。 */
    @Bean
    SocketServer socketServer(RoootConfig config, RpcDispatcher dispatcher, EventHub hub, AgentService agent,
                              TraceWriter trace) {
        dispatcher.registerConnected("agent.run", agent::start);
        dispatcher.registerConnected("session.create", agent::create);
        dispatcher.registerConnected("session.send_message", agent::send);
        dispatcher.register("session.compact", agent::compact);
        dispatcher.registerConnected("permission.respond", agent::respond);
        dispatcher.register("session.get_history", agent::history);
        dispatcher.register("session.close", agent::closeSession);
        dispatcher.register("skill.list", agent::skills);
        dispatcher.registerConnected("event.subscribe", hub::subscribe);
        return new SocketServer(config.host(), config.port(), dispatcher, connection -> {
            hub.unsubscribe(connection);
            agent.disconnect(connection);
        }, trace);
    }
}
