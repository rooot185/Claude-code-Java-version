# Rooot 线路协议（S2）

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

## S2 命令

- `agent.run` 参数为 `goal` 和客户端绝对工作目录 `workspace`，返回 `run_id`；同一时刻只运行一个任务。
- `event.subscribe` 使用 `topics`（支持 `*`、`?`）和 `scope`（`global` 或 `run:<run_id>`）筛选事件。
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
| -32001 | 已有任务正在运行 |
| -32002 | 模型配置无效或缺少密钥 |
| -32003 | 运行记录或 Core 状态错误 |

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
    }
  },
  "required" : [ "run_id" ]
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
      "description" : "global 或 run:<run_id>"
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
