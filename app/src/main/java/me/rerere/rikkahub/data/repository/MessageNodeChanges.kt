package me.rerere.rikkahub.data.repository

import me.rerere.rikkahub.data.db.entity.MessageNodePosition
import me.rerere.rikkahub.data.model.MessageNode

/**
 * 一次落库要对消息节点表做的改动。没变化的节点不写：长会话每次落库通常只有最后一两个节点变了，
 * 整份删掉重写既慢，又会把加载时没读出来的节点一起删掉。
 */
internal class MessageNodeChanges(
    val deletedIds: List<String>,
    /** 新增或内容变了的节点，整行写入；index 是它在表里的位置 */
    val written: List<IndexedValue<MessageNode>>,
    /** 内容没变，只是位置或选中的分支变了 */
    val repositioned: List<IndexedValue<MessageNode>>,
    /** 没读出来的节点让出来的新位置，内容原样留着 */
    val movedUnreadable: List<MessageNodePosition>,
)

/**
 * 对比数据库和内存，算出要写的改动。
 *
 * @param stored 数据库里现有的节点，按位置排序
 * @param previous 上次落库或加载时的节点，内容和数据库一致
 * @param current 要落库的节点
 * @param unreadable 加载时没读出来的节点（内容损坏或者太大）：不在内存里不等于被删了，留在原来的相对位置
 */
internal fun diffMessageNodes(
    stored: List<MessageNodePosition>,
    previous: List<MessageNode>,
    current: List<MessageNode>,
    unreadable: Set<String>,
): MessageNodeChanges {
    val currentIds = current.mapTo(HashSet()) { it.id.toString() }
    val storedIndex = stored.associate { it.id to it.nodeIndex }
    val previousById = previous.associateBy { it.id.toString() }

    // 没读出来的节点跟在它前面最近的、还留着的节点后面；前面没有这样的节点就排在最前
    val unreadableAfter = HashMap<String?, MutableList<String>>()
    var anchor: String? = null
    stored.forEach { row ->
        if (row.id in currentIds) {
            anchor = row.id
        } else if (row.id in unreadable) {
            unreadableAfter.getOrPut(anchor) { mutableListOf() }.add(row.id)
        }
    }

    // 位置只决定先后，不要求连续：原来的位置还排得下就不动，删掉中间的节点不用改写后面的
    var lastIndex = -1
    fun place(id: String): Int {
        lastIndex = storedIndex[id]?.takeIf { it > lastIndex } ?: (lastIndex + 1)
        return lastIndex
    }

    val written = mutableListOf<IndexedValue<MessageNode>>()
    val repositioned = mutableListOf<IndexedValue<MessageNode>>()
    val movedUnreadable = mutableListOf<MessageNodePosition>()
    fun placeUnreadable(after: String?) {
        unreadableAfter[after]?.forEach { id ->
            val index = place(id)
            if (index != storedIndex[id]) movedUnreadable += MessageNodePosition(id, index)
        }
    }

    placeUnreadable(after = null)
    current.forEach { node ->
        val id = node.id.toString()
        val index = place(id)
        val before = previousById[id]
        when {
            id !in storedIndex || before == null || before.messages != node.messages ->
                written += IndexedValue(index, node)

            index != storedIndex[id] || before.selectIndex != node.selectIndex ->
                repositioned += IndexedValue(index, node)
        }
        placeUnreadable(after = id)
    }
    return MessageNodeChanges(
        deletedIds = stored.map { it.id }.filter { it !in currentIds && it !in unreadable },
        written = written,
        repositioned = repositioned,
        movedUnreadable = movedUnreadable,
    )
}
