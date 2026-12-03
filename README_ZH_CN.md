<div align="center">
  <img src="docs/icon.png" alt="App 图标" width="100" />
  <h1>RikkaHub</h1>

一个原生 Android LLM 聊天客户端，支持切换不同的供应商进行聊天 🤖💬

[English](README.md) | [繁體中文](README_ZH_TW.md) | 简体中文

点击链接加入群聊 👉 [【RikkaHub】](https://qm.qq.com/q/I8MSU0FkOu)

</div>

<div align="center">
  <img src="docs/img/poster.png" alt="RikkaHub" width="800" />
</div>

## 🚀 下载

🔗 [前往官网下载](https://rikka-ai.com/download)（推荐）

🔗 [前往 Google Play 下载](https://play.google.com/store/apps/details?id=me.rerere.rikkahub)

> [!WARNING]
> RikkaHub 存在许多 fork 版本，fork 版本出现问题与 RikkaHub 无关，请谨慎使用 fork 版本，避免隐私泄露或者过度索要权限问题。

> [!NOTE]
> 本仓库是自维护分支。上面的下载链接指向上游项目；本分支的安装包在本地构建
> （见 [开发](#-开发)），配套的是你自己部署的后端（见 [自建部署](#-自建部署)）。

## ✨ 功能特色

- 🎨 现代化安卓 APP 设计（Material 3 Expressive / 预测性返回）
- 📦 工作区：基于 proot 的 Linux 智能体环境
- 🖧 远程工作区（SSH）：命令和文件都跑在自己服务器上
- 🏢 配置下发：后台统一维护供应商、MCP、助手和技能，推送到每台手机
- 📱 Phone Use：让 AI 操控手机
- 🎬 媒体生成（图片、视频）
- 🔄 多种类型的供应商支持，自定义 API / URL / 模型（目前支持 OpenAI、Google、Anthropic）
- 🖥️ Web 多端访问支持
- 🛠️ MCP 与 Skills 支持
- 📝 Markdown 渲染（支持代码高亮、数学公式、表格、Mermaid）
- 🔍 搜索功能（Exa、Tavily、Zhipu、LinkUp、Brave、Perplexity、..）
- 🧩 Prompt 变量（模型名称、时间等）
- 🤳 二维码导出和导入提供商
- 🤖 智能体自定义
- 🧠 基于文件的记忆
- 📝 AI 翻译
- 🌐 自定义 HTTP 请求头和请求体
- 💌 SillyTavern 角色卡导入

## 🏢 自建部署

这个分支支持把后端换成**你自己的**：一个服务统一维护基线配置（AI 供应商、MCP 服务、默认助手、
技能、SSH 工作区），下发给每台手机，每个人拿到自己的凭据。

```
手机 App  --HTTPS-->  反向代理(:443)  -->  配置下发服务(:3726)
手机 App  --SSH(:22)-->  远程工作区机器（可以和左边同一台）
```

配置下发服务是一个零依赖的 Node.js 服务，代码在 [`tools/config-server/`](tools/config-server/)。
它自带一个小管理页，用来维护供应商、MCP 服务、用户和工作区，
并对外提供一份 JSON，客户端定时拉取。

| 文档 | 内容 |
| --- | --- |
| **[docs/deployment.md](docs/deployment.md)** | **从这里开始**——从空机器开始部署：服务端、HTTPS、systemd/launchd、远程工作区、签发识别码 |
| [docs/remote-config.md](docs/remote-config.md) | 下发协议：字段含义、合并规则、用户覆盖、限流语义 |
| [docs/remote-config.example.json](docs/remote-config.example.json) | 一份完整的配置样例 |
| [tools/config-server/README.md](tools/config-server/README.md) | 服务端接口参考与运维细节 |

上手前有两件事值得先知道：

- **下发地址编译在 App 里**（`RemoteConfigSchema.kt` 的 `REMOTE_CONFIG_ENDPOINT`）。
  换成自己的地址后重新构建即可；用户不需要填地址，也就没有「填错地址」这类问题。
- **App 里还自带一个 Web 服务**（Ktor，8080 端口），把聊天界面暴露给同一局域网的其它设备。
  它和配置下发服务是两回事，不需要部署，详见 `docs/deployment.md` 的「客户端内置 Web 服务」一节。

## 📚 文档索引

| 路径 | 内容 |
| --- | --- |
| [docs/](docs/) | 部署指南、下发协议、生成流程参考 |
| [tools/config-server/](tools/config-server/) | 配置下发后端（Node.js，零依赖） |
| [AGENTS.md](AGENTS.md) | 仓库约定（贡献者与 agent 都看这份） |
| [terminal/README.md](terminal/README.md) | 终端模拟器内核及其与 `terminal-view` aar 的关系 |

## ✨ 开发

> [!IMPORTANT]
> 本项目不接受 Pull Request（PR）。

本项目使用 [Android Studio](https://developer.android.com/studio) 开发。

构建命令：

```bash
./gradlew assembleGithubDebug    # GitHub 渠道 Debug APK
./gradlew assembleGithubRelease  # GitHub 渠道 Release APK（每日构建用）
./gradlew bundlePlayRelease      # 上架 Google Play 的 AAB
./gradlew test                   # 所有模块的 JVM 单元测试
./gradlew lint                   # Android Lint
./gradlew spotlessApply          # 用 ktlint 格式化相对 origin/master 改动过的 Kotlin 文件
```

App 有一个 `distribution` 维度的 product flavor：`github`（默认）和 `play`，共用同一个 applicationId。
渠道差异用 `BuildConfig.IS_PLAY_STORE` 判断（Play 版不检查更新、不显示更新提醒）。

> [!TIP]
> 你需要在 `app` 文件夹下添加 `google-services.json` 文件才能构建应用。
> 上游的发布工作流只在上游仓库触发，本分支需要本地构建。

技术栈文档:

- [Kotlin](https://kotlinlang.org/) (开发语言)
- [Koin](https://insert-koin.io/) (依赖注入)
- [Jetpack Compose](https://developer.android.com/jetpack/compose) (UI 框架)
- [DataStore](https://developer.android.com/topic/libraries/architecture/datastore?hl=zh-cn#preferences-datastore) (
  偏好数据存储)
- [Room](https://developer.android.com/training/data-storage/room) (数据库)
- [Coil](https://coil-kt.github.io/coil/) (图片加载)
- [Material 3 Expressive](https://m3.material.io/) (UI 设计)
- [Navigation 3](https://developer.android.com/guide/navigation/navigation-3) (导航)
- [Okhttp](https://square.github.com/okhttp/) (HTTP 客户端)
- [kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization) (Json序列化)

## 💖 赞助商

| 赞助商 | 介绍 |
|:---:|:---|
| <img src="docs/sponsors/sta1n.png" alt="STA1N API" width="50" /><br /><b><a href="https://sta1n.ai">STA1N API🍪</a></b> | 感谢<a href="https://sta1n.ai">STA1N API</a>对本项目的赞助！主营 RP 的站。 |
| <img src="docs/sponsors/api-mart.png" alt="APIMart" width="50" /><br /><b><a href="https://go.apimart.ai/gh-rikkahub">APIMart</a></b> | 感谢 APIMart 赞助了本项目！APIMart 是专注 AI 图片/视频生成的低价 API 平台，GPT-Image-2 低至 $0.006/张，1 美元可出图 160+ 张。图片、视频一套异步 API 通吃，提交任务拿 ID、回调取结果，跑批万张不超时、换模型不改代码。按量付费、无月费，通过<a href="https://go.apimart.ai/gh-rikkahub">此注册链接</a>注册即可开用。 |
| <img src="docs/sponsors/ztest.png" alt="真测 ztest.ai" width="50" /><br /><b><a href="https://ztest.ai">真测 ztest.ai</a></b> | 感谢<a href="https://ztest.ai">真测 ztest.ai</a>对本项目的赞助！真测 ztest.ai 是一个 AI 中转站模型检测平台，检测结果数据全公开，23 项探针覆盖协议、身份、能力、内容完整性、安全性、性能六大维度，交叉印证识别伪造与降级。作为独立第三方验证平台，实时监测 AI 中转站的模型真实性、响应质量与服务可用性。 |
| <img src="docs/sponsors/maru.png" alt="MaruCode" width="50" /><br /><b><a href="https://api.muteki.site/register?aff=Rikkahub&promo=Rikkahub">MaruCode</a></b> | <b><a href="https://api.muteki.site/register?aff=Rikkahub&promo=Rikkahub">MaruCode</a></b> 是一家偶尔做做慈善的小破站 API，自营号池，主要提供 Codex、Claude Code、GPT Image 等主流模型，支持 Websocket 协议，明码标价(Codex 0.25x, CC 1.5x)，透明汇率(1:1)，<a href="https://images-2.muteki.site">生图工作台🖼️</a> |
| <img src="docs/sponsors/naapi.png" alt="钠API" width="50" /><br /><b><a href="https://naapi.cc/register?aff=rikkahub">钠API</a></b> | 感谢<a href="https://naapi.cc/register?aff=rikkahub">钠API 钠API</a>对本项目的赞助！NaAPI 是一个兼容 OpenAI 的 LLM 网关，以优惠价格提供 OpenAI、Anthropic、Google 等 300+ 模型访问。一个 base URL 加一个 key 即可接入；多线路冗余、自动故障切换，长链路 SSE 不中断；按量付费、充值额度 1:1，无订阅、无隐藏加价。 |

## 💰 捐赠

* [Ko-fi](https://ko-fi.com/reovodev)
* [爱发电](https://afdian.com/a/reovo)

## ⭐ Star History

如果喜欢这个项目，请给个 Star ⭐

<a href="https://www.star-history.com/?type=date&repos=re-ovo%2Frikkahub">
 <picture>
   <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/chart?repos=re-ovo/rikkahub&type=date&theme=dark&legend=top-left&sealed_token=sYstWeq7LkzQQViTjK0MYlvvA_qkfuwjOxOqgbRpLUZZwok5rO6LXhpVL7Mq-q3o89BfKpzE7g66BCy18H6eiqTsD8czD0J-HejLqmHy-npcvCTHu11wZw" />
   <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/chart?repos=re-ovo/rikkahub&type=date&theme=light&legend=top-left&sealed_token=sYstWeq7LkzQQViTjK0MYlvvA_qkfuwjOxOqgbRpLUZZwok5rO6LXhpVL7Mq-q3o89BfKpzE7g66BCy18H6eiqTsD8czD0J-HejLqmHy-npcvCTHu11wZw" />
   <img alt="Star History Chart" src="https://api.star-history.com/chart?repos=re-ovo/rikkahub&type=date&theme=light&legend=top-left&sealed_token=sYstWeq7LkzQQViTjK0MYlvvA_qkfuwjOxOqgbRpLUZZwok5rO6LXhpVL7Mq-q3o89BfKpzE7g66BCy18H6eiqTsD8czD0J-HejLqmHy-npcvCTHu11wZw" />
 </picture>
</a>

## 📄 许可证

本项目基于 [GNU Affero General Public License v3.0](LICENSE) (AGPL-3.0) 开源。
