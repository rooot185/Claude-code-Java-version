# Rooot 线路协议（S0）

> 此文件由协议模型和生成器生成，请运行生成命令更新。

## 传输与范围

- TCP 默认监听 `127.0.0.1:7437`，使用 UTF-8。
- 每条 JSON 消息以换行符结束；单条请求最多 1 MiB。
- S0 仅支持单个请求/响应、字符串 ID 和按名称组织的参数；批量请求与通知不在本阶段范围。

## 请求示例

```json
{"jsonrpc":"2.0","id":"u-1","method":"core.ping","params":{"client":"rooot-cli/0.0.1"}}
```

## 成功响应示例

```json
{"jsonrpc":"2.0","id":"u-1","result":{"server_version":"0.0.1","uptime_ms":12,"received_at":"2026-01-01T00:00:00Z"}}
```

## 错误码

| 错误码 | 含义 |
| --- | --- |
| -32700 | JSON 解析失败 |
| -32600 | 请求信封无效或消息超出上限 |
| -32601 | 方法不存在 |
| -32602 | 方法参数无效 |
| -32603 | 处理函数内部错误 |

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
