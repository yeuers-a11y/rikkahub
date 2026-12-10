# 远程配置下发

公司内部的基线配置（默认助手、AI 提供商和模型、MCP 服务）由后台统一维护，用户装好 App 就能直接用，
不用一台一台去手机上配。

> 本文讲的是**协议**：字段什么意思、客户端怎么合并。
> 怎么把这套服务部署起来看 [deployment.md](deployment.md)，
> 服务端接口清单看 [../tools/config-server/README.md](../tools/config-server/README.md)。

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

地址写死在应用里（`RemoteConfigSchema.kt` 的 `REMOTE_CONFIG_ENDPOINT`），用户不用自己填，
也就没有填错地址的可能。当前是：

```
https://setup.xins.live/rikkahub.json
```

换地址改这个常量就行。

## 用户识别码

不同的人要用不同的 MCP 密钥（每个人的 Token 不一样），所以后台按用户下发。

- App 第一次打开会引导用户填一个 6 位数字的用户识别码，向管理员领取
- 请求带上这个码：`https://setup.xins.live/rikkahub.json?user=123456`
- **不带识别码或码不存在一律 401**，不会返回任何配置——配置里有 API Key，不能谁扫到地址都能拿走
  （限流预算用完时是 429）
- 同一个 IP 一小时内错 20 次会被封一小时；还有一层全局失败预算（每小时 1000 次，不分来源）。
  两层都只统计**无效尝试**：拿着有效码的正常用户完全不受计数影响，
  不会被别人刷爆限流连累，也不会因为自己偶尔输错一次就被挡住
- 6 位码的取值空间是 900000（首位不能是 0），按全局预算算枚举完至少要 900 小时（37 天）
- 来源地址取 `X-Forwarded-For` 的**最右侧**（代理写入的那一跳），客户端伪造左侧无效；
  代理要自己追加或覆盖这个头
- **识别码有有效期**：每次成功同步时，如果剩余有效期不足 30 天就自动顺延一次
  （码值不变，用户无感知），但从签发算起最多续到硬上限（默认 365 天），
  到点需要管理员在后台点「续期」
- **过期的识别码返回 403**（不是 401）：码是对的、只是到期了，客户端提示「请联系管理员续期」
- 有效期会随响应下发给客户端，App 的「配置下发」页显示这个码还剩几天、什么时候到期
- **有效期到期不会撤销已经下发到手机的凭据**：那是一份已经拷到本地的 API Key。
  泄漏之后要在后台删掉该用户、重新签发，等过期没有用
- 后台按码返回该用户专属的配置：基础配置 + 这个用户的覆盖（见下）
- 换了识别码，客户端会把已应用的版本号清零，重新应用新用户的配置

后台侧（`tools/config-server/`）管理识别码和每个用户的专属密钥。

## 协议

顶层字段：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `schemaVersion` | 数字 | 协议版本，当前为 `1` |
| `version` | 数字 | 配置版本号，**每次改配置都要调大**。客户端只在版本变大时才应用，避免旧配置覆盖新配置 |
| `providers` | 数组 | AI 提供商和模型 |
| `mcpServers` | 数组 | MCP 服务 |
| `assistants` | 数组 | 助手 |
| `workspaces` | 数组 | SSH 工作区（远程工作区） |
| `skills` | 数组 | 下发的技能清单（内容包按 `downloadPath` 增量下载） |
| `defaults` | 对象，可选 | 客户端的几个默认模型槽位（`chatModel` / `fastModel` / `translateModel` / `ocrModel`），不填就保留用户原来的选择 |
| `toolHarness` | 对象，可选 | 工具调度策略：`onDemandTools`（按需加载工具）、`onDemandThreshold`（工具数超过多少才按需加载，默认 8）、`codeMode`（工作区代码模式）、`contextIndex` / `contextIndexThreshold`（大工具输出进索引）、`mcpToolIdleTimeoutSeconds` / `mcpToolMaxTimeoutSeconds`（MCP 工具调用超时）。老后台不返回时客户端保留现有配置 |
| `codeExpiresAt` | 字符串，可选 | 这个识别码的到期时间（ISO-8601）。只在按用户下发的响应里出现，老后台不返回 |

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
      "key": "glm-4-6",
      "modelId": "glm-4.6",
      "displayName": "GLM 4.6",
      "abilities": ["tool", "reasoning"],
      "builtInSearch": true
    }
  ]
}
```

- `type`：`openai` / `google` / `claude`。绑定账号登录的提供商（ChatGPT、Grok）没法靠下发配置获得凭据，不支持
- `models[].key` 在同一个提供商内唯一，助手用它引用模型
- `models[].abilities`：`tool` / `reasoning`
- `models[].builtInSearch`：模型内置搜索，默认开启；开启后聊天页的联网搜索默认落在「模型搜索」这一档
- 上下文长度和输入模态不用配：下发的模型统一按 **200k 上下文、支持图片输入** 处理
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
  "headers": [{ "name": "Authorization", "value": "Bearer xxxx" }],
  "enabledTools": ["search_docs", "read_doc"]
}
```

- `type`：`streamable_http` / `sse`
- `enabledTools`（可选）：工具白名单。省略或为 `null` 时启用该 MCP 的全部工具；设为数组时仅启用列表内的工具（含空数组表示全部禁用），上游未来新增的工具也会默认保持禁用
- 需要 OAuth 授权的 MCP 服务没法靠下发配置完成授权，只能下发不需要授权的

### assistants

```json
{
  "key": "company-default",
  "locked": false,
  "name": "公司助手",
  "systemPrompt": "你是公司内部的智能助手",
  "enableWebSearch": true,
  "providerKey": "company-gateway",
  "modelKey": "glm-4-6",
  "mcpServerKeys": ["internal-search"]
}
```

- `enableWebSearch`：助手的网络搜索，默认开启
- `providerKey` + `modelKey` 指定用哪个提供商的哪个模型；填了但配置里不存在时，助手退回全局默认模型
- `mcpServerKeys` 列出这个助手能用的 MCP 服务；不填时默认启用全部下发的 MCP 服务
- `workspaceKey` 指定这个助手用哪个下发的 SSH 工作区；不填时默认用第一个启用的下发工作区
- **温度、Top P、最大 token、推理等级、上下文消息条数不在协议里**：这些是个人偏好，下发会冲掉用户自己调过的值，
  统一用应用里的默认值

### workspaces

下发给客户端的 SSH 工作区。客户端拿到后可以直接连上远程机器开终端，不用自己填主机和账号。

```json
{
  "key": "dev-box",
  "locked": true,
  "enabled": true,
  "name": "研发机器",
  "type": "ssh",
  "host": "10.0.0.5",
  "port": 22,
  "username": "deploy",
  "authType": "password",
  "password": "ssh-password",
  "privateKey": "",
  "passphrase": "",
  "hostKey": { "type": "ssh-ed25519", "key": "AAAAC3NzaC1lZDI1NTE5AAAAI..." },
  "jumpHost": {
    "host": "bastion.example.com",
    "port": 22,
    "username": "jump",
    "authType": "private_key",
    "privateKey": "-----BEGIN OPENSSH PRIVATE KEY-----\n..."
  },
  "remoteRoot": "/srv/rikkahub",
  "remoteDirNaming": "code",
  "remoteSkillsDir": "/srv/rikkahub-skills"
}
```

- `remoteDir` 不用手填：服务端按 `remoteRoot` + `remoteDirNaming` 算好放在下发结果里，
  客户端只消费算好的值
- `remoteSkillsDir`（可选）：同机共享的**只读**技能目录（绝对路径），
  让 SSH 工作区能直接读取并执行技能脚本，不用每个用户各存一份
- `type`：目前只有 `ssh`
- `authType`：`password` / `private_key`。选 `private_key` 时 `privateKey` 必填
- `hostKey`：服务器主机公钥（算法 + Base64 公钥）。填了客户端就不用再让人手动确认指纹；
  不填则由用户第一次连接时确认一次
- `jumpHost`：跳板机，字段和主机一样，只是不带 `remoteRoot`
- `password` / `privateKey` / `passphrase` 会明文发到设备上，和 API Key 一样敏感
- **远程目录只配根目录**：后台只填 `remoteRoot`（绝对路径），服务端给每个用户分一个子目录，
  下发时把算好的最终目录放在 `remoteDir` 里，客户端不用自己拼

#### 远程目录怎么分

大家都连同一台机器，共用一个目录会互相覆盖对方写的文件，所以后台只配一个根目录，
子目录由服务端按用户分（`remoteDirNaming` 决定目录名）：

| remoteDirNaming | 目录名 | 例子 |
| --- | --- | --- |
| `code`（默认） | 识别码 | 根目录 `/srv/rikkahub` + 识别码 `123456` → `/srv/rikkahub/123456` |
| `name` | 用户名-识别码 | 用户名 `Zhang San` → `/srv/rikkahub/Zhang_San-123456` |

用户名压不出可用字符（比如全是中文）时退回识别码，目录照样唯一。
主机、端口、根目录这些公司统一的东西，个人覆盖也改不动——用户覆盖里带了也会被服务端忽略。

#### 助手默认用哪个工作区

下发工作区多半就是给助手用的，所以助手默认绑上第一个启用的下发工作区，不用用户自己去工作区里选一遍：

- 助手填了 `workspaceKey` 就用它指定的
- 没填就用第一个启用的下发工作区；一个都没有时助手不绑工作区
- 引用了不存在或禁用的工作区时视为没填

客户端把下发的 SSH 工作区落地成本地工作区（工作区 id 由 key 映射而来，同一个 key 反复下发不会产生重复条目），
助手绑上之后聊天页就有 shell 工具可用：命令在远程机器上跑，文件也在那边。

#### 用户专属的工作区凭据

每个人可能有自己的 SSH 账号或私钥，可以在「用户」里按工作区覆盖：

```json
{
  "123456": {
    "overrides": {
      "workspaces": {
        "dev-box": { "username": "zhangsan", "password": "他的密码" }
      }
    }
  }
}
```

- 只允许覆盖 `username` / `password` / `privateKey` / `passphrase`
- 覆盖的条目必须勾了「强制覆盖」（`locked: true`），否则客户端会保留本地已有条目，覆盖不生效；
  服务端会在保存时直接报错
- 目录、主机、端口不接受个人覆盖

### skills

下发给客户端的技能清单。因为技能可能带有脚本、参考文档和二进制附件，不把文件内容内联到 JSON 里，
而是在 `rikkahub.json` 中下发清单，客户端按 `sha256` 增量拉取对应的 `.zip` 包：

```json
{
  "name": "pdf",
  "locked": true,
  "enabled": true,
  "sha256": "e3b0c442...",
  "size": 48120,
  "downloadPath": "/skills/pdf.zip"
}
```

> `sha256` / `size` / `downloadPath` 不用手填：保存配置时服务端按技能库里的真实文件补全，
> 技能没安装就直接拒绝保存。手写配置时只放 `name` / `locked` / `enabled` 也够。

- 技能包下载地址：`GET /skills/<name>.zip?user=<识别码>`，走与 `/rikkahub.json` 相同的识别码鉴权与限流
- 客户端只在本地缺失或 `sha256` 变化时重新下载并原子解压到技能目录，避免每次同步重复传输
- **自动保持启用**：客户端技能默认是禁用的，但所有由后台下发并落盘成功的技能都会自动在助手的 `enabledSkills` 中保持启用
- **取消下发即删除禁用**：后台取消勾选或删除技能后，客户端下次同步会自动删除该受管技能目录并从助手移除启用状态（不影响内置技能或用户本地技能）

### defaults

客户端的四个默认模型槽位。不填就保留用户原来的选择：

```json
{
  "chatModel":      { "providerKey": "company-gateway", "modelKey": "glm-4-6" },
  "fastModel":      { "providerKey": "company-gateway", "modelKey": "glm-4-6" },
  "translateModel": { "providerKey": "company-gateway", "modelKey": "glm-4-6" },
  "ocrModel":       { "providerKey": "company-gateway", "modelKey": "glm-4-6" }
}
```

`providerKey` / `modelKey` 必须指向配置里真实存在的条目，否则服务端保存时直接拒绝。

### toolHarness

工具调度策略。不下发这个字段时，客户端保留自己的设置：

| 字段 | 默认 | 说明 |
| --- | --- | --- |
| `onDemandTools` | `true` | 工具按需加载：工具很多时只把索引给模型，需要时再拉取完整定义 |
| `onDemandThreshold` | `8` | 工具数量超过这个值才启用按需加载 |
| `codeMode` | `true` | 工作区代码模式：让模型写脚本通过桥接执行，而不是逐个调工具 |
| `contextIndex` | `true` | 大工具输出进索引：超过阈值的工具输出完整写入本会话的全文索引，上下文里只放大纲和与提问最相关的几段，模型用 `context_search` / `context_read` 取回其余部分。完整副本同时保存在会话绑定的工作区里，脚本可以直接读 |
| `contextIndexThreshold` | `16384` | 工具输出超过多少字符才进索引，范围 2048-262144。`code_execute` 的输出至少要超过 32768 字符才进索引 |
| `mcpToolIdleTimeoutSeconds` | `120` | MCP 工具调用连续多少秒没有进度通知就取消，范围 10-3600。服务器每发一次 `notifications/progress` 重新计时，用户填写 elicitation 表单期间不计时 |
| `mcpToolMaxTimeoutSeconds` | `1800` | 单次 MCP 工具调用的总时长上限，持续发进度也不能超过；不小于空闲超时，最大 86400 |

## 用户专属配置

后台可以为每个用户存一份覆盖配置，只写和基础配置不同的部分。存放在 `users.json`：

```json
{
  "123456": {
    "name": "张三",
    "version": 1,
    "codeIssuedAt": "2026-01-01T00:00:00.000Z",
    "codeExpiresAt": "2026-04-01T00:00:00.000Z",
    "lastUsedAt": "2026-02-01T10:00:00.000Z",
    "lastIp": "192.168.1.20",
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

`codeExpiresAt` 之后的识别码不再下发（403），管理员在后台点「续期」重新算一个周期。
`lastUsedAt` / `lastIp` 用来判断这个码还在不在用，以及排查泄漏。

管理员在后台删掉的码会记进 `revoked-codes.json` 作废，不会再被生成出来发给另一个人——
否则手上还留着旧码的人能拉到新同事的配置。

覆盖按条目粒度生效：上面这份配置只替换 `internal-search` 这个 MCP 服务的请求头，
服务地址、名称、其他 MCP 服务都还是基础配置里的样子。

下发给该用户的版本号是 `基础版本 + 用户版本`，两者都单调递增，加起来也单调递增，
客户端只在版本变大时才应用。

## 改配置的流程

1. 改后台那份 JSON，或者在管理页里改
2. 把 `version` 调大（管理页点「保存并下发」会自动调大）
3. 不用通知任何人，App 下次同步就会生效

## 安全提醒

- 配置里通常带 `apiKey` 和 MCP 的 Token，**配置地址必须走 HTTPS**，
  放在内网也要确认代理不会明文转发
- 下发的 SSH 工作区里可能有密码和私钥，敏感程度和 API Key 一样，同样不能走明文 HTTP
- 下发接口必须带用户识别码，识别码等于凭据，别公开发到群里
- 识别码泄露了就在后台删掉该用户重新生成，旧码立即失效
- 管理页和后台接口有密码（HTTP Basic），密码在服务启动时打印
- Token 泄漏了就在后台换一份并调大 `version`，下次同步所有设备都会换掉
