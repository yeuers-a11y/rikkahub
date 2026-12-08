<div align="center">
  <img src="docs/icon.png" alt="App Icon" width="100" />
  <h1>RikkaHub · Work</h1>

  A native Android LLM chat client that talks to a backend you run yourself 🤖💬

  [简体中文](README_ZH_CN.md) | [繁體中文](README_ZH_TW.md) | English
</div>

<div align="center">
  <img src="docs/img/poster.png" alt="RikkaHub" width="800" />
</div>

> [!IMPORTANT]
> This repository is a **self-maintained fork** of [RikkaHub](https://github.com/re-ovo/rikkahub).
> The app is displayed as **Work**; the applicationId is still `me.rerere.rikkahub`.
> The branch targets people who deploy their own backend and build their own APK —
> it takes no pull requests and publishes no builds. Upstream behaviour is documented in
> [re-ovo/rikkahub](https://github.com/re-ovo/rikkahub); this file describes **this branch**.

## 🧭 What the system is made of

```
phone app  --HTTPS-->  reverse proxy(:443)  -->  config server(:3726)
phone app  --SSH(:22)-->  remote workspace host (can be the same machine)
```

| Component | Where it runs | Do you deploy it |
| --- | --- | --- |
| **Config server** | A Node process on your machine (`tools/config-server/`) | **Yes** — one backend owns providers, MCP servers, assistants, skills and workspaces |
| **Remote workspace (SSH)** | Any machine with `sshd`; can be the same one | Yes — just open SSH |
| **Built-in web server** | A Ktor server inside the app (port 8080) | No — it ships with the app |

The three are unrelated. The third one is an upstream feature: it is off by default here and its
settings entry was removed, so it is rarely used. The first two are the point of this branch.

## 🚀 Getting started

1. **Deploy the config server** — follow [docs/deployment.md](docs/deployment.md) from an empty
   machine: clone, start the Node service, put it behind an HTTPS reverse proxy, set
   `TRUSTED_PROXIES`.
2. **Point the app at your server** — the endpoint is compiled into the app
   (`REMOTE_CONFIG_ENDPOINT` in `RemoteConfigSchema.kt`); change that one line and rebuild.
   Users never type a URL, so there is no class of "wrong address" bugs.
3. **Build and install** — `./gradlew assembleGithubDebug`; the APK lands in
   `app/build/outputs/apk/github/debug/`.
4. **Issue user codes** — generate a 6-digit code in the admin page and hand it to the user.
   They type it on the onboarding screen on first launch, and the app syncs the configuration
   from then on.

## ✨ What this branch adds

### 🏢 Config push: one backend for every phone

- The backend keeps one JSON document. The app checks on launch and whenever it returns to the
  foreground and pulls it when more than 6 hours have passed since the last sync. A failed sync
  changes nothing; the app keeps its current configuration.
- Seven kinds of content can be pushed: AI providers and models, MCP servers, assistants, SSH
  remote workspaces, skill packages, the four default model slots (chat / fast / translate / OCR),
  and the tool scheduling strategy.
- Every entry carries a `locked` flag: locked entries overwrite the local copy on every sync and
  are marked as backend-managed, unlocked ones keep whatever the user changed.
- **6-digit user codes**: the first digit is not 0, and the code is a credential — a missing or
  invalid code always returns 401, an expired one returns 403. Codes expire (90 days by default,
  auto-extended when less than 30 days remain, hard-capped at 365 days from issue) and need an
  admin to renew them; deleting a user revokes their code immediately and prevents it from being
  issued to somebody else.
- **Per-user overrides**: the backend can store a per-user difference (per entry, for example
  only replacing the headers of one MCP server), and users may override the SSH username,
  password or private key of their own workspace.
- **Admin page**: log in with a password in the browser, with sections for overview, AI
  providers, default models, MCP servers, skills, SSH workspaces, assistants and users. Saves are
  validated against the client protocol and rejected with reasons, so a broken configuration is
  never pushed to a phone.
- **Protection**: the admin page sits behind HTTP Basic auth with per-IP rate limiting; code
  guessing is bounded by both a per-IP and a global budget; proxy headers are only trusted from
  `TRUSTED_PROXIES`, so a forged source address cannot bypass the limits.
- The server has zero third-party dependencies — Node built-ins only — and the admin page is
  hand-written HTML/CSS/JS.

### 🖧 Remote workspace: commands and files run on your own server

The basic shape of the SSH workspace (password or key auth, jump hosts, host key pinning) comes
from upstream. This branch adds:

- **Stability**: one connection serves at most 6 command/terminal channels at a time. When the
  channels are full, new operations retry a moment later instead of kicking somebody else off;
  keepalives run every 15 seconds and a connection is only considered dead after 6 unanswered
  probes; idle connections close after 10 minutes.
- **Backend-pushed workspaces**: configure one in the admin page and it appears on every phone
  after a sync — nobody has to type host and account details.
- **One directory per person**: the server computes a subdirectory per code (for example
  `/srv/rikkahub/123456`); the client creates it level by level over SFTP on first use, so the
  SSH account needs write access to the parent directory and no manual setup is required.
- **Their own SSH credentials**: everyone may log into the same machine with their own account.
  Host, port and directory are fixed centrally and cannot be overridden per user; an overridden
  entry has to be flagged as forced, otherwise the server refuses to save it.
- **Assistants bind automatically** to the first enabled pushed workspace, so the AI can run
  commands and touch files on the server right inside a chat.
- Files produced in a workspace can be sent back into the chat, and attachments sent in the chat
  are synced to the remote side automatically.

### 🧰 Tooling: on-demand loading and code mode

- **On-demand tools**: once more than a threshold of MCP tools is available (8 by default), the
  full tool descriptions are no longer sent with every request. The model gets three fixed
  entries — `search_tools` / `call_tool` / `annotate_tool` — and looks tools up on demand.
- **Workspace code mode**: when an assistant has a ready workspace, the model can write a Python
  or Node.js script that orchestrates tools in bulk, installs dependencies, keeps intermediate data
  in the workspace and sends the resulting files back into the chat. Consecutive runs in one
  conversation reuse the same process, which is recycled after 5 idle minutes.
- **Approvals cannot be bypassed**: tools that need approval also pause inside a script and raise
  an approval card; the model can also stage several write operations for a single batch
  confirmation.
- Tool names match regardless of case and separators (`mcp__Finance__get_book`,
  `Finance/get_book` or the short name all resolve); a short name that is ambiguous raises an
  error asking for the server prefix instead of guessing.
- Tool arguments are normalised against the declared JSON Schema (numbers written as strings,
  booleans written as `"true"`, and so on); tool output beyond 32K characters is written to a
  workspace file and only a summary plus the path stays in the chat.

### 💬 Chat rendering

- **Smooth streaming**: text arrives at roughly 25–52 characters per second and each new
  character fades in from semi-transparent over 260ms, so wrapped lines never show half a
  character. The remaining text is caught up faster once generation ends, and history renders
  instantly with no animation.
- The status line sits on its own row and settles on top of the input box when the messages fill
  the screen. Ordinary tools are reported as coarse phases without exposing reasoning content,
  while code mode shows the tool being called and the approval state.
- **Rich cards** (tables, formulas, charts) are buffered until complete, previewed with a
  skeleton of the same shape for at least 1 second and then faded in place — no height jumps, no
  second flicker. Reply images fill the width with rounded corners and appear one after another.
- **Mermaid** diagrams fill the content width with adaptive height; the preview and export
  buttons moved to the top right of the code header. Exported PNGs no longer carry a watermark and
  long flowcharts are no longer squashed.
- The full-screen image preview gained a share button, and assistant messages show how long the
  reply took.

### 🎨 Product defaults

- The app is displayed as **Work**; three cool-toned themes were added (default: "Glacier
  Slate", 10 themes in total) and AMOLED dark mode is on by default.
- **No built-in providers**: AI providers come from the backend or from the user.
- **No built-in web search**: the built-in Bing search was removed and the search service list
  starts empty. Web search is provided by the search services you add yourself (Exa, Tavily,
  Zhipu, LinkUp, Brave, Perplexity, …) or by an MCP server.
- The whole update check was removed (no version lookups, no update prompts). The upstream
  scheduled build and release workflows are still in the repository, but they are gated on the
  upstream repository name, so they produce no artefacts here — build the APK yourself.
- Settings and the sidebar were slimmed down: the sponsor popup, the memory entry, the chat
  suggestion switch, the message navigation button and a batch of other switches are gone, and
  the behaviour is now fixed (code blocks always wrap, chat suggestions are off by default).

## 📦 Feature overview

- 🎨 Material 3 Expressive design with 10 preset themes (including 3 new cool-toned ones)
- 📦 Workspaces: a proot-based Linux agent environment (local) and SSH remote workspaces
- 🏢 Config push: one backend for providers, MCP, assistants, skills, workspaces and tool policy
- 📱 Phone Use: the AI reads the screen and operates your other apps
- 🎬 Media generation (images and video)
- 🔄 Multiple provider types, custom API / URL / models (OpenAI, Google, Anthropic compatible)
- 🖥️ Built-in web server (upstream feature, off by default here)
- 🛠️ MCP and Skills support
- 📝 Markdown rendering (code highlighting, formulas, tables, Mermaid)
- 🔍 Search capabilities (Exa, Tavily, Zhipu, LinkUp, Brave, Perplexity, … — add them yourself)
- 🧩 Prompt variables (model name, time, …)
- 🤳 QR code export and import for providers
- 🤖 Agent customization
- 📝 AI translation
- 🌐 Custom HTTP request headers and bodies
- 💌 SillyTavern character card import

## 🔨 Building

The project is developed with [Android Studio](https://developer.android.com/studio).

```bash
./gradlew assembleGithubDebug    # GitHub-channel debug APK
./gradlew assembleGithubRelease  # GitHub-channel release APK
./gradlew bundlePlayRelease      # AAB for Google Play
./gradlew test                   # JVM unit tests for all modules
./gradlew lint                   # Android Lint
./gradlew spotlessApply          # ktlint-format Kotlin files changed vs origin/master
```

- The app has a `distribution` product flavor: `github` (default) and `play`. They share the same
  applicationId; channel differences are decided by `BuildConfig.IS_PLAY_STORE` (the Play build
  offers no external storage mounting, shows no battery optimisation prompt and disables the
  Phone Use screen control).
- This branch produces a single **arm64-v8a** APK with no ABI splits, so it cannot be installed on
  x86_64 emulators.

> [!TIP]
> Building needs `app/google-services.json`. Upstream release workflows only run on the upstream
> repository, so build locally.

Technology stack:

- [Kotlin](https://kotlinlang.org/) (language)
- [Koin](https://insert-koin.io/) (dependency injection)
- [Jetpack Compose](https://developer.android.com/jetpack/compose) (UI)
- [DataStore](https://developer.android.com/topic/libraries/architecture/datastore) (preferences)
- [Room](https://developer.android.com/training/data-storage/room) (database)
- [Coil](https://coil-kt.github.io/coil/) (image loading)
- [Material 3 Expressive](https://m3.material.io/) (design)
- [Navigation 3](https://developer.android.com/guide/navigation/navigation-3) (navigation)
- [Okhttp](https://square.github.com/okhttp/) (HTTP client)
- [kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization) (JSON)

## 📚 Documentation

| Path | Contents |
| --- | --- |
| **[docs/deployment.md](docs/deployment.md)** | **Start here** — deploy from an empty machine: server, HTTPS, systemd/launchd, remote workspace, issuing user codes |
| [docs/remote-config.md](docs/remote-config.md) | Push protocol: fields, merge rules, per-user overrides, rate limiting |
| [docs/remote-config.example.json](docs/remote-config.example.json) | A complete sample configuration |
| [tools/config-server/README.md](tools/config-server/README.md) | Server API reference and operational notes |
| [docs/references/chat-generation-pipeline.md](docs/references/chat-generation-pipeline.md) | Reference for the message generation pipeline |
| [terminal/README.md](terminal/README.md) | Terminal emulator core and its relation to the `terminal-view` aar |
| [AGENTS.md](AGENTS.md) | Repository conventions for contributors and agents |

## 📄 License

This project is licensed under the [GNU Affero General Public License v3.0](LICENSE) (AGPL-3.0).

Upstream project and credits: [RikkaHub](https://github.com/re-ovo/rikkahub) and the
[RikkaHub website](https://rikka-ai.com).
