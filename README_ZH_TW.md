<div align="center">
  <img src="docs/icon.png" alt="App 圖標" width="100" />
  <h1>RikkaHub</h1>

一個原生 Android LLM 聊天客戶端，支持切換不同的供應商進行聊天 🤖💬

點擊加入我們的Discord伺服器 👉 [【RikkaHub】](https://discord.gg/9weBqxe5c4)

[English](README.md) | 繁體中文 | [简体中文](README_ZH_CN.md)

</div>

<div align="center">
  <img src="docs/img/poster.png" alt="RikkaHub" width="800" />
</div>

## 🚀 下載

🔗 [前往官網下載](https://rikka-ai.com/download)（推薦）

🔗 [前往 Google Play 下載](https://play.google.com/store/apps/details?id=me.rerere.rikkahub)

> [!WARNING]
> RikkaHub 存在許多 fork 版本，fork 版本出現問題與 RikkaHub 無關，請謹慎使用 fork 版本，避免隱私洩露或者過度索要權限問題。

> [!NOTE]
> 本倉庫是自維護分支。上面的下載連結指向上游專案；本分支的安裝包在本地建置
> （見 [開發](#-開發)），配套的是你自己部署的後端（見 [自建部署](#-自建部署)）。

## ✨ 功能特色

- 🎨 現代化安卓 APP 設計（Material 3 Expressive / 預測性返回）
- 📦 工作區：基於 proot 的 Linux 智能體環境
- 🖧 遠端工作區（SSH）：命令和檔案都跑在自己伺服器上
- 🏢 配置下發：後台統一維護供應商、MCP、助手和技能，下發到每台手機
- 📱 Phone Use：讓 AI 操控手機
- 🎬 媒體生成（圖片、影片）
- 🔄 多種類型的供應商支持，自定義 API / URL / 模型（目前支援 OpenAI、Google、Anthropic）
- 🖥️ Web 多端存取支援
- 🛠️ MCP 與 Skills 支援
- 📝 Markdown 渲染（支援程式碼高亮、數學公式、表格、Mermaid）
- 🔍 搜尋功能（Exa、Tavily、Zhipu、LinkUp、Brave、Perplexity、..）
- 🧩 Prompt 變數（模型名稱、時間等）
- 🤳 二維碼匯出和匯入提供商
- 🤖 智能體自訂
- 🧠 基於檔案的記憶
- 📝 AI翻譯
- 🌐 自定義HTTP請求頭和請求體
- 💌 SillyTavern 角色卡匯入

## 🏢 自建部署

這個分支支援把後端換成**你自己的**：一個服務統一維護基線配置（AI 供應商、MCP 服務、預設助手、
技能、SSH 工作區），下發到每台手機，每個人拿到自己的憑證。

```
手機 App  --HTTPS-->  反向代理(:443)  -->  配置下發服務(:3726)
手機 App  --SSH(:22)-->  遠端工作區機器（可以和左邊同一台）
```

配置下發服務是一個零依賴的 Node.js 服務，程式碼在 [`tools/config-server/`](tools/config-server/)。
它自帶一個小管理頁，用來維護供應商、MCP 服務、使用者和工作區，
並對外提供一份 JSON，客戶端定時拉取。

| 文件 | 內容 |
| --- | --- |
| **[docs/deployment.md](docs/deployment.md)** | **從這裡開始**——從空機器開始部署：服務端、HTTPS、systemd/launchd、遠端工作區、簽發識別碼 |
| [docs/remote-config.md](docs/remote-config.md) | 下發協議：欄位含義、合併規則、使用者覆蓋、限流語義 |
| [docs/remote-config.example.json](docs/remote-config.example.json) | 一份完整的配置樣例 |
| [tools/config-server/README.md](tools/config-server/README.md) | 服務端介面參考與維運細節 |

動手前有兩件事值得先知道：

- **下發地址編譯在 App 裡**（`RemoteConfigSchema.kt` 的 `REMOTE_CONFIG_ENDPOINT`）。
  換成自己的地址後重新建置即可；使用者不需要填地址，也就沒有「填錯地址」這類問題。
- **App 裡還自帶一個 Web 服務**（Ktor，8080 埠），把聊天介面暴露給同一區域網的其他裝置。
  它和配置下發服務是兩回事，不需要部署，詳見 `docs/deployment.md` 的「客戶端內建 Web 服務」一節。

## 📚 文件索引

| 路徑 | 內容 |
| --- | --- |
| [docs/](docs/) | 部署指南、下發協議、生成流程參考 |
| [tools/config-server/](tools/config-server/) | 配置下發後端（Node.js，零依賴） |
| [AGENTS.md](AGENTS.md) | 倉庫約定（貢獻者與 agent 都看這份） |
| [terminal/README.md](terminal/README.md) | 終端模擬器核心及其與 `terminal-view` aar 的關係 |

## ✨ 開發

> [!IMPORTANT]
> 本項目不接受 Pull Request（PR）。

本項目使用[Android Studio](https://developer.android.com/studio)開發。

建置命令：

```bash
./gradlew assembleGithubDebug    # GitHub 渠道 Debug APK
./gradlew assembleGithubRelease  # GitHub 渠道 Release APK（每日建置用）
./gradlew bundlePlayRelease      # 上架 Google Play 的 AAB
./gradlew test                   # 所有模組的 JVM 單元測試
./gradlew lint                   # Android Lint
./gradlew spotlessApply          # 用 ktlint 格式化相對 origin/master 改動過的 Kotlin 檔案
```

App 有一個 `distribution` 維度的 product flavor：`github`（預設）和 `play`，共用同一個 applicationId。
渠道差異用 `BuildConfig.IS_PLAY_STORE` 判斷（Play 版不檢查更新、不顯示更新提醒）。

> [!TIP]
> 你需要在 `app` 資料夾下添加 `google-services.json` 檔案才能建置應用。
> 上游的發布工作流只在上游倉庫觸發，本分支需要本地建置。

技術棧文檔:

- [Kotlin](https://kotlinlang.org/) (開發語言)
- [Koin](https://insert-koin.io/) (依賴注入)
- [Jetpack Compose](https://developer.android.com/jetpack/compose) (UI 框架)
- [DataStore](https://developer.android.com/topic/libraries/architecture/datastore?hl=zh-cn#preferences-datastore) (
  偏好數據存儲)
- [Room](https://developer.android.com/training/data-storage/room) (數據庫)
- [Coil](https://coil-kt.github.io/coil/) (圖片加載)
- [Material 3 Expressive](https://m3.material.io/) (UI 設計)
- [Navigation 3](https://developer.android.com/guide/navigation/navigation-3) (導航)
- [Okhttp](https://square.github.com/okhttp/) (HTTP 客戶端)
- [kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization) (Json序列化)

## 💖 贊助商

| 贊助商 | 介紹 |
|:---:|:---|
| <img src="docs/sponsors/sta1n.png" alt="STA1N API" width="50" /><br /><b><a href="https://sta1n.ai">STA1N API🍪</a></b> | 感謝<a href="https://sta1n.ai">STA1N API</a>對本專案的贊助！主營 RP 的站。 |
| <img src="docs/sponsors/api-mart.png" alt="APIMart" width="50" /><br /><b><a href="https://go.apimart.ai/gh-rikkahub">APIMart</a></b> | 感謝 APIMart 贊助了本專案！APIMart 是專注 AI 圖片/影片生成的低价 API 平台，GPT-Image-2 低至 $0.006/張，1 美元可出圖 160+ 張。圖片、影片一套非同步 API 通吃，提交任務拿 ID、回呼取結果，批次生成萬張不逾時、換模型不改程式碼。按量付費、無月費，透過<a href="https://go.apimart.ai/gh-rikkahub">此註冊連結</a>註冊即可開始使用。 |
| <img src="docs/sponsors/ztest.png" alt="真测 ztest.ai" width="50" /><br /><b><a href="https://ztest.ai">真测 ztest.ai</a></b> | 感謝<a href="https://ztest.ai">真测 ztest.ai</a>對本專案的贊助！真测 ztest.ai 是一個 AI 中轉站模型檢測平台，檢測結果數據全公開，23 項探針覆蓋協議、身份、能力、內容完整性、安全性、效能六大維度，交叉印證識別偽造與降級。作為獨立第三方驗證平台，即時監測 AI 中轉站的模型真實性、回應品質與服務可用性。 |
| <img src="docs/sponsors/maru.png" alt="MaruCode" width="50" /><br /><b><a href="https://api.muteki.site/register?aff=Rikkahub&promo=Rikkahub">MaruCode</a></b> | <b><a href="https://api.muteki.site/register?aff=Rikkahub&promo=Rikkahub">MaruCode</a></b> 是一家偶爾做做慈善的小破站 API，自營號池，主要提供 Codex、Claude Code、GPT Image 等主流模型，支援 Websocket 協議，明碼標價(Codex 0.25x, CC 1.5x)，透明匯率(1:1)，<a href="https://images-2.muteki.site">生图工作台🖼️</a> |
| <img src="docs/sponsors/naapi.png" alt="鈉API" width="50" /><br /><b><a href="https://naapi.cc/register?aff=rikkahub">鈉API</a></b> | 感謝<a href="https://naapi.cc/register?aff=rikkahub">鈉API 鈉API</a>對本專案的贊助！NaAPI 是一個相容 OpenAI 的 LLM 閘道，以優惠價格提供 OpenAI、Anthropic、Google 等 300+ 模型存取。一個 base URL 加一個 key 即可接入；多線路冗餘、自動故障切換，長鏈路 SSE 不中斷；按量付費、儲值額度 1:1，無訂閱、無隱藏加價。 |

## 💰 捐贈

* [Ko-fi](https://ko-fi.com/reovodev)
* [愛發電](https://afdian.com/a/reovo)

## ⭐ Star History

如果喜歡這個項目，請給個Star ⭐

<a href="https://www.star-history.com/?type=date&repos=re-ovo%2Frikkahub">
 <picture>
   <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/chart?repos=re-ovo/rikkahub&type=date&theme=dark&legend=top-left&sealed_token=sYstWeq7LkzQQViTjK0MYlvvA_qkfuwjOxOqgbRpLUZZwok5rO6LXhpVL7Mq-q3o89BfKpzE7g66BCy18H6eiqTsD8czD0J-HejLqmHy-npcvCTHu11wZw" />
   <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/chart?repos=re-ovo/rikkahub&type=date&theme=light&legend=top-left&sealed_token=sYstWeq7LkzQQViTjK0MYlvvA_qkfuwjOxOqgbRpLUZZwok5rO6LXhpVL7Mq-q3o89BfKpzE7g66BCy18H6eiqTsD8czD0J-HejLqmHy-npcvCTHu11wZw" />
   <img alt="Star History Chart" src="https://api.star-history.com/chart?repos=re-ovo/rikkahub&type=date&theme=light&legend=top-left&sealed_token=sYstWeq7LkzQQViTjK0MYlvvA_qkfuwjOxOqgbRpLUZZwok5rO6LXhpVL7Mq-q3o89BfKpzE7g66BCy18H6eiqTsD8czD0J-HejLqmHy-npcvCTHu11wZw" />
 </picture>
</a>

## 📄 許可證

本項目基於 [GNU Affero General Public License v3.0](LICENSE) (AGPL-3.0) 開源。
