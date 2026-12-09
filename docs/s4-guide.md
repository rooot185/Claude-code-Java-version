# S4 学习笔记：会话和记忆

S3 的一次 run 从一个目标开始，结束后消息列表就随 Java 方法返回而消失。S4 在 run 外面增加一层 **Session（会话）**：一次对话有一个会话，每次发送消息会创建一个新的 run。同一会话中的后续 run 可以读到之前保存的消息。

## 1. 从一条消息开始

```text
CLI / TUI                           Core
创建会话 session.create ──────────→ 创建 session_id 和本地目录
订阅 session:<session_id> ─────────→ 只接收这个会话的事件
发送消息 session.send_message ────→ 检查会话状态并占用该会话
                                    读取之前的 thread 和 notes
                                    保存用户消息，启动新的 run
实时显示事件 ←───────────────────── 模型输出、工具调用和结果
等待本轮结束 ←───────────────────── 保存消息，变为 waiting_for_input
关闭会话 session.close ───────────→ 标记 closed，保留文件
```

`session.send_message` 的响应要等本轮结束才能收到，响应里有 `run_id`；这不影响过程中的事件推送。客户端的 `SocketClient` 有专门的读线程，用请求 ID 把响应交还给等待它的调用，并把事件交给显示代码。这个请求使用 `callUntilComplete`，一般请求仍使用 15 秒超时；断线和线程中断都会结束等待。

同一个 TCP 连接收到长请求时，Core 把它交给虚拟线程执行，读循环仍可接收其他请求。响应和事件最终经过连接自己的写队列，因此不会把两条 JSON 写到同一行。

## 2. 会话、run 和事件

- **session_id**：标识一次多轮对话，多个 run 共享它的历史和笔记。
- **run_id**：标识用户发出的一轮任务。每轮有单独的任务文件与 `runs/<run_id>/events.jsonl`。
- **事件**：用于展示或回放过程，例如 `llm.token`、`tool.call_started`。事件包含所属 `session_id` 和 `run_id`；纯会话事件没有对应 run 时，`run_id` 可以为空。

`rooot run` 仍然是一次性任务，调用后立即得到 run ID；它在内部创建一次性会话，运行结束后自动关闭。`rooot chat` 和默认 TUI 则创建多轮会话。TUI 的 `--observe` 查看全部会话，`--replay` 仍可读取过去某个 run 的事件文件。

每个会话使用自己的状态锁。两个不同会话可以同时运行；同一会话运行期间再发送消息，会得到 `-32012`，而不是同时修改一份历史。不同会话在同一工作目录运行时，文件工具或 Bash 仍可能修改同一个文件，S4 没有为整个工作目录加锁。

## 3. 历史和笔记分别保存什么

会话文件默认位于 `~/.rooot/sessions/<session_id>/`；thread 在首次发送时创建，notes 在首次保存笔记时创建：

| 文件 | 内容和用途 |
| --- | --- |
| `meta.json` | 工作目录、会话状态、标题和 run ID 列表 |
| `thread.jsonl` | 用户消息、助手消息、工具调用及对应结果；一行一个 JSON |
| `notes.md` | 模型通过 `note_save` 主动保存、希望后续继续使用的笔记 |

`SessionStore` 用 Jackson 将 Spring AI 消息转成自己的 JSON 记录；读取时重新构造 `UserMessage`、`AssistantMessage` 和 `ToolResponseMessage`。特别要保留工具调用 ID、工具名和参数，并让工具结果的 ID 与名称相匹配。它们是模型判断“哪个结果属于哪个工具调用”的依据。

开始新一轮时，`AgentLoop` 先读取并检查历史，然后保存这次用户消息。若历史最后一行不完整，或最后一次工具调用还没有对应结果，存储层会恢复末尾的有效内容；若中间损坏或工具结果不匹配，会明确报错，避免悄悄丢掉后面的消息。

`note_save` 是提供给模型的工具，而不是模型自动具有的记忆。模型可以选择调用它；保存后的笔记在下一轮构造系统提示时加入。`thread` 保存实际对话过程，`notes` 是模型主动记录的要点，两者有不同用途。会话、笔记、事件和 trace 可能含用户输入或文件内容；不要把运行数据加入 Git。

## 4. 怎么使用

在想让 Agent 工作的目录启动客户端（示例中的脚本路径请换成你的项目路径）：

```powershell
& 'E:\path\to\RoootClaude\rooot.cmd' chat
```

输入一行发送，使用 `/exit`、`/quit` 或输入结束退出。默认 TUI：

```powershell
& 'E:\path\to\RoootClaude\rooot-tui.cmd'
```

TUI 初始是浏览模式：`i` 进入输入、`q` 退出，方向键滚动，`Tab` 和 `Shift+Tab` 选择工具，`Enter` 展开或折叠。输入模式中 `Enter` 发送，`Ctrl+O` 插入换行，`Esc` 返回浏览，`Ctrl+Q` 退出；正在执行的一轮会先结束，再正常关闭会话。模型生成时显示原始 Markdown，输出结束后显示基础标题、粗体、列表与代码块。

不设置额外变量时，使用用户目录保存会话。自动测试可以给 Core 进程设置 `ROOOT_SESSIONS_DIR`，把会话放到临时目录；客户端不需要设置它。正常使用不必复制或修改已有模型配置。

## 5. 限制与建议的阅读顺序

S4 不截断历史，长会话可能增加模型费用，也可能超过模型上下文上限。Core 重启后，旧文件保留，但 S4 的会话索引只在内存中，不能继续发送旧会话；可以查看文件，后续阶段再讨论更完整的恢复能力。若历史太大而超过单条 IPC 响应限制，`session.get_history` 返回 `-32013`，文件仍然保留。

建议按下面的顺序阅读：

1. `rooot-core/.../agent/AgentService.java`：会话创建、状态、锁及每轮 run。
2. `rooot-agent/.../session/SessionStore.java`：消息追加、恢复和成对检查。
3. `rooot-agent/.../AgentRunner.java`、`AgentLoop.java`：注入历史、执行工具、追加新消息。
4. `rooot-agent/.../tool/NoteSaveTool.java`：模型怎样保存笔记。
5. `rooot-core/.../events/EventHub.java`、`transport/SocketServer.java` 与 `rooot-common/.../transport/SocketClient.java`：事件过滤和请求/响应并行。
6. `rooot-tui/.../TuiInput.java`、`TuiState.java`、`MarkdownRenderer.java`：按键状态、事件块与终端显示。
