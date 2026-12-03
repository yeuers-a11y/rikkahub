# 消息生成链路（实现参考）

一句话：从 `ChatService.sendMessage()` 进，从 `runAgent()` 发出的 `AgentEvent` 出，中间由 `ChatRequestFactory` 组装请求、
`ChatToolFactory` 提供工具、`AgentLoop` 驱动「请求模型 → 执行工具 → 再请求」。本文只描述当前代码，路径相对仓库根目录。

---

## 核心类概览

| 类 / 文件 | 职责 |
|---|---|
| `ChatService`（`app/src/main/java/me/rerere/rikkahub/service/ChatService.kt`） | 编排层：入队、开生成任务、跑一轮、审批、压缩、标题与建议 |
| `ConversationSession`（`service/ConversationSession.kt`） | 单会话的内存状态：权威 `Conversation`、`flush()` 落库、任务槽、引用计数 |
| `ConversationInbox`（`service/ConversationInbox.kt`） | 消息队列 + 通知队列（暂停 / 恢复 / 取下一项）；`ConversationSessionManager`（`service/ConversationSessionManager.kt`）负责 session 的创建、加载、引用计数与闲置回收 |
| `ChatRequestFactory`（`data/ai/ChatRequestFactory.kt`） | 解析一轮上下文；组装每一步的消息与参数；变换管道；压缩摘要 |
| `ChatToolFactory`（`data/ai/tools/ChatToolFactory.kt`） | 组装本轮可用工具（记忆 / 搜索 / 本地 / 会话 / 工作区 / Skill / MCP / 代码模式） |
| `runAgent` / `AgentLoop` / `AgentHooks`（`ai/src/main/java/me/rerere/ai/agent/`） | 模型调用循环：流式合并、工具执行、审批判定、结束原因 |
| `MessageTransformer`（`data/ai/transformers/Transformer.kt`） | 输入 / 输出变换器的接口与 `fold` 管道；`Tool`（`ai/.../core/Tool.kt`）是工具定义：`name` / `description` / `parameters` / `systemPrompt` / `needsApproval` / `execute` |

---

## 完整链路

```
用户发送（聊天页 / 语音 / Web）
    │
    ▼
ChatService.sendMessage()                       ChatService.kt:476
    ├── session.inbox.enqueue(content, answer)   入队，不直接生成
    └── dispatchInbox()                          ChatService.kt:516  ← canStartNextTurn 时才开跑
            │
            ▼
        sendQueuedMessage()                      ChatService.kt:531
            ├── finishInterruptedPendingTools()  补全上次被打断的工具调用
            ├── replaceUserRegexes(assistant)    用户文本套用助手 USER 作用域正则
            ├── 追加 USER 节点（+ 等待中的通知节点）→ session.flush()
            └── runTurn(session)                 ChatService.kt:732
                    ├── createContext(...)      → ChatTurnContext（助手/模型/记忆/工具）
                    └── while (true)            ChatService.kt:777
                            ├── createAgent(turn, history, ...) → (AgentRequest, AgentHooks)
                            ├── runAgent(request, hooks).flowOn(IO).collect {}   ChatService.kt:799
                            │       └── AgentLoop.run()（见阶段三、阶段四）      AgentLoop.kt:54
                            ├── MessageUpdated：upsertMessage(replyNodeId, msg) + replyMessageId
                            │       + AppEvent.ChatGenerationUpdate + 每 30s 落一次检查点
                            ├── Retrying → processingStatus 显示重试原因；Finished → 记录 finishReason
                            └── reason == Paused → compressMidTurn() → 新开一条回复，继续下一轮
                    │
                    ▼
              session.finishGeneration()（NonCancellable：兜底 finishReasoning + flush）
                    + AppEvent.ChatGenerationEnded
                    + 生成标题 / 生成建议 / 记忆整理（等审批时推迟到审批之后）
```

---

## 阶段一：入队与预处理

- `sendMessage()` 只把内容塞进 `ConversationInbox`；真正开跑由 `dispatchInbox()` 决定（`ChatService.kt:516`）；
  生成中的会话还能继续排队，一轮失败时 `reportFailure()` 暂停队列（`ChatService.kt:628`）。
- 通知（后台命令结束等）走 `postNotice()`，空闲时单独开一轮（`sendQueuedNotices()`，`ChatService.kt:594`）。
- 用户文本的正则替换在入队后立刻做（`ChatService.kt:544`），只作用于 `UIMessagePart.Text`。

## 阶段二：请求组装（输入变换）

`ChatRequestFactory.buildStep()`（`ChatRequestFactory.kt:227`）是唯一的组装点：

1. 系统消息 = 助手系统提示词（会话级提示词需助手允许才覆盖）+ 记忆提示 + 每个工具的 `systemPrompt`；
2. 历史消息 `limitContext(assistant.contextMessageLimit)`（`ai/.../ui/Message.kt:195`，阶梯式截断保缓存），
   再走输入变换管道；
3. 生成 `TextGenerationParams`（温度、topP、maxTokens、tools、reasoningLevel、自定义头与 body、sessionId）。

输入变换器顺序（`ChatRequestFactory.kt:87`）：`TimeReminderTransformer`（时间/日期）→
`PromptInjectionTransformer`（Mode / Lorebook 注入）→ `PlaceholderTransformer`（`{{placeholder}}`）→
`DocumentAsPromptTransformer`（文档转文本）→ `OcrTransformer`（图片 OCR）→ `TemplateTransformer`（Pebble 模板）→
`WorkspaceReminderTransformer`（工作区路径）。

`PromptInjectionTransformer` 的注入位置：`BEFORE_SYSTEM_PROMPT`、`AFTER_SYSTEM_PROMPT`、`TOP_OF_CHAT`、
`BOTTOM_OF_CHAT`、`AT_DEPTH`（从最新消息往前数第 N 条）。

## 阶段三：模型循环与流式合并

- 循环体在 `AgentLoop.run()`（`AgentLoop.kt:54`），`maxSteps` 默认 256（`Agent.kt:25`）。
- 每步：`prepareStep()` 拿到要发的消息与参数 → `params.tools` 强制换成 `request.tools`（声明给模型的工具和
  能执行的工具始终是同一份）→ `streamText()` 或 `generateText()`（`stream` 由助手的 `streamOutput` 决定）；
  chunk 用 `StreamChunkHandler` 合并成 part，每次合并后发一次预览事件（`previewStep` → `visualTransforms`）。
- 重试：`withRetry` 按 `RetryPolicy` 执行（开了 `enableAutoRetry` 时用 `RetryPolicy.CHAT`，最多 2 次，`ChatRequestFactory.kt:351`），每次重试都从本步起点重新合并。

## 阶段四：工具执行与审批

工具集合由 `ChatToolFactory.createTools()`（`ChatToolFactory.kt:57`）组装，顺序：

1. 记忆工具（`assistant.enableMemory`）：`memory_read` / `memory_write` / `memory_str_replace` / `memory_append` /
   `memory_delete` / `memory_list`（`MemoryTools.kt:23`）；外部搜索（`shouldUseExternalWebSearch`）：`search_web`、
   `scrape_web`（`SearchTools.kt`）；
2. 本地工具（`assistant.localTools`）：`eval_javascript`、`get_time_info`、`clipboard_tool`、`text_to_speech`、
   `ask_user`、`get_screen_time`、`calendar_query`、`calendar_create`、`chart_display`、`phone_use`；
3. 会话工具（`assistant.enableRecentChatsReference`）：`recent_chats`、`conversation_search`、`conversation_read`；
4. 工作区工具（工作区 Shell 已就绪）：`workspace_read_file` / `workspace_write_file` / `workspace_edit_file` /
   `workspace_shell` / `workspace_shell_output` / `workspace_shell_kill` / `workspace_send_file`；
5. Skill 工具（`assistant.enabledSkills`）：`use_skill`；MCP 工具：`mcp__{server}__{tool}`，同名服务器会加数字
   后缀（`disambiguateMcpServerNames`）；
6. 代码模式工具 `code_execute`（见下）。

审批状态机（`ToolApprovalState`，`ai/.../ui/UIMessagePart.kt:12`）：

```
Auto（默认）── tool.needsApproval(input) == true ──► Pending
  Pending ── 批准 ──► Approved ──► 执行工具
  Pending ── 拒绝 ──► Denied(reason) ──► 输出 {"error": "Tool execution denied by user. Reason: ..."}
  Pending ── 代答 ──► Answered(answer) ──► 直接把答案作为工具结果
```

- 判定在 `AgentLoop.requestApprovals()`（`AgentLoop.kt:76`）；只要有工具停在 Pending，本轮以 `AgentFinishReason.AwaitingApproval` 结束。用户操作走 `ChatService.handleToolApproval()`（`ChatService.kt:674`）：把审批结果写回消息的 tool part（`Conversation.withToolApproval`）→ `flush()` → 再次 `runTurn()`；因为最后一条是助手消息，`AgentLoop` 从那条消息继续。
- 工具结果内联在助手消息的 `UIMessagePart.Tool.output` 里，不单独创建 TOOL 角色消息。
- 工具内部抛错不会中断整轮：`ToolExecutionException` 转成错误 part（超大错误体硬截断到 32KB），其它异常转成 `{"error": ...}` 文本；只有协程本身被取消才向上抛（`AgentLoop.kt:225`）。

工具输出截断（`ChatToolFactory.kt:142`）：工作区已就绪且带 rootfs 能力时，工具文本输出超过 32KB 会
前 4KB 留在消息里，完整内容写到 `filesDir/tool_outputs/{uuid}.txt`，并提示模型用 `cat /tool_outputs/<file>`
读取；`search_web` 不截断（结果列表与引用跳转依赖完整 JSON）。

## 阶段五：输出变换与落库

输出变换器（`ChatRequestFactory.kt:97`）：`ThinkTagTransformer`、`Base64ImageToLocalFileTransformer`、
`RegexOutputTransformer`。流式过程中走 `previewStep` → `visualTransforms`（只影响展示，如 `<think>` → Reasoning part）；
每步结束走 `finishStep` → `transforms` + `visualTransforms` + `onGenerationFinish`（真实改写并落库）。每步只处理
这一步新生成的 part（`transformNewParts`，`ChatRequestFactory.kt:330`），避免正则叠加。

落库：`session.update {}` 只改内存，`session.flush()` 才写库；`ConversationSession` 加载后即是权威状态，不再从数据库
回读覆盖内存（`ConversationSession.kt:38`）。回复按节点 id 写入（`Conversation.upsertMessage`），同一节点里的多条
消息构成分支，`selectIndex` 决定当前用哪条。

## 关键机制

### 按需加载工具与代码模式

- 开关在 `Settings.toolHarnessConfig`（`data/datastore/Settings.kt:110`）：`onDemandTools`（默认开）、
  `onDemandThreshold`（默认 8）、`codeMode`（默认开）。
- MCP 工具数达到阈值时，MCP 工具不再直接进顶层 `tools` 数组，改由三个元工具代理 `search_tools` /
  `call_tool` / `annotate_tool`（`data/ai/tools/OnDemandTools.kt`），以保持 Prompt Cache。
- 代码模式下额外注入 `code_execute`（`data/ai/tools/CodeModeTool.kt`）：在工作区里跑 Python 3 / Node.js，
  通过 `CodeModeBridge` 以编程方式调用 MCP 与内置工具；被排除的工具见 `CODE_MODE_EXCLUDED_TOOLS`。
  代码模式要求助手绑定了 Shell 已就绪的工作区，否则不注入。

### 上下文压缩

- 手动：`ChatService.compressConversation()`（`ChatService.kt:1139`）；自动：一轮结束后
  `launchAutoCompressIfNeeded()`（`ChatService.kt:1168`），阈值 = `model.contextLength *
  settings.autoCompressThreshold`。
- 中途压缩：一批工具执行完、上下文超阈值时 `hooks.shouldPause` 返回 true → 本轮以 `Paused` 结束 →
  `compressMidTurn()`（`ChatService.kt:1244`）→ 插入摘要检查点 → 新开一条回复继续。
- 摘要由 `ChatRequestFactory.generateCompressionSummary()` 生成：请求前缀与正常对话完全一致（系统提示、工具定义、
  参数、sessionId 相同），只把压缩指令作为最后一条用户消息，以便命中提示词缓存；检查点之后追加一句「历史已被
  摘要替代，请继续」的提示（`ChatRequestFactory.kt:301`）。

### 暂停与取消

- 暂停：`AgentHooks.shouldPause` → `AgentFinishReason.Paused`（工具都已执行完、模型还没回复，再跑一次即继续）；
  步数上限：`AgentFinishReason.StepLimitReached`（`maxSteps` 用尽）。
- 停止：`ChatService.stopGeneration()`（`ChatService.kt:1697`）暂停队列并取消会话任务，随后
  `finishInterruptedPendingTools()` 给没跑完的工具补上取消结果，保证这条消息之后还能发给模型。

### 通知

`ChatNotificationManager` 订阅 `AppEventBus` 上的 `ChatGenerationUpdate` / `ChatGenerationEnded`：Live Update
（ongoing，channel `chat_live_update`）在生成中且 App 在后台时按当前阶段更新，1 秒节流；生成完成
（channel `chat_completed`）在生成结束且 App 在后台时发出。

---

## 常见改动落点

| 想做什么 | 改哪里 |
|---|---|
| 加一个输入 / 输出变换器 | 实现 `InputMessageTransformer` / `OutputMessageTransformer`（`data/ai/transformers/Transformer.kt`），加进 `ChatRequestFactory` 的 `inputTransformers` / `outputTransformers` 列表（`ChatRequestFactory.kt:87`、`:97`） |
| 加一个工具 | 实现 `Tool`（`ai/.../core/Tool.kt`），在 `ChatToolFactory.createTools()` 的 `baseTools` 里注册；需要人工确认就设 `needsApproval = { true }` |
| 改模型请求参数（温度、头、body、工具定义）或工具的系统提示 | `ChatRequestFactory.buildStep()`（`ChatRequestFactory.kt:227`），工具提示写在 `Tool.systemPrompt` 里 |
| 改回复落库 / 分支规则 | `Conversation.upsertMessage`、`Conversation.selectBranch`（`data/model/Conversation.kt`、`ConversationMessages.kt`） |
| 改审批交互 | `AgentLoop.requestApprovals()`（`AgentLoop.kt:76`）+ `ChatService.handleToolApproval()`（`ChatService.kt:674`） |
