# 从零部署 RikkaHub 自维护服务

这份文档带你看从一台空机器开始，把 RikkaHub 自维护分支的「配置下发」和「远程工作区」跑起来。

只关心协议细节（字段含义、合并规则）看 [remote-config.md](remote-config.md)；
只关心服务端后台本身的接口和参数，看 [../tools/config-server/README.md](../tools/config-server/README.md)。

> **赶时间版**：`node tools/config-server/server.mjs` 起服务 → 管理页配好提供商/助手 →
> 前面套一层 HTTPS 反代（记得配 `TRUSTED_PROXIES`）→ 改 `RemoteConfigSchema.kt:12` 的地址重建 App →
> 管理页生成 6 位识别码发给用户 → 用户首启输入。远程工作区就是再开一台（或同一台）机器的 SSH。
> 每一步的坑在下面各节。

---

## 0. 先分清三台「服务器」

这套系统里有三个容易被混为一谈的东西。先把这三个分清楚，后面的步骤就顺了：

| 名字 | 跑在哪 | 要不要你部署 | 地址在哪配 |
| --- | --- | --- | --- |
| **配置下发服务** | 你自己的机器上一个 Node 进程（`tools/config-server/`） | **要**，这是本文主角 | 客户端里写死的常量 `REMOTE_CONFIG_ENDPOINT` |
| **远程工作区（SSH）** | 任意一台开了 `sshd` 的机器，**可以和配置下发服务同一台** | 要，但只是开 SSH | 服务端管理页的「SSH 工作区」栏 |
| **客户端内置 Web 服务** | 手机 App 自己起的 Ktor 服务（8080 端口） | **不用**，它长在 App 里 | 设置页「Web服务器」 |

第 3 个和前两个没有任何关系：它把手机上的聊天界面用网页暴露给同一局域网的其他设备，
访问入口是 `http://<手机的局域网 IP>:8080`。它不参与配置下发，见 [第 11 节](#11-客户端内置-web-服务可选多端访问)。

一句话概括本文要做的事：

```
手机 App  --HTTPS-->  反向代理(:443)  -->  配置下发服务(:3726)
手机 App  --SSH(:22)-->  远程工作区机器（可与左边同一台）
```

---

## 1. 前置条件

- **一台有公网 IP 的机器**（或一台能通过内网穿透/反代暴露出去的机器）。
  配置里通常带 API Key 和 MCP Token，**必须走 HTTPS**。
- **一个域名**，例如 `setup.example.com`，A 记录指到这台机器。
- **Node.js 18 或更高**。配置下发服务零第三方依赖，只用 Node 内置模块（包括全局 `fetch`），
  但 Node 本身得自己装：macOS 用 `brew install node`；Debian 12 / Ubuntu 22.04+ 用 `apt install nodejs`
  （自带的就够）；更老的发行版用 NodeSource 或 nvm 装。
- **一个反向代理**负责 TLS。Caddy 最省事，nginx 也行，第 6 节有现成配置。
- **一台远程工作区机器**。想和配置下发服务同机就同机，见第 8 节。

验证 Node 在位：

```bash
node --version   # 需要 v18 以上
```

---

## 2. 拉代码

```bash
git clone <你的仓库地址> rikkahub
cd rikkahub
```

服务端只有 `tools/config-server/` 这一个目录要用，其余是 App 代码，**不需要构建**。

---

## 3. 启动配置下发服务

先在前台跑一次，看看它长什么样：

```bash
node tools/config-server/server.mjs
```

正常输出：

```text
远程配置后台已启动
  管理页:   http://127.0.0.1:3726/
  下发地址: http://127.0.0.1:3726/rikkahub.json
  局域网:   http://192.168.66.66:3726/rikkahub.json
  配置文件: .../.local/config/rikkahub.json
```

首次启动会生成一个随机管理员密码，同时写进 `.local/config/admin-password.txt`（权限 600）。
**只有输出是终端时密码才会打印出来**——用 launchd/systemd 或 `> log` 重定向启动时，
终端只会告诉你密码文件在哪，要自己去读那个文件。

密码文件已经存在时服务会直接复用；**忘了密码就删掉这个文件重新启动**，服务会生成一个新的。

环境变量（都在 `tools/config-server/server.mjs` 里读）：

| 变量 | 默认值 | 说明 |
| --- | --- | --- |
| `PORT` | `3726` | 监听端口 |
| `HOST` | `0.0.0.0` | 监听地址。放在反代后面建议改成 `127.0.0.1` |
| `CONFIG` | `.local/config/rikkahub.json` | 基础配置文件路径 |
| `USERS` | `.local/config/users.json` | 用户与覆盖配置路径 |
| `SKILLS_DIR` | `.local/config/skills` | 服务端技能库目录（含 `index.json`、私有展开目录、下发用 zip，以及给 SSH 工作区用的只读镜像 `published/`） |
| `ADMIN_PASSWORD` | 自动生成 | 管理页密码。不设就生成随机串存到密码文件 |
| `ADMIN_PASSWORD_FILE` | `.local/config/admin-password.txt` | 密码文件路径 |
| `TRUSTED_PROXIES` | 空 | 可信反向代理地址，逗号分隔。见第 6 节，**这行不配限流就会被绕过** |
| `CODE_TTL_DAYS` | `90` | 识别码一次签发有效多少天 |
| `CODE_RENEW_BEFORE_DAYS` | `30` | 剩余有效期不足这么多天时客户端自动续期 |
| `CODE_HARD_MAX_DAYS` | `365` | 从签发算起最多续到多久，到点必须管理员手动续期 |
| `GITHUB_TOKEN` | 空 | 可选。导入 GitHub 私有仓库里的技能时用 |

> `.local/` 里放的是运行数据（配置、识别码、管理员密码、备份），**不要提交到 git**。
> 本仓库的 `.gitignore` 已经忽略该目录。

---

## 4. 配好基础配置

浏览器打开 `http://<服务器 IP>:3726/`，用第 3 步拿到的密码登录（HTTP Basic，浏览器会弹框）。

管理页左侧有这几栏，按顺序填：

1. **AI 提供商**：填 `type`（`openai` / `google` / `claude`）、`baseUrl`、`apiKey`，
   再在下面加模型（模型 `key` 在同一个提供商内唯一，助手要靠它引用）。
2. **默认模型与工具调度**：给聊天/快速/翻译/OCR 四个槽位各选一个模型；
   顺便决定工具是按需加载还是全量声明、工作区代码模式开不开。
3. **MCP 服务**：填 `type`（`sse` / `streamable_http`）和 `url`。要带 Token 就加请求头。
4. **技能下发**：见 [第 8.6 节](#86-让远程工作区也能用下发的技能可选) 和
   [tools/config-server/README.md](../tools/config-server/README.md#技能skills导入与下发)。
5. **SSH 工作区**：远程工作区，见 [第 8 节](#8-远程工作区和配置下发服务同一台机器)。
6. **默认助手**：选一个 `providerKey` + `modelKey`，需要的话再勾 `mcpServerKeys` 和工作区。
7. **用户与识别码**：见 [第 9 节](#9-签发识别码发给用户)。

填完点右上角**「保存并下发」**——保存即发布，服务端会把 `version` 自动加一。

填错的东西服务端会当场拒绝并说明原因（键重复、路径不绝对、助手引用了不存在的条目等），
不会把坏配置推到手机上。

字段的完整说明在 [remote-config.md](remote-config.md#providers)，
一份可抄的样例在 [remote-config.example.json](remote-config.example.json)。

---

## 5. 让客户端指向你的服务端

App 不让用户手填下发地址，地址写死在代码里：

```
app/src/main/java/me/rerere/rikkahub/data/remote/config/RemoteConfigSchema.kt:12
    const val REMOTE_CONFIG_ENDPOINT = "https://setup.xins.live/rikkahub.json"
```

**换成你自己的地址**，改这一行，然后重新构建 App：

```bash
./gradlew assembleGithubDebug
```

APK 在 `app/build/outputs/apk/github/debug/`。

这么做是有意的：地址写死就没有「用户填错地址」这一类问题，也避免了用户把地址指到
自己的服务器上偷配置。代价是换地址要发版。

> 本分支上游的 `google-services.json` 未必在你手上，构建前先确认 `app/google-services.json` 存在。

---

## 6. 反向代理 + HTTPS（关键一步）

配置里有 API Key，明文 HTTP 等于把钥匙挂在门口。必须上 TLS。

### 6.1 Caddy（最省事）

```caddyfile
setup.example.com {
    reverse_proxy 127.0.0.1:3726
}
```

Caddy 自动申请证书。它默认会维护 `X-Forwarded-For`，最右侧就是真实的客户端 IP，
正好是服务端取的那一个。

### 6.2 nginx

```nginx
server {
    listen 443 ssl;
    server_name setup.example.com;

    ssl_certificate     /etc/letsencrypt/live/setup.example.com/fullchain.pem;
    ssl_certificate_key /etc/letsencrypt/live/setup.example.com/privkey.pem;

    location / {
        proxy_pass http://127.0.0.1:3726;
        proxy_http_version 1.1;
        proxy_set_header Host              $host;
        proxy_set_header X-Real-IP         $remote_addr;
        proxy_set_header X-Forwarded-For   $remote_addr;   # 覆盖，不是追加
        proxy_set_header X-Forwarded-Proto $scheme;
    }
}
```

`location /` 一段就够，**不需要**为 `/rikkahub.json` 和 `/skills/` 单独开 location：
管理页和下发接口在同一个服务里（管理页有密码，下发接口有识别码）。

### 6.3 必须配 `TRUSTED_PROXIES`

服务端的限流按来源 IP 计数，而来源 IP 只能从 `X-Forwarded-For` 里取。
它取的是**最右边**那个地址（离服务端最近的一跳代理写入的），所以：

- 代理必须**追加或覆盖**这个头。用 nginx 的 `$proxy_add_x_forwarded_for`（追加），
  或 `$remote_addr`（覆盖）都行；Caddy 默认会维护它。两种写法下最右侧都是真实客户端 IP，
  也是服务端取的那一个。
- 客户端在左边伪造什么都不影响：服务端不看左边。

即使代理配置对了，服务端也只采信**白名单里的代理**写来的这个头。
所以要在服务端把代理地址告诉它：

```bash
TRUSTED_PROXIES=127.0.0.1 node tools/config-server/server.mjs
```

不配的后果：

- **不配代理却盲目相信这个头** → 限流形同虚设，6 位码可以被暴力枚举。
- **配了代理但不填白名单** → 所有人都算同一个 IP，一个人输错 20 次，
  这个 IP 上的无效尝试就都被挡住了（有效码不受影响，别的用户照样能拉配置）。

### 6.4 验证代理

```bash
# 不带识别码：期望 401
curl -i https://setup.example.com/rikkahub.json

# 带一个不存在的码：期望 401（而不是 200）
curl -i "https://setup.example.com/rikkahub.json?user=000000"
```

---

## 7. 让服务常驻

### 7.1 macOS：launchd 用户级作业

写 `~/Library/LaunchAgents/local.rikkahub.config-server.plist`：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>Label</key>
  <string>local.rikkahub.config-server</string>
  <key>ProgramArguments</key>
  <array>
    <string>/opt/homebrew/bin/node</string>
    <string>/绝对路径/rikkahub/tools/config-server/server.mjs</string>
  </array>
  <key>WorkingDirectory</key>
  <string>/绝对路径/rikkahub</string>
  <key>RunAtLoad</key>
  <true/>
  <key>KeepAlive</key>
  <true/>
  <key>ThrottleInterval</key>
  <integer>10</integer>
  <key>StandardOutPath</key>
  <string>/tmp/rikkahub-config-server.log</string>
  <key>StandardErrorPath</key>
  <string>/tmp/rikkahub-config-server.log</string>
  <key>Umask</key>
  <integer>077</integer>
  <key>EnvironmentVariables</key>
  <dict>
    <key>PATH</key>
    <string>/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin</string>
    <key>TRUSTED_PROXIES</key>
    <string>127.0.0.1</string>
  </dict>
</dict>
</plist>
```

> `node` 的绝对路径用 `which node` 查。Intel Mac 是 `/usr/local/bin/node`。

加载并管理：

```bash
launchctl bootstrap gui/$(id -u) ~/Library/LaunchAgents/local.rikkahub.config-server.plist
launchctl print gui/$(id -u)/local.rikkahub.config-server            # 看状态
launchctl kickstart -k gui/$(id -u)/local.rikkahub.config-server     # 改完代码重启
```

两个坑：

- **改了 plist 要 `bootout` + `bootstrap` 重新加载**，`kickstart` 不会重读配置文件。
- **日志必须放 `/tmp`**。launchd 打不开外接卷（`/Volumes/...`）上的日志文件，
  作业会以 `EX_CONFIG`(78) 启动失败，表现是 `last exit code = 78` 且端口没人监听。
  代价是重启后日志没了。

```bash
launchctl bootout gui/$(id -u)/local.rikkahub.config-server
```

### 7.2 Linux：systemd

`/etc/systemd/system/rikkahub-config-server.service`：

```ini
[Unit]
Description=RikkaHub Config Server
After=network.target

[Service]
Type=simple
User=rikkahub
WorkingDirectory=/opt/rikkahub
Environment=PORT=3726
Environment=HOST=127.0.0.1
Environment=TRUSTED_PROXIES=127.0.0.1
ExecStart=/usr/bin/node /opt/rikkahub/tools/config-server/server.mjs
Restart=always
RestartSec=5

[Install]
WantedBy=multi-user.target
```

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now rikkahub-config-server
sudo journalctl -u rikkahub-config-server -f
```

systemd 的日志走 journald，没有外接卷的坑。

---

## 8. 远程工作区（和配置下发服务同一台机器）

远程工作区就是一台开着 `sshd` 的机器，App 连上去开终端、跑命令、读写文件。
**它和配置下发服务可以完全是同一台机器**，本节就按这个场景写。

### 8.1 远端机器要准备什么

- **一台能 SSH 的机器**：macOS 上是「系统设置 → 通用 → 共享 → 远程登录」打开；
  Linux 上是 `sudo apt install openssh-server && sudo systemctl enable --now ssh`。
- **sshd 要允许 `exec` 和 `sftp` 两个 channel**（默认就允许），开终端还需要 PTY（默认允许）。
- **一个 POSIX 登录 shell**。客户端会先探测 `bash`，没有就退回 `/bin/sh`。
- **`ps` 与 `awk`**：客户端用它们找并杀掉后台进程树。
- **`/tmp` 可写**：pid 文件和临时文件都放这里。
- **代码模式额外需要 `python3` 或 `node`**：客户端把脚本塞给远端解释器执行，
  远端没装 `python3` / `node` 时代码模式会直接失败。
- **不需要 proot**：proot 只用于手机本地的工作区，SSH 工作区是直接在远端系统上跑的。
- **用跳板机时，跳板机的 sshd 必须允许 TCP 转发**（`AllowTcpForwarding yes`，默认是 yes），
  否则隧道开不起来，报错是 `jump host could not open a tunnel to host:port`。
- **多人共用一台机器时，务必调大 sshd 并发上限并开启服务端保活**。OpenSSH 默认的
  `MaxStartups 10:30:100` 和 `MaxSessions 10` 偏小，多客户端并发建连或同时开终端/跑命令时
  容易触发服务端随机丢弃握手或拒绝新 channel；建议在 `/etc/ssh/sshd_config`（或
  `/etc/ssh/sshd_config.d/99-rikkahub.conf`）中按在线人数调优并重载 `sshd`：

```sshdconfig
# 并发未认证连接上限与单连接并发通道上限（按实际人数调整）
MaxStartups 50:30:200
MaxSessions 50

# 服务端保活：每 30 秒探测一次，连续 6 次（180 秒）无回应再清理死连接
TCPKeepAlive yes
ClientAliveInterval 30
ClientAliveCountMax 6
```

- **工作根目录**。下面用 `/srv/rikkahub`：

```bash
sudo mkdir -p /srv/rikkahub
sudo chown "$USER":"$(id -gn)" /srv/rikkahub
```

### 8.2 每个用户一个子目录

大家都连同一台机器，共用一个目录会互相覆盖对方写的文件。
服务端只配**一个根目录**，子目录由服务端按用户算好（`remoteDirNaming` 决定命名）：

| `remoteDirNaming` | 目录名 | 例子 |
| --- | --- | --- |
| `code`（默认） | 识别码 | 根目录 `/srv/rikkahub` + 识别码 `123456` → `/srv/rikkahub/123456` |
| `name` | 用户名-识别码 | 用户名 `Zhang San` → `/srv/rikkahub/Zhang_San-123456` |

用户名压不出可用字符（比如全是中文）时退回识别码，目录照样唯一。

> **服务端只在配置里写路径，不会在远端机器上建目录。** 客户端连上后直接 stat 这个路径，
> 目录不存在会报 `Path does not exist`。所以每签发一个识别码，就要在远端机器上把对应目录建好：

```bash
sudo mkdir -p /srv/rikkahub/123456
sudo chown "$USER":"$(id -gn)" /srv/rikkahub/123456
```

### 8.3 在管理页里填工作区

管理页 →「SSH 工作区」→ 新建：

| 字段 | 说明 |
| --- | --- |
| `host` | 远端主机名或 IP。和服务同机时填 `127.0.0.1` 或对外的域名 |
| `port` | SSH 端口，默认 22 |
| `username` | SSH 账号 |
| `authType` | `password` 或 `private_key`；选私钥必须同时填私钥 |
| `privateKey` / `passphrase` | 私钥正文和口令 |
| `hostKey` | 服务器主机公钥（算法 + Base64）。填了客户端就不用让人手动确认指纹 |
| `jumpHost` | 跳板机，字段同上（不带 `remoteRoot`） |
| `remoteRoot` | 远程根目录，必须是绝对路径 |
| `remoteDirNaming` | 子目录命名方式，`code` 或 `name` |
| `remoteSkillsDir` | 可选。同机共享的**只读**技能目录（绝对路径），让工作区能直接读技能脚本，不用每个用户各存一份 |

`hostKey` 用 `ssh-keyscan` 取：

```bash
ssh-keyscan -t ed25519 127.0.0.1 2>/dev/null
```

输出形如 `127.0.0.1 ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAA...`，
填进 `hostKey` 时拆成 `type`（`ssh-ed25519`）和 `key`（Base64 那一段）两个字段。
客户端用 `StrictHostKeyChecking=yes`，**填错就一定连不上**；填对了则第一次连接也不用人工确认指纹。

### 8.4 每个人用自己的 SSH 凭据

每个人可能有自己的账号或私钥。在管理页「用户」里按工作区覆盖：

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

- 只允许覆盖 `username` / `password` / `privateKey` / `passphrase`，
  主机、端口、目录这些公司统一的东西不接受个人覆盖。
- 被覆盖的条目必须勾了「强制覆盖」（`locked: true`），否则客户端会保留本地已有的条目、
  覆盖不生效。服务端在保存用户时就会直接报错，不会等到客户端那里才发现。

### 8.5 助手绑上工作区

下发的助手默认绑上第一个启用的下发工作区（也可以在助手里用 `workspaceKey` 指定）。
绑上之后聊天页就有 shell 工具可用：命令在远程机器上跑，文件也在那边。

助手不指定工作区、也没有任何启用的下发工作区时，助手就不绑工作区，聊天页没有 shell 工具。

### 8.6 让远程工作区也能用下发的技能（可选）

服务端技能库会给已下发的技能维护一份**只读镜像**：`SKILLS_DIR/published/`
（默认 `.local/config/skills/published`）。它只包含当前勾选了「下发给客户端」的技能，
没下发的技能不会出现在里面——这样 SSH 工作区里的 AI 也看不到不该给它的技能。

工作区和配置服务同一台机器时，在管理页把这个绝对路径填进工作区的 `remoteSkillsDir` 即可：

```
remoteSkillsDir = /绝对路径/rikkahub/.local/config/skills/published
```

填之前确认 SSH 账号对它有读权限。不在同一台机器上就不要填，客户端会退回自己的技能目录。

---

## 9. 签发识别码，发给用户

管理页「用户」→ 给每个人生成一个 6 位数字识别码（首位不会是 0），填上他的名字，
「保存并下发」。把这个码单独发给他。

客户端拿到码之后：

1. **首次打开 App** 会弹出「请输入用户识别码」的引导页（因为本分支把「配置下发」的设置入口
   从设置主页移除了，引导页是唯一入口）。
2. 输入 6 位码 → 点「确认并同步」→ 客户端带 `?user=<码>` 拉配置，
   校验通过后把码写进本地设置，之后每次启动/回到前台时同步。
3. **同步不是定时器**：App 冷启动（延迟 2 秒）和每次回到前台时检查一次
   「距上次同步是否已满 6 小时」（`RemoteConfigSync.kt` 的 `SYNC_INTERVAL_MILLIS`），
   满了才拉；手动点「立即同步」则忽略这个间隔。所以改完配置后最坏要等 6 小时，
   或者让用户回一次前台再等下一次检查。

识别码相关的规则：

- 服务端**只认注册过的码**，没带码或码不存在一律 401，不会返回任何配置。
- 码有有效期（默认 90 天）。剩余不足 30 天时，**跟着客户端的下一次成功同步自动顺延一次**
  （码值不变，用户无感知），但从签发算起最多续到 365 天，之后必须管理员手动续期。
  过期返回 **403**，提示用户找管理员续期——和 401 区分开，是为了让用户知道是过期不是填错。
- 同一个码可以在多台设备上同时用。码就是凭据，谁拿到谁就能拉到那份配置（含明文 API Key 和
  MCP Token），**按人头发，别发群里**。
- 码泄漏了：管理页删掉这个用户，码立即作废（作废记录写在 `revoked-codes.json`，
  这个码不会再被生成出来发给另一个人）。已经拷到手机上的 API Key 不会因为删码或过期而失效，
  正确做法是同时把密钥换掉并调大 `version`。

---

## 10. 端到端验证

```bash
# 1. 服务活着
curl -i "http://127.0.0.1:3726/api/status"

# 2. 下发接口认码
curl -i "https://setup.example.com/rikkahub.json?user=123456"   # 期望 200 + JSON
curl -i "https://setup.example.com/rikkahub.json?user=000000"   # 不存在的码：期望 401
# 用一个真实存在但已过期的码试，才是 403（区分「填错」和「到期」）

# 3. 技能包也要能下载（如果下发了技能）
curl -I "https://setup.example.com/skills/pdf.zip?user=123456"
```

App 侧：首次打开 → 引导页填码 → 同步成功后进入应用，
设置页能看到「配置下发」相关状态（生效版本、下发的技能、识别码剩余天数）。

---

## 11. 客户端内置 Web 服务（可选，多端访问）

这个和配置下发服务没关系，是 App 自带的 Ktor 服务，把手机上的聊天界面用网页暴露出去，
让同一局域网的电脑/平板访问。

- **默认端口 8080**（`Settings.kt` 的 `webServerPort`），设置页只接受 1024–65535。
- **默认关闭**（`webServerEnabled = false`）。开启后 App 启动时会自动拉起这个服务
  （`RikkaHubApp.startWebServerIfEnabled`），所以它是随 App 常驻的，不是手动点一下就开。
- 监听地址两档：`localhostOnly = true` 只绑 `127.0.0.1`（仅本机，且不注册 mDNS）；
  默认绑 `0.0.0.0`，同一局域网的设备可以访问。
- 访问地址在设置页「Web服务器」里给：局域网地址（设备 WiFi IP + 端口）、
  mDNS 地址（默认 `rikkahub.local`）、本机地址（`http://localhost:8080`）。
- **访问密码默认是关的**（`webServerJwtEnabled = false`，口令为空）。打开后网页访问需要口令，
  口令换取的 JWT 有效期 30 天；改口令会让旧 token 立刻失效。
- 网页走的是**明文 HTTP**，没有 TLS。
- 移动数据网络下局域网地址不可用；Android 上还需要「本地网络」权限和通知权限
  （服务是前台服务，通知栏有一个停止按钮）。

> [!WARNING]
> 不开访问密码时，同一网段任何人都能打开你的聊天界面，而且 `/api/events` 这个 SSE 接口的
> 首帧会推送完整设置快照（**包含各提供商的 API Key**）。在办公室/宿舍这类共享网络里用，
> 一定要把访问密码打开。

> 本分支把设置主页的入口精简掉了，「Web服务器」和「配置下发」两页当前**没有 UI 入口**
> （路由还在，`RouteActivity.kt` 的 `Screen.SettingWeb` / `Screen.SettingRemoteConfig`）。
> 配置下发的入口是首次启动的识别码引导页；内置 Web 服务目前只能靠改设置或恢复入口来开。

---

## 12. 日常运维

### 备份

要备份的是 `.local/config/`：

```bash
tar czf rikkahub-config-backup-$(date +%F).tar.gz .local/config
```

里面的 `rikkahub.json`（基础配置）、`users.json`（用户和覆盖）、`admin-password.txt`（管理密码）、
`revoked-codes.json`（作废码）都是敏感文件。服务端写文件是「先写临时文件再 rename」的原子写，
中途被 kill 不会留下半个文件。

### 改配置

1. 管理页改 → 「保存并下发」（`version` 自动 +1）
2. 客户端下次同步自动生效，不用通知任何人

版本号单调递增，客户端只在版本变大时才应用，所以旧配置不会盖掉新配置。

### 换密钥

API Key 或 MCP Token 泄漏了：在管理页换一份 → 保存并下发 → 所有设备下次同步就换掉。
紧急情况可以让用户手动点「立即同步」。

### 续期

管理页会显示每个码还剩几天。机器时间往前跳、或者一批码集中到期时，
点「全部续期」（`POST /api/users/renew-all`）一次性重算，这是那种情况下唯一的救命手段。

### 定时备份

`.local/config/` 里全是敏感文件，建议每天凌晨备份一次：

```cron
0 3 * * * cd /opt/rikkahub && tar czf backup-$(date +\%F).tar.gz .local/config
```

---

## 13. 故障排查

| 症状 | 原因 | 处理 |
| --- | --- | --- |
| 客户端提示同步失败 / 一直转圈 | 客户端连不上下发地址 | 先在手机浏览器打开那个地址，看能不能返回 JSON |
| 客户端返回 401 | 没带码、码不存在、或者没开识别码 | 确认码已签发；App 侧引导页只接受 6 位数字 |
| 客户端返回 403 | 码存在但过期 | 管理页点「续期」 |
| 客户端返回 429 | 试错次数超预算 | 等限流窗口过去；检查是不是有代理在伪造来源导致限流误判 |
| 客户端提示「配置协议版本不匹配」 | 下发的 `schemaVersion` 不是 1 | 服务端会自动写 1；手改 JSON 时别动这个字段 |
| 改了配置，手机上迟迟不生效 | 自动同步是「回前台时检查是否满 6 小时」，不是定时器 | 让用户手动点「立即同步」，或等下一次回前台 |
| 内置 Web 服务的「局域网地址」显示成 localhost | mDNS 注册失败，`address` 没被赋值 | 同一 WiFi 下用手机设置页显示的 WiFi IP 手动拼 `http://IP:8080` |
| 同网段的人能直接看聊天和 API Key | 内置 Web 服务没开访问密码 | 打开「启用身份验证」并设口令 |
| 服务进程在，端口没人监听 | launchd 作业 `EX_CONFIG`(78) | 日志路径挪到 `/tmp` |
| 改了 plist 没生效 | `kickstart` 不重读配置 | `bootout` + `bootstrap` |
| 管理页打不开但服务在跑 | Basic 认证弹框被拦 | 密码在 `.local/config/admin-password.txt` |
| 换了一个用户，所有人一起被限流 | 代理没配 `TRUSTED_PROXIES`，所有人算同一个 IP | 填上代理地址 |
| 远程工作区连上就报 `Path does not exist` | 远端机器上没建这个用户的子目录 | 按 8.2 建目录 |
| 远程工作区偶发断联、握手超时或打开命令失败 | 多人共用机器撞到 sshd 默认 `MaxStartups` / `MaxSessions` 上限，或中间网络缺少保活 | 按 8.1 调大 `MaxStartups`、`MaxSessions` 并配置 `ClientAliveInterval` / `ClientAliveCountMax` 后重载 `sshd` |
| 远程工作区提示主机密钥不匹配 | 下发的 `hostKey` 和实际服务器对不上 | 重新 `ssh-keyscan` 填 |
| 代码模式在远端报 `python3 is not installed` | 远端没装解释器 | 远端装 `python3` 或 `node` |
| 手改 JSON 写坏了 | 下发接口会退回上一份可用配置并记日志 | 用 `POST /api/config/bump` 校验，服务端会拒绝坏配置而不是推出去 |

服务端**不写日志文件**：请求记录只存在内存里（最近 200 条），`GET /api/logs` 返回最近 80 条倒序，
进程一重启就没了。错误另外打到 stderr，所以常驻运行时把 stderr 重定向到文件（launchd 的
`StandardErrorPath` / systemd 的 journald）才有东西可查。

---

## 14. 安全清单

上线前逐条过一遍：

- [ ] 下发地址走 HTTPS，证书正常，没有明文回落到 HTTP
- [ ] `HOST=127.0.0.1`，服务只由反向代理对外暴露
- [ ] `TRUSTED_PROXIES` 填了代理地址，代理正确覆盖/追加 `X-Forwarded-For`
- [ ] 管理员密码不是默认值，且没出现在命令行历史里
- [ ] `.local/` 没进 git（`.gitignore` 已忽略），备份文件权限是 600
- [ ] 识别码按人头发，没进群聊
- [ ] 远程工作区的 `hostKey` 填了（免掉人工确认指纹这一步）
- [ ] SSH 私钥、密码走 HTTPS 下发，没有落到明文日志里
- [ ] 远端机器开了防火墙，22 端口只对需要的来源开放
- [ ] 内置 Web 服务如果要开，访问密码一定要设

---

## 15. 相关文档

| 文档 | 内容 |
| --- | --- |
| [remote-config.md](remote-config.md) | 下发协议：字段含义、合并规则、用户覆盖、限流语义 |
| [remote-config.example.json](remote-config.example.json) | 一份完整的配置样例 |
| [../tools/config-server/README.md](../tools/config-server/README.md) | 服务端接口清单、校验规则、launchd 运维细节 |
| [../tools/config-server/server.mjs](../tools/config-server/server.mjs) | 服务端实现（零依赖，约 2400 行） |
