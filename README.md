<div align="center">
  <img src="docs/icon.png" alt="App Icon" width="100" />
  <h1>RikkaHub</h1>

A native Android LLM chat client that supports switching between different providers for
conversations 🤖💬

Click to join our Discord server 👉 [【RikkaHub】](https://discord.gg/9weBqxe5c4)

[简体中文](README_ZH_CN.md) | [繁體中文](README_ZH_TW.md) | English
</div>

<div align="center">
  <img src="docs/img/poster.png" alt="RikkaHub" width="800" />
</div>

## 🚀 Download

🔗 [Download from Website](https://rikka-ai.com/download) (Recommended)

🔗 [Download from Google Play](https://play.google.com/store/apps/details?id=me.rerere.rikkahub)

> [!WARNING]
> There are many forked versions of RikkaHub. Issues with forks are unrelated to RikkaHub, so please use forks with caution to avoid privacy leaks or excessive permission requests.

> [!NOTE]
> This is a self-maintained fork. The store links above point at the upstream project; builds from
> this branch are made locally (see [Development](#-development)) and are meant to be used with a
> backend you run yourself (see [Self-hosted deployment](#-self-hosted-deployment)).

## ✨ Features

- 🎨 Material 3 Expressive design
- 📦 Workspace: a proot-based Linux agent environment
- 🖧 Remote workspace over SSH: run the agent's shell and files on your own server
- 🏢 Remote config push: one backend ships providers, MCP servers, assistants and skills to every phone
- 📱 Phone Use: let the AI operate your phone
- 🎬 Media generation (image and video)
- 🔄 Multiple AI Provider Support: custom API / URL / models (all OpenAI, Google, Anthropic compatible api)
- 🖥️ Web access for multi-platform use
- 🛠️ MCP and Skills support
- 📝 Markdown Rendering (with code highlighting, Latex formulas, tables, Mermaid)
- 🔍 Search capabilities (Exa, Tavily, Zhipu, LinkUp, Brave, Perplexity, etc.)
- 🧩 Prompt variables (model name, time, etc.)
- 🤳 QR code export and import for providers
- 🤖 Agent customization
- 🧠 File-based memory
- 📝 AI Translation
- 🌐 Custom HTTP request headers and request bodies
- 💌 Silly Tavern character card import

## 🏢 Self-hosted deployment

This fork can run against **your own backend**: one service maintains the baseline
configuration (AI providers, MCP servers, default assistants, skills, SSH workspaces) and
pushes it to every phone, each user getting their own credentials.

```
phone app  --HTTPS-->  reverse proxy(:443)  -->  config server(:3726)
phone app  --SSH(:22)-->  remote workspace host (can be the same machine)
```

The config server is a zero-dependency Node.js service that lives in
[`tools/config-server/`](tools/config-server/). It ships a small admin page for editing
providers, MCP servers, users and workspaces, and serves one JSON document that the app
polls.

| Document | What it covers |
| --- | --- |
| **[docs/deployment.md](docs/deployment.md)** | **Start here** — deploy from an empty machine: server, HTTPS, systemd/launchd, remote workspace, issuing user codes |
| [docs/remote-config.md](docs/remote-config.md) | Wire protocol: fields, merge rules, per-user overrides, rate limiting |
| [docs/remote-config.example.json](docs/remote-config.example.json) | A complete sample configuration |
| [tools/config-server/README.md](tools/config-server/README.md) | Server API reference and operational notes |

Two things worth knowing before you start:

- **The push URL is compiled into the app** (`REMOTE_CONFIG_ENDPOINT` in
  `RemoteConfigSchema.kt`). Point it at your own server and rebuild — users never type
  a URL, so there is no class of "wrong address" bugs.
- **The app also has its own built-in web server** (Ktor, port 8080) that exposes the
  chat UI to other devices on the same LAN. It is unrelated to the config server and
  needs no deployment; see the *Web服务器* section of `docs/deployment.md`.

## 📚 Documentation

| Path | Contents |
| --- | --- |
| [docs/](docs/) | Deployment guide, push protocol, pipeline reference |
| [tools/config-server/](tools/config-server/) | The config-push backend (Node.js, zero dependencies) |
| [AGENTS.md](AGENTS.md) | Repository conventions for contributors and agents |
| [terminal/README.md](terminal/README.md) | Terminal emulator core and its relation to the `terminal-view` aar |

## ✨ Development

> [!IMPORTANT]
> This project does not accept pull requests (PRs).

This project is developed using [Android Studio](https://developer.android.com/studio).

Build commands:

```bash
./gradlew assembleGithubDebug    # GitHub-channel debug APK
./gradlew assembleGithubRelease  # GitHub-channel release APK (used by daily builds)
./gradlew bundlePlayRelease      # AAB for Google Play
./gradlew test                   # JVM unit tests for all modules
./gradlew lint                   # Android Lint
./gradlew spotlessApply          # ktlint-format Kotlin files changed vs origin/master
```

The app has a `distribution` product flavor: `github` (default) and `play`. They share the
same applicationId; channel differences are decided by `BuildConfig.IS_PLAY_STORE`
(the Play build skips update checks and update prompts).

> [!TIP]
> You need a `google-services.json` file at the `app` folder to build the app.
> The upstream release workflows only run on the upstream repository, so build locally.

Technology stack documentation:

- [Kotlin](https://kotlinlang.org/) (Development language)
- [Koin](https://insert-koin.io/) (Dependency Injection)
- [Jetpack Compose](https://developer.android.com/jetpack/compose) (UI framework)
- [DataStore](https://developer.android.com/topic/libraries/architecture/datastore) (Preference data
  storage)
- [Room](https://developer.android.com/training/data-storage/room) (Database)
- [Coil](https://coil-kt.github.io/coil/) (Image loading)
- [Material 3 Expressive](https://m3.material.io/) (UI design)
- [Navigation 3](https://developer.android.com/guide/navigation/navigation-3) (Navigation)
- [Okhttp](https://square.github.com/okhttp/) (HTTP client)
- [kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization) (JSON serialization)

## 💖 Sponsors

| Sponsor | Description |
|:---:|:---|
| <img src="docs/sponsors/sta1n.png" alt="STA1N API" width="50" /><br /><b><a href="https://sta1n.ai">STA1N API🍪</a></b> | 感谢<a href="https://sta1n.ai">STA1N API</a>对本项目的赞助！STA1N API 是一家专注于 RP（角色扮演）的 API 提供商。 |
| <img src="docs/sponsors/api-mart.png" alt="APIMart" width="50" /><br /><b><a href="https://go.apimart.ai/gh-rikkahub">APIMart</a></b> | Thanks to APIMart for sponsoring this project! APIMart is a low-cost API platform for AI image & video generation — GPT-Image-2 from $0.006/image, 160+ images per dollar. One async API covers image & video: submit a task, get an ID, fetch results by polling or callback. Batch tens of thousands of images without timeouts, switch models without changing code. Pay-as-you-go, no monthly fee — <a href="https://go.apimart.ai/gh-rikkahub">sign up here</a> to get started. |
| <img src="docs/sponsors/ztest.png" alt="真测 ztest.ai" width="50" /><br /><b><a href="https://ztest.ai">真测 ztest.ai</a></b> | 感谢<a href="https://ztest.ai">真测 ztest.ai</a>对本项目的赞助！真测 ztest.ai 是一个 AI 中转站模型检测平台，检测结果数据全公开，23 项探针覆盖协议、身份、能力、内容完整性、安全性、性能六大维度，交叉印证识别伪造与降级。作为独立第三方验证平台，实时监测 AI 中转站的模型真实性、响应质量与服务可用性。 |
| <img src="docs/sponsors/maru.png" alt="MaruCode" width="50" /><br /><b><a href="https://api.muteki.site/register?aff=Rikkahub&promo=Rikkahub">MaruCode</a></b> | <b><a href="https://api.muteki.site/register?aff=Rikkahub&promo=Rikkahub">MaruCode</a></b> 是一家偶尔做做慈善的小破站 API，自营号池，主要提供 Codex、Claude Code、GPT Image 等主流模型，支持 Websocket 协议，明码标价(Codex 0.25x, CC 1.5x), 透明汇率(1:1),<a href="https://images-2.muteki.site">生图工作台🖼️</a> |
| <img src="docs/sponsors/naapi.png" alt="NaAPI 钠API" width="50" /><br /><b><a href="https://naapi.cc/register?aff=rikkahub">NaAPI 钠API</a></b> | 感谢<a href="https://naapi.cc/register?aff=rikkahub">NaAPI 钠API</a>对本项目的赞助！NaAPI 是一个兼容 OpenAI 的 LLM 网关，以优惠价格稳定提供 OpenAI、Anthropic、Google 等厂商的 300+ 款模型。只需一个 Base URL 和一个 Key 即可接入；多线路冗余、自动故障切换，长链路 SSE 不中断；严格按量付费，充值 1:1，无需订阅，无隐藏加价。 |

## 💰 Donate

* [Ko-fi](https://ko-fi.com/reovodev)
* [爱发电](https://afdian.com/a/reovo)

## ⭐ Star History

If you like this project, please give it a star ⭐

<a href="https://www.star-history.com/?type=date&repo=re-ovo%2Frikkahub">
 <picture>
   <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/chart?repos=re-ovo/rikkahub&type=date&theme=dark&legend=top-left&sealed_token=sYstWeq7LkzQQViTjK0MYlvvA_qkfuwjOxOqgbRpLUZZwok5rO6LXhpVL7Mq-q3o89BfKpzE7g66BCy18H6eiqTsD8czD0J-HejLqmHy-npcvCTHu11wZw" />
   <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/chart?repos=re-ovo/rikkahub&type=date&theme=light&legend=top-left&sealed_token=sYstWeq7LkzQQViTjK0MYlvvA_qkfuwjOxOqgbRpLUZZwok5rO6LXhpVL7Mq-q3o89BfKpzE7g66BCy18H6eiqTsD8czD0J-HejLqmHy-npcvCTHu11wZw" />
   <img alt="Star History Chart" src="https://api.star-history.com/chart?repos=re-ovo/rikkahub&type=date&theme=light&legend=top-left&sealed_token=sYstWeq7LkzQQViTjK0MYlvvA_qkfuwjOxOqgbRpLUZZwok5rO6LXhpVL7Mq-q3o89BfKpzE7g66BCy18H6eiqTsD8czD0J-HejLqmHy-npcvCTHu11wZw" />
 </picture>
</a>

## 📄 License

This project is licensed under the [GNU Affero General Public License v3.0](LICENSE) (AGPL-3.0).
