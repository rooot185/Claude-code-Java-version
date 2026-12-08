# S1 学习笔记：Agent 的第一次运行

> 本文描述 `stage/s1` 的结构。S2 已将 Agent 移入 Core，当前的运行方式见 [S2 学习笔记](s2-guide.md)。

这份笔记按程序真正运行的顺序讲解，适合已经了解 Java 类、接口和基本集合的读者。可以先读一遍流程，再打开对应代码对照。

## 1. S1 比 S0 多了什么

S0 的 CLI 会通过 TCP 联系 Core 并发送 `ping`。S1 另外增加 `run`：用户给出一个目标，程序调用模型；模型可以请求读取文件；程序读取后将结果返回给模型；模型再给出回答。

```text
rooot.cmd run --goal "读取 README.md 并介绍项目"
    │
    ▼
RoootCli                     解析命令、读取用户的模型配置
    │
    ▼
AgentRunner                  组装模型、工具和事件处理器
    │
    ▼
AgentLoop ───────► Spring AI / DeepSeek
    │                     │
    │       模型要求调用 read_file
    ▼                     │
ReadFileTool ◄────────────┘
    │
    └── 读取结果加入消息历史，交给模型继续处理
```

S1 中这条链路在 **CLI 进程内**运行，所以执行 `run` 不需要先启动 Core。项目新增的 `rooot-agent` 是 Maven 模块，也就是一组可被其他模块依赖的 Java 代码；它本身不是新进程。S2 才会把执行入口转到 Core，再通过进程间通信向 CLI 提供事件。

## 2. 从命令进入 AgentRunner

[RoootCli](../rooot-cli/src/main/java/com/rooot/cli/RoootCli.java) 识别 `run --goal`，并调用 `AgentConfigLoader` 读取模型配置。只有 `run` 需要 API Key：`ping` 和 `--version` 不会因为没配置模型而失效。

Windows 下 Java 默认输出编码可能与终端或管道接收方不同：CLI 统一使用 UTF-8。PowerShell 7 和支持 UTF-8 的终端可以直接使用；若老式 CMD 中仍显示乱码，可先执行 `chcp 65001` 再运行命令。

[AgentRunner](../rooot-agent/src/main/java/com/rooot/agent/AgentRunner.java) 的职责相当于“组装现场”：生成本次运行的 ID，注册 `ReadFileTool`，创建事件总线和事件文件，然后启动 `AgentLoop`。它负责发布开始和结束事件；它不决定模型下一步要做什么。

## 3. AgentLoop 为什么需要消息历史

[AgentLoop](../rooot-agent/src/main/java/com/rooot/agent/AgentLoop.java) 每一步都会调用模型。模型 API 不会自动保存 Rooot 的运行状态，因此我们把已有消息一起传过去：

```text
第 1 次：system + 用户目标
第 2 次：system + 用户目标 + assistant 的工具请求 + 工具结果
```

这里的 `assistant` 消息是模型上一次的回复。若它包含 `tool_use`，必须先把这条回复放入历史，再执行工具并添加对应的 `tool_result`。每个结果都带上原来的调用 ID；同一轮有多个工具调用时，它们的结果放在同一条工具结果消息里。

循环中有几种重要情况：

- 模型完成回答：本次运行成功。
- 模型请求工具：本地执行工具，然后把结果交还模型。
- 工具失败：把错误作为工具结果返回，模型可以继续解释或尝试其他办法。
- 模型调用失败、回复被截断，或达到默认 20 步上限：结束本次运行并记录失败原因。

## 4. Spring AI 做什么，我们自己做什么

[LanguageModel](../rooot-agent/src/main/java/com/rooot/agent/llm/LanguageModel.java) 是我们定义的模型接口；[SpringAiLanguageModel](../rooot-agent/src/main/java/com/rooot/agent/llm/SpringAiLanguageModel.java) 是使用 Spring AI 的实现。测试可以注入另一种模拟实现，而不需要真的调用网络。

Spring AI 负责构造 Anthropic 消息格式请求、接收流式数据并整理模型返回的工具调用；`AgentLoop` 自己控制何时调用工具和何时发起下一轮。流式输出意味着文字可以分片到达，所以代码一边发布 `llm.token` 事件，一边汇总完整回复用于下一轮。

[SseCompletionGuard](../rooot-agent/src/main/java/com/rooot/agent/llm/SseCompletionGuard.java) 只检查流是否收到最终的 `message_stop` 标记；真正的 SSE 解析仍由 Spring AI 完成。这样连接在最后突然中断时，不会把缺少结束标记的半条回复算作成功。

这里选用的是 DeepSeek 模型，Anthropic 是**消息格式**。DeepSeek 的兼容接口会忽略工具结果中的 `is_error`，因此工具失败时，我们会在结果文本中写入 `Error:`。S1 按选择显式关闭模型思考模式；这不影响模型请求工具。

## 5. 模型不能直接执行本地工具

[ToolRegistry](../rooot-agent/src/main/java/com/rooot/agent/tool/ToolRegistry.java) 维护工具名称和 Java 实现的对应关系，并提供工具的参数说明。模型只看到“有一个 `read_file` 工具，参数需要 `path`”；本地执行由 [ToolInvoker](../rooot-agent/src/main/java/com/rooot/agent/tool/ToolInvoker.java) 和 [ReadFileTool](../rooot-agent/src/main/java/com/rooot/agent/tool/ReadFileTool.java) 完成。

`ReadFileTool` 只接受相对当前工作目录的路径，并解析符号链接后检查目标仍在该目录内。读取最多 512 KiB，超出时追加 `[truncated]`。这是程序的路径检查，并非操作系统级沙箱；发送给模型的工具结果可能包含文件内容，因此应在准备交给模型处理的目录中启动命令。

工具调用默认最多等待 10 秒。失败、参数错误和超时都会形成错误结果，同时发布 `tool.call_failed` 事件。

## 6. EventBus 和 JSONL 有什么用

[EventBus](../rooot-agent/src/main/java/com/rooot/agent/event/EventBus.java) 类似广播：Agent 发布“发生了什么”，终端和事件文件分别订阅，互不需要知道对方存在。

- `run.started` / `run.finished`：一次运行的开始和结束。
- `step.started` / `step.finished`：Agent 每一轮的开始和结束。
- `llm.token` / `llm.usage`：模型文字片段和用量。
- `tool.call_started` / `tool.call_finished` / `tool.call_failed`：工具调用过程。

[EventWriter](../rooot-agent/src/main/java/com/rooot/agent/event/EventWriter.java) 将事件写到当前工作目录的 `runs/<run_id>/events.jsonl`。JSONL 的意思是“一行一个 JSON 对象”，便于逐行读取。每条事件写完就刷新；强制关闭进程或写入失败时，最后的事件仍可能缺失。

事件文件会记录用户目标、模型输出和工具调用信息。项目中的 `runs/` 已被 Git 忽略；如果在其他项目目录运行，那个项目自己的 Git 忽略规则需要由其维护。

## 7. 自己配置与运行

打开 PowerShell，创建用户配置目录并打开配置文件：

```powershell
$roootConfigDir = Join-Path $env:USERPROFILE '.rooot'
New-Item -ItemType Directory -Force -Path $roootConfigDir | Out-Null
notepad (Join-Path $roootConfigDir 'config.properties')
```

如果文件不存在，按记事本提示创建。保留原有内容，添加一行 `llm.api-key=<你的 DeepSeek API Key>`，并把尖括号中的内容替换为自己的密钥。密钥明文保存在个人用户目录中，不需要发送到聊天；真实模型调用可能产生费用。

默认使用 `deepseek-v4-pro`、20 步和 `https://api.deepseek.com/anthropic`。可在相同文件里分别设置 `llm.model`、`agent.max-steps`、`llm.base-url`，或通过 `ROOOT_LLM_MODEL`、`ROOOT_AGENT_MAX_STEPS`、`ROOOT_LLM_BASE_URL` 环境变量覆盖。密钥按照已选择的方式从用户文件读取。

在项目根目录构建后运行：

```powershell
mvn verify
.\rooot.cmd run --goal "请读取 README.md 并用三句话介绍这个项目"
```

其中 `mvn verify` 的自动化测试使用临时目录、假密钥和本机模拟 HTTP 服务，不会调用付费模型；下一行才会访问你配置的真实服务。

## 8. 建议阅读顺序

1. 从 `RoootCli.runAgent` 看入口。
2. 看 `AgentRunner.run` 如何组装依赖和订阅事件。
3. 看 `AgentLoop.run` 如何维护消息历史及停止条件。
4. 看 `ReadFileTool.execute` 和 `ToolInvoker.invoke` 如何完成本地调用。
5. 最后看 `SpringAiLanguageModel.chat` 如何把流式片段变成完整回复。
