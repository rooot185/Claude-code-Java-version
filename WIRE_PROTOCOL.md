# Rooot 线路协议（S6）

> 此文件由协议模型和生成器生成，请运行生成命令更新。

## 传输与范围

- TCP 默认监听 `127.0.0.1:7437`，使用 UTF-8。
- 每条 JSON 消息以换行符结束；单条请求最多 1 MiB。
- 命令使用 JSON-RPC 请求/响应，支持字符串 ID 和按名称组织的参数；批量请求与 JSON-RPC 通知不在本阶段范围。
- 事件以 `{"kind":"event","event":{...}}` 推送；事件信封不是 JSON-RPC 通知。
- 同一连接可能交错收到响应和事件，客户端应按 ID 分发响应。

## 请求示例

```json
{"jsonrpc":"2.0","id":"u-1","method":"core.ping","params":{"client":"rooot-cli/0.0.1"}}
```

## 成功响应示例

```json
{"jsonrpc":"2.0","id":"u-1","result":{"server_version":"0.0.1","uptime_ms":12,"received_at":"2026-01-01T00:00:00Z"}}
```

## 事件推送示例

```json
{"kind":"event","event":{"type":"run.started","run_id":"20261208-120000-abcdef01"}}
```

## 运行、会话和订阅命令

- `agent.run` 参数为 `goal` 和客户端绝对工作目录 `workspace`，立即返回 `run_id` 和 `session_id`；一次性会话结束后自动关闭。
- `session.create` 接收绝对路径 `workspace` 和可选 `title`，返回 `session_id`、`status`。
- `session.send_message` 接收 `session_id`、`content`，等本轮完成后返回 `run_id`；等待期间仍推送事件。不同会话可并行，同一会话忙时拒绝新消息。
- `session.get_history` 接收 `session_id`，返回 `messages`；历史超过单条响应大小时返回 -32013，完整文件仍在本地。
- `session.compact` 接收 `session_id` 和可选字符串 `focus`；长请求成功后返回 `status=compacted` 与 `backup_file`。同一会话忙时返回 -32012，其他请求和会话可以继续。
- `context.usage` 描述最近一次请求的总输入用量、水位、窗口和来源；用量未知时 `known=false`。`context.compacted` 与 `context.compaction_failed` 描述自动或手动压缩结果。
- `session.close` 接收 `session_id`，返回 `status`；Core 重启后 S4 暂不恢复旧会话。
- `permission.requested` 事件包含 `request_id`、`session_id`、`tool_use_id`、`tool_name`、`params`、`outside_cwd`；`permission.resolved` 包含请求 ID 和最终决定。
- `permission.respond` 接收 `session_id`、`request_id`、`decision`；决定为 `allow_once`、`deny_once`、`always_allow` 或 `always_deny`。只接受发起本轮请求的连接回复，过期或重复答复无效。
- `event.subscribe` 使用 `topics`（支持 `*`、`?`）和 `scope`（`global`、`run:<run_id>` 或 `session:<session_id>`）筛选事件。
- 会话事件包括 `session.created`、`session.message_received`、`session.resumed`、`session.waiting_for_input` 和 `session.closed`；关联事件包含 `session_id`。
- 指定 `replay_from_run` 时还需提供原项目 `workspace`；从文件开头回放后继续实时订阅。
- 历史回放与实时订阅的切换在连接正常、事件已落盘时不会遗漏；断线后从头回放可能重复。

## 错误码

| 错误码 | 含义 |
| --- | --- |
| -32700 | JSON 解析失败 |
| -32600 | 请求信封无效或消息超出上限 |
| -32601 | 方法不存在 |
| -32602 | 方法参数无效 |
| -32603 | 处理函数内部错误 |
| -32002 | 模型配置无效或缺少密钥 |
| -32003 | 运行记录或 Core 状态错误 |
| -32010 | 会话不存在 |
| -32011 | 会话已关闭 |
| -32012 | 同一会话正在处理消息 |
| -32013 | 会话历史超过单条响应上限 |
| -32015 | 审批无效、已结束或不属于当前连接 |
| -32016 | 会话摘要或压缩失败，原历史或备份仍保留 |

## 协议模型及 JSON Schema

Schema 描述数据结构；运行时仍会独立验证输入。

### JsonRpcRequest

```json
{
  "$schema" : "https://json-schema.org/draft/2020-12/schema",
  "type" : "object",
  "properties" : {
    "id" : {
      "type" : "string"
    },
    "jsonrpc" : {
      "type" : "string"
    },
    "method" : {
      "type" : "string"
    },
    "params" : {
      "type" : "object"
    }
  },
  "required" : [ "id", "jsonrpc", "method" ]
}
```

### PingCommand

```json
{
  "$schema" : "https://json-schema.org/draft/2020-12/schema",
  "type" : "object",
  "properties" : {
    "client" : {
      "type" : "string",
      "description" : "发送请求的客户端标识"
    }
  },
  "required" : [ "client" ]
}
```

### PongResult

```json
{
  "$schema" : "https://json-schema.org/draft/2020-12/schema",
  "type" : "object",
  "properties" : {
    "received_at" : {
      "type" : "string"
    },
    "server_version" : {
      "type" : "string"
    },
    "uptime_ms" : {
      "type" : "integer"
    }
  },
  "required" : [ "received_at", "server_version", "uptime_ms" ]
}
```

### CoreStartedEvent

```json
{
  "$schema" : "https://json-schema.org/draft/2020-12/schema",
  "type" : "object",
  "properties" : {
    "listen_addr" : {
      "type" : "string"
    },
    "type" : {
      "type" : "string"
    },
    "version" : {
      "type" : "string"
    }
  },
  "required" : [ "listen_addr", "type", "version" ]
}
```

### AgentRunCommand

```json
{
  "$schema" : "https://json-schema.org/draft/2020-12/schema",
  "type" : "object",
  "properties" : {
    "goal" : {
      "type" : "string",
      "description" : "用户目标"
    },
    "workspace" : {
      "type" : "string",
      "description" : "客户端工作目录"
    }
  },
  "required" : [ "goal", "workspace" ]
}
```

### AgentRunResult

```json
{
  "$schema" : "https://json-schema.org/draft/2020-12/schema",
  "type" : "object",
  "properties" : {
    "run_id" : {
      "type" : "string"
    },
    "session_id" : {
      "type" : "string"
    }
  },
  "required" : [ "run_id", "session_id" ]
}
```

### EventSubscribeCommand

```json
{
  "$schema" : "https://json-schema.org/draft/2020-12/schema",
  "type" : "object",
  "properties" : {
    "replay_from_run" : {
      "type" : "string"
    },
    "scope" : {
      "type" : "string",
      "description" : "global、run:<run_id> 或 session:<session_id>"
    },
    "topics" : {
      "type" : "array",
      "items" : {
        "type" : "string"
      }
    },
    "workspace" : {
      "type" : "string"
    }
  },
  "required" : [ "topics" ]
}
```

### EventSubscribeResult

```json
{
  "$schema" : "https://json-schema.org/draft/2020-12/schema",
  "type" : "object",
  "properties" : {
    "replayed_count" : {
      "type" : "integer"
    },
    "subscription_id" : {
      "type" : "string"
    }
  },
  "required" : [ "replayed_count", "subscription_id" ]
}
```

### EventPushEnvelope

```json
{
  "$schema" : "https://json-schema.org/draft/2020-12/schema",
  "type" : "object",
  "properties" : {
    "event" : { },
    "kind" : {
      "type" : "string"
    }
  },
  "required" : [ "event", "kind" ]
}
```
