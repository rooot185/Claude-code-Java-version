# S3 学习笔记：追踪与自主规划

S3 建立在 S2 的 Core、CLI、事件订阅和回放之上，主要增加两种能力：观察数据经过了哪里，以及让模型用任务工具管理复杂目标。

## 1. 一次任务的整体流程

```text
用户输入目标
  → CLI 发送 agent.run，Core 生成 run_id
  → AgentRunner 为这次运行创建工具注册表和 TaskManager
  → AgentLoop 将消息与工具说明交给模型
  → 模型可以请求 task_create、read_file 等工具
  → Java 执行工具，把结果作为 tool_result 加进消息历史
  → AgentLoop 再调用模型，直到结束或达到最大步数
```

模型决定是否拆分目标，Java 程序负责提供工具、执行工具并保存结果。系统提示会建议模型对复杂目标进行规划，但同一个目标在不同运行中不一定得到完全相同的工具调用。

建议按这个顺序读代码：

1. `rooot-core/.../agent/AgentService.java`：接收运行命令，组装模型和 `AgentRunner`。
2. `rooot-agent/.../AgentRunner.java`：创建本次运行的事件文件、任务管理器和工具表。
3. `rooot-agent/.../AgentLoop.java`：维护模型消息历史，执行“模型请求工具 → Java 执行 → 工具结果回传”的循环。
4. `rooot-agent/.../tool/TaskTools.java` 与 `task/TaskManager.java`：了解模型如何创建和更新任务。
5. `rooot-agent/.../llm/TracingLanguageModel.java` 与 `rooot-common/.../trace/TraceWriter.java`：理解模型包装器和后台写入队列。
6. `rooot-core/.../rpc/RpcDispatcher.java`、`events/EventHub.java`、`transport/SocketServer.java`：查看 IPC 与事件层的追踪点。
7. `rooot-tui/.../TuiState.java`：看事件如何变成模型文本块和可折叠的工具块。

## 2. 任务是模型的规划工具

一次 run 有自己的 `runs/<run_id>/.tasks/`，每个任务保存成 `task_1.json` 这样的文件。目录位于**发起 run 的工作目录**，不一定是 RoootClaude 源码目录。

四个工具共享同一个 `TaskManager`：

| 工具 | 用途 |
| --- | --- |
| `task_create` | 创建任务，可指定等待的任务 ID |
| `task_get` | 查看一个任务的完整内容 |
| `task_list` | 查看所有任务与状态 |
| `task_update` | 修改状态或依赖 |

任务状态只有 `pending`、`in_progress` 和 `completed`。例如任务 2 的 `blocked_by` 是 `[1]`，表示规划上先完成任务 1；当任务 1 被标记完成时，管理器会从其他任务的 `blocked_by` 中移除 1。

这个依赖关系是给模型参考的信息：它不是一个调度器，不会阻止模型提前调用 `write_file` 或其他工具。每个 JSON 文件先写临时文件再替换目标文件，降低单个文件写到一半损坏的机会；跨多个任务的更新不是数据库事务。

## 3. 文件工具和 Bash 工具

`read_file`、`write_file`、`list_dir` 使用发起 run 时的工作目录作为根目录。它们接受相对路径，拒绝 `..`、绝对路径和指向根目录之外的链接。`write_file` 可以创建父目录，也会覆盖已有文件；`list_dir` 默认两层，最多四层、200 个条目。

`bash` 使用 Git for Windows 提供的 Git Bash，默认超时 60 秒，最长 120 秒，标准输出和错误输出合并，最多保留 64 KiB。命令无需交互输入。

**Bash 不是沙箱。** 工作目录只是命令开始执行的位置；命令仍然能以当前用户的权限访问其他文件、运行程序或访问网络。请在理解这一点后再提供任务目标；S3 尚未实现后续阶段的权限确认。

工具调用的事件中包含参数和输出，TUI 展开时可以查看。为遵守现有 Socket 单行上限，特别大的事件字段会带提示截断；这不改变传给工具的原始参数，也不改变传回模型的原始工具结果。

## 4. events.jsonl 与 daemon.jsonl 的区别

- `runs/<run_id>/events.jsonl`：某一次任务的步骤、模型输出和工具调用事件，适合回放“Agent 做了什么”。
- `~/.rooot/traces/daemon.jsonl`：Core 的跨层时间线，适合查看“数据如何流动”。它跨多次运行保存；刚收到 `agent.run` 时尚未生成 run ID，因此对应记录的 `run_id` 可以为空。

trace 每行是一个 JSON 对象。五种方向分别表示：

| 方向 | 例子 |
| --- | --- |
| `CLIENT→CORE` | 客户端发送命令 |
| `CORE→CLIENT` | Core 写出响应或事件推送 |
| `CORE` | 事件总线发布事件 |
| `CORE→LLM` | Agent 把消息和工具定义交给模型 |
| `LLM→CORE` | 模型返回聚合后的结果、用量和耗时 |

“写出响应”表示服务器已成功把数据写到连接，不等同于客户端业务代码已经处理完成。

## 5. 为什么使用包装器和队列

`TracingLanguageModel` 实现与真实模型相同的 `LanguageModel` 接口。它在调用前记录输入，再调用内部模型，在调用后记录结果；AgentLoop 不必了解文件怎么写。这就是装饰器（也叫包装器）模式。

完整模式记录的是模型层看到的消息、工具定义和聚合回复，并非底层 HTTP 原始报文。系统不主动记录配置中的密钥或认证头；但你的目标、模型回复、工具参数和文件内容本身可能包含敏感信息。即使关闭完整模型内容，IPC 和事件记录仍可能包含这些用户内容。

`TraceWriter` 把每条记录先放进队列，再由后台线程逐行写入。正常关闭时等待队列中的记录写完，最多等待 10 秒；超时会提示可能有记录未写入。如果强制结束进程，尚未写出的记录也可能丢失。当前队列无界，写入长期跟不上时可能占用较多内存；trace 文件也暂不自动轮转。

## 6. 查看和配置 trace

Core 启动后可在项目目录运行：

```powershell
.\rooot.cmd trace
.\rooot.cmd trace '<run_id>' --layer llm
.\rooot.cmd trace --direction 'CORE→LLM' --raw
.\rooot.cmd trace --follow
```

默认展示摘要；`--raw` 输出完整 JSON 行，`--follow` 持续读取新增记录，按 Ctrl+C 结束。查看命令直接读取本地文件，不要求 Core 在线或模型密钥。

默认启用 trace、记录完整模型内容。需要临时更改时，在启动 Core 的 PowerShell 中设置，例如：

```powershell
$env:ROOOT_TRACE_INCLUDE_LLM_PAYLOAD = 'false'
$env:ROOOT_TRACE_FILE = 'C:/temp/rooot-trace.jsonl'
```

这两个变量分别控制模型内容详略和文件位置；`ROOOT_TRACE_ENABLED=false` 可以关闭 trace。要让之后启动的查看命令读取相同文件，也需在它的终端设置相同的文件路径。环境变量属于进程启动时的环境，修改后要重启 Core。等价属性名是 `trace.include-llm-payload`、`trace.file`、`trace.enabled`；仅在需要时由你自行填写到用户配置中，无需将配置放进项目。

## 7. 使用终端界面

`rooot-tui.cmd` 会显示连续的模型输出与工具块。工具默认折叠；按 Tab 或 Shift+Tab 选择工具，按 Enter 展开或折叠；支持鼠标的终端也可点击工具行。方向键或 PageUp/PageDown 滚动，`q` 退出。按选择，`**粗体**` 等 Markdown 标记保留原文。

S2 与 S3 是两个独立 worktree，但默认使用同一用户目录配置和端口。如果要同时运行两个 Core，请给它们及各自的 CLI/TUI 设置不同端口；各自的测试与运行工作目录也应分开。

## 8. 验证时看什么

- 运行 `mvn -B -ntp clean verify`：检查任务管理、工具、trace、终端和原有 S0–S2 功能。
- 在临时工作目录发起复杂目标：检查 `runs/<run_id>/.tasks/`、`events.jsonl`、终端工具块与 trace 的对应关系。
- 查看 `CORE→LLM` 的第二轮请求：找到上一轮工具的 `tool_results`，理解工具结果为什么能影响模型的下一步。

真实模型可能选择不同工具或顺序，因此排查实现时应先看离线模拟模型测试，再看真实模型结果。
