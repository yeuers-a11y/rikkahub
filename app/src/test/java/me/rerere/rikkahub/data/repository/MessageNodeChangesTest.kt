package me.rerere.rikkahub.data.repository

import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.db.entity.MessageNodePosition
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Test

class MessageNodeChangesTest {
    private val a = MessageNode.of(UIMessage.user("a"))
    private val b = MessageNode.of(UIMessage.assistant("b"))
    private val c = MessageNode.of(UIMessage.user("c"))
    private val d = MessageNode.of(UIMessage.assistant("d"))

    private fun MessageNode.key() = id.toString()

    private fun stored(vararg ids: String) = ids.mapIndexed { index, id -> MessageNodePosition(id, index) }

    private fun diff(
        stored: List<MessageNodePosition>,
        previous: List<MessageNode>,
        current: List<MessageNode>,
        unreadable: Set<String> = emptySet(),
    ) = diffMessageNodes(stored, previous, current, unreadable)

    /** 把改动套用到表上，返回按位置排好的节点 id */
    private fun List<MessageNodePosition>.apply(changes: MessageNodeChanges): List<String> {
        val table = associateTo(mutableMapOf()) { it.id to it.nodeIndex }
        changes.deletedIds.forEach { table.remove(it) }
        (changes.written + changes.repositioned).forEach { (index, node) -> table[node.key()] = index }
        changes.movedUnreadable.forEach { table[it.id] = it.nodeIndex }
        assertEquals("positions must be unique", table.size, table.values.toSet().size)
        return table.entries.sortedBy { it.value }.map { it.key }
    }

    @Test
    fun `nothing is written when nothing changed`() {
        // 生成结束时会复制一遍所有节点，内容一样就不算变化
        val copies = listOf(a, b).map { node -> node.copy(messages = node.messages.map { it.copy() }) }
        val changes = diff(stored(a.key(), b.key()), listOf(a, b), copies)

        assertEquals(emptyList<String>(), changes.deletedIds)
        assertEquals(emptyList<MessageNode>(), changes.written)
        assertEquals(emptyList<MessageNode>(), changes.repositioned)
    }

    @Test
    fun `only the changed and the new node are written`() {
        val longer = b.copy(messages = listOf(b.currentMessage.copy(parts = UIMessage.assistant("b, longer").parts)))
        val table = stored(a.key(), b.key())
        val changes = diff(table, listOf(a, b), listOf(a, longer, c))

        assertEquals(listOf(IndexedValue(1, longer), IndexedValue(2, c)), changes.written)
        assertEquals(emptyList<MessageNode>(), changes.repositioned)
        assertEquals(listOf(a, b, c).map { it.key() }, table.apply(changes))
    }

    @Test
    fun `switching branch only updates the selection`() {
        val branched = b.copy(messages = b.messages + UIMessage.assistant("b2"))
        val switched = branched.copy(selectIndex = 1)
        val changes = diff(stored(a.key(), b.key()), listOf(a, branched), listOf(a, switched))

        assertEquals(emptyList<MessageNode>(), changes.written)
        assertEquals(listOf(IndexedValue(1, switched)), changes.repositioned)
    }

    @Test
    fun `deleting from the middle leaves the rest untouched`() {
        val table = stored(a.key(), b.key(), c.key(), d.key())
        val changes = diff(table, listOf(a, b, c, d), listOf(a, c, d))

        assertEquals(listOf(b.key()), changes.deletedIds)
        assertEquals(emptyList<MessageNode>(), changes.written)
        assertEquals(emptyList<MessageNode>(), changes.repositioned)
        assertEquals(listOf(a, c, d).map { it.key() }, table.apply(changes))
    }

    @Test
    fun `inserting in the middle shifts the following nodes`() {
        val table = stored(a.key(), b.key(), c.key())
        val changes = diff(table, listOf(a, b, c), listOf(a, d, b, c))

        assertEquals(listOf(d), changes.written.map { it.value })
        assertEquals(listOf(b, c), changes.repositioned.map { it.value })
        assertEquals(listOf(a, d, b, c).map { it.key() }, table.apply(changes))
    }

    @Test
    fun `unreadable nodes keep their place`() {
        val table = stored("broken-1", a.key(), "broken-2", b.key(), "broken-3")
        val unreadable = setOf("broken-1", "broken-2", "broken-3")
        val changes = diff(table, listOf(a, b), listOf(a, b, c, d), unreadable)

        assertEquals(emptyList<String>(), changes.deletedIds)
        assertEquals(listOf(c, d), changes.written.map { it.value })
        assertEquals(
            listOf("broken-1", a.key(), "broken-2", b.key(), "broken-3", c.key(), d.key()),
            table.apply(changes),
        )
    }

    @Test
    fun `unreadable nodes move along when a node is inserted before them`() {
        val table = stored(a.key(), "broken", b.key())
        val changes = diff(table, listOf(a, b), listOf(c, a, b), setOf("broken"))

        assertEquals(listOf(c.key(), a.key(), "broken", b.key()), table.apply(changes))
    }

    @Test
    fun `unreadable nodes fall back to the nearest remaining node`() {
        val table = stored(a.key(), b.key(), "broken", c.key())
        val changes = diff(table, listOf(a, b, c), listOf(a, c), setOf("broken"))

        assertEquals(listOf(b.key()), changes.deletedIds)
        assertEquals(listOf(a.key(), "broken", c.key()), table.apply(changes))
    }

    @Test
    fun `rows missing from both memory and the unreadable list are deleted`() {
        val table = stored(a.key(), "leftover")
        val changes = diff(table, listOf(a), listOf(a))

        assertEquals(listOf("leftover"), changes.deletedIds)
    }

    @Test
    fun `nodes missing from the table are written again`() {
        val table = stored(a.key())
        val changes = diff(table, listOf(a, b), listOf(a, b))

        assertEquals(listOf(IndexedValue(1, b)), changes.written)
    }
}
