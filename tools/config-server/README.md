# 远程配置下发后台

给自维护版 RikkaHub 用的配置下发服务。维护一份 JSON，客户端定期拉取，把公司内部的基线配置
（默认助手、AI 提供商和模型、MCP 服务）合并进本地设置。

> 本文是这个服务的**接口参考与运维笔记**。
> 从零部署（HTTPS 反代、launchd/systemd 常驻、远程工作区同机部署、签发识别码）看
> [../../docs/deployment.md](../../docs/deployment.md)，
> 下发协议的字段含义看 [../../docs/remote-config.md](../../docs/remote-config.md)。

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
| `SKILLS_DIR` | `.local/config/skills` | 服务端技能库目录（存放 `index.json`、解压文件与下发 `.zip` 包） |
| `GITHUB_TOKEN` | 空 | 可选，用于导入 GitHub 私有仓库中的技能 |
| `ADMIN_PASSWORD` | 自动生成 | 初始管理密码，仅在尚未启用 TOTP 动态口令时用于首次登录；启用 TOTP 后自动停用 |
| `ADMIN_PASSWORD_FILE` | `.local/config/admin-password.txt` | 初始密码文件路径 |
| `ADMIN_AUTH_FILE` | `.local/config/admin-auth.json` | 认证状态文件路径（存放会话签名密钥、TOTP 密钥、防重放步数与会话吊销记录，权限 `0600`） |
| `ADMIN_TOTP_SECRET` | 空 | 可选，直接用环境变量托管 Base32 TOTP 密钥（配置后跳过初始密码，直接以 TOTP 登录） |
| `ADMIN_SESSION_TTL_DAYS` | `30` | 管理后台登录后的免重复验证天数（默认 30 天，支持随时手动退出或下线全部设备） |
| `TRUSTED_PROXIES` | 空 | 可信反向代理的地址，逗号分隔。只有请求来自这些地址时才采信 `X-Forwarded-For`；不设置就越过该请求头。旧的 `TRUST_PROXY=1` 仍兼容，等价于只信任本机回环 |
| `CODE_TTL_DAYS` | `90` | 识别码一次续期给多久（天） |
| `CODE_RENEW_BEFORE_DAYS` | `30` | 剩余有效期不足这么多天时自动续期 |
| `CODE_HARD_MAX_DAYS` | `365` | 从签发算起最多续到多久，到点必须手动续期 |

## 常驻运行

本机用 launchd 用户级作业常驻（`~/Library/LaunchAgents/local.rikkahub.config-server.plist`）：
登录后自动启动，进程退出自动拉起。

```bash
launchctl print gui/$(id -u)/local.rikkahub.config-server     # 看状态
launchctl kickstart -k gui/$(id -u)/local.rikkahub.config-server  # 改完代码重启
```

- 改了 plist 要走 `launchctl bootout` + `launchctl bootstrap gui/$(id -u) <plist>`，`kickstart` 不会重读配置
- 日志只能放 `/tmp`：launchd 打不开外置卷（`/Volumes/...`）上的日志文件，作业会以 `EX_CONFIG`(78) 启动失败，
  表现是 `last exit code = 78` 且端口没人监听。代价是重启后日志没了
- 输出被重定向时不打印管理密码（日志是 644 的），密码在 600 的 `admin-password.txt` 里

## 访问控制

配置里有 API Key，所以服务端有三层防护：

1. **管理页和后台接口走 TOTP 动态口令 + 签名会话 Cookie**：
   - 未绑定 TOTP 前，首次打开管理页使用初始密码登录（密码存于 `admin-password.txt`），随后可在左下角「安全认证」直接扫描本地生成的 SVG 二维码绑定手机验证器（Apple 密码 / 1Password / Google Authenticator / Bitwarden 等），并核验一次 6 位动态码后激活。
   - 激活 TOTP 后**彻底停用旧密码登录**；登录成功签发 `HttpOnly; SameSite=Lax`（HTTPS 下自动加 `Secure`）的 HMAC-SHA256 签名会话 Cookie，默认保持 30 天有效（服务重启不掉线），支持随时退出登录或下线全部设备。
   - 管理登录同时受双层限流（单 IP 15 分钟 5 次 + 全局 15 分钟 15 次冷却）、单调时间步防重放（同一 30 秒窗口内的动态码仅可消费一次）与写接口同源 CSRF 校验保护。
   - 若手机丢失无法获取动态码，SSH 登录服务器执行 `ADMIN_AUTH_FILE=<路径> node server.mjs --reset-totp`（或删除 `admin-auth.json`）并重启服务即可回退到初始密码重新绑定。
2. **下发接口必须带有效识别码**：`/rikkahub.json` 不带 `user` 或码不存在一律 401，不再返回基础配置。
   限流预算用完时返回 429；码存在但已过期返回 403（码是对的，只是到期了）。
3. **识别码试错限流**：同一个 IP 一小时内错 20 次就封一小时；另外还有一层**全局**失败预算
   （每小时 1000 次，不分来源）。两层都只统计**无效尝试**——拿着有效码的正常用户不受任何计数影响，
   既不会被别人刷爆限流连累（NAT 后面一个人输错就封全段），也不会因为自己偶尔输错一次就被挡住。
   6 位码的取值空间是 900000（首位不能是 0），按全局预算算，枚举完至少要 900 小时（37 天）以上。

限流按来源计数，来源地址必须由服务端决定，所以 `X-Forwarded-For` 取的是**最右侧**那个地址
（最近一跳代理写入的），客户端在左边填什么都无效。前提是代理自己追加或覆盖这个头
（Nginx 用 `$proxy_add_x_forwarded_for` 追加，或 `$remote_addr` 覆盖）。取最左侧的话，
`X-Forwarded-For: 随便填, 真实地址` 就能让每个请求都算成一个新来源，限流直接失效。

注意：限流只有在 `TRUSTED_PROXIES` 配置正确时才不会被绕过。放在反向代理后面时必须把代理地址填进去，
否则所有人都算同一个 IP，一个人输错 20 次，**这个 IP 上的无效尝试**就都被挡住了；
不过有效码不受影响，别的用户照样能拉配置。反过来，不配代理却盲目相信 `X-Forwarded-For`，
限流就形同虚设——所以这里用的是地址白名单，而不是一个「是否信任代理」的开关。

403 和 401 的区别会透露「这个码登记过、只是过期了」。过期码本身拿不到任何配置，
这个信息泄露价值很低，换来的是用户知道自己该找管理员续期而不是以为自己码填错了，所以保留。

用户码泄露了怎么办：在管理页点「删除」，服务端会删掉这个用户**并把它的码作废**，旧码立刻失效。
作废记录写在 `revoked-codes.json`（保留最近 500 条），这个码不会再被生成出来发给另一个人——
否则留着旧码的人能拉到新同事的配置。

## 用法

1. 浏览器打开 `http://127.0.0.1:3726/`，用表单维护 AI 提供商、MCP 服务和默认助手
2. 在「用户」里给每个人生成一个 6 位识别码，填上他专属的 MCP 密钥
3. 点「保存并下发」。保存即发布，服务端会把 `version` 自动加一
4. 把识别码发给对应的人，他在 App 首次启动时填进去，就会拉到自己的配置

## SSH 工作区

「SSH 工作区」这一栏配置远程工作区：主机、端口、账号、认证方式、主机公钥、跳板机。
下发的配置里带上这些，客户端就能直接连上去开终端，不用用户自己填主机和账号。

**远程目录只配一个根目录**（`remoteRoot`，必须是绝对路径），服务端给每个用户分一个子目录：

| 子目录命名 | 目录名 | 例子 |
| --- | --- | --- |
| `code`（默认） | 识别码 | 根目录 `/srv/rikkahub` + 识别码 `123456` → `/srv/rikkahub/123456` |
| `name` | 用户名-识别码 | 用户名 `Zhang San` → `/srv/rikkahub/Zhang_San-123456` |

大家都连同一台机器，共用一个目录会互相覆盖对方写的文件，所以子目录一定要分开。
用户名压不出可用字符（全是中文之类）时退回识别码，目录照样唯一。
下发时服务端把算好的最终目录放在 `remoteDir` 里，客户端不再自己拼。

每个人可能有自己的 SSH 账号或私钥：在「用户」里按工作区填「专属用户名 / 密码 / 私钥 / 私钥口令」，
只覆盖这几个字段，主机、端口、目录这些公司统一的东西不接受个人覆盖。
专属凭据要求对应的工作区勾了「强制覆盖」，否则客户端会保留本地已有的条目、覆盖不生效——
服务端在保存用户时就会直接报错，不会等到客户端那里才发现不生效。

SSH 密码和私钥会明文发到设备上，和 API Key 一样敏感，配置地址必须走 HTTPS。

助手默认就用下发的这个工作区：在「默认助手」里可以给每个助手选一个工作区，
留空表示「用第一个启用的下发工作区」。助手绑上工作区后，聊天页的 shell 命令就在那台远程机器上跑。

识别码有有效期（默认 90 天一续，最多续到签发后 365 天）：客户端每次同步时，如果剩余有效期
不足 30 天就自动顺延一次，码值不变，用户无感知；管理页会显示每个码还剩几天，
到点前点那个「续期」按钮即可。
App 的「配置下发」页也会显示这个码还剩几天、什么时候到期。
有效期约束的是「码泄漏后还能用多久」和「离职后遗留凭据的寿命」——它不防枚举，枚举由限流兜住。

有效期依赖服务端时钟。机器时间往前跳、或者一批码集中到期时，在管理页点「全部续期」一次性重算
（`POST /api/users/renew-all`），这是那种情况下唯一的救命手段。

同一个识别码可以在多台设备上同时用——这是「好记」要付的代价。识别码是凭据，
谁拿到谁就能拉到那份配置（含明文 API Key 和 MCP Token），发码时按人头发。

**已经下发到手机里的凭据不会因为码过期而失效**——那是一份已经拷到本地的 API Key。
泄漏之后正确的做法是在管理页删掉该用户并重新签发，等过期是没有用的。

App 里的下发地址写死在 `REMOTE_CONFIG_ENDPOINT`，当前是 `https://setup.xins.live/rikkahub.json`，
用内网穿透把本服务暴露到 `setup.xins.live` 上即可，穿透配置要同时放行 `/rikkahub.json` 和 `/skills/` 路径。

## 技能（Skills）导入与下发

管理页「技能」一栏维护服务端技能库：

1. 输入 GitHub 仓库或子目录链接（如 `https://github.com/anthropics/skills` 或 `anthropics/skills`），也可以上传本地 `.zip` / `SKILL.md`
2. 点击「识别技能」，服务端一次性拉取仓库归档包并扫描所有 `SKILL.md`（按客户端 `SkillValidator` 规则校验），展示可安装的技能列表
3. 勾选需要的技能点「安装选中技能」入库
4. 在技能库列表中打开目标技能的「下发给客户端」开关，点右上角「保存并下发」即可推送给所有客户端
5. 下发的技能在客户端会自动安装并保持启用；取消勾选或删除技能后，客户端下次同步会自动删除并禁用该技能

## 用户隔离

每个用户一份覆盖配置，存在 `.local/config/users.json`：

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

被管理员删掉的码记在同目录的 `revoked-codes.json` 里（保留最近 500 个），以后不会再发出去。
已经作废的码不能被一次保存重新写回来——要重新启用就生成一个新的码。
注意只有走管理页删除才会作废；直接手改 `users.json` 删掉的码不在作废表里，仍可能被重新发出去。

覆盖按条目粒度生效：只替换 `internal-search` 这个 MCP 服务的请求头，其余还是基础配置。

客户端请求带识别码：`GET /rikkahub.json?user=123456`。
响应里会带 `codeExpiresAt`（这个码什么时候到期）和 `X-Code-Expires-At` 响应头，App 拿它显示剩余天数。
下发给该用户的版本号是 `基础版本 + 用户版本`，两者都单调递增，加起来也单调递增。

客户端只在 `version` 变大时才应用配置，所以改完配置只要保存，客户端下次同步就能拿到。

## 接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| `GET` | `/` | 未登录返回独立登录页，已登录返回控制台管理页 |
| `GET` | `/api/auth/status` | 查询当前登录态与认证模式（`totp` / `password`） |
| `POST` | `/api/auth/login` | 提交 6 位 TOTP 动态码（未启用 TOTP 时提交初始密码）并签发会话 Cookie |
| `POST` | `/api/auth/logout` | 退出当前登录并服务端吊销该会话 |
| `POST` | `/api/auth/totp/setup` | 生成待确认 TOTP 密钥与本地 SVG 二维码（已启用时需先核验当前动态码） |
| `POST` | `/api/auth/totp/confirm` | 核验新验证器的 6 位动态码后激活 TOTP，并停用旧密码与旧会话 |
| `POST` | `/api/auth/revoke-all` | 下线所有其他已登录设备 |
| `GET` | `/rikkahub.json` | 下发用的配置，客户端拉这个 |
| `GET` | `/skills/{name}.zip` | 客户端按需下载已勾选下发的技能包（需带 `?user=<识别码>`） |
| `GET` | `/api/config` | 当前配置（管理页用） |
| `PUT` | `/api/config` | 保存配置，服务端校验并把版本号加一 |
| `GET` | `/api/skills` | 服务端技能库列表 |
| `POST` | `/api/skills/inspect` | 识别 GitHub 链接或本地上传包中的技能 |
| `POST` | `/api/skills/install` | 将识别结果中勾选的技能安装到技能库 |
| `GET` | `/api/skills/{name}/preview` | 查看已安装技能的 `SKILL.md` 与文件列表 |
| `POST` | `/api/skills/{name}/update` | 从原 GitHub 仓库重新拉取更新（若在下发中且内容有变会自动递增配置版本） |
| `DELETE` | `/api/skills/{name}` | 删除技能（若在下发中会同步移出下发清单并递增版本） |
| `GET` | `/api/users` | 用户列表和各自的覆盖配置 |
| `PUT` | `/api/users` | 更新这次提交的那些用户（不整表替换），改了自己的密钥后版本号加一 |
| `DELETE` | `/api/users/{code}` | 删掉这个用户，并把它的识别码作废 |
| `POST` | `/api/users/generate` | 生成一个没用过的 6 位识别码 |
| `POST` | `/api/users/renew` | 给指定用户续期（重新计算识别码有效期） |
| `POST` | `/api/users/renew-all` | 给所有已到期或快到期的用户批量续期 |
| `POST` | `/api/config/bump` | 只把版本号加一（手动改过 JSON 文件时用） |
| `GET` | `/api/status` | 当前版本、条目数、过期人数、限流计数 |
| `GET` | `/api/logs` | 最近请求记录 |

## 服务端校验

保存前会按客户端协议校验，出问题直接拒绝并列出原因：

- `schemaVersion` 必须是 1
- `key` 不能为空、同一类目下不能重复，且只能包含字母、数字、下划线和连字符（前端用 `.` 拼表单路径，key 里不能有分隔符）
- 提供商类型只能是 `openai` / `google` / `claude`，MCP 类型只能是 `sse` / `streamable_http`
- MCP 的 `url` 必须以 `http://` 或 `https://` 开头
- MCP 的 `url` 里的空白字符会被自动去掉：地址常是从聊天窗口粘贴的，会带上空格和换行，
  这些空白会被编码成 `%20` 发出去，`?key=xxx` 这类参数直接失效，
  表现是「连接正常，但一个工具都没有」。拉取工具时服务端返回 0 个工具也会直接报错，
  而不是当成成功
- 助手的 `providerKey` / `modelKey` / `mcpServerKeys` 必须指向真实存在的条目
- 工作区的 `host` / `username` / `remoteRoot` 不能为空，`remoteRoot` 必须是绝对路径，
  端口要在 1-65535，认证方式只能是 `password` / `private_key`（选私钥时必须给私钥）
- 用户覆盖了某个 MCP 的请求头时，该 MCP 必须勾「强制覆盖」，否则客户端会保留本地条目、覆盖不生效
- 用户覆盖工作区时，该工作区必须勾「强制覆盖」，且只能覆盖用户名和凭据那几个字段
- 采样参数（温度、Top P 等）不在协议里，保存时会自动剔除

`POST /api/config/bump` 和 `PUT /api/config` 走同一套校验：手改 JSON 文件写坏了，bump 会被拒绝而不是把坏配置推出去。
磁盘上的配置文件语法损坏时，下发接口会退回上一份可用配置并记日志，而不是让整个服务 500。

这样一份坏配置不会被下发到所有手机上。

## 注意

配置里含有 API Key 和 MCP 凭据，服务默认监听所有网卡，同网段的人拿到地址就能取走配置。
只在内网用，需要对外暴露时自己在前面套一层反向代理加认证。

## 相关

- 客户端实现：`app/src/main/java/me/rerere/rikkahub/data/remote/config/`
- 协议说明：`docs/remote-config.md`
- 示例配置：`docs/remote-config.example.json`
