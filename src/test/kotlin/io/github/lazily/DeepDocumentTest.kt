package io.github.lazily

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Texts and lossless trees a peer controls,
 * nested or chained [DEEP] levels: no walk may use a call per level, and none
 * may cost a pass over the input per level. [DeepDocumentReferenceTest] checks the same walks
 * against recursive ones.
 */
class DeepDocumentTest {
    private val letters = String(CharArray(DEEP) { 'a' + it % 26 })

    // -- Text ----------------------------------------------------------------

    /** Everything a replica does with a text whose characters form one origin chain. */
    private fun exerciseText(
        doc: TextCrdt,
        text: String,
    ) {
        assertEquals(text, doc.text())
        val late = TextCrdt(90)
        late.applyDelta(doc.deltaSince(emptyMap()).reversed())
        assertEquals(text, late.text())
        val fork = doc.fork(91)
        val middle = text.length / 2
        fork.insert(middle, '|')
        fork.delete(0)
        doc.merge(fork)
        val merged = text.substring(1, middle) + "|" + text.substring(middle)
        assertEquals(merged, doc.text())
        doc.gcWith { true }
        assertEquals(merged, doc.text())
    }

    private fun chain(peerOf: (Int) -> Long): List<TextOp> =
        (1..DEEP).map { i ->
            TextOp(OpId(i.toLong(), peerOf(i)), letters[i - 1], if (i == 1) null else OpId(i - 1L, peerOf(i - 1)), null)
        }

    @Test
    fun text_by_one_author() = exerciseText(TextCrdt(1, letters), letters)

    @Test
    fun text_by_two_authors_taking_turns() = exerciseText(TextCrdt(3).also { it.applyDelta(chain { i -> 1L + i % 2 }) }, letters)

    @Test
    fun a_deleted_chain_is_collected_whole() {
        val doc = TextCrdt(3)
        doc.applyDelta(chain { 1 }.map { it.copy(deleted = OpId(DEEP + it.id.counter, 1)) })
        assertEquals(DEEP, doc.gcWith { true })
        assertTrue(doc.deltaSince(emptyMap()).isEmpty())
    }

    // -- Keys and the lossless tree --------------------------------------------

    @Test
    fun a_key_after_a_run_of_255s() {
        val key = keyBetween(ByteArray(DEEP) { -1 }, null)
        assertContentEquals(ByteArray(DEEP + 1) { if (it < DEEP) -1 else -128 }, key)
        assertEquals(List(DEEP) { 255 } + 128, keyBetween(List(DEEP) { 255 }, null))
        // Below `hi` at the first digit, then the same run.
        assertEquals(listOf(1) + List(DEEP) { 255 } + 133, keyBetween(listOf(1) + List(DEEP) { 255 } + 10, listOf(2)))
    }

    private fun create(
        counter: Int,
        parent: TreeNodeId,
        sort: List<Int>,
        seed: NodeSeed,
    ): TreeOp {
        val id = TreeOpId(counter.toLong(), 7)
        return TreeOp(id, TreeOpKind.CreateNode(TreeNodeId(id), parent, SortKey(sort, 7), seed))
    }

    private fun leaf(text: String) = NodeSeed.Leaf(LeafKind.Raw, text)

    /** One element inside another, [DEEP] times, with a leaf innermost. */
    private fun nestedElements(): List<TreeOp> {
        val ops = ArrayList<TreeOp>()
        var parent = TreeNodeId.ROOT
        for (i in 1..DEEP + 1) {
            ops += create(i, parent, listOf(128), if (i <= DEEP) NodeSeed.Element("e") else leaf("leaf"))
            parent = TreeNodeId(ops.last().id)
        }
        return ops
    }

    @Test
    fun a_sibling_key_of_255s_from_a_peer() {
        val tree = LosslessTreeCrdt(1)
        val theirs = create(1, TreeNodeId.ROOT, List(DEEP) { 255 }, leaf("a"))
        tree.applyUpdate(TreeUpdate(listOf(theirs)))
        tree.createNode(TreeNodeId.ROOT, TreeNodeId(theirs.id), leaf("b"))
        assertEquals("ab", tree.render())
    }

    @Test
    fun a_nested_tree_from_a_peer() {
        val tree = LosslessTreeCrdt(2)
        tree.applyUpdate(TreeUpdate(nestedElements()))
        assertEquals("leaf", tree.render())
        val copy = LosslessTreeCrdt(3)
        copy.applyUpdate(tree.diff(TreeVersionFrontier()))
        assertEquals("leaf", copy.render())
        assertEquals("leaf", tree.fork(4).render())
    }

    @Test
    fun a_nested_tree_delivered_children_first() {
        val tree = LosslessTreeCrdt(2)
        tree.applyUpdate(TreeUpdate(nestedElements().reversed()))
        assertEquals("leaf", tree.render())
        assertEquals(DEEP + 1, tree.liveNodeCount())
    }

    @Test
    fun a_wide_tree_from_a_peer() {
        val tree = LosslessTreeCrdt(2)
        tree.applyUpdate(
            TreeUpdate((1..DEEP).map { create(it, TreeNodeId.ROOT, listOf(it shr 16, it shr 8 and 255, it and 255, 1), leaf("a")) }),
        )
        assertEquals(DEEP, tree.render().length)
    }

    private companion object {
        const val DEEP = 50_000
    }
}
