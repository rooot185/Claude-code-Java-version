# RoootClaude

RoootClaude 是一个用于学习编码 Agent 核心设计的 Java 项目。当前是 **S6：上下文管理与压缩**。

S0 建立 CLI 和 Core 的通信；S1 实现 Agent 循环、模型调用、文件读取和事件记录；S2 增加进程间事件与回放；S3 增加追踪、任务规划和执行工具；S4 增加多轮会话和笔记；S5 增加工具校验与审批；S6 增加分层记忆、上下文水位和压缩。

## 从一次 ping 看架构

```text
rooot-cli（普通 Java 进程）
    │  按配置连接本机 TCP；发送一行 JSON-RPC 请求
    ▼
rooot-core（Spring Boot 进程）
    │  读取一行 → 校验请求 → 分发 core.ping → 写回一行响应
    ▼
rooot-cli 解析响应并展示 pong、服务版本、运行时长和往返耗时
```

| 模块 | 职责 | 关键位置 |
| --- | --- | --- |
| `rooot-common` | 共用的配置、协议模型、JSON 编解码和 Socket 客户端 | `ConfigLoader`、`JsonCodec`、`SocketClient` |
| `rooot-agent` | Agent 循环、DeepSeek 接入、工具和事件 | `AgentRunner`、`AgentLoop`、`ReadFileTool` |
| `rooot-core` | 后台进程，负责运行 Agent、处理请求、广播与回放事件 | `AgentService`、`SocketServer`、`EventHub` |
| `rooot-cli` | 用户输入命令的独立客户端 | `RoootCli` |
| `rooot-tui` | 多轮输入和事件展示的独立终端界面 | `RoootTui`、`TuiState` |

Core 的一个普通线程负责等待新连接，客户端连接由 Java 21 的虚拟线程处理。普通线程保证后台进程可以持续运行；虚拟线程让每个连接可以按顺序读写，同时不阻塞其他连接。

CLI 的可执行 JAR 复用了 Spring Boot 的 Maven 打包插件来携带依赖，但它运行的是普通 Java `main` 方法，不会启动 Spring 容器。

## 环境要求

- JDK 21。
- Maven 3.9.9，或其他与 Spring Boot 4.1.3 兼容的 Maven 版本。
- Windows 可直接使用下面的 `.cmd` 启动脚本；其他系统可以运行对应的 `java -jar` 命令。
- Windows 执行 `bash` 工具需要 Git for Windows 自带的 Git Bash，并让 Git 在 `PATH` 中可发现。
- `ping` 和 `--version` 不需要模型密钥；运行 Agent 需要 DeepSeek API Key 及可用额度。

## 构建和运行

在项目根目录执行：

```powershell
mvn verify
```

第一次运行时 Maven 会下载依赖。`verify` 会编译五个模块、运行单元测试和真实进程通信测试，并检查生成的协议文档是否同步。自动化测试使用模拟模型，不调用付费 API。

Windows 上如果已有 Core 正在使用旧的 JAR，重新打包或执行 `clean` 可能因为文件被占用而失败；可以先在启动 Core 的终端按 `Ctrl+C`，构建后再按需启动。

CLI 输出使用 UTF-8。若老式 CMD 中的中文显示乱码，可先执行 `chcp 65001`，再运行 CLI。

在项目根目录启动后台进程并查看状态：

```powershell
.\rooot.cmd core start
.\rooot.cmd core status
```

然后执行：

```powershell
.\rooot.cmd ping
.\rooot.cmd --version
```

成功时，`ping` 的输出类似：

```text
pong server=0.0.1 uptime=1234ms latency=10ms
```

配置模型密钥后，可以在另一个终端打开事件界面：

```powershell
.\rooot-tui.cmd
```

这会创建自己的会话。按 `i` 输入问题并按 Enter 发送；按 `Esc` 返回浏览模式。输入模式下 `Ctrl+O` 换行、`Ctrl+Q` 退出。也可以用普通命令行进行多轮对话：

```powershell
.\rooot.cmd chat
```

输入 `/exit` 或 `/quit` 结束 chat。要观察其他客户端的事件，可以在另一个终端执行 `.\rooot-tui.cmd --observe`。然后发起一次 Agent 任务；`run` 需要 Core 已启动：

```powershell
.\rooot.cmd run --goal "请读取 README.md 并用三句话介绍这个项目"
```

终端显示模型文本和工具调用，运行记录写入当前工作目录下的 `runs/<run_id>/events.jsonl`。文件读取只接受相对于当前工作目录的路径；读取到的内容会发送给 DeepSeek。改变当前目录后，可以通过启动脚本的绝对路径运行其他项目，例如 `& 'E:\path\to\RoootClaude\rooot.cmd' run --goal "..."`。

TUI 浏览模式可使用方向键或 PageUp/PageDown 滚动，按 Tab 或 Shift+Tab 选择工具，按 Enter 展开或折叠详情，按 `q` 退出；支持鼠标的终端也可以点击工具行。CLI 输出的 `[run]` 后面是运行 ID；要回放其他项目中的记录，可执行：

```powershell
.\rooot-tui.cmd --replay '<run_id>' --workspace 'E:\path\to\your-project'
```

不指定 `--workspace` 时，回放从启动 TUI 的当前目录查找。断线后从头回放可能再次显示之前看过的事件。`.cmd` 会在正常退出时恢复原控制台代码页；也可以在 UTF-8 的交互终端直接使用 JAR。

每个会话的 `meta.json`、`thread.jsonl` 和 `notes.md` 位于 `~/.rooot/sessions/<session_id>/`，运行事件仍在工作目录的 `runs/` 下。这些文件可能包含对话和工具结果。S6 读取历史给模型时会截短过长的工具结果副本；自动压缩只改变当前运行的内存历史。在 chat 或 TUI 输入 `/compact` 可主动压缩并备份原历史。Core 重启后文件仍在，但暂不能继续旧会话。详见 [S6 学习笔记](docs/s6-guide.md)。

复杂目标可以由模型自行拆成任务，任务文件存放在发起运行的目录下 `runs/<run_id>/.tasks/`。`write_file` 会创建或覆盖文件；`bash` 使用当前用户权限运行命令，并不是沙箱，命令可以访问工作目录以外的文件。

Core 默认把跨层追踪写入 `~/.rooot/traces/daemon.jsonl`。查看时无需启动 Core 或提供模型密钥：

```powershell
.\rooot.cmd trace
.\rooot.cmd trace '<run_id>' --layer llm
.\rooot.cmd trace --direction 'CORE→LLM' --raw
.\rooot.cmd trace --follow
```

默认记录完整的模型层消息和回复，内容可能包含你的目标、工具参数或文件内容；这不是底层 HTTP 报文。普通退出时最多等待 10 秒让 trace 队列写完，超时会提示可能丢失记录；强制结束也可能丢失排队中的记录。当前 trace 文件不自动轮转。

由 `core start` 启动的后台进程可用下面的命令停止：

```powershell
.\rooot.cmd core stop
```

也可手动运行 Core，在启动它的终端按 `Ctrl+C` 停止：

```powershell
java -jar rooot-core/target/rooot-core-0.0.1.jar
java -jar rooot-cli/target/rooot-cli-0.0.1.jar ping
java -jar rooot-tui/target/rooot-tui-0.0.1.jar
```

## 配置

CLI 与 Core 的非密钥配置使用相同规则，优先级从低到高为：**内建默认值 → 用户目录中的属性文件 → 系统环境变量**。没有配置文件时仍可运行 Core、`ping` 和 `--version`；`run` 需要用户配置模型密钥。

默认地址为 `127.0.0.1:7437`。如需配置，请由你自己在用户目录下创建或编辑 `.rooot/config.properties`。已有配置可保留，再按需添加：

```properties
host=127.0.0.1
port=7437
log.level=INFO
log.file=~/.rooot/logs/core.log
log.format=text
# 以下值由你自己在本机填写，不要把真实密钥放进项目文件。
llm.api-key=<你的 DeepSeek API Key>
llm.model=deepseek-v4-pro
agent.max-steps=20
```

Windows PowerShell 中可以先执行以下命令打开配置文件；若文件不存在，按记事本提示创建：

```powershell
$roootConfigDir = Join-Path $env:USERPROFILE '.rooot'
New-Item -ItemType Directory -Force -Path $roootConfigDir | Out-Null
notepad (Join-Path $roootConfigDir 'config.properties')
```

API Key 请在本机填入 `llm.api-key`，不要发送到聊天中。该文件以明文保存在你的用户目录；本地配置文件与运行记录已列入 Git 忽略规则。项目没有受 Git 跟踪的配置示例文件，以上片段仅用于说明写法。

也可以设置环境变量 `ROOOT_HOST`、`ROOOT_PORT`、`ROOOT_LOG_LEVEL`、`ROOOT_LOG_FILE` 和 `ROOOT_LOG_FORMAT`。如果在两个独立终端里分别启动 Core 和 CLI，需要确保它们读到相同的地址和端口。环境变量优先于属性文件；端口必须是 1 到 65535 之间的整数。

Core 默认以 `INFO` 级别、文本格式同时输出到控制台和 `~/.rooot/logs/core.log`。文件达到 10 MiB 时按 Spring Boot 的 Logback 策略滚动归档，历史保留周期为 5。`log.level` 支持 `TRACE`、`DEBUG`、`INFO`、`WARN`、`ERROR`、`OFF`；`log.format` 支持 `text` 和 `json`，后者使用 Spring Boot 内置的 Logstash JSON 格式。

`log.file` 可以是绝对路径、相对当前工作目录的路径，或者以 `~/` 开头的用户目录路径。Windows 属性文件中建议使用 `/`，例如 `C:/logs/rooot-core.log`；文件路径不能为空。配置示例不包含密钥。

模型相关的非密钥配置也可用 `ROOOT_LLM_MODEL`、`ROOOT_LLM_BASE_URL`、`ROOOT_AGENT_MAX_STEPS` 覆盖；默认接口地址为 `https://api.deepseek.com/anthropic`。模型配置由 Core 进程在每次任务开始前读取。CLI 和 TUI 为获取连接地址也会解析同一个属性文件，但不使用模型密钥，也不通过 Socket 发送密钥。Core 启动后不会自动获得其他终端中新设置的环境变量；修改此类变量后需重启 Core。

S6 默认按模型服务返回的窗口计算水位，达到 90% 且本轮需要继续调用模型时尝试自动压缩。一般无需新增配置。可选属性 `context.window-tokens` 手动覆盖窗口，`context.auto-compact-percent` 设置 0 到 100（0 表示关闭自动压缩），`llm.models-url` 指定与模型服务同源的模型列表地址；对应环境变量分别为 `ROOOT_CONTEXT_WINDOW_TOKENS`、`ROOOT_CONTEXT_AUTO_COMPACT_PERCENT`、`ROOOT_LLM_MODELS_URL`。无法查到窗口时程序会显示已知值或回退估算的来源。

trace 的可选属性为 `trace.enabled`、`trace.file`、`trace.include-llm-payload`，对应环境变量 `ROOOT_TRACE_ENABLED`、`ROOOT_TRACE_FILE`、`ROOOT_TRACE_INCLUDE_LLM_PAYLOAD`。布尔值使用 `true` 或 `false`；默认启用、默认记录完整模型内容。设置环境变量时需在启动 Core 的终端中设置，查看自定义 trace 文件的 CLI 终端也需读取同一文件路径。无需新增配置即可使用默认行为。

## 协议和文档

[WIRE_PROTOCOL.md](WIRE_PROTOCOL.md) 记录当前支持的协议范围、请求与响应示例、事件信封、错误码和由模型生成的 JSON Schema。当前仍只实现项目需要的 JSON-RPC 子集。

修改协议模型后，在 Windows 的项目根目录运行：

```powershell
.\scripts\generate-protocol.cmd
mvn verify
```

前一条命令显式更新文档，后一条命令检查它是否与当前模型一致。Schema 描述数据结构；Core 仍会在运行时验证请求。

## 常见问题

- `core not running`：先在另一个终端启动 Core，并检查两端配置的地址、端口是否一致。
- 端口被占用：结束占用该端口的进程，或为 Core 和 CLI 配置同一个其他端口。
- `port 必须是 1 到 65535 之间的整数`：检查属性文件中的 `port` 和环境变量 `ROOOT_PORT`。
- 协议文档检查失败：运行 `scripts/generate-protocol.cmd` 后重新执行 `mvn verify`。

学习计划和每阶段的验收记录保存在 [`docs/coach/`](docs/coach/plan.md)。

想按请求的实际运行顺序阅读代码，可以从 [S0 学习笔记](docs/s0-guide.md)开始。

S1 的执行流程、工具边界和测试方式见 [S1 学习笔记](docs/s1-guide.md)。

S2 的进程通信、事件订阅和回放方式见 [S2 学习笔记](docs/s2-guide.md)。

S3 的任务工具、trace 和终端交互见 [S3 学习笔记](docs/s3-guide.md)。

S4 的会话与笔记见 [S4 学习笔记](docs/s4-guide.md)，S5 的工具参数和权限审批见 [S5 学习笔记](docs/s5-guide.md)。

S6 的上下文水位、历史截断、自动与手动压缩见 [S6 学习笔记](docs/s6-guide.md)。
