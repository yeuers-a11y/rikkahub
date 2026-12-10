package me.rerere.rikkahub.data.ai.tools

import android.content.Context
import android.util.Log
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.db.SQLiteConfiguration
import kotlin.uuid.Uuid

private const val TAG = "ToolOutputIndexStore"
private const val DB_NAME = "tool_output_index"
private const val DB_VERSION = 1

/** 索引只是上下文的延伸，不进备份；超过这个天数的来源在打开数据库时清掉，兜住没走删除流程的会话 */
private const val RETENTION_MILLIS = 30L * 24 * 60 * 60 * 1000

/** 每个会话最多保留这么多份来源，超出时删最早的 */
private const val MAX_SOURCES_PER_CONVERSATION = 64

/**
 * 工具输出索引，单独一个数据库文件，不和聊天数据库混在一起：
 * 不进备份、不需要 Room 迁移，坏了直接删掉重建也不丢聊天记录。
 * 和消息搜索一样加载 `simple` 分词器，中文逐字、英文按词切分。
 *
 * tool_output_fts 存块的标题和正文；tool_output_chunk 是普通表，记录每个 FTS 行属于哪个来源、哪个会话、第几块，
 * 按会话删除和按块号读取都先经它定位 rowid，避免扫描 FTS 虚表。
 */
internal class ToolOutputIndexStore(private val context: Context) : ToolOutputStore {

    private val writeMutex = Mutex()

    private val helper: SupportSQLiteOpenHelper by lazy {
        SQLiteConfiguration.openHelperFactory(context).create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(DB_NAME)
                .callback(object : SupportSQLiteOpenHelper.Callback(DB_VERSION) {
                    override fun onCreate(db: SupportSQLiteDatabase) = createTables(db)

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                        dropTables(db)
                        createTables(db)
                    }

                    override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                        dropTables(db)
                        createTables(db)
                    }

                    override fun onOpen(db: SupportSQLiteDatabase) {
                        runCatching { pruneExpired(db) }.onFailure { Log.w(TAG, "prune failed", it) }
                    }
                })
                .build()
        ).apply { setWriteAheadLoggingEnabled(true) }
    }

    private val db: SupportSQLiteDatabase get() = helper.writableDatabase

    override suspend fun index(
        conversationId: String,
        toolName: String,
        label: String,
        totalChars: Int,
        chunks: List<ToolOutputChunk>,
    ): String = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            val sourceId = "o" + Uuid.random().toHexString().take(8)
            val database = db
            database.beginTransaction()
            try {
                database.execSQL(
                    """
                    INSERT INTO tool_output_source(id, conversation_id, tool_name, label, total_chars, chunk_count, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """.trimIndent(),
                    arrayOf<Any?>(sourceId, conversationId, toolName, label, totalChars, chunks.size, System.currentTimeMillis())
                )
                chunks.forEach { chunk ->
                    database.execSQL(
                        "INSERT INTO tool_output_fts(title, text) VALUES (?, ?)",
                        arrayOf(chunk.title, chunk.text)
                    )
                    database.execSQL(
                        """
                        INSERT INTO tool_output_chunk(fts_rowid, source_id, conversation_id, chunk_index)
                        VALUES (last_insert_rowid(), ?, ?, ?)
                        """.trimIndent(),
                        arrayOf<Any?>(sourceId, conversationId, chunk.index)
                    )
                }
                trimConversation(database, conversationId)
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
            sourceId
        }
    }

    override suspend fun search(
        conversationId: String,
        query: ToolOutputQuery,
        sourceId: String?,
        limit: Int,
    ): List<ToolOutputHit> = withContext(Dispatchers.IO) {
        val match = query.toFtsMatch() ?: return@withContext emptyList()
        val sourceFilter = if (sourceId != null) "AND c.source_id = ?" else ""
        val args = buildList<Any> {
            add(match)
            add(conversationId)
            if (sourceId != null) add(sourceId)
            add(limit)
        }
        runCatching {
            db.query(
                """
                SELECT c.source_id, c.chunk_index, f.title, f.text
                FROM tool_output_fts AS f
                JOIN tool_output_chunk AS c ON c.fts_rowid = f.rowid
                WHERE tool_output_fts MATCH ? AND c.conversation_id = ? $sourceFilter
                ORDER BY f.rank
                LIMIT ?
                """.trimIndent(),
                args.toTypedArray()
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        add(
                            ToolOutputHit(
                                sourceId = cursor.getString(0),
                                chunkIndex = cursor.getInt(1),
                                title = cursor.getString(2),
                                text = cursor.getString(3),
                            )
                        )
                    }
                }
            }
        }.onFailure {
            // 查询语法出错时不让工具调用失败，当作没有命中
            Log.w(TAG, "search failed: $match", it)
        }.getOrDefault(emptyList())
    }

    override suspend fun read(
        conversationId: String,
        sourceId: String,
        fromChunk: Int,
        count: Int,
    ): List<ToolOutputChunk> = withContext(Dispatchers.IO) {
        db.query(
            """
            SELECT c.chunk_index, f.title, f.text
            FROM tool_output_chunk AS c
            JOIN tool_output_fts AS f ON f.rowid = c.fts_rowid
            WHERE c.conversation_id = ? AND c.source_id = ? AND c.chunk_index >= ? AND c.chunk_index < ?
            ORDER BY c.chunk_index
            """.trimIndent(),
            arrayOf<Any>(conversationId, sourceId, fromChunk, fromChunk + count)
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(ToolOutputChunk(cursor.getInt(0), cursor.getString(1), cursor.getString(2)))
                }
            }
        }
    }

    override suspend fun sources(conversationId: String): List<ToolOutputSource> = withContext(Dispatchers.IO) {
        db.query(
            """
            SELECT id, tool_name, label, total_chars, chunk_count, created_at
            FROM tool_output_source
            WHERE conversation_id = ?
            ORDER BY created_at DESC
            """.trimIndent(),
            arrayOf(conversationId)
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        ToolOutputSource(
                            id = cursor.getString(0),
                            toolName = cursor.getString(1),
                            label = cursor.getString(2),
                            totalChars = cursor.getInt(3),
                            chunkCount = cursor.getInt(4),
                            createdAt = cursor.getLong(5),
                        )
                    )
                }
            }
        }
    }

    override suspend fun deleteConversation(conversationId: String) = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            val database = db
            database.beginTransaction()
            try {
                database.execSQL(
                    "DELETE FROM tool_output_fts WHERE rowid IN (SELECT fts_rowid FROM tool_output_chunk WHERE conversation_id = ?)",
                    arrayOf(conversationId)
                )
                database.execSQL("DELETE FROM tool_output_chunk WHERE conversation_id = ?", arrayOf(conversationId))
                database.execSQL("DELETE FROM tool_output_source WHERE conversation_id = ?", arrayOf(conversationId))
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
        }
    }

    private fun trimConversation(database: SupportSQLiteDatabase, conversationId: String) {
        val stale = database.query(
            "SELECT id FROM tool_output_source WHERE conversation_id = ? ORDER BY created_at DESC LIMIT -1 OFFSET ?",
            arrayOf<Any>(conversationId, MAX_SOURCES_PER_CONVERSATION)
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
        stale.forEach { deleteSource(database, it) }
    }

    private fun pruneExpired(database: SupportSQLiteDatabase) {
        val cutoff = System.currentTimeMillis() - RETENTION_MILLIS
        val expired = database.query(
            "SELECT id FROM tool_output_source WHERE created_at < ?",
            arrayOf<Any>(cutoff)
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
        if (expired.isEmpty()) return
        database.beginTransaction()
        try {
            expired.forEach { deleteSource(database, it) }
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
        Log.i(TAG, "pruned ${expired.size} expired sources")
    }

    private fun deleteSource(database: SupportSQLiteDatabase, sourceId: String) {
        database.execSQL(
            "DELETE FROM tool_output_fts WHERE rowid IN (SELECT fts_rowid FROM tool_output_chunk WHERE source_id = ?)",
            arrayOf(sourceId)
        )
        database.execSQL("DELETE FROM tool_output_chunk WHERE source_id = ?", arrayOf(sourceId))
        database.execSQL("DELETE FROM tool_output_source WHERE id = ?", arrayOf(sourceId))
    }

    private fun createTables(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS tool_output_source(
                id TEXT PRIMARY KEY NOT NULL,
                conversation_id TEXT NOT NULL,
                tool_name TEXT NOT NULL,
                label TEXT NOT NULL,
                total_chars INTEGER NOT NULL,
                chunk_count INTEGER NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS index_tool_output_source_conversation ON tool_output_source(conversation_id, created_at)"
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS tool_output_chunk(
                fts_rowid INTEGER PRIMARY KEY,
                source_id TEXT NOT NULL,
                conversation_id TEXT NOT NULL,
                chunk_index INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS index_tool_output_chunk_source ON tool_output_chunk(source_id, chunk_index)"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS index_tool_output_chunk_conversation ON tool_output_chunk(conversation_id)"
        )
        db.execSQL(
            "CREATE VIRTUAL TABLE IF NOT EXISTS tool_output_fts USING fts5(title, text, tokenize = 'simple')"
        )
    }

    private fun dropTables(db: SupportSQLiteDatabase) {
        db.execSQL("DROP TABLE IF EXISTS tool_output_fts")
        db.execSQL("DROP TABLE IF EXISTS tool_output_chunk")
        db.execSQL("DROP TABLE IF EXISTS tool_output_source")
    }
}
