# S7：Skills、子 Agent 和 MCP

S7 在原有 Agent 循环上增加三种能力：用户用斜杠命令选择 Skill，主 Agent 把任务交给子 Agent，MCP 客户端发现外部服务提供的工具。模型仍先返回工具调用请求，Rooot 的 `ToolInvoker` 再检查参数和权限并执行工具。

## Skills

输入 `/review src`、`/orchestrate 目标`、`/init` 或 `/summarize`。项目目录 `.rooot/skills/` 优先于用户目录 `~/.rooot/skills/`，最后查找内建 Skill。每个位置支持 `review.md` 或 `review/SKILL.md`。输入命令时，Tab 可以补全唯一匹配的名称。

例如，用户可以在本机自行创建一个 Markdown 文件：

```markdown
---
name: inspect
description: 检查指定文件
allowed_tools:
  - read_file
  - list_dir
---
请检查 $ARGUMENTS 并报告发现。
```

`$ARGUMENTS` 替换为命令后面的内容。白名单在注册工具时生效，Skill 未列出的工具不会发送给模型。未识别的斜杠命令会作为普通消息处理。

## 子 Agent

`spawn_agent` 使用独立的消息列表运行子任务，父 Agent 需要在 `prompt` 中提供任务所需上下文。默认角色有 `planner`、`executor`、`reviewer`；`agent_result` 查询本会话的后台任务。后台任务可跨消息继续运行，会话关闭时会尝试取消，Core 重启后不会恢复正在运行的任务。

角色可通过本机 `.rooot/agents/<名称>.yaml` 或 `~/.rooot/agents/<名称>.yaml` 覆盖。角色文件包含 `description`、`system_prompt` 和 `allowed_tools`，前台子任务默认等待 120 秒，可在用户的 `config.properties` 中设置 `subagent.timeout-seconds`。审查角色按已确认方案允许 `bash`，命令仍经过现有权限规则。

## MCP

Core 通过 Spring AI MCP Client Starter 连接外部服务。可选的个人配置文件为 `~/.rooot/mcp.properties`，具体连接属性使用 Spring AI 的 `spring.ai.mcp.client.stdio.connections` 和 `spring.ai.mcp.client.streamable-http.connections`。未配置外部服务时无需创建该文件。服务工具按 `服务名__工具名` 注册，实际调用通过参数校验和权限审批。

例如，已经有本地 HTTP MCP 服务时，可以自行在该文件填写以下内容，再重启 Core：

```properties
spring.ai.mcp.client.streamable-http.connections.example.url=http://127.0.0.1:3001
spring.ai.mcp.client.streamable-http.connections.example.endpoint=/mcp
```

STDIO 服务则需要在本机配置启动程序和参数，例如 `spring.ai.mcp.client.stdio.connections.local.command` 与 `spring.ai.mcp.client.stdio.connections.local.args[0]`。具体值取决于你安装的服务；Windows 路径可以使用正斜杠。服务配置不存入仓库。

项目目录 `.rooot/` 不纳入 Git，用户目录中的配置也属于本机文件。请自行填写服务地址、启动命令和凭据，避免将真实配置复制到仓库。
