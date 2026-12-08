<div align="center">
  <img src="docs/icon.png" alt="App 图标" width="100" />
  <h1>RikkaHub · Work</h1>

  原生 Android LLM 聊天客户端，可以对接你自己部署的后端 🤖💬

  [English](README.md) | [繁體中文](README_ZH_TW.md) | 简体中文
</div>

<div align="center">
  <img src="docs/img/poster.png" alt="RikkaHub" width="800" />
</div>

> [!IMPORTANT]
> 本仓库是 [RikkaHub](https://github.com/re-ovo/rikkahub) 的**自维护分支**，App 显示名为 **Work**，
> 包名仍是 `me.rerere.rikkahub`。本分支面向「自己部署后端、自己分发安装包」的场景，
> 不接受 Pull Request，也不对外发布安装包——请自行构建。
> 上游的功能与文档仍以 [re-ovo/rikkahub](https://github.com/re-ovo/rikkahub) 为准，本文件描述的是**本分支**的行为。

## 🧭 这套系统由什么组成

```
手机 App  --HTTPS-->  反向代理(:443)  -->  配置下发服务(:3726)
手机 App  --SSH(:22)-->  远程工作区机器（可以和左边同一台）
```

| 组件 | 跑在哪 | 要不要你部署 |
| --- | --- | --- |
| **配置下发服务** | 你的机器上一个 Node 进程（`tools/config-server/`） | **要**，一个后台统一维护供应商、MCP、助手、技能和工作区 |
| **远程工作区（SSH）** | 任意一台开了 `sshd` 的机器，可以和上面同一台 | 要，只是开 SSH |
| **客户端内置 Web 服务** | 手机 App 自带的 Ktor 服务（8080 端口） | 不用，它长在 App 里 |

三者互不相干。第三个是上游功能，本分支默认关闭且已移除设置页入口，基本用不上；
前两个才是这个分支的重点。

## 🚀 快速开始

1. **部署配置下发服务**——按 [docs/deployment.md](docs/deployment.md) 从一台空机器开始：
   拉代码、起 Node 服务、套 HTTPS 反代、配 `TRUSTED_PROXIES`。
2. **把 App 指向你的服务端**——下发地址编译在 App 里
   （`RemoteConfigSchema.kt` 的 `REMOTE_CONFIG_ENDPOINT`），改这一行后重新构建；
   用户不需要填地址，也就没有「填错地址」这类问题。
3. **构建并安装**——`./gradlew assembleGithubDebug`，APK 在
   `app/build/outputs/apk/github/debug/`。
4. **签发识别码**——在管理页生成一个 6 位数字码发给用户，用户首次启动时在引导页输入，
   之后 App 自动同步这份配置。

## ✨ 本分支新增的能力

### 🏢 配置下发：一个后台统管所有手机

- 后台维护一份 JSON，App 在启动和回到前台时检查，距上次同步超过 6 小时拉一次；
  同步失败不影响使用，App 保持原有配置。
- 可下发七类内容：AI 供应商与模型、MCP 服务、助手、SSH 远程工作区、技能包、
  四个默认模型槽位（聊天/快速/翻译/OCR）、工具调度策略。
- 每条带 `locked` 标记：锁定项每次同步强制覆盖本地并标为「后台下发」，
  未锁定项保留用户自己改过的内容。
- **6 位用户识别码**：首位不为 0，等同凭据；缺失或无效一律 401，码过期返回 403。
  码有有效期（签发默认 90 天，剩余不足 30 天自动顺延，签发起最多 365 天），
  到期后需管理员在后台续期；删用户时该码立即作废且不会被再发给别人。
- **按用户覆盖**：后台可以为每人只写一份差异（按条目粒度，例如只换某个 MCP 的请求头），
  用户还能覆盖自己工作区的 SSH 用户名/密码/私钥。
- **管理页**：浏览器里用密码登录，分「概览 / AI 提供商 / 默认模型 / MCP 服务 / 技能库 /
  SSH 工作区 / 默认助手 / 用户」几栏；保存前按客户端协议校验，有问题直接拒绝，
  不会把坏配置推到手机上。
- **防护**：管理页走 HTTP Basic 认证并按 IP 限流；识别码试错有同 IP 与全局两层预算；
  只采信来自 `TRUSTED_PROXIES` 的代理头，避免伪造来源绕过限流。
- 服务端零第三方依赖，只用 Node 内置模块，管理页是手写 HTML/CSS/JS。

### 🖧 远程工作区：命令和文件跑在你自己服务器上

SSH 工作区的基础形态（账号密码或私钥、跳板机、主机指纹校验）是上游已有的能力，
本分支在其上补了下面这些：

- **稳定性增强**：一条连接最多同时开 6 个命令/终端通道，通道满了只会让新操作稍后重试，
  不会把别人正在用的连接踢掉；每 15 秒保活，连续 6 次无回应才判断线；空闲 10 分钟才断开。
- **后台下发工作区**：管理员配一次，所有人同步后自动出现在工作区列表里，不用各自填主机账号。
- **每人一个目录**：服务端按识别码给每人算一个子目录（如 `/srv/rikkahub/123456`），
  客户端首次使用时通过 SFTP 逐级创建（SSH 账号需对父目录有写权限），不需要管理员手工建目录。
- **每人自己的 SSH 凭据**：同一台机器上每个人用自己的账号登录，主机、端口、目录统一配置、
  个人改不动；覆盖的条目必须标记为强制覆盖，否则服务端直接拒绝保存。
- **助手默认绑定**下发的第一个可用工作区，聊天页里 AI 就能直接在服务器上跑命令、读写文件。
- 工作区生成的文件可以直接发回聊天，聊天里的附件也会自动同步到远端。

### 🧰 工具链：按需加载与代码模式

- **工具按需加载**：可用 MCP 工具超过阈值（默认 8 个）时，不再把全部工具说明塞进每次请求，
  只给模型 `search_tools` / `call_tool` / `annotate_tool` 三个固定入口，需要时再检索调用。
- **工作区代码模式**：助手绑定了就绪的工作区后，模型可以写 Python 或 Node.js 脚本，
  在脚本里批量编排工具、装依赖、把中间数据留在工作区，最后把文件直接发回聊天。
  同一会话里的多次执行默认复用同一个进程，空闲 5 分钟自动回收。
- **审批不可绕过**：脚本里调用需要审批的工具同样会暂停并弹出审批卡片；
  模型也可以一次提交多条写操作，生成一张批量确认卡片。
- 工具名大小写与分隔符兼容（`mcp__Finance__get_book`、`Finance/get_book`、短名都能命中），
  同名短名冲突时直接报错要求带服务器前缀，不盲猜。
- 工具入参按声明的 JSON Schema 自动归一化（数字写成字符串、布尔写成 `"true"` 等）；
  工具返回超过 32K 字符时完整内容落盘成工作区文件，聊天里只留摘要和路径。

### 💬 聊天页渲染

- **流式平滑吐字**：文字按每秒约 25~52 字的节奏吐出，每个新字在 260ms 内从半透明渐显到清晰，
  折行时不会出现半截字；生成结束后加速追平剩余内容，历史消息直接完整显示。
- 底部状态提示行独立出来，消息把屏幕铺满后自动吸附在输入框上方；
  普通工具只显示粗粒度阶段，不暴露思考内容，代码模式下则直接显示正在调用的工具与审批状态。
- **富文本卡片**（表格、公式、图表）先缓冲到完整，用同形状骨架铺垫至少 1 秒再原位淡入，
  无高度跳变、无二次闪烁；回复图片铺满宽度圆角展示，同样按顺序逐个出现。
- **Mermaid** 图铺满内容宽度、高度自适应，预览与导出按钮移到标题行右上角；
  导出的 PNG 去掉了水印，长流程图不再被压扁。
- 图片全屏预览新增分享按钮；助手消息显示本次回复耗时。

### 🎨 产品口径定制

- 应用显示名改为 **Work**；新增三套冷色主题（默认「冰川雾蓝」，主题共 10 套），AMOLED 暗色默认开启。
- **不预置任何供应商**：AI 供应商只能由后台下发或用户自行添加。
- **不再预置联网搜索**：内置 Bing 搜索已移除，搜索服务列表默认为空；
  联网搜索改由你自行添加的搜索服务（Exa、Tavily、Zhipu、LinkUp、Brave、Perplexity 等）
  或 MCP 服务提供。
- 整套更新检查已移除（不查新版本、不弹更新提醒）；仓库里保留了上游的定时构建与发布流水线，
  但加了仓库名门禁，在本仓库不会产出安装包，需要本地自行构建。
- 设置页与侧边栏精简：删掉赞助弹窗、记忆入口、聊天建议开关、消息导航按钮等一批开关，
  行为改为固定（代码块永远换行、聊天建议默认关闭）。

## 📦 功能总览

- 🎨 Material 3 Expressive 设计，10 套预设主题（含 3 套新增冷色主题）
- 📦 工作区：基于 proot 的 Linux 智能体环境（本地）与 SSH 远程工作区
- 🏢 配置下发：后台统管供应商、MCP、助手、技能、工作区与工具调度策略
- 📱 Phone Use：让 AI 读取屏幕并操作本机其它应用
- 🎬 媒体生成（图片、视频）
- 🔄 多种类型的供应商支持，自定义 API / URL / 模型（OpenAI、Google、Anthropic 兼容）
- 🖥️ 内置 Web 服务（上游功能，本分支默认关闭）
- 🛠️ MCP 与 Skills 支持
- 📝 Markdown 渲染（代码高亮、数学公式、表格、Mermaid）
- 🔍 搜索能力（Exa、Tavily、Zhipu、LinkUp、Brave、Perplexity 等，需自行添加）
- 🧩 Prompt 变量（模型名称、时间等）
- 🤳 二维码导出和导入供应商
- 🤖 智能体自定义
- 📝 AI 翻译
- 🌐 自定义 HTTP 请求头和请求体
- 💌 SillyTavern 角色卡导入

## 🔨 构建

本项目使用 [Android Studio](https://developer.android.com/studio) 开发。

```bash
./gradlew assembleGithubDebug    # GitHub 渠道 Debug APK
./gradlew assembleGithubRelease  # GitHub 渠道 Release APK
./gradlew bundlePlayRelease      # 上架 Google Play 的 AAB
./gradlew test                   # 所有模块的 JVM 单元测试
./gradlew lint                   # Android Lint
./gradlew spotlessApply          # 用 ktlint 格式化相对 origin/master 改动过的 Kotlin 文件
```

- App 有一个 `distribution` 维度的 product flavor：`github`（默认）和 `play`，共用同一个
  applicationId；渠道差异用 `BuildConfig.IS_PLAY_STORE` 判断（Play 版不提供外部存储挂载、
  不弹电池优化提示、禁用 Phone Use 屏幕操作能力）。
- 本分支只产出 **arm64-v8a** 的单个 APK，不做 ABI 拆包，x86_64 模拟器装不上。

> [!TIP]
> 构建需要 `app/google-services.json`；上游的发布工作流只在上游仓库触发，本分支请本地构建。

技术栈：

- [Kotlin](https://kotlinlang.org/)（开发语言）
- [Koin](https://insert-koin.io/)（依赖注入）
- [Jetpack Compose](https://developer.android.com/jetpack/compose)（UI 框架）
- [DataStore](https://developer.android.com/topic/libraries/architecture/datastore)（偏好数据存储）
- [Room](https://developer.android.com/training/data-storage/room)（数据库）
- [Coil](https://coil-kt.github.io/coil/)（图片加载）
- [Material 3 Expressive](https://m3.material.io/)（UI 设计）
- [Navigation 3](https://developer.android.com/guide/navigation/navigation-3)（导航）
- [Okhttp](https://square.github.com/okhttp/)（HTTP 客户端）
- [kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization)（JSON 序列化）

## 📚 文档索引

| 路径 | 内容 |
| --- | --- |
| **[docs/deployment.md](docs/deployment.md)** | **从零部署**：服务端、HTTPS、systemd/launchd、远程工作区、签发识别码 |
| [docs/remote-config.md](docs/remote-config.md) | 下发协议：字段含义、合并规则、用户覆盖、限流语义 |
| [docs/remote-config.example.json](docs/remote-config.example.json) | 一份完整的配置样例 |
| [tools/config-server/README.md](tools/config-server/README.md) | 配置下发后端的接口参考与运维细节 |
| [docs/references/chat-generation-pipeline.md](docs/references/chat-generation-pipeline.md) | 消息生成链路参考 |
| [terminal/README.md](terminal/README.md) | 终端模拟器内核及其与 `terminal-view` aar 的关系 |
| [AGENTS.md](AGENTS.md) | 仓库约定（贡献者与 agent 都看这份） |

## 📄 许可证

本项目基于 [GNU Affero General Public License v3.0](LICENSE)（AGPL-3.0）开源。

上游项目与致谢：[RikkaHub](https://github.com/re-ovo/rikkahub) 及 [RikkaHub 官网](https://rikka-ai.com)。
