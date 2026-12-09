# 按需加载工具与代码模式优化详细设计方案

> 适用仓库：`rikkahub-自维护分支`  
> 涉及模块：`OnDemandTools`、`ToolParameterHints`、`ChatToolFactory`、`CodeModeTool`、`CodeModeBridge`、`ToolHarnessUIs`、`WorkspaceRepository`、`Settings` / `RemoteConfigSchema`

## 1. 背景与设计目标

当前版本已经完成了按需加载（`search_tools` / `call_tool` / `annotate_tool`）与工作区代码模式（`code_execute`，基于 fd 3/4 JSON-RPC 桥接 Python 3 / Node.js）的基础闭环，包括 Prompt Cache 稳定性、同 Server 样板剥离、`load_artifact`、`.py_packages` 隔离、结构化 `ToolError` 与取消/超时强杀清理。

本方案聚焦消除影响实际使用体验的 **5 个核心结构性断层**：

1. **多跳往返税**：`<available_mcp_tools>` 仅列工具短名，模型即使看中目标工具也要先查 schema、再查依赖、再调用，动辄消耗 2~3 轮 LLM 推理。
2. **代码内盲写参数**：`search_tools` 被排除在 `code_execute` 之外，脚本中途需要查其他工具 schema 时必须中断报错回到 LLM 再查一轮。
3. **无状态冷启动**：每次 `code_execute` 均重启全新进程，变量与 `import` 全部丢失，探索式数据分析需反复拉取数据或手动落盘缓存。
4. **审批红线硬断层**：脚本内调用任何 `needsApproval == true` 的工具直接返回 `approval_required` 并打断流程，批量写操作被迫退化为多轮单次 `call_tool`。
5. **执行期黑盒与输出断层**：脚本运行期间无实时进度；生成的图片/文件无法一步交付；远程 SSH 工作区下大输出绕过 32KB 截断保护。

### 1.1 架构红线（Non-Negotiables）

- **Prompt Cache 零破坏**：L0 目录增强、Pinned 工具清单与运行时探测结果均按确定性排序且在会话内静态不变，绝不在对话中途改写 `tools` 数组或系统提示词前缀。
- **审批红线不可绕过**：所有 `needsApproval == true` 的工具在单次调用、批量调用、代码模式中均严格遵循 fail-closed 原则，无法静默绕过。
- **全环境平滑降级**：兼容本地 PRoot、远程 SSH、无工作区、仅 Python / 仅 Node、老版本远程配置后台。

### 1.2 三层渐进式工具调度架构（Progressive Tool Harness）

| 层级 | 名称 | 核心职责 | 典型耗时/轮次 |
| --- | --- | --- | --- |
| **L0** | 静态目录层 | Pinned 高频核心工具直出顶层；其余延迟工具以确定性极简签名展示在 `<available_mcp_tools>` | 0 次检索，直接调用 |
| **L1** | 按需发现层 | `search_tools` 依赖自动展开 + 紧凑签名（省 60%~75% token）；`call_tool` 批量并发；前置校验与零命中自动别名沉淀 | 1 跳完成发现与调用 |
| **L2** | 有状态代码编排层 | 会话级常驻 REPL Worker + RPC v2（代码内只读自省、流式进度、富媒体直出、挂起审批与批量提案） | 1~2 轮完成复杂多步分析与批量写入 |

---

## 2. Phase 1（P0）：按需加载工具深度优化

涉及文件：
- `app/src/main/java/me/rerere/rikkahub/data/ai/tools/OnDemandTools.kt`
- `app/src/main/java/me/rerere/rikkahub/data/ai/tools/ToolParameterHints.kt`
- `app/src/main/java/me/rerere/rikkahub/data/ai/tools/ChatToolFactory.kt`
- `app/src/main/java/me/rerere/rikkahub/data/datastore/Settings.kt`
- `app/src/main/java/me/rerere/rikkahub/data/remote/config/RemoteConfigSchema.kt`

### 2.1 L0 目录升级：确定性极简类型签名

改造 `IndexedCatalog.IndexedEntry` 与 `buildDeferredCatalogPrompt`：

1. **预计算字段**：在 `IndexedCatalog.IndexedEntry` 中增加 `compactSignature: String`。
2. **渲染规则**：`shortName(req1*, req2*, opt1?) [access <- deps]`
   - 必填参数（`required` 中声明且在 `properties` 中存在）加 `*` 后缀；可选参数加 `?` 后缀。
   - 若参数总数 $> 5$，展示所有必填参数，再按属性名升序补足至 4 个，末尾附 `+N`。
   - 访问标记：`[R]`（`READ_ONLY`）、`[W]`（`MUTATING`）、`[W!]`（`DESTRUCTIVE` 或 `requiresApproval`），`UNKNOWN` 省略。
   - 依赖标记：若 `dependencies` 非空，追加 `<- dep1, dep2`（最多 2 个）。
3. **示例输出**：
   ```xml
   <available_mcp_tools>
     <server name="Finance">list_books() [R], search_vouchers(book_id*, query?, limit?) [R &lt;- list_books], delete_voucher(id*) [W!]</server>
   </available_mcp_tools>
   ```
4. **预算与降级**：
   - 当 `deferredEntries.size <= 100` 且渲染结果总字符数 $\le 4000$ 时启用签名版；否则自动回退至现有纯短名格式。
   - 仅依赖静态元数据（server 名、工具名、schema、annotations、持久化 metadata），严格升序排序，保证字节级稳定。

### 2.2 `search_tools`：依赖链自动展开 + `compact` 签名模式

#### 参数扩展
- `detail`: 扩展枚举为 `"summary" | "compact" | "full"`。
  - `query` 检索默认 `"summary"`；
  - `names` 精确拉取默认 `"compact"`；
  - 模型需要完整原始 JSON Schema 时可显式传 `"full"`。
- `include_dependencies`: `boolean`（`names` 查询默认 `true`，`query` 查询默认 `false`）。

#### 依赖递归解析
在 `searchCatalog` 精确名称匹配阶段后执行：
1. 对命中的目标条目提取 `buildMergedDependencies(entry, localMetadata)`。
2. 执行 BFS 展开，最大深度 `2`，使用 `visited: MutableSet<String>` 防止循环依赖。
3. 解析优先级：同 `server` 下精确短名 → `resolveEntryWithCaseInsensitive`。
4. 展开出的前置依赖工具追加至结果列表，附加字段 `"includedAsDependencyOf": ["mcp__Finance__search_vouchers"]`。
5. 依赖工具不受 `read_only=true` 过滤静默丢弃，但显式保留 `mutating` / `requiresApproval` 标记。

#### `compact` Schema 渲染器
新增 `formatCompactSchema(schema: InputSchema?): CompactSchemaView`：
```kotlin
internal data class CompactSchemaView(
    val signature: String,            // 例: "(book_id: string, status?: \"draft\"|\"posted\" = \"draft\", limit?: int)"
    val paramNotes: Map<String, String>, // 仅保留有 description / enum / 嵌套结构的字段，每条 <= 100 chars
)
```
相比直接吐出 `InputSchema.Obj`，token 体积减少 **60%~75%**，且直接贴合 Python / JS 调用形式。

### 2.3 Pinned 高频核心工具直出 + `call_tool` 批量并发

#### 配置扩展（向后兼容）
```kotlin
// ToolHarnessConfig / RemoteConfigSchema 中均为可选字段，缺省为空
val pinnedTools: List<String> = emptyList(),          // 支持 "mcp__server__tool" / "server/tool" / "server/*"
val synonymMap: Map<String, List<String>> = emptyMap() // 服务端可下发的跨语言/领域词典扩展
```
- `ChatToolFactory.assembleChatTools` 中，命中 `pinnedTools` 的 MCP 工具标记 `deferred = false`，按工具名升序直接放入顶层 `tools` 数组；剩余工具继续走按需加载。

#### `call_tool` 批量并发模式
- 新增可选参数 `calls: Array<{ name: string, arguments?: object }>`（上限 `10` 条，与单次 `name`/`arguments` 互斥）。
- **审批门控**：`needsApproval` 检查 `calls` 全部条目；任一条目 `needsApproval == true` 或无法解析时整体 fail-closed 返回 `true`（或在 `execute` 中拒绝含需审批项的混合批量，提示单独调用审批工具）。
- **并发语义**：使用 `coroutineScope { calls.map { async { ... } }.awaitAll() }` 并发执行，按输入顺序返回：
  ```json
  {
    "batch": true,
    "results": [
      { "name": "mcp__Finance__list_books", "ok": true, "result": { ... } },
      { "name": "mcp__Finance__list_periods", "ok": false, "error": "..." }
    ]
  }
  ```

### 2.4 参数前置校验升级（`ToolParameterHints.kt`）

新增 `validateTopLevelArguments(schema: InputSchema?, args: JsonObject): List<ArgumentIssue>`，覆盖三类高频参数错误：

1. **缺失必填**：沿用现有规则（在 `properties` 中声明且无非 null `default`）。
2. **未知字段拼写纠错**：当 `properties` 非空且 `additionalProperties != true` 时，对未知 key 计算 Levenshtein 距离（$\le 2$）或归一化名称（忽略大小写与 `_`/`-`）匹配，输出精确建议：
   `Unknown parameter 'bookId'. Did you mean 'book_id'?`
3. **枚举与基础类型拦截**：
   - 字段声明 `enum` 且实参不在合法集合中 → 返回合法枚举列表；
   - 明显类型冲突（期望 `integer` / `number` / `boolean` / `array` / `object`，实际传入不兼容 JSON 类型）→ 拦截并附带 `buildMinimalParameterExample(schema)`。

### 2.5 零命中自动别名沉淀

在 `createOnDemandTools` 作用域内维护轻量环形缓冲 `recentMisses`（最多保留最近 3 条）：
```kotlin
private data class MissedQuery(
    val query: String,
    val tokens: List<String>,
    val matchedNames: Set<String>,
    val timestampMs: Long,
)
```
- **触发条件**：当模型刚执行过一次 `search_tools(query=Q)` 且 `matchedTotal == 0`（或目标工具不在前 3 名），紧接着通过 `search_tools(names=...)` 或 `call_tool` 成功调用工具 `T`（时间窗口 $\le 3$ 分钟）。
- **自动沉淀**：提取 `Q` 中的有效关键词（过滤 `GENERIC_TAG_STOPWORDS`、单字符、纯数字），与工具 `T` 现有 `tags` 去重合并（遵守 `MAX_LOCAL_TAGS = 15` 上限），在后台协程调用 `onUpdateToolMetadata` 持久化，无需消耗主模型额外一轮调用 `annotate_tool`。

### 2.6 全环境大输出截断闭环（`ChatToolFactory.kt`）

替换当前仅对 `rootfs == true` 生效的截断逻辑，按运行环境分三档处理超过 `MAX_TOOL_OUTPUT_CHARS`（32KB）的输出：

| 环境 | 处理策略 | 返回给模型的提示 |
| --- | --- | --- |
| 本地 Rootfs 工作区 | 写入 `/tool_outputs/<uuid>.txt` | 返回路径 + 4KB 预览 + `cat`/`grep` 及 `code_execute` 读取提示 |
| 远程 SSH 工作区 | 写入 `<workspaceDir>/.code_mode_cache/tool_outputs/<uuid>.txt` | 返回远程路径 + 4KB 预览 + `code_execute` 读取示例 |
| 无工作区 | 合法 JSON 做**结构化采样截断**（保留顶层 keys、数组 `totalCount`、前 3 条 + 末 1 条）；非 JSON 保留头 6KB + 尾 2KB | 显式标注总字符数与已截断范围，防止撑爆上下文 |

---

## 3. Phase 2（P1）：代码模式流式交互、代码内自省与富媒体直出

涉及文件：
- `app/src/main/java/me/rerere/rikkahub/data/ai/tools/CodeModeBridge.kt`
- `app/src/main/java/me/rerere/rikkahub/data/ai/tools/CodeModeTool.kt`
- `app/src/main/java/me/rerere/rikkahub/ui/components/message/tools/ToolHarnessUIs.kt`
- `app/src/main/java/me/rerere/rikkahub/data/repository/WorkspaceRepository.kt`

### 3.1 JSON-RPC v2 帧协议规范

保持 `RPC_FRAME_PREFIX = "__RIKKAHUB_RPC__:"` 与 fd 3/4 通道不变，向后兼容 v1 帧：

#### 脚本 → 宿主（fd 3）
```jsonc
// 1. 工具调用（新增单次超时与只读重试选项）
{"type": "call", "id": 1, "name": "mcp__Finance__list_books", "args": {}, "timeoutMs": 30000, "retries": 1}

// 2. 代码内只读自省（不计入 maxToolCalls 配额）
{"type": "inspect", "id": 2, "op": "search", "query": "凭证", "servers": ["Finance"], "readOnly": true, "detail": "compact"}
{"type": "inspect", "id": 3, "op": "describe", "names": ["mcp__Finance__search_vouchers"], "includeDependencies": true}

// 3. 实时进度推送（无须宿主回包）
{"type": "progress", "message": "正在核对 3 月流水", "current": 3, "total": 12}

// 4. 富媒体/文件直出
{"type": "emit", "id": 4, "kind": "image", "path": "charts/cashflow.png", "caption": "2026年3月现金流趋势"}

// 5. 批量写操作提案（P2 使用）
{"type": "stage", "id": 5, "name": "mcp__Finance__create_voucher", "args": {...}, "summary": "补记3月银行手续费"}

// 6. 执行完成
{"type": "done", "execId": "e1", "ok": true, "stdout": "...", "result": {...}, "stagedActions": [...]}
```

#### 宿主 → 脚本（fd 4）
```jsonc
// 1. 初始化 / 常驻 Worker 派发新脚本
{"type": "init", "code": "...", "maxStdoutChars": 65536, "builtinTools": [...]}
{"type": "exec", "execId": "e2", "code": "...", "maxStdoutChars": 65536}

// 2. 统一响应帧（用于 call / inspect / emit / stage）
{"type": "response", "id": 1, "ok": true, "json": {...}}
{"type": "response", "id": 1, "ok": false, "error": "...", "errorCode": "invalid_arguments", "hint": "..."}
```

### 3.2 代码内只读自省 API

在 `CodeModeTool` 中注入共享的 `IndexedCatalog` 与 `liveMetadata`，Python / JS 引导脚本新增全局辅助函数：

- **Python**：
  - `search_tools(query="", names=None, servers=None, read_only=False, detail="compact", limit=15)`
  - `describe_tool(name, include_dependencies=True)`
  - `mcp.<server>.<tool>.schema()`（在 `_make_tool_fn` 返回的函数对象上挂载 `.schema` 方法）
- **JavaScript**：
  - `await searchTools({ query, names, servers, readOnly, detail, limit })`（别名 `search_tools`）
  - `await describeTool(name, { includeDependencies: true })`（别名 `describe_tool`）
  - `await mcp.<server>.<tool>.schema()`

宿主侧收到 `inspect` 帧后直接查询内存 `IndexedCatalog`，毫秒级返回，不消耗 `MAX_TOOL_CALLS_PER_RUN` 配额，也不污染对话历史。

### 3.3 流式进度与 UI 实时卡片（`ToolHarnessUIs.kt`）

1. **实时状态结构**：
   ```kotlin
   internal data class CodeModeLiveState(
       val currentTool: String? = null,
       val currentToolStartedAtMs: Long? = null,
       val progressMessage: String? = null,
       val progressCurrent: Int? = null,
       val progressTotal: Int? = null,
       val completedCalls: List<CodeModeToolTrace> = emptyList(),
   )
   ```
2. **推送与节流**：`CodeModeBridge.execute` 接受 `onLiveState: ((CodeModeLiveState) -> Unit)?`，在收到 `call` 开始/完成或 `progress` 帧时更新内存态（150ms 节流合并），仅驱动当前消息卡片的内存 `StateFlow` 刷新，不触发频繁写库。
3. **UI 展示**：`CodeExecuteToolUI.Summary` 在 `context.loading == true` 时：
   - 顶部显示当前状态行（如 `正在调用 Finance / monthly_detail · 已执行 4 次工具` 或脚本上报的 `正在核对 3 月流水 (3/12)`）；
   - 下方实时渲染已完成工具的 `ToolTagChip`（带耗时与 ✓/✕）。

### 3.4 富媒体与文件原生直出（`show_image` / `emit_file`）

- **SDK API**：
  - Python：`show_image(path, caption=None)` / `emit_file(path, caption=None)`
  - JS：`await showImage(path, caption)` / `await emitFile(path, caption)`
- **宿主校验与处理**：
  1. 将 `path` 基于当前 `cwd` 解析为规范化绝对路径，校验必须位于 `workspaceDir` 之内（拦截 `..` 路径穿越与符号链接逃逸）；
  2. `kind == "image"`：校验文件存在且大小 $\le 10\text{MB}$、扩展名为常见图片格式（`png`/`jpg`/`jpeg`/`webp`/`gif`），拉取至应用缓存目录并构造 `UIMessagePart.Image` 加入 `extraParts`；
  3. `kind == "file"`：校验文件大小 $\le 50\text{MB}$，构造附件交付 Part 加入 `extraParts`；
  4. 返回 `{"ok": true, "emitted": true, "path": "..."}` 给脚本，避免模型结束后再多调一轮 `workspace_send_file`。

### 3.5 环境预探测缓存 + JS 并发对齐 + 单次调用护栏

1. **运行时预探测（`WorkspaceRepository`）**：
   - 工作区 `READY` 时执行一次轻量探测并按 `workspaceId` 缓存：
     ```kotlin
     data class WorkspaceRuntimeCapabilities(
         val hasPython3: Boolean,
         val pythonVersion: String? = null,
         val hasNode: Boolean,
         val nodeVersion: String? = null,
         val installedPyPackages: Set<String> = emptySet(), // 探测 pandas/numpy/openpyxl/matplotlib/requests 等
     )
     ```
   - `buildCodeModeSystemPrompt` 注入已确认的可用运行时与已装包集合（避免模型无谓调用 `pip_install`）；若 `hasPython3 == false && hasNode == true`，自动将默认语言提示切为 `javascript`。
2. **Node SDK 限流并发器**：
   - 在 `NODE_BOOTSTRAP` 中注入 `callToolsParallel(calls, { concurrency = 8, returnErrors = false } = {})`（别名 `call_tools_parallel`），用有界并发池（上限 16）替代无节制 `Promise.all`。
3. **单次工具调用超时与只读重试**：
   - `handleToolCall` 为单次内部调用设置独立 `withTimeout(callTimeoutMs)`（默认 `30_000L`，不超过脚本剩余总超时）。
   - 若请求指定 `retries > 0`（上限 `2`）且目标工具判定为 `READ_ONLY`，在遇到 `timeout` 或 `network_error` 时自动指数退避重试（300ms → 900ms）。

---

## 4. Phase 3（P2）：会话级常驻 REPL Worker 与审批流打通

涉及文件：
- `app/src/main/java/me/rerere/rikkahub/data/ai/tools/CodeModeSessionManager.kt`（新增）
- `app/src/main/java/me/rerere/rikkahub/data/ai/tools/CodeModeBridge.kt`
- `app/src/main/java/me/rerere/rikkahub/data/ai/tools/CodeModeTool.kt`
- `app/src/main/java/me/rerere/rikkahub/ui/components/message/tools/ToolHarnessUIs.kt`

### 4.1 会话级常驻 REPL Worker（`CodeModeSessionManager`）

#### 会话模型
```kotlin
internal data class CodeModeSessionKey(
    val conversationId: Uuid,
    val workspaceId: String,
    val language: CodeModeLanguage,
    val cwd: String,
)
```
- `CodeModeSessionManager` 维护 `ConcurrentHashMap<CodeModeSessionKey, ManagedWorker>`。
- 每个 `ManagedWorker` 持有 `WorkspaceProcess`、专属 `Mutex`（保证同一会话内 `exec` 严格串行，防止管道串帧）、`lastUsedAtMs` 与 `stderr` 采集线程。

#### Worker 持久化执行循环
- **Python**：
  - 维持跨轮共享的 `env` 字典与后台 `_reader_loop` 线程；
  - 主循环持续等待 `exec` 帧：收到后截断归零 stdout 临时文件（`os.ftruncate(1, 0); os.lseek(1, 0, os.SEEK_SET)`），执行本次 `ast.parse` + `exec` + 末行 `eval`，完成后发 `done` 帧但不退出进程。
- **Node.js**：
  - 使用 `vm.createContext(sandbox)` 维护持久上下文；
  - 每次收到 `exec` 帧先清空 stdout 临时文件，再通过 `vm.runInContext` 运行异步包装脚本并发送 `done` 帧。

#### 参数与容错生命周期
- `code_execute` 新增可选参数：`stateful: boolean = true`、`reset: boolean = false`。
- **超时/取消自愈**：单次执行超时或用户取消时，立即 `forceClose()` 销毁该 `ManagedWorker` 并从池中移除；下次调用透明拉起新进程，并在返回体中注入 `"sessionReset": true, "resetReason": "previous_timeout_or_cancel"`，提醒模型内存变量已重建。
- **空闲回收**：后台协程每 60 秒扫描一次，超过 `5 分钟` 无活动的 Worker 自动 `forceClose()`；对话销毁时主动释放对应 `conversationId` 下的全部 Worker。

### 4.2 审批流打通：可暂停计时器 + 双模式审批

#### 基础组件：可暂停超时计时器（`PausableDeadline`）
替换 `CodeModeBridge.execute` 中固定的 `withTimeoutOrNull(timeoutMillis)`：
- 维护剩余执行预算 `remainingMs`；
- 进入等待用户审批时调用 `pause()` 冻结倒计时，用户做出决定后调用 `resume()` 继续扣除剩余预算，避免用户阅读审批弹窗期间误触发脚本超时。

#### 模式 A：RPC 挂起式实时审批（适合后续逻辑依赖写操作返回值）
```kotlin
enum class CodeModeApprovalDecision {
    ALLOW_ONCE,
    ALLOW_FOR_SCRIPT,
    DENY,
}
```
1. `handleToolCall` 检测到 `tool.needsApproval(args) == true`；
2. 检查本轮脚本的 `scriptApprovedTools: MutableSet<String>`，若已授权则直接放行；
3. 若宿主未注入 `requestApproval` 回调，沿用现有 fail-closed 返回 `approval_required`；
4. 若已注入回调：暂停 `PausableDeadline` → 弹出审批卡片（标明「由代码模式触发」、目标工具名与格式化参数，支持勾选「本次脚本内允许该工具」）→ 恢复计时器：
   - `ALLOW_ONCE`：执行本次调用；
   - `ALLOW_FOR_SCRIPT`：加入本轮白名单并执行；
   - `DENY`：返回 `rpcError(code = "user_rejected", message = "User denied tool execution")`，脚本可通过 `except ToolError` 捕获并继续处理其余逻辑。

#### 模式 B：`stage_action` 批量提案（适合“分析后批量写入 N 条”）
1. **脚本侧**：提供 `stage_action(name, args, summary="")`（JS：`await stageAction(name, args, summary)`）。
2. **宿主校验**：收到 `stage` 帧后校验工具存在性与 `validateTopLevelArguments`，校验通过即追加至 `stagedActions` 列表并立即返回 `{"staged": true, "index": idx}`，脚本零阻塞跑完。
3. **UI 批量确认卡片**：`CodeModeExecutionResult` 新增 `stagedActions: List<StagedToolAction>`。`CodeExecuteToolUI` 在结果底部渲染批量审批面板：
   - 列表展示每条操作的 `summary`、工具名与可展开的 JSON 参数，默认全选且支持单独取消勾选；
   - 点击「确认执行已选（N 项）」后，客户端按序执行选中工具并在卡片内实时回显每项结果，无需多轮 LLM 往返。

### 4.3 本地轻量可观测性（`ToolHarnessMetrics`，已移除）

> 已移除：统计只存在内存里，也没有任何页面或接口读取，进程重启即丢失，等于空转，故整体删除。

纯本地内存/JSON 环形统计（无外部上报），用于量化调优词典、Pinned 清单与工具 `note`：
- `search_tools`：总检索数、零命中率、Top 10 零命中 query；
- 工具调用：按工具名统计前置参数拦截次数、服务端报错次数、P50/P95 耗时；
- `code_execute`：总执行数、首次成功率、超时率、常驻 Worker 命中率、平均内部调用数。

---

## 5. 实施顺序与测试验收矩阵

### 5.1 推荐提交拆解顺序

1. **PR 1（P0 参数与截断基础）**：`ToolParameterHints.kt` 未知字段/枚举校验 + `ChatToolFactory.kt` 远程 SSH 与无工作区大输出截断。
2. **PR 2（P0 按需加载提速）**：`OnDemandTools.kt` 极简签名目录、`compact` 详情、依赖自动展开、`call_tool` 批量并发、Pinned 工具与 `RemoteConfigSchema` 扩展、零命中自动别名沉淀。
3. **PR 3（P1 代码模式协议与自省）**：`CodeModeBridge.kt` RPC v2（`inspect` / `progress` / `emit`）、JS `callToolsParallel`、单次超时与只读重试、`WorkspaceRepository` 运行时预探测缓存。
4. **PR 4（P1 交互 UI 升级）**：`ToolHarnessUIs.kt` 流式进度卡片与直出图片/文件渲染。
5. **PR 5（P2 常驻与审批闭环）**：`CodeModeSessionManager` 常驻 REPL Worker、`PausableDeadline` + 挂起式实时审批、`stage_action` 批量确认面板（`ToolHarnessMetrics` 后已移除）。

### 5.2 核心单测与验收清单

| 阶段 | 测试类 | 必测边界场景 |
| --- | --- | --- |
| **P0** | `OnDemandToolsTest` / `ToolParameterHintsTest` | 签名目录字节确定性（打乱输入顺序输出一致）；依赖 A→B→A 环路不死循环；未知字段拼写纠错建议；`call_tool` 批量含需审批工具时 fail-closed；远程与无工作区 $>32\text{KB}$ 输出截断不丢结构 |
| **P1** | `CodeModeBridgeTest` | `inspect` 不消耗 `maxToolCalls` 配额；`emit` 拦截 `../../etc/passwd` 与超限图片；`progress` 帧实时回调且不破坏 `done` 帧；JS `callToolsParallel` 并发数不超 `concurrency`；只读工具 `timeout` 自动重试而写工具绝不重试 |
| **P2** | `CodeModeSessionManagerTest` / `CodeModeBridgeTest` | 同一会话两轮 `code_execute` 变量复用；`reset=true` 与超时强杀后重建并回传 `sessionReset=true`；空闲 5 分钟自动清理进程；等待审批期间 `PausableDeadline` 暂停不触发超时；`stage_action` 参数非法时即时报错 |
