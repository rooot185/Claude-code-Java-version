# S2 学习笔记：把事件送出 Core 进程

## 1. 这一阶段解决什么问题

S1 的 CLI 自己创建 `AgentRunner`，所以 Agent 产生的事件只能由该 JVM 里的监听器直接接收。S2 把运行位置移动到 Core：CLI 负责发起任务，TUI 负责观察，两个客户端通过各自的 TCP 连接接收 Core 的事件。

```text
CLI ──订阅事件、发起任务──▶ Core ──执行──▶ AgentLoop ──▶ DeepSeek
 │                            │
 └────────接收事件───────────┤──▶ 项目目录/runs/<run_id>/events.jsonl
TUI ──订阅、回放────────────▶│
```

一个事件可以同时被写入文件、推送给 CLI、推送给 TUI。Agent 不需要知道有多少个终端正在观察它。

## 2. 一次任务从哪里开始

1. `RoootCli` 建立 Socket 连接并注册事件监听，再发送 `event.subscribe`。先订阅才能避免任务很快启动时漏掉开始事件。
2. CLI 把目标和发起命令时的绝对工作目录作为 `agent.run` 参数发送给 Core。Core 校验参数和模型配置，生成 `run_id`，把运行交给后台虚拟线程。
3. `AgentService` 使用已有的 `AgentRunner`、`AgentLoop` 和 `read_file` 执行任务。S2 按参考实现限制：同一时刻只运行一个 Agent，其他客户端仍可 `ping` 和订阅。
4. 每个事件先写入 JSONL，再交给 `EventHub`。订阅者根据事件类型和运行范围接收匹配的事件。
5. CLI 收到当前 `run_id` 的 `run.finished` 后，根据成功或失败状态退出。事件可能比 `agent.run` 的响应先到，CLI 会先放入队列，获得 ID 后再处理。

## 3. 一条连接上的两类消息

命令请求与响应使用 JSON-RPC，响应的 `id` 与请求相同。事件则沿用教程自定义的信封：

```json
{"kind":"event","event":{"type":"run.started","run_id":"20261208-120000-abcdef01"}}
```

这条事件不是 JSON-RPC 通知。`SocketClient` 使用独立读取线程，按消息结构将响应交给等待该 ID 的 `CompletableFuture`，将事件交给监听器。连接断开时，尚未完成的请求会收到连接失败，而不是一直等待。

服务端的同一连接只有一个写线程。命令响应和事件先进入同一队列，再逐行写入 Socket，这样多个线程就不会把两个 JSON 对象的字符交错在一起。队列有上限；长时间不读取的客户端会断开，避免拖住整个 Agent。

## 4. 订阅、回放与并发

`event.subscribe` 接受事件类型模式，例如 `run.*`、`tool.*`；`*` 代表任意多个字符，`?` 代表一个字符。`scope` 是 `global` 或 `run:<run_id>`。一个连接可以订阅，多个连接也可以同时订阅。

指定 `replay_from_run` 和原项目的 `workspace` 后，Core 会逐行读取 `runs/<run_id>/events.jsonl`，把符合类型和范围的历史事件推给客户端，然后继续接收实时事件。文件不存在时回放数量为 0。

有一个容易忽略的并发问题：如果先读完历史、再过一会儿注册实时订阅，这个间隙产生的新事件可能既不在已读取的历史中，也没有被实时订阅接住。这里用一把共享锁协调：

- 发布事件时，先在锁内把事件写入文件，再把它加入订阅者的发送队列。
- 回放时，在同一把锁内读取历史并注册实时订阅。

因此，在连接保持正常且事件成功写入文件时，切换期间不会因为这个间隙丢失或重复事件。发送队列不是持久队列；断线后从头回放可能再次显示之前看过的事件。强制关闭或写盘失败也可能影响记录。

## 5. 为什么要传工作目录

假设 Core 从目录 A 启动，而 CLI 从目录 B 发起任务。Rooot 使用 B 作为 `read_file` 的根目录，运行记录也保存在 B。这样保留了 S1 已确定的行为；教程参考实现则使用 Core 的工作目录。

`read_file` 只接受相对路径，并在解析符号链接后检查目标仍位于根目录内。该检查是应用层约束，不是操作系统级沙箱。回放也会检查运行 ID 和记录路径，避免通过路径穿越到项目外。

## 6. 模块与终端

- `rooot-common`：协议模型、JSON 和 CLI/TUI 共用的 `SocketClient`。
- `rooot-agent`：模型调用、Agent 循环、工具和事件文件写入。
- `rooot-core`：任务管理、事件订阅/广播、回放和 TCP 服务。
- `rooot-cli`：命令入口、任务输出和 Core 进程管理。
- `rooot-tui`：独立的事件界面，不需要模型密钥。

TUI 使用 Lanterna 绘制字符界面，使用 JLine JNI 处理 Windows 终端的输入和模式。`rooot-tui.cmd` 在运行时切换到 UTF-8，正常退出后恢复原代码页；界面中使用方向键或 PageUp/PageDown 滚动，按 `q` 退出。虚拟终端测试验证界面状态，实际终端测试验证中文与终端恢复。

## 7. 配置和进程管理

Core 每次运行任务前读取用户目录中的模型配置文件，并应用 Core 自身环境变量的覆盖。环境变量属于进程：已经运行的 Core 不会自动得到后来在另一个终端设置的新值，修改后应重启 Core。CLI 和 TUI 为获取连接地址也会解析同一个属性文件，但不使用模型密钥，也不通过 Socket 发送 API Key。

`rooot core start` 启动后台 Core 并保存进程身份；`status` 通过 `core.ping` 检查；`stop` 比对 PID 和启动时间，只结束由管理命令启动且身份可确认的进程。手动启动的 Core 请在原终端按 `Ctrl+C`。

建议阅读顺序：`RoootCli.runAgent` → `SocketClient` → `AgentService` → `AgentRunner` → `EventHub` → `RoootTui`。协议字段和 JSON Schema 见 [线路协议](../WIRE_PROTOCOL.md)。
