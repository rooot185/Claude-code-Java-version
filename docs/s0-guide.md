# S0 学习笔记：从 ping 看懂两个进程如何协作

## 1. 这一阶段解决什么问题

目标是把一个本地 Agent 的通信地基搭起来：命令行是**客户端**，Core 是**后台服务端**。它们分别运行在不同的 Java 进程里，所以客户端不能直接调用后台进程里的 Java 方法，必须先把请求编码成数据，再通过连接发送。

S0 的可见结果是一条 `ping` 请求得到一条 `pong` 响应。后面的阶段会沿着这条边界增加模型调用、工具调用和事件订阅。

## 2. 先分清模块和进程

| 名称 | 是什么 | 负责什么 |
| --- | --- | --- |
| `rooot-common` | Maven 模块 | 两端共享的配置规则、JSON 编解码和协议模型 |
| `rooot-core` | Maven 模块；运行后是后台进程 | 监听连接、检查请求、执行处理函数 |
| `rooot-cli` | Maven 模块；运行后是客户端进程 | 接收命令、发送请求、展示响应 |

模块是**构建和组织代码**的单位，进程是**运行程序**的单位。两个程序都引用 `rooot-common`，但 CLI 没有直接调用 Core 中的类。

CLI 打包时借用 Spring Boot 的 Maven 插件把依赖放进可执行 JAR；运行入口仍是普通 Java `main`，不会因此启动 Spring 容器。

## 3. 一条请求的完整旅程

按这个顺序阅读源码，可以沿着数据走一遍：

1. `RoootCli.main` 接收 `ping`，调用 `ConfigLoader.load()` 找到 Core 地址。
2. `RoootCli` 建立 TCP 连接，把 `JsonRpcRequest` 转成 JSON，在末尾加上换行后发出。
3. `SocketServer` 接受连接，交给一个虚拟线程；`NdjsonFrameReader` 读取到换行符为止。
4. `RpcDispatcher` 先解析 JSON，再检查请求信封中的 `jsonrpc`、`id` 和 `method`，根据方法名找到处理函数。
5. `RoootCoreApplication` 注册的 `core.ping` 处理函数检查 `params.client`，构造包含版本、运行时长和接收时间的 `PongResult`。
6. Core 把结果放进成功响应，编码成一行 JSON 写回；CLI 再验证响应并打印 `pong`。

简化后的请求如下。`id` 是这次请求的编号，响应会带回相同的 `id`：

```json
{"jsonrpc":"2.0","id":"cli-1","method":"core.ping","params":{"client":"rooot-cli/0.0.1"}}
```

`method` 决定请求交给哪个处理函数；`params` 是这个方法自己的参数。JSON-RPC 定义消息信封，我们自己的 `core.ping` 约定 `client` 必须是字符串。

## 4. 为什么要在 JSON 后面加换行

TCP 提供的是一串连续字节，不会自动告诉接收方“一条消息到这里结束”。即使发送方一次写入，接收方也可能分几次读到，或者一次读到多条消息。

S0 约定：**每条 JSON 消息以换行符结束**。接收方持续读字节，遇到换行后再把这一帧交给 JSON 解析器。JSON 字符串中的换行由 JSON 编码为转义字符，不会被当成消息分隔符。

`NdjsonFrameReader` 还限制单条请求最多 1 MiB，避免一直等待换行时无限累积数据。超过上限会返回 `-32600` 并结束该连接。

## 5. 为什么既有普通线程，又有虚拟线程

`SocketServer` 用一个普通平台线程执行 `accept` 循环。它负责等待新连接，也让后台进程在没有客户端时继续存活。

每接到一个连接，服务端就把这个连接的读写任务交给一个虚拟线程。这样代码仍是容易阅读的“先读、再处理、再写”，一个客户端停在半条消息上时，其他连接仍能继续处理。

虚拟线程不是无限资源：连接、内存和执行时间仍然需要管理。`stop()` 会关闭监听 socket 和活动连接，并停止工作线程。

## 6. 请求为什么分层校验

收到的数据来自另一个进程，不能假定它总是正确。`RpcDispatcher` 按顺序检查：

| 阶段 | 例子 | 错误码 |
| --- | --- | --- |
| JSON 解析 | 发来的文本不是合法 JSON | `-32700` |
| 请求信封 | 没有 `method`，或 `jsonrpc` 不是 `2.0` | `-32600` |
| 方法路由 | 方法名不存在 | `-32601` |
| 业务参数 | `client` 缺失或不是字符串 | `-32602` |
| 处理函数 | 处理函数自身发生异常 | `-32603` |

`RpcDispatcher` 负责前面的通用步骤；`core.ping` 处理函数负责理解并检查自己的业务参数。CLI 收到响应后也会检查信封与结果，避免把另一端发来的错误数据当成成功。

S0 支持字符串请求 ID 和按名称组织的参数，不包含 JSON-RPC 批量请求和通知；完整范围及数据模型见 [线路协议](../WIRE_PROTOCOL.md)。

## 7. 两个进程怎么找到同一个端口

`ConfigLoader` 先读取内建默认值，再读取用户目录下的 `.rooot/config.properties`，最后用环境变量覆盖。越靠后的来源优先级越高：

```text
默认 host / port < 属性文件 host / port < ROOOT_HOST / ROOOT_PORT
```

这个加载器在 `rooot-common` 中：Core 启动时使用它，CLI 发请求前也使用它。Spring Boot 在这里负责管理 Core 的配置对象和生命周期；独立 CLI 不需要启动 Spring，也不需要另外维护一套优先级。

## 8. 日志为什么要在启动早期配置

Core 默认将 INFO 级别的文本日志输出到控制台和用户目录的 `.rooot/logs/core.log`。达到 10 MiB 时，Spring Boot 内置的 Logback 滚动策略会归档文件；历史保留周期为 5。`log.level`、`log.file`、`log.format` 可以在属性文件中设置，也可以用对应的 `ROOOT_LOG_*` 环境变量覆盖。`json` 格式使用 Spring Boot 的 Logstash JSON，每条日志是一行机器可读的对象。

Spring Boot 在普通 `@Bean` 创建之前初始化日志，所以 Core 的 `main` 会先调用共享的 `ConfigLoader`。接着，`CoreLoggingListener` 在 Spring 环境准备阶段放入日志配置，顺序比 Boot 自身的日志初始化监听器更早。最后，同一个配置对象被注册给后续 Bean 使用，避免日志和服务端分别读取出不同的配置。

## 9. 生成文档和运行时校验有什么不同

`PingCommand` 等 Java record 描述协议字段。开发时，`ProtocolDocGenerator` 读取这些模型，借助 victools 生成 JSON Schema，再写入 `WIRE_PROTOCOL.md`。测试会重新生成内容，与仓库里的文档比较。

Schema 描述**数据应该长什么样**；它本身不会替服务端处理每一个请求。Core 仍然单独检查 `client`，测试分别覆盖 Schema 的必填规则和运行时的错误响应。

修改协议模型后，运行：

```powershell
.\scripts\generate-protocol.cmd
mvn verify
```

## 10. 测试怎样证明它真的工作

- `ConfigLoaderTest` 使用临时用户目录验证默认值、文件和环境变量的覆盖关系，不修改你的配置。
- `RpcDispatcherTest` 验证成功响应和各层错误码。
- `SocketServerTest` 验证半条消息不会挡住另一个客户端，以及超长消息会被拒绝。
- `RoootProcessIT` 启动真实的 Core 和 CLI 两个 JVM，使用临时端口验证 `ping`、`--version`、Core 未启动时的提示，以及文本/JSON 日志输出和超过 10 MiB 后的归档。
- `ProtocolDocumentationTest` 检查 `client` 的 Schema 与生成文档的一致性。

从项目根目录运行 `mvn verify` 可以执行这些检查。第一次运行需要 Maven 下载依赖；运行步骤和配置示例见 [README](../README.md)。
