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
| `USERS` | `.local/config/users.json` | 用户配置路径 |
| `ADMIN_PASSWORD` | 自动生成 | 管理页密码，不设就生成一个随机串存到 `admin-password.txt` |
| `ADMIN_PASSWORD_FILE` | `.local/config/admin-password.txt` | 密码文件路径 |

## 访问控制

配置里有 API Key，所以服务端有三层防护：

1. **管理页和后台接口要密码**：HTTP Basic 认证，启动时终端会打印密码（也可以自己用 `ADMIN_PASSWORD` 指定）。
   浏览器打开管理页会弹登录框。
2. **下发接口必须带有效识别码**：`/rikkahub.json` 不带 `user` 或码不存在一律 401，不再返回基础配置。
3. **识别码试错限流**：同一个 IP 一小时内错 20 次就封一小时，6 位码没法被枚举。

用户码泄露了怎么办：在管理页删掉该用户、重新生成一个，旧码立即失效。

## 用法

1. 浏览器打开 `http://127.0.0.1:3726/`，用表单维护 AI 提供商、MCP 服务和默认助手
2. 在「用户」里给每个人生成一个 6 位识别码，填上他专属的 MCP 密钥
3. 点「保存并下发」。保存即发布，服务端会把 `version` 自动加一
4. 把识别码发给对应的人，他在 App 首次启动时填进去，就会拉到自己的配置

App 里的下发地址写死在 `REMOTE_CONFIG_ENDPOINT`，当前是 `https://setup.xins.live/rikkahub.json`，
用内网穿透把本服务暴露到 `setup.xins.live` 上即可，穿透配置要带上 `/rikkahub.json` 这个路径。

## 用户隔离

每个用户一份覆盖配置，存在 `.local/config/users.json`：

```json
{
  "123456": {
    "name": "张三",
    "version": 1,
    "overrides": {
      "mcpServers": {
        "internal-search": {
          "headers": [{ "name": "Authorization", "value": "Bearer 张三的Token" }]
        }
      }
    }
  }
}
```

覆盖按条目粒度生效：只替换 `internal-search` 这个 MCP 服务的请求头，其余还是基础配置。

客户端请求带识别码：`GET /rikkahub.json?user=123456`。
下发给该用户的版本号是 `基础版本 + 用户版本`，两者都单调递增，加起来也单调递增。

客户端只在 `version` 变大时才应用配置，所以改完配置只要保存，客户端下次同步就能拿到。

## 接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `GET` | `/` | 管理页 |
| `GET` | `/rikkahub.json` | 下发用的配置，客户端拉这个 |
| `GET` | `/api/config` | 当前配置（管理页用） |
| `PUT` | `/api/config` | 保存配置，服务端校验并把版本号加一 |
| `GET` | `/api/users` | 用户列表和各自的覆盖配置 |
| `PUT` | `/api/users` | 保存用户列表，用户改了自己的密钥后版本号加一 |
| `POST` | `/api/users/generate` | 生成一个没用过的 6 位识别码 |
| `POST` | `/api/config/bump` | 只把版本号加一（手动改过 JSON 文件时用） |
| `GET` | `/api/status` | 当前版本和条目数 |
| `GET` | `/api/logs` | 最近请求记录 |

## 服务端校验

保存前会按客户端协议校验，出问题直接拒绝并列出原因：

- `schemaVersion` 必须是 1
- `key` 不能为空、同一类目下不能重复
- 提供商类型只能是 `openai` / `google` / `claude`，MCP 类型只能是 `sse` / `streamable_http`
- 助手的 `providerKey` / `modelKey` / `mcpServerKeys` 必须指向真实存在的条目
- 采样参数（温度、Top P 等）不在协议里，保存时会自动剔除

这样一份坏配置不会被下发到所有手机上。

## 注意

配置里含有 API Key 和 MCP 凭据，服务默认监听所有网卡，同网段的人拿到地址就能取走配置。
只在内网用，需要对外暴露时自己在前面套一层反向代理加认证。

## 相关

- 客户端实现：`app/src/main/java/me/rerere/rikkahub/data/remote/config/`
- 协议说明：`docs/remote-config.md`
- 示例配置：`docs/remote-config.example.json`
