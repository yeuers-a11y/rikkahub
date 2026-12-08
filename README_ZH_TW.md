<div align="center">
  <img src="docs/icon.png" alt="App 圖標" width="100" />
  <h1>RikkaHub · Work</h1>

  原生 Android LLM 聊天客戶端，可以對接你自己部署的後端 🤖💬

  [English](README.md) | 繁體中文 | [简体中文](README_ZH_CN.md)
</div>

<div align="center">
  <img src="docs/img/poster.png" alt="RikkaHub" width="800" />
</div>

> [!IMPORTANT]
> 本倉庫是 [RikkaHub](https://github.com/re-ovo/rikkahub) 的**自維護分支**，App 顯示名為 **Work**，
> 套件名仍是 `me.rerere.rikkahub`。本分支面向「自己部署後端、自己分發安裝包」的場景，
> 不接受 Pull Request，也不對外發布安裝包——請自行建置。
> 上游的功能與文件仍以 [re-ovo/rikkahub](https://github.com/re-ovo/rikkahub) 為準，本檔案描述的是**本分支**的行為。

## 🧭 這套系統由什麼組成

```
手機 App  --HTTPS-->  反向代理(:443)  -->  配置下發服務(:3726)
手機 App  --SSH(:22)-->  遠端工作區機器（可以和左邊同一台）
```

| 元件 | 跑在哪 | 要不要你部署 |
| --- | --- | --- |
| **配置下發服務** | 你的機器上一個 Node 程序（`tools/config-server/`） | **要**，一個後台統一維護供應商、MCP、助手、技能和工作區 |
| **遠端工作區（SSH）** | 任意一台開了 `sshd` 的機器，可以和上面同一台 | 要，只是開 SSH |
| **客戶端內建 Web 服務** | 手機 App 自帶的 Ktor 服務（8080 埠） | 不用，它長在 App 裡 |

三者互不相干。第三個是上游功能，本分支預設關閉且已移除設定頁入口，基本用不上；
前兩個才是這個分支的重點。

## 🚀 快速開始

1. **部署配置下發服務**——照 [docs/deployment.md](docs/deployment.md) 從一台空機器開始：
   拉程式碼、起 Node 服務、套 HTTPS 反代、設定 `TRUSTED_PROXIES`。
2. **把 App 指向你的服務端**——下發位址編譯在 App 裡
   （`RemoteConfigSchema.kt` 的 `REMOTE_CONFIG_ENDPOINT`），改這一行後重新建置；
   使用者不需要填位址，也就沒有「填錯位址」這類問題。
3. **建置並安裝**——`./gradlew assembleGithubDebug`，APK 在
   `app/build/outputs/apk/github/debug/`。
4. **簽發識別碼**——在管理頁產生一個 6 位數字碼發給使用者，使用者首次啟動時在引導頁輸入，
   之後 App 自動同步這份配置。

## ✨ 本分支新增的能力

### 🏢 配置下發：一個後台統管所有手機

- 後台維護一份 JSON，App 在啟動和回到前景時檢查，距上次同步超過 6 小時拉一次；
  同步失敗不影響使用，App 保持原有配置。
- 可下發七類內容：AI 供應商與模型、MCP 服務、助手、SSH 遠端工作區、技能套件、
  四個預設模型槽位（聊天/快速/翻譯/OCR）、工具調度策略。
- 每項帶 `locked` 標記：鎖定項每次同步強制覆蓋本機並標為「後台下發」，
  未鎖定項保留使用者自己改過的內容。
- **6 位使用者識別碼**：首位不為 0，等同憑證；缺少或無效一律 401，碼過期回傳 403。
  碼有有效期（簽發預設 90 天，剩餘不足 30 天自動順延，簽發起最多 365 天），
  到期後需管理員在後台續期；刪除使用者時該碼立即作廢且不會再發給別人。
- **依使用者覆寫**：後台可以為每人只寫一份差異（依項目粒度，例如只換某個 MCP 的請求標頭），
  使用者還能覆寫自己工作區的 SSH 使用者名稱/密碼/私鑰。
- **管理頁**：瀏覽器裡用密碼登入，分「概覽 / AI 供應商 / 預設模型 / MCP 服務 / 技能庫 /
  SSH 工作區 / 預設助手 / 使用者」幾欄；儲存前按用戶端協定驗證，有問題直接拒絕，
  不會把壞配置推到手機上。
- **防護**：管理頁走 HTTP Basic 驗證並按 IP 限流；識別碼試錯有同 IP 與全域兩層預算；
  只採信來自 `TRUSTED_PROXIES` 的代理標頭，避免偽造來源位址繞過限流。
- 服務端零第三方相依，只用 Node 內建模組，管理頁是手寫 HTML/CSS/JS。

### 🖧 遠端工作區：命令和檔案跑在你自己伺服器上

SSH 工作區的基本樣貌（帳號密碼或私鑰、跳板機、主機指紋校驗）來自上游，本分支補了下面這些：

- **穩定性強化**：一條連線最多同時開 6 個命令/終端通道，通道滿了只會讓新操作稍後重試，
  不會把別人正在用的連線踢掉；每 15 秒保活，連續 6 次無回應才判斷斷線；閒置 10 分鐘才斷線。
- **後台下發工作區**：管理員配一次，所有人同步後自動出現在工作區清單裡，不用各自填主機帳號。
- **每人一個目錄**：服務端依識別碼為每人算一個子目錄（如 `/srv/rikkahub/123456`），
  客戶端首次使用時透過 SFTP 逐級建立（SSH 帳號需對父目錄有寫入權限），不必管理員手工建目錄。
- **每人自己的 SSH 憑證**：同一台機器上每個人用自己的帳號登入，主機、埠號、目錄由後台統一配置、
  個人改不動；要覆寫的項目必須標記為強制覆寫，否則服務端直接拒絕儲存。
- **助手預設綁定**下發的第一個可用工作區，聊天頁裡 AI 就能直接在伺服器上跑命令、讀寫檔案。
- 工作區產生的檔案可以直接發回聊天，聊天裡的附件也會自動同步到遠端。

### 🧰 工具鏈：按需載入與程式碼模式

- **工具按需載入**：可用 MCP 工具超過門檻值（預設 8 個）時，不再把全部工具說明塞進每次請求，
  只給模型 `search_tools` / `call_tool` / `annotate_tool` 三個固定入口，需要時再檢索呼叫。
- **工作區程式碼模式**：助手綁定了就緒的工作區後，模型可以寫 Python 或 Node.js 指令碼，
  在指令碼裡批次編排工具、安裝相依套件、把中間資料留在工作區，最後把檔案直接發回聊天。
  同一場對話裡的多次執行預設重複使用同一個程序，閒置 5 分鐘自動回收。
- **審批不可繞過**：指令碼裡呼叫需要審批的工具同樣會暫停並彈出審批卡片；
  模型也可以一次提交多筆寫入操作，產生一張批次確認卡片。
- 工具名大小寫與分隔符相容（`mcp__Finance__get_book`、`Finance/get_book` 或短名都能命中），
  同名短名衝突時直接報錯要求帶伺服器前綴，不亂猜。
- 工具入參依宣告的 JSON Schema 自動正規化（數字寫成字串、布林寫成 `"true"` 等）；
  工具回傳超過 32K 字元時完整內容落地成工作區檔案，聊天裡只留摘要和路徑。

### 💬 聊天頁渲染

- **流式平滑吐字**：文字依每秒約 25~52 字的節奏吐出，每個新字在 260ms 內從半透明漸顯到清晰，
  折行時不會出現半截字；生成結束後加速追平剩餘內容，歷史訊息直接完整顯示。
- 底部狀態提示列獨立成一行，訊息鋪滿螢幕後自動吸附在輸入框上方；
  一般工具只顯示粗粒度階段，不曝露思考內容，程式碼模式下則直接顯示正在呼叫的工具與審批狀態。
- **富文字卡片**（表格、公式、圖表）先緩衝到完整，用同形狀骨架鋪墊至少 1 秒再原位淡入，
  無高度跳動、無二次閃爍；回覆圖片鋪滿寬度圓角展示，同樣依序逐個出現。
- **Mermaid** 圖鋪滿內容寬度、高度自適應，預覽與匯出按鈕移到標題列右上角；
  匯出的 PNG 去掉了浮水印，長流程圖不再被壓扁。
- 圖片全螢幕預覽新增分享按鈕；助手訊息顯示本次回覆耗時。

### 🎨 產品口徑客製

- 應用顯示名改為 **Work**；新增三套冷色主題（預設「冰川霧藍」，主題共 10 套），AMOLED 暗色預設開啟。
- **不預置任何供應商**：AI 供應商只能由後台下發或使用者自行新增。
- **不再預置網路搜尋**：內建 Bing 搜尋已移除，搜尋服務清單預設為空；
  網路搜尋改由你自行新增的搜尋服務（Exa、Tavily、Zhipu、LinkUp、Brave、Perplexity 等）
  或 MCP 服務提供。
- 整套更新檢查已移除（不查新版本、不彈更新提醒）；倉庫裡保留了上游的定時建置與發布流水線，
  但加了倉庫名門禁，在本倉庫不會產出安裝包，需要本地自行建置。
- 設定頁與側邊欄精簡：刪掉贊助彈窗、記憶入口、聊天建議開關、訊息導覽按鈕等一批開關，
  行為改為固定（程式碼區塊永遠換行、聊天建議預設關閉）。

## 📦 功能總覽

- 🎨 Material 3 Expressive 設計，10 套預設主題（含 3 套新增冷色主題）
- 📦 工作區：基於 proot 的 Linux 智能體環境（本地）與 SSH 遠端工作區
- 🏢 配置下發：後台統管供應商、MCP、助手、技能、工作區與工具調度策略
- 📱 Phone Use：讓 AI 讀取螢幕並操作本機其它應用
- 🎬 媒體生成（圖片、影片）
- 🔄 多種類型的供應商支援，自訂 API / URL / 模型（OpenAI、Google、Anthropic 相容）
- 🖥️ 內建 Web 服務（上游功能，本分支預設關閉）
- 🛠️ MCP 與 Skills 支援
- 📝 Markdown 渲染（程式碼高亮、數學公式、表格、Mermaid）
- 🔍 搜尋能力（Exa、Tavily、Zhipu、LinkUp、Brave、Perplexity 等，需自行新增）
- 🧩 Prompt 變數（模型名稱、時間等）
- 🤳 二維碼匯出和匯入供應商
- 🤖 智能體自訂
- 📝 AI 翻譯
- 🌐 自訂 HTTP 請求標頭和請求體
- 💌 SillyTavern 角色卡匯入

## 🔨 建置

本專案使用 [Android Studio](https://developer.android.com/studio) 開發。

```bash
./gradlew assembleGithubDebug    # GitHub 渠道 Debug APK
./gradlew assembleGithubRelease  # GitHub 渠道 Release APK
./gradlew bundlePlayRelease      # 上架 Google Play 的 AAB
./gradlew test                   # 所有模組的 JVM 單元測試
./gradlew lint                   # Android Lint
./gradlew spotlessApply          # 用 ktlint 格式化相對 origin/master 改動過的 Kotlin 檔案
```

- App 有一個 `distribution` 維度的 product flavor：`github`（預設）和 `play`，共用同一個
  applicationId；渠道差異用 `BuildConfig.IS_PLAY_STORE` 判斷（Play 版不提供外部儲存掛載、
  不彈電池最佳化提示、停用 Phone Use 螢幕操作能力）。
- 本分支只產出 **arm64-v8a** 的單一 APK，不做 ABI 拆包，x86_64 模擬器裝不上。

> [!TIP]
> 建置需要 `app/google-services.json`；上游的發布工作流只在上游倉庫觸發，本分支請自行建置。

技術堆疊：

- [Kotlin](https://kotlinlang.org/)（開發語言）
- [Koin](https://insert-koin.io/)（相依注入）
- [Jetpack Compose](https://developer.android.com/jetpack/compose)（UI 框架）
- [DataStore](https://developer.android.com/topic/libraries/architecture/datastore)（偏好資料儲存）
- [Room](https://developer.android.com/training/data-storage/room)（資料庫）
- [Coil](https://coil-kt.github.io/coil/)（圖片載入）
- [Material 3 Expressive](https://m3.material.io/)（UI 設計）
- [Navigation 3](https://developer.android.com/guide/navigation/navigation-3)（導覽）
- [Okhttp](https://square.github.com/okhttp/)（HTTP 用戶端）
- [kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization)（JSON 序列化）

## 📚 文件索引

| 路徑 | 內容 |
| --- | --- |
| **[docs/deployment.md](docs/deployment.md)** | **從零部署**：服務端、HTTPS、systemd/launchd、遠端工作區、簽發識別碼 |
| [docs/remote-config.md](docs/remote-config.md) | 下發協議：欄位含義、合併規則、使用者覆寫、限流語義 |
| [docs/remote-config.example.json](docs/remote-config.example.json) | 一份完整的配置樣例 |
| [tools/config-server/README.md](tools/config-server/README.md) | 配置下發後端的介面參考與維運細節 |
| [docs/references/chat-generation-pipeline.md](docs/references/chat-generation-pipeline.md) | 訊息生成鏈路參考 |
| [terminal/README.md](terminal/README.md) | 終端模擬器核心及其與 `terminal-view` aar 的關係 |
| [AGENTS.md](AGENTS.md) | 倉庫約定（貢獻者與 agent 都看這份） |

## 📄 許可證

本專案基於 [GNU Affero General Public License v3.0](LICENSE)（AGPL-3.0）開源。

上游專案與致謝：[RikkaHub](https://github.com/re-ovo/rikkahub) 及 [RikkaHub 官網](https://rikka-ai.com)。
