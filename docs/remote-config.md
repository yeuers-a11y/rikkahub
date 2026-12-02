# 远程配置下发

公司内部的基线配置（默认助手、AI 提供商和模型、MCP 服务）由后台统一维护，用户装好 App 就能直接用，
不用一台一台去手机上配。

## 工作方式

```
后台一份 JSON  ──HTTP GET──▶  App 拉取 ──合并──▶  本地设置
```

- 后台只需要提供一个可访问的 URL，内容是一份 JSON 文件。放在 Nginx、公司对象存储、GitHub Pages、
  Firebase Hosting 都行，也可以自己写个小服务动态生成。
- App 在**启动时**和**每次回到前台时**检查，距上次同步超过 6 小时就拉一次；也可以在
  「设置 → 企业配置下发」里手动点「立即同步」。
- 同步失败不影响使用，App 只是保持原有配置。

## 配置地址

在 App 的「设置 → 企业配置下发」里填写完整地址，例如：

```
https://config.example.com/rikkahub.json
```

## 协议

顶层字段：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `schemaVersion` | 数字 | 协议版本，当前为 `1` |
| `version` | 数字 | 配置版本号，**每次改配置都要调大**。客户端只在版本变大时才应用，避免旧配置覆盖新配置 |
| `providers` | 数组 | AI 提供商和模型 |
| `mcpServers` | 数组 | MCP 服务 |
| `assistants` | 数组 | 助手 |

完整的示例见 [`remote-config.example.json`](remote-config.example.json)。

### key 与 locked

每一条配置都有一个 `key`，是业务可读的唯一标识（如 `company-gateway`）。App 用它生成稳定的内部 ID，
所以：

- 同一个 key 反复下发不会产生重复条目
- `assistants` 里可以通过 key 引用对应的提供商的模型和 MCP 服务

`locked` 决定这条配置和用户本地已有内容冲突时怎么处理：

| locked | 行为 |
| --- | --- |
| `false`（默认） | 本地没有就补上；本地有（用户自己改过的）就保留用户的 |
| `true` | 每次同步都用后台的值覆盖本地，并标记为「由后台管理」 |

公司统一的东西（网关地址、MCP 服务、Token）用 `locked: true`，别让用户改坏；
给用户自由度的（某个助手的人设、参数）用 `locked: false`。

### providers

```json
{
  "key": "company-gateway",
  "locked": true,
  "type": "openai",
  "name": "公司统一网关",
  "enabled": true,
  "baseUrl": "https://ai-gateway.example.com/v1",
  "apiKey": "sk-xxxx",
  "customHeaders": [{ "name": "X-Company", "value": "internal" }],
  "models": [
    {
      "key": "glm-4.6",
      "modelId": "glm-4.6",
      "displayName": "GLM 4.6",
      "contextLength": 200000,
      "abilities": ["tool", "reasoning"]
    }
  ]
}
```

- `type`：`openai` / `google` / `claude`。绑定账号登录的提供商（ChatGPT、Grok）没法靠下发配置获得凭据，不支持
- `models[].key` 在同一个提供商内唯一，助手用它引用模型
- `models[].abilities`：`tool` / `reasoning`
- `apiKey` 会明文发到设备上，配置地址必须走 HTTPS

### mcpServers

```json
{
  "key": "internal-search",
  "locked": true,
  "type": "streamable_http",
  "name": "内部知识库",
  "enabled": true,
  "url": "https://mcp.example.com/mcp",
  "headers": [{ "name": "Authorization", "value": "Bearer xxxx" }]
}
```

- `type`：`streamable_http` / `sse`
- 需要 OAuth 授权的 MCP 服务没法靠下发配置完成授权，只能下发不需要授权的

### assistants

```json
{
  "key": "company-default",
  "locked": false,
  "name": "公司助手",
  "systemPrompt": "你是公司内部的智能助手",
  "temperature": 0.3,
  "reasoningLevel": "high",
  "enableWebSearch": false,
  "providerKey": "company-gateway",
  "modelKey": "glm-4.6",
  "mcpServerKeys": ["internal-search"]
}
```

- `providerKey` + `modelKey` 指定用哪个提供商的哪个模型；填了但配置里不存在时，助手退回全局默认模型
- `mcpServerKeys` 列出这个助手能用的 MCP 服务；不填时默认启用全部下发的 MCP 服务
- `reasoningLevel`：`auto` / `off` / `low` / `medium` / `high` / `xhigh` / `max`

## 改配置的流程

1. 改后台那份 JSON
2. 把 `version` 调大（这是关键，不调大客户端不会应用）
3. 不用通知任何人，App 下次同步就会生效

## 安全提醒

- 配置里通常带 `apiKey` 和 MCP 的 Token，**配置地址必须走 HTTPS**，
  放在内网也要确认代理不会明文转发
- Token 泄漏了就在后台换一份并调大 `version`，下次同步所有设备都会换掉
