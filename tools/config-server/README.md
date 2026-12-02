# 远程配置下发后台

给自维护版 RikkaHub 用的配置下发服务。维护一份 JSON，客户端定期拉取，把公司内部的基线配置
（默认助手、AI 提供商和模型、MCP 服务）合并进本地设置。

## 启动

```bash
node tools/config-server/server.mjs
```

零依赖，只用 Node 内置模块。默认监听 `0.0.0.0:3726`，启动后终端会打印管理页和局域网下发地址：

```text
远程配置后台已启动
  管理页:   http://127.0.0.1:3726/
  下发地址: http://127.0.0.1:3726/rikkahub.json
  局域网:   http://192.168.66.66:3726/rikkahub.json
  配置文件: .../.local/config/rikkahub.json
```

环境变量：

| 变量 | 默认值 | 说明 |
| --- | --- | --- |
| `PORT` | `3726` | 监听端口 |
| `HOST` | `0.0.0.0` | 监听地址，改成 `127.0.0.1` 就只有本机能访问 |
| `CONFIG` | `.local/config/rikkahub.json` | 配置文件路径 |

## 用法

1. 浏览器打开 `http://127.0.0.1:3726/`，用表单维护 AI 提供商、MCP 服务和默认助手
2. 点「保存并下发」。保存即发布，服务端会把 `version` 自动加一
3. 手机上打开 App，进入「设置 → 企业配置下发」，打开开关，填入下发地址
   （电脑的局域网 IP，例如 `http://192.168.66.66:3726/rikkahub.json`），点「立即同步」

客户端只在 `version` 变大时才应用配置，所以改完配置只要保存，客户端下次同步就能拿到。

## 接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `GET` | `/` | 管理页 |
| `GET` | `/rikkahub.json` | 下发用的配置，客户端拉这个 |
| `GET` | `/api/config` | 当前配置（管理页用） |
| `PUT` | `/api/config` | 保存配置，服务端校验并把版本号加一 |
| `POST` | `/api/config/bump` | 只把版本号加一（手动改过 JSON 文件时用） |
| `GET` | `/api/status` | 当前版本和条目数 |
| `GET` | `/api/logs` | 最近请求记录 |

## 服务端校验

保存前会按客户端协议校验，出问题直接拒绝并列出原因：

- `schemaVersion` 必须是 1
- `key` 不能为空、同一类目下不能重复
- 提供商类型只能是 `openai` / `google` / `claude`，MCP 类型只能是 `sse` / `streamable_http`
- 助手的 `providerKey` / `modelKey` / `mcpServerKeys` 必须指向真实存在的条目

这样一份坏配置不会被下发到所有手机上。

## 注意

配置里含有 API Key 和 MCP 凭据，服务默认监听所有网卡，同网段的人拿到地址就能取走配置。
只在内网用，需要对外暴露时自己在前面套一层反向代理加认证。

## 相关

- 客户端实现：`app/src/main/java/me/rerere/rikkahub/data/remote/config/`
- 协议说明：`docs/remote-config.md`
- 示例配置：`docs/remote-config.example.json`
