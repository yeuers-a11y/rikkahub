package me.rerere.rikkahub.data.repository

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.tools.ToolOutputIndexStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.AppDatabaseFactory
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import kotlin.uuid.Uuid

/** 真实 SQLite：保存会话只写有变化的节点，读不出来的节点不会被顺带删掉 */
@RunWith(AndroidJUnit4::class)
class ConversationRepositorySaveTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var directory: File
    private lateinit var database: AppDatabase
    private lateinit var toolOutputStore: ToolOutputIndexStore
    private lateinit var repository: ConversationRepository

    @Before
    fun setUp() {
        directory = Files.createTempDirectory(context.cacheDir.toPath(), "conversation-save-test-").toFile()
        database = AppDatabaseFactory.create(context, File(directory, "db").path)
        toolOutputStore = ToolOutputIndexStore(context, File(directory, "tool-output").path)
        repository = createRepository()
    }

    // 每次新建都相当于重启应用，内存里的记录全部清空
    private fun createRepository() = ConversationRepository(
        conversationDAO = database.conversationDao(),
        messageNodeDAO = database.messageNodeDao(),
        favoriteDAO = database.favoriteDao(),
        database = database,
        filesManager = FilesManager(context, FilesRepository(database.managedFileDao()), AppScope()),
        messageFtsManager = MessageFtsManager(database),
        toolOutputStore = toolOutputStore,
    )

    @After
    fun tearDown() {
        database.close()
        toolOutputStore.close()
        directory.deleteRecursively()
    }

    private fun texts(conversation: Conversation) =
        conversation.messageNodes.map { (it.currentMessage.parts.single() as UIMessagePart.Text).text }

    /** 节点 id 到 rowid：整行重写会换 rowid，只改位置不会 */
    private fun rowids(): Map<String, Long> =
        database.openHelper.readableDatabase.query("SELECT id, rowid FROM message_node").use {
            buildMap { while (it.moveToNext()) put(it.getString(0), it.getLong(1)) }
        }

    private fun Conversation.plus(vararg messages: UIMessage) =
        copy(messageNodes = messageNodes + messages.map { MessageNode.of(it) })

    @Test
    fun savingOnlyRewritesChangedNodes() = runBlocking {
        val first = Conversation.ofId(Uuid.random()).plus(UIMessage.user("one"), UIMessage.assistant("two"))
        repository.insertConversation(first)
        val before = rowids()

        val edited = first.messageNodes[1].copy(messages = listOf(UIMessage.assistant("two, edited")))
        val second = first.copy(messageNodes = listOf(first.messageNodes[0], edited)).plus(UIMessage.user("three"))
        repository.updateConversation(second, previous = first)

        val after = rowids()
        val (one, two) = first.messageNodes.map { it.id.toString() }
        assertEquals(before[one], after[one])
        assertNotEquals(before[two], after[two])
        assertEquals(listOf("one", "two, edited", "three"), texts(repository.getConversationById(first.id)!!))
    }

    @Test
    fun deletingAndReorderingMatchesAFullRewrite() = runBlocking {
        val first = Conversation.ofId(Uuid.random())
            .plus(*(1..130).map { UIMessage.user("message $it") }.toTypedArray())
        repository.insertConversation(first)

        val nodes = first.messageNodes
        val second = first.copy(
            messageNodes = nodes.take(3) + MessageNode.of(UIMessage.user("inserted")) + nodes.drop(5).take(100),
        )
        repository.updateConversation(second, previous = first)

        val loaded = createRepository().getConversationById(first.id)!!
        assertEquals(second.messageNodes.map { it.id }, loaded.messageNodes.map { it.id })
        assertEquals(texts(second), texts(loaded))
    }

    @Test
    fun unreadableNodeSurvivesSavingAndKeepsItsPlace() = runBlocking {
        val conversation = Conversation.ofId(Uuid.random()).plus(UIMessage.user("one"), UIMessage.user("three"))
        repository.insertConversation(conversation)
        val id = conversation.id.toString()
        val dao = database.messageNodeDao()
        dao.updateNodeIndex(conversation.messageNodes[1].id.toString(), 2)
        val broken =
            MessageNodeEntity(Uuid.random().toString(), id, nodeIndex = 1, messages = "not json", selectIndex = 0)
        dao.insert(broken)

        // 重启后打开会话，再发一条消息
        repository = createRepository()
        val loaded = repository.getConversationById(conversation.id)!!
        assertEquals(listOf("one", "three"), texts(loaded))
        repository.updateConversation(loaded.plus(UIMessage.user("four")), previous = loaded)

        val rows = dao.getNodesOfConversation(id)
        assertEquals(4, rows.size)
        assertEquals(broken, rows[1])
        assertEquals(listOf("one", "three", "four"), texts(createRepository().getConversationById(conversation.id)!!))
    }

    @Test
    fun repairedNodeIsWrittenBack() = runBlocking {
        val conversation = Conversation.ofId(Uuid.random()).plus(UIMessage.user("cut here"))
        repository.insertConversation(conversation)
        val dao = database.messageNodeDao()
        val nodeId = conversation.messageNodes.single().id.toString()
        val raw = dao.getNodesOfConversation(conversation.id.toString()).single().messages
        // 落单的 \uD83D 吞掉了后面的引号
        dao.updateMessages(nodeId, raw.replace("cut here\"", "cut here🐢"))

        assertEquals(listOf("cut here\uFFFD"), texts(repository.getConversationById(conversation.id)!!))
        assertEquals(
            raw.replace("cut here", "cut here\uFFFD"),
            dao.getNodesOfConversation(conversation.id.toString()).single().messages,
        )
    }

    @Test
    fun brokenMetadataFallsBackToDefaults() = runBlocking {
        val conversation = Conversation.ofId(Uuid.random()).plus(UIMessage.user("hello"))
        repository.insertConversation(conversation)
        database.openHelper.writableDatabase.execSQL(
            "UPDATE conversationentity SET suggestions = ?, config = ?, lorebook_ids = ?",
            arrayOf("[\"broken", "{", "nope"),
        )

        val loaded = repository.getConversationById(conversation.id)!!
        assertEquals(listOf("hello"), texts(loaded))
        assertEquals(emptyList<String>(), loaded.chatSuggestions)
        assertNull(loaded.config)
    }

    @Test
    fun conversationWithBrokenNodesCanBeDeleted() = runBlocking {
        val conversation = Conversation.ofId(Uuid.random()).plus(UIMessage.user("hello"))
        repository.insertConversation(conversation)
        database.messageNodeDao().updateMessages(conversation.messageNodes.single().id.toString(), "not json")

        repository.deleteConversation(conversation.id)

        assertNull(repository.getConversationById(conversation.id))
        assertEquals(emptyMap<String, Long>(), rowids())
    }
}
