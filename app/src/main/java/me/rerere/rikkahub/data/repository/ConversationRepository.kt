package me.rerere.rikkahub.data.repository

import android.database.sqlite.SQLiteBlobTooBigException
import android.net.Uri
import android.util.Log
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingSource
import androidx.paging.map
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.tools.ToolOutputStore
import me.rerere.rikkahub.data.datastore.ConversationSortOrder
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.dao.ConversationDAO
import me.rerere.rikkahub.data.db.dao.FavoriteDAO
import me.rerere.rikkahub.data.db.dao.MessageNodeDAO
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.db.fts.MessageSearchSort
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.decodeStoredJson
import me.rerere.rikkahub.utils.replaceLoneSurrogates
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

private const val TAG = "ConversationRepository"

class ConversationRepository(
    private val conversationDAO: ConversationDAO,
    private val messageNodeDAO: MessageNodeDAO,
    private val favoriteDAO: FavoriteDAO,
    private val database: AppDatabase,
    private val filesManager: FilesManager,
    private val messageFtsManager: MessageFtsManager,
    private val toolOutputStore: ToolOutputStore,
) {
    companion object {
        private const val PAGE_SIZE = 20
        private const val INITIAL_LOAD_SIZE = 40
        private const val NODE_PAGE_SIZE = 64

        // 低于 SQLite 单条语句的参数个数上限
        private const val MAX_SQL_VARIABLES = 500
    }

    // 各会话最近一次加载时没读出来的节点。它们不在内存里，落库时要靠这份记录认出来，不能当成被删掉的节点
    private val unreadableNodeIds = ConcurrentHashMap<String, Set<String>>()

    suspend fun hasFileReference(fileUrl: String): Boolean =
        messageNodeDAO.hasFileReference(JsonInstant.encodeToString(fileUrl))

    suspend fun getRecentConversations(assistantId: Uuid, limit: Int = 10): List<Conversation> {
        return database.withTransaction {
            conversationDAO.getRecentConversationsOfAssistant(
                assistantId = assistantId.toString(),
                limit = limit
            ).map { entity ->
                val nodes = loadMessageNodes(entity.id)
                conversationEntityToConversation(entity, nodes)
            }
        }
    }

    fun getConversationsOfAssistant(assistantId: Uuid): Flow<List<Conversation>> {
        return conversationDAO
            .getConversationsOfAssistantLight(assistantId.toString())
            .map { flow ->
                flow.map(::conversationSummaryToConversation)
            }
    }

    suspend fun getTitlesOfAssistant(assistantId: Uuid): Set<String> =
        conversationDAO.getTitlesOfAssistant(assistantId.toString()).toSet()

    suspend fun getConversationIdsOfAssistant(assistantId: Uuid): List<Uuid> =
        conversationDAO.getIdsOfAssistant(assistantId.toString()).map(Uuid::parse)

    fun getConversationsOfAssistantPaging(assistantId: Uuid): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.getConversationsOfAssistantPaging(assistantId.toString()) }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    fun getUnfiledConversationsOfAssistantPaging(
        assistantId: Uuid,
        sortOrder: ConversationSortOrder = ConversationSortOrder.UPDATE_TIME,
    ): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = {
            conversationDAO.getUnfiledConversationsOfAssistantPaging(
                assistantId = assistantId.toString(),
                sortByCreateTime = sortOrder == ConversationSortOrder.CREATE_TIME,
            )
        }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    fun getConversationsOfFolderPaging(
        folderId: Uuid,
        sortOrder: ConversationSortOrder = ConversationSortOrder.UPDATE_TIME,
    ): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = {
            conversationDAO.getConversationsOfFolderPaging(
                folderId = folderId.toString(),
                sortByCreateTime = sortOrder == ConversationSortOrder.CREATE_TIME,
            )
        }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    suspend fun getConversationsOfAssistantPage(
        assistantId: Uuid,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        val pagingSource = conversationDAO.getConversationsOfAssistantPaging(assistantId.toString())
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    suspend fun searchConversationsOfAssistantPage(
        assistantId: Uuid,
        titleKeyword: String,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        val pagingSource = conversationDAO.searchConversationsOfAssistantPaging(
            assistantId = assistantId.toString(),
            searchText = titleKeyword
        )
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    suspend fun getUnfiledConversationsOfAssistantPage(
        assistantId: Uuid,
        offset: Int,
        limit: Int,
    ): ConversationPageResult = loadConversationPage(
        conversationDAO.getUnfiledConversationsOfAssistantPaging(assistantId.toString(), sortByCreateTime = false),
        offset,
        limit,
    )

    suspend fun getConversationsOfFolderPage(
        folderId: Uuid,
        offset: Int,
        limit: Int,
    ): ConversationPageResult = loadConversationPage(
        conversationDAO.getConversationsOfFolderPaging(folderId.toString(), sortByCreateTime = false),
        offset,
        limit,
    )

    private suspend fun loadConversationPage(
        pagingSource: PagingSource<Int, LightConversationEntity>,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    fun searchConversations(titleKeyword: String): Flow<List<Conversation>> {
        return conversationDAO
            .searchConversations(titleKeyword)
            .map { flow ->
                flow.map { entity ->
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    fun searchConversationsPaging(titleKeyword: String): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.searchConversationsPaging(titleKeyword) }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    fun searchConversationsOfAssistant(assistantId: Uuid, titleKeyword: String): Flow<List<Conversation>> {
        return conversationDAO
            .searchConversationsOfAssistant(assistantId.toString(), titleKeyword)
            .map { flow ->
                flow.map { entity ->
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    fun searchConversationsOfAssistantPaging(assistantId: Uuid, titleKeyword: String): Flow<PagingData<Conversation>> =
        Pager(
            config = PagingConfig(
                pageSize = PAGE_SIZE,
                initialLoadSize = INITIAL_LOAD_SIZE,
                enablePlaceholders = false
            ),
            pagingSourceFactory = {
                conversationDAO.searchConversationsOfAssistantPaging(
                    assistantId.toString(),
                    titleKeyword
                )
            }
        ).flow.map { pagingData ->
            pagingData.map { entity ->
                conversationSummaryToConversation(entity)
            }
        }

    /** 只取标题，不加载消息 */
    suspend fun getConversationTitle(id: Uuid): String? =
        conversationDAO.getConversationTitleById(id.toString())

    suspend fun getConversationById(uuid: Uuid): Conversation? {
        return database.withTransaction {
            val entity = conversationDAO.getConversationById(uuid.toString()) ?: return@withTransaction null
            val nodes = loadMessageNodes(entity.id)
            conversationEntityToConversation(entity, nodes)
        }
    }

    suspend fun existsConversationById(uuid: Uuid): Boolean {
        return conversationDAO.existsById(uuid.toString())
    }

    suspend fun countConversations(): Int {
        return conversationDAO.countAll()
    }

    suspend fun countConversationsByAssistant(): Map<Uuid, Int> {
        return conversationDAO.countByAssistant().mapNotNull { row ->
            runCatching { Uuid.parse(row.assistantId) }.getOrNull()?.let { it to row.count }
        }.toMap()
    }

    suspend fun insertConversation(conversation: Conversation) {
        database.withTransaction {
            conversationDAO.insert(
                conversationToConversationEntity(conversation)
            )
            writeMessageNodes(conversation.id.toString(), conversation.messageNodes.withIndex())
        }
        updateMessageIndex(conversation)
    }

    /**
     * 保存会话。[previous] 是数据库里现在的内容（上次落库或加载时的状态），给了就只写有变化的消息节点；
     * 不给时不知道数据库里是什么，整份重写。
     */
    suspend fun updateConversation(conversation: Conversation, previous: Conversation? = null) {
        val conversationId = conversation.id.toString()
        database.withTransaction {
            conversationDAO.update(
                conversationToConversationEntity(conversation)
            )
            if (previous == null) {
                messageNodeDAO.deleteByConversation(conversationId)
                writeMessageNodes(conversationId, conversation.messageNodes.withIndex())
            } else {
                writeNodeChanges(
                    conversationId = conversationId,
                    changes = diffMessageNodes(
                        stored = messageNodeDAO.getNodePositions(conversationId),
                        previous = previous.messageNodes,
                        current = conversation.messageNodes,
                        unreadable = unreadableNodeIds[conversationId].orEmpty(),
                    ),
                )
            }
        }
        // 只改了标题、配置这类会话字段时消息没变，不必把整个会话的索引读一遍再比对
        if (previous?.messageNodes !== conversation.messageNodes) updateMessageIndex(conversation)
    }

    /** 删除会话和它引用的附件。消息读不出来时也要删得掉，只是找不到附件、没法一起清理 */
    suspend fun deleteConversation(conversationId: Uuid, knownFiles: Collection<Uri>? = null) {
        val id = conversationId.toString()
        val files = knownFiles ?: ignoreFailure("read files of $id") {
            getConversationById(conversationId)?.files
        }.orEmpty()
        // 会话的搜索索引、里面被索引的大工具输出一起删掉；索引出问题不影响删除会话
        ignoreFailure("delete message index of $id") { messageFtsManager.deleteConversation(id) }
        ignoreFailure("delete tool output index of $id") { toolOutputStore.deleteConversation(id) }
        database.withTransaction {
            // 收藏表和会话没有外键，要单独删
            favoriteDAO.deleteNodeFavoritesOfConversation(id)
            // message_node 会通过 CASCADE 自动删除
            conversationDAO.deleteById(id)
        }
        unreadableNodeIds.remove(id)
        filesManager.deleteChatFilesNow(files.toList())
    }

    // 搜索索引可以重建，更新失败不能算成会话没保存上
    private suspend fun updateMessageIndex(conversation: Conversation) {
        ignoreFailure("index conversation ${conversation.id}") { messageFtsManager.indexConversation(conversation) }
    }

    private suspend fun <T> ignoreFailure(action: String, block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "$action failed", e)
        null
    }

    /** 删除这些节点的收藏，节点从会话里移除后调用 */
    suspend fun deleteNodeFavorites(conversationId: Uuid, nodeIds: Collection<Uuid>) {
        nodeIds
            .map { NodeFavoriteAdapter.buildRefKey(conversationId.toString(), it.toString()) }
            .chunked(500)
            .forEach { favoriteDAO.deleteByRefKeys(it) }
    }

    suspend fun searchMessages(
        keyword: String,
        sort: MessageSearchSort = MessageSearchSort.RELEVANCE,
        assistantId: Uuid? = null,
    ) = messageFtsManager.search(keyword, sort, assistantId?.let { listOf(it.toString()) })

    suspend fun rebuildAllIndexes(onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }) {
        messageFtsManager.deleteAll()
        val allIds = conversationDAO.getAllIds()
        val total = allIds.size
        allIds.forEachIndexed { index, id ->
            val entity = conversationDAO.getConversationById(id) ?: return@forEachIndexed
            val nodes = loadMessageNodes(entity.id)
            val conversation = conversationEntityToConversation(entity, nodes)
            messageFtsManager.indexConversation(conversation)
            onProgress(index + 1, total)
        }
    }

    fun conversationToConversationEntity(conversation: Conversation): ConversationEntity {
        require(conversation.messageNodes.none { it.messages.any { message -> message.hasBase64Part() } })
        return ConversationEntity(
            id = conversation.id.toString(),
            title = conversation.title,
            nodes = "[]", // nodes 现在存储在单独的表中
            createAt = conversation.createAt.toEpochMilli(),
            updateAt = conversation.updateAt.toEpochMilli(),
            assistantId = conversation.assistantId.toString(),
            chatSuggestions = JsonInstant.encodeToString(conversation.chatSuggestions).replaceLoneSurrogates(),
            isPinned = conversation.isPinned,
            customSystemPrompt = conversation.customSystemPrompt ?: "",
            modeInjectionIds = JsonInstant.encodeToString(conversation.modeInjectionIds),
            lorebookIds = JsonInstant.encodeToString(conversation.lorebookIds),
            workspaceCwd = conversation.workspaceCwd ?: "",
            folderId = conversation.folderId?.toString() ?: "",
            config = conversation.config?.let { JsonInstant.encodeToString(it).replaceLoneSurrogates() } ?: "",
        )
    }

    fun conversationEntityToConversation(
        conversationEntity: ConversationEntity,
        messageNodes: List<MessageNode>
    ): Conversation {
        return Conversation(
            id = Uuid.parse(conversationEntity.id),
            title = conversationEntity.title,
            messageNodes = messageNodes.filter { it.messages.isNotEmpty() },
            createAt = Instant.ofEpochMilli(conversationEntity.createAt),
            updateAt = Instant.ofEpochMilli(conversationEntity.updateAt),
            assistantId = Uuid.parse(conversationEntity.assistantId),
            chatSuggestions = conversationEntity.decodeColumn("suggestions", conversationEntity.chatSuggestions)
                ?: emptyList(),
            isPinned = conversationEntity.isPinned,
            customSystemPrompt = conversationEntity.customSystemPrompt.ifEmpty { null },
            modeInjectionIds =
            conversationEntity.decodeColumn("mode_injection_ids", conversationEntity.modeInjectionIds)
                ?: emptySet(),
            lorebookIds = conversationEntity.decodeColumn("lorebook_ids", conversationEntity.lorebookIds)
                ?: emptySet(),
            workspaceCwd = conversationEntity.workspaceCwd.ifEmpty { null },
            folderId = conversationEntity.folderId.ifEmpty { null }?.let { Uuid.parse(it) },
            // 解析不了时当作还没固定配置，加载会话时会按助手当前的配置补上
            config = conversationEntity.config.ifEmpty { null }?.let { conversationEntity.decodeColumn("config", it) },
        )
    }

    // 会话列表也会解析这些列，一条坏数据不能让整个列表打不开
    private inline fun <reified T : Any> ConversationEntity.decodeColumn(column: String, json: String): T? {
        val decoded = decodeStoredJson<T>(json)
        if (decoded == null) Log.e(TAG, "conversation $id has broken $column, using default")
        return decoded?.value
    }

    fun getPinnedConversations(): Flow<List<Conversation>> {
        return conversationDAO
            .getPinnedConversations()
            .map { flow ->
                flow.map { entity ->
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    suspend fun updatePinStatus(conversationId: Uuid, isPinned: Boolean) {
        conversationDAO.updatePinStatus(
            id = conversationId.toString(),
            isPinned = isPinned,
        )
    }

    suspend fun updateConversationAssistant(conversationId: Uuid, assistantId: Uuid) {
        conversationDAO.updateAssistantId(conversationId.toString(), assistantId.toString())
    }

    /**
     * 只更新会话持有的配置（含注入绑定和工作目录），不重写消息节点。
     */
    suspend fun updateConversationConfig(conversation: Conversation) {
        conversationDAO.updateConfig(
            id = conversation.id.toString(),
            config = conversation.config?.let { JsonInstant.encodeToString(it).replaceLoneSurrogates() } ?: "",
            modeInjectionIds = JsonInstant.encodeToString(conversation.modeInjectionIds),
            lorebookIds = JsonInstant.encodeToString(conversation.lorebookIds),
            workspaceCwd = conversation.workspaceCwd ?: "",
        )
    }

    suspend fun updateTitle(conversationId: Uuid, title: String) {
        conversationDAO.updateTitle(conversationId.toString(), title)
    }

    suspend fun updateCustomSystemPrompt(conversationId: Uuid, customSystemPrompt: String?) {
        conversationDAO.updateCustomSystemPrompt(conversationId.toString(), customSystemPrompt ?: "")
    }

    suspend fun updateChatSuggestions(conversationId: Uuid, chatSuggestions: List<String>) {
        conversationDAO.updateChatSuggestions(
            id = conversationId.toString(),
            chatSuggestions = JsonInstant.encodeToString(chatSuggestions).replaceLoneSurrogates(),
        )
    }

    /**
     * 单列更新会话的文件夹归属，folderId 为 null 表示移出文件夹（未归类）。
     */
    suspend fun updateConversationFolderId(conversationId: Uuid, folderId: Uuid?) {
        conversationDAO.updateFolderId(
            id = conversationId.toString(),
            folderId = folderId?.toString() ?: ""
        )
    }

    private fun conversationSummaryToConversation(entity: LightConversationEntity): Conversation {
        return Conversation(
            id = Uuid.parse(entity.id),
            assistantId = Uuid.parse(entity.assistantId),
            title = entity.title,
            isPinned = entity.isPinned,
            createAt = Instant.ofEpochMilli(entity.createAt),
            updateAt = Instant.ofEpochMilli(entity.updateAt),
            messageNodes = emptyList(),
            folderId = entity.folderId.ifEmpty { null }?.let { Uuid.parse(it) },
        )
    }

    private suspend fun loadMessageNodes(conversationId: String): List<MessageNode> {
        val favoriteNodeIds = favoriteDAO
            .getFavoriteNodeIdsOfConversation(conversationId)
            .mapNotNull { runCatching { Uuid.parse(it) }.getOrNull() }
            .toSet()

        return database.withTransaction {
            val ids = messageNodeDAO.getNodePositions(conversationId).map { it.id }
            val nodes = ids.indices.step(NODE_PAGE_SIZE)
                .flatMap { offset -> readNodePage(conversationId, offset, minOf(NODE_PAGE_SIZE, ids.size - offset)) }
                .mapNotNull { entity ->
                    val messages = readNodeMessages(entity) ?: return@mapNotNull null
                    val nodeId = Uuid.parse(entity.id)
                    MessageNode(
                        id = nodeId,
                        messages = messages,
                        selectIndex = entity.selectIndex.coerceIn(0, messages.lastIndex.coerceAtLeast(0)),
                        isFavorite = favoriteNodeIds.contains(nodeId)
                    )
                }
            rememberUnreadableNodes(conversationId, ids - nodes.mapTo(HashSet()) { it.id.toString() })
            nodes
        }
    }

    /** 单行大到放不进 CursorWindow 时整页都读不出来，改成逐行读，只跳过放不下的那一行 */
    private suspend fun readNodePage(conversationId: String, offset: Int, size: Int): List<MessageNodeEntity> =
        readNodes(conversationId, limit = size, offset = offset)
            ?: (offset until offset + size).flatMap { readNodes(conversationId, limit = 1, offset = it).orEmpty() }

    private suspend fun readNodes(conversationId: String, limit: Int, offset: Int): List<MessageNodeEntity>? = try {
        messageNodeDAO.getNodesOfConversationPaged(conversationId, limit, offset)
    } catch (e: CancellationException) {
        // CancellationException 是 IllegalStateException 的子类，必须先重新抛出
        throw e
    } catch (e: SQLiteBlobTooBigException) {
        Log.w(TAG, "readNodes: $conversationId limit=$limit offset=$offset", e)
        null
    } catch (e: IllegalStateException) {
        Log.w(TAG, "readNodes: $conversationId limit=$limit offset=$offset", e)
        null
    }

    /** 解析节点的消息。能还原的顺手写回数据库，以后读取不用再还原；还原不了返回 null */
    private suspend fun readNodeMessages(entity: MessageNodeEntity): List<UIMessage>? {
        val decoded = decodeStoredJson<List<UIMessage>>(entity.messages)
        decoded?.repaired?.let { repaired ->
            Log.w(TAG, "readNodeMessages: repaired node ${entity.id}")
            messageNodeDAO.updateMessages(entity.id, repaired)
        }
        return decoded?.value
    }

    private fun rememberUnreadableNodes(conversationId: String, nodeIds: List<String>) {
        if (nodeIds.isEmpty()) {
            unreadableNodeIds.remove(conversationId)
        } else {
            // 内容留在数据库里，保存会话时不会删掉它们
            Log.e(TAG, "loadMessageNodes: $conversationId has unreadable nodes $nodeIds")
            unreadableNodeIds[conversationId] = nodeIds.toSet()
        }
    }

    private suspend fun writeNodeChanges(conversationId: String, changes: MessageNodeChanges) {
        changes.deletedIds.chunked(MAX_SQL_VARIABLES).forEach { messageNodeDAO.deleteByIds(it) }
        changes.repositioned.forEach { (index, node) ->
            messageNodeDAO.updatePosition(node.id.toString(), index, node.selectIndex)
        }
        changes.movedUnreadable.forEach { messageNodeDAO.updateNodeIndex(it.id, it.nodeIndex) }
        writeMessageNodes(conversationId, changes.written)
    }

    private suspend fun writeMessageNodes(conversationId: String, nodes: Iterable<IndexedValue<MessageNode>>) {
        val entities = nodes.map { (index, node) ->
            MessageNodeEntity(
                id = node.id.toString(),
                conversationId = conversationId,
                nodeIndex = index,
                messages = JsonInstant.encodeToString(node.messages).replaceLoneSurrogates(),
                selectIndex = node.selectIndex
            )
        }
        messageNodeDAO.insertAll(entities)
    }
}

/**
 * 轻量级的会话查询结果，不包含 nodes 和 suggestions 字段
 */
data class LightConversationEntity(
    val id: String,
    val assistantId: String,
    val title: String,
    val isPinned: Boolean,
    val createAt: Long,
    val updateAt: Long,
    val folderId: String = "",
)

data class ConversationPageResult(
    val items: List<Conversation>,
    val nextOffset: Int?,
)
