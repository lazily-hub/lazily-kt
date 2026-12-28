package io.github.lazily

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The walks [DeepDocumentTest] takes deep, on small random input, against the plain
 * recursive or repeated-pass form each of them replaced: same results, order
 * and failures.
 */
class DeepDocumentReferenceTest {
    private fun <T> Random.pick(items: List<T>): T = items[nextInt(items.size)]

    @Test
    fun text_garbage_collection() {
        repeat(300) { seed ->
            val random = Random(seed)
            val ids = ArrayList<OpId>()
            val ops =
                (1..random.nextInt(1, 30)).map { i ->
                    val origin = if (ids.isEmpty() || random.nextInt(5) == 0) null else random.pick(ids)
                    ids += OpId(i.toLong(), random.nextLong(1, 4))
                    TextOp(ids.last(), 'a' + i % 26, origin, if (random.nextInt(3) > 0) OpId(100L + i, random.nextLong(1, 4)) else null)
                }
            val stable = { id: OpId -> id.peer != 3L }

            val kept = ops.associateBy { it.id }.toMutableMap()
            while (true) {
                val referenced = kept.values.mapNotNull { it.origin }.toSet()
                if (!kept.values.removeAll { op -> op.deleted?.let(stable) == true && op.id !in referenced }) break
            }
            val doc = TextCrdt(9)
            doc.applyDelta(ops)
            val text = doc.text()
            assertEquals(ops.size - kept.size, doc.gcWith(stable), "seed $seed")
            assertEquals(kept.values.toSet(), doc.deltaSince(emptyMap()).toSet(), "seed $seed")
            assertEquals(text, doc.text(), "seed $seed")
        }
    }

    private fun recursiveKey(
        lo: List<Int>?,
        hi: List<Int>?,
    ): List<Int> {
        val result = ArrayList<Int>()
        for (i in 0..(lo?.size ?: 0) + (hi?.size ?: 0) + 2) {
            val a = lo?.getOrNull(i) ?: 0
            val b = if (hi != null) hi.getOrNull(i) ?: 0 else 256
            if (a + 1 < b) return result + (a + b) / 2
            result += a
            if (a < b) return result + recursiveKey(lo.orEmpty().drop(i + 1), null)
        }
        return result + 128
    }

    @Test
    fun keys_between_neighbours() {
        val random = Random(1)
        val digits = listOf(0, 0, 1, 2, 127, 128, 254, 255, 255, 255)

        fun key() = if (random.nextInt(6) == 0) null else List(random.nextInt(5)) { random.pick(digits) }
        repeat(20_000) {
            val lo = key()
            val hi = key()
            val expected = recursiveKey(lo, hi)
            assertEquals(expected, keyBetween(lo, hi), "$lo $hi")
            val asBytes = { digits: List<Int> -> ByteArray(digits.size) { i -> digits[i].toByte() } }
            assertEquals(asBytes(expected).toList(), keyBetween(lo?.let(asBytes), hi?.let(asBytes)).toList(), "$lo $hi")
        }
    }

    /** Replicas that edit concurrently; every op either of them made. */
    private fun treeHistory(random: Random): List<TreeOp> {
        val replicas = listOf(LosslessTreeCrdt(1), LosslessTreeCrdt(2), LosslessTreeCrdt(3))
        repeat(random.nextInt(5, 40)) {
            val tree = random.pick(replicas)
            val nodes = arrayListOf(TreeNodeId.ROOT)
            var at = 0
            while (at < nodes.size) nodes += tree.children(nodes[at++])
            val elements = nodes.filter { it == TreeNodeId.ROOT || tree.elementKind(it) != null }
            val leaves = nodes.filter { tree.leafKind(it) != null }
            when (random.nextInt(8)) {
                0, 1 -> tree.createNode(random.pick(elements), null, NodeSeed.Element("e"))
                2, 3 -> tree.createNode(random.pick(elements), nodes.random(random), NodeSeed.Leaf(LeafKind.Raw, "abc"))
                4 -> if (leaves.isNotEmpty()) tree.editLeaf(random.pick(leaves), 0, 0, "x")
                5 -> random.pick(leaves.ifEmpty { return@repeat }).let { tree.splitLeaf(it, tree.leafText(it).length / 2) }
                6 -> if (nodes.size > 1) tree.tombstoneNode(random.pick(nodes.drop(1)))
                7 -> tree.applyUpdate(random.pick(replicas).diff(tree.frontier()))
            }
        }
        return replicas.flatMap { it.diff(TreeVersionFrontier()).ops }.distinctBy { it.id }
    }

    /** Deliver [ops] by passing over the buffer until a pass applies nothing. */
    private fun deliverInPasses(
        tree: LosslessTreeCrdt,
        ops: List<TreeOp>,
    ) {
        val nodes = hashSetOf(TreeNodeId.ROOT)
        val held = HashSet<TreeOpId>()
        var pending = ops
        while (true) {
            val blocked = ArrayList<TreeOp>()
            for (op in pending) {
                val ready =
                    when (val k = op.kind) {
                        is TreeOpKind.CreateNode -> k.parent in nodes
                        is TreeOpKind.Tombstone -> k.node in nodes
                        is TreeOpKind.Reorder -> k.node in nodes
                        is TreeOpKind.LeafEdit -> k.node in nodes && k.prev in held
                        is TreeOpKind.SplitLeaf -> k.node in nodes && k.prev in held
                        is TreeOpKind.MergeLeaves -> k.left in nodes && k.right in nodes && k.prevLeft in held && k.prevRight in held
                    }
                if (!ready) {
                    blocked += op
                    continue
                }
                tree.applyUpdate(TreeUpdate(listOf(op)))
                held += op.id
                (op.kind as? TreeOpKind.CreateNode)?.let { nodes += it.id }
                (op.kind as? TreeOpKind.SplitLeaf)?.let { nodes += it.new }
            }
            if (blocked.size == pending.size) return
            pending = blocked
        }
    }

    @Test
    fun tree_delivery_in_any_order() {
        repeat(400) { seed ->
            val random = Random(seed)
            val ops = treeHistory(random).shuffled(random)
            val lost = ops.drop(random.nextInt(2))
            val expected = LosslessTreeCrdt(8)
            deliverInPasses(expected, lost)
            val actual = LosslessTreeCrdt(9)
            actual.applyUpdate(TreeUpdate(lost))
            assertEquals(expected.render(), actual.render(), "seed $seed")
            assertEquals(expected.liveNodeCount(), actual.liveNodeCount(), "seed $seed")
            assertEquals(expected.diff(TreeVersionFrontier()), actual.diff(TreeVersionFrontier()), "seed $seed")
            // Whatever was still blocked is applied once the lost op arrives.
            expected.applyUpdate(TreeUpdate(ops))
            actual.applyUpdate(TreeUpdate(ops.take(1)))
            assertEquals(expected.diff(TreeVersionFrontier()), actual.diff(TreeVersionFrontier()), "seed $seed")
        }
    }
}
