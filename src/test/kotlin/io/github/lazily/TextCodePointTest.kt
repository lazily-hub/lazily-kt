package io.github.lazily

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** One element per code point, as in every other binding: element ids must match across peers. */
class TextCodePointTest {
    private val mixed = "aé日😀b"
    private val characters = listOf("a", "é", "日", "😀", "b")

    private fun leafWith(text: String): Pair<LosslessTreeCrdt, TreeNodeId> {
        val tree = LosslessTreeCrdt(1)
        return tree to tree.createNode(TreeNodeId.ROOT, null, NodeSeed.Leaf(LeafKind.Token, text))
    }

    @Test
    fun one_element_and_one_op_per_code_point() {
        val inserted = TextCrdt(1).also { it.insertString(0, mixed) }
        for (text in listOf(TextCrdt(1, mixed), inserted)) {
            assertEquals(5, text.len())
            val ops = text.deltaSince(emptyMap())
            assertEquals(characters, ops.map { it.ch })
            assertEquals((1L..5L).map { OpId(it, 1) }, ops.map { it.id })
            assertEquals(listOf(null) + ops.dropLast(1).map { it.id }, ops.map { it.origin })
            assertEquals(mixed, TextCrdt(2).also { it.applyDelta(ops.reversed()) }.text())
        }
    }

    @Test
    fun indexes_count_code_points() {
        val text = TextCrdt(1, mixed)
        text.insert(4, "🙂")
        text.insert(6, '!')
        assertEquals("aé日😀🙂b!", text.text())
        text.delete(3)
        assertEquals("aé日🙂b!", text.text())
        text.insertString(3, "😀-")
        assertEquals("aé日😀-🙂b!", text.text())
        assertEquals(8, text.len())
    }

    @Test
    fun an_element_is_exactly_one_code_point() {
        for (ch in listOf("", "ab", "😀!")) {
            assertFailsWith<IllegalArgumentException> { TextOp(OpId(1, 1), ch, null, null) }
            assertFailsWith<IllegalArgumentException> { TextCrdt(1).insert(0, ch) }
        }
        assertEquals(TextOp(OpId(1, 1), "a", null, null), TextOp(OpId(1, 1), 'a', null, null))
    }

    @Test
    fun a_leaf_is_edited_split_and_merged_at_byte_offsets() {
        val (tree, leaf) = leafWith(mixed)
        val peer = tree.fork(2)
        // a: 1 byte, é: 2, 日: 3, 😀: 4.
        tree.editLeaf(leaf, 6, 4, "🙂🙃")
        assertEquals("aé日🙂🙃b", tree.render())
        assertFailsWith<TreeException> { tree.editLeaf(leaf, 8, 0, "x") }
        val edit = tree.diff(peer.frontier()).ops.single().kind as TreeOpKind.LeafEdit
        assertEquals(listOf("😀", "🙂", "🙃"), edit.ops.map { it.ch })

        val tail = tree.splitLeaf(leaf, 10)
        val split = tree.diff(peer.frontier()).ops.last().kind as TreeOpKind.SplitLeaf
        assertEquals(4, split.atChar)
        peer.applyUpdate(tree.diff(peer.frontier()))
        // Both sides rebuilt the leaves from their text: a later edit must find the same ids.
        peer.editLeaf(tail, 4, 0, "+")
        tree.applyUpdate(peer.diff(tree.frontier()))
        assertEquals("aé日🙂🙃+b", tree.render())
        tree.mergeAdjacentLeaves(leaf, tail)
        peer.applyUpdate(tree.diff(peer.frontier()))
        peer.editLeaf(leaf, 14, 1, "")
        tree.applyUpdate(peer.diff(tree.frontier()))
        assertEquals("aé日🙂🙃b", tree.render())
        assertEquals("aé日🙂🙃b", peer.render())
    }
}
