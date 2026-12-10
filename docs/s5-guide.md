# S5：为工具调用增加审批

本阶段让工具调用经过「参数校验 → 权限判断 → 执行 → 错误分类」。Core 负责保存和执行规则；CLI 和 TUI 展示请求、收集用户决定。S5 使用单独 worktree，不影响之前阶段的代码。

## 从代码入口开始读

1. `rooot-agent/.../tool/ToolInvoker.java`：把模型传来的 JSON 参数解析成对象，使用工具自身的 JSON Schema 校验，然后请求授权；授权成功才执行工具。
2. `rooot-agent/.../tool/PermissionManager.java`：根据默认规则、长期决定以及 Bash 命令特征做判断。需要询问时创建 `CompletableFuture`，先记录请求、再发布事件，然后只让当前工具线程等待。
3. `rooot-core/.../agent/AgentService.java`：管理会话并把每一轮的审批关联到发起该轮的 Socket 连接；回复必须带上当前请求 ID。
4. `rooot-cli/.../RoootCli.java` 和 `rooot-tui/.../RoootTui.java`：接收审批事件并把决定发送回 Core。Socket 读线程不等待键盘输入，因此长任务运行中仍能传递审批事件。

`Future` 可以理解为一个尚未有结果的盒子。工具线程等待盒子填入结果时，其他线程仍然能收发消息；用户回答后，Core 根据请求 ID 找到正确的盒子并填入决定。

## 使用审批

在 `rooot run`、`rooot chat` 或 TUI 中遇到审批时：`y` 允许一次，`n` 拒绝一次，`a` 始终允许，`d` 始终拒绝。TUI 还支持方向键选择后按回车。长期决定按工具名保存在用户目录 `.rooot/policy.properties`，会影响此后其他工作目录和重启后的运行；审慎选择，必要时可关闭 Core 后编辑或删除该工具对应的策略项。

默认 `read_file`、`list_dir`、`note_save` 允许；`write_file`、`bash` 及任务工具询问。Bash 中部分可能指向工作目录外的特征即使已有长期决定也会再次询问。这只是基于字符串的启发式检查，不能阻止所有越界访问，不是操作系统沙箱。超大的审批参数无法完整放入事件时会被拒绝，避免基于被截断的信息授权。

默认等待审批 60 秒。可选的本机配置项是 `permission.timeout-seconds`，或用环境变量 `ROOOT_PERMISSION_TIMEOUT_SECONDS` 覆盖；必须为正整数。无需为了默认值新增配置。用户配置文件和策略文件都放在用户目录，不提交到 Git。

## 理解错误与重试

`schema_error` 表示参数不合法，`permission_denied` 表示本次未获批准，`timeout` 表示工具执行超时；它们不会自动重试。工具返回 `runtime_error` 或 `rate_limited` 时，最多额外执行两次，间隔分别为 2 秒和 4 秒。由于这也适用于 Bash 和写文件，第一次执行即使报错也可能已经产生副作用，后续重试可能重复这些副作用。

## 与 Python 实现的对应关系

Python 教程使用 Pydantic 检查参数、`asyncio.Future` 等待审批、TOML 保存长期决定；Java 版分别采用 JSON Schema Validator、`CompletableFuture` 和 JDK Properties。TUI 使用已有 Lanterna/JLine，而不是 Python Textual。保留的核心思想是工具执行前的可观察决策，而不是逐行翻译 Python。
