package io.github.lazily

// -- Memoized semantic tree over a SourceTree (#lzsemtree) --------------------
//
// Native Kotlin port of `lazily-rs::sem_tree`. The syntactic document tree
// ([SourceTree]) holds *input* cells; the **semantic** tree (e.g. "unresolved
// prompts", "drainable heads", "section summaries") is a layer of **memoized
// slots** derived from it. [SemTree] builds one memoized slot per node that
// folds `(node value, child derived values) -> D`.
//
// Because each node has its own memo slot and a parent reads its *children's*
// derived slots (not their raw cells), the derivation is **incremental and
// glitch-free**: editing one node recomputes only that node's **ancestor chain**
// — a sibling subtree's derived value stays cached. And the memo guard means a
// node edit that doesn't change the folded result stops the recompute from
// propagating to the parent at all. Incrementality covers value edits, removals,
// and reorders of children; after structural growth call [build] again.

/**
 * A shared fold `(node value, children derived) -> derived`.
 */
fun interface SemFold<V, D> {
    fun fold(
        nodeValue: V,
        childDeriveds: List<D>,
    ): D
}

/** Read a slot via the non-reified internal accessor (returns [Any]). */
// Declared on [ComputeOps] so a read inside an [allocSemSlot] body (Compute
// receiver) tracks against the recomputing memo slot; a top-level
// `ctx.slotValue(...)` (Context receiver) is an untracked snapshot (#lzcellkernel).
private fun ComputeOps.slotValue(id: Int): Any = getSlotAny(id)

/** Subscribe the recomputing slot to slot [id] without reading it. */
private fun Compute.track(id: Int) = ctx.registerDependencyInternal(id, nodeId)

/** Allocate a memo slot over [compute] without a reified type parameter. */
private fun Context.allocSemSlot(compute: Compute.() -> Any?): Computed<Any> =
    slotAny(compute).let { Computed(handleToken(it)) }

/**
 * A memoized semantic derivation over a [SourceTree]: one `memo` slot per node,
 * each folding `(node value, child derived values) -> D`.
 *
 * @param K node-id type
 * @param D derived value type
 */
class SemTree<K : Any, D : Any> private constructor(
    private val rootToken: Long,
    private val nodes: Map<K, Long>,
) {
    /** The root derived slot. */
    fun root(): Computed<@UnsafeVariance D> = Computed(rootToken)

    /** Read the derived value at the root (reactive). */
    fun value(ops: ComputeOps): D {
        @Suppress("UNCHECKED_CAST")
        return ops.slotValue(nodeId(rootToken)) as D
    }

    /** The derived slot for a node id, if it was present at build time. */
    fun node(id: K): Computed<@UnsafeVariance D>? = nodes[id]?.let { Computed(it) }

    /** Read the derived value at a node id, if present (reactive). */
    fun nodeValue(
        ops: ComputeOps,
        id: K,
    ): D? {
        val slotToken = nodes[id] ?: return null
        @Suppress("UNCHECKED_CAST")
        return ops.slotValue(nodeId(slotToken)) as D
    }

    companion object {
        /**
         * Build the semantic tree from [rootId], folding each node with [fold]
         * (`fold(node_value, children_derived) -> derived`). Children are folded
         * in the tree's current order.
         */
        @Suppress("UNCHECKED_CAST")
        fun <K : Any, V : Any, D : Any> build(
            ctx: Context,
            tree: SourceTree<K, V>,
            rootId: K,
            fold: SemFold<V, D>,
        ): SemTree<K, D> {
            // Parents first, later siblings first; walked backwards that is
            // children first, in order. No tracking frame is active here, so
            // reading children does not create a spurious subscription.
            val root = SemNode(rootId, null)
            val walk = ArrayList<SemNode<K>>()
            val open = arrayListOf(root)
            while (open.isNotEmpty()) {
                val node = open.removeAt(open.lastIndex)
                walk.add(node)
                for (c in tree.children(node.id).keysNow()) {
                    val child = SemNode(c, node)
                    node.children[c] = child
                    open.add(child)
                }
            }
            val evaluation = SemEvaluation(ctx, tree)
            val nodes = LinkedHashMap<K, Long>()
            for (node in walk.asReversed()) {
                node.token = allocate(ctx, tree, node, fold, evaluation)
                evaluation.bySlot[node.slot] = node
                nodes[node.id] = node.token
            }
            return SemTree(root.token, nodes)
        }

        /**
         * Allocate the memo slot of one node, whose children have theirs.
         *
         * Returns the slot id (so the generic [D] never crosses a reified
         * `memo`/`get` boundary — slots are read back as `Any` and cast at the
         * public API).
         */
        private fun <K : Any, V : Any, D : Any> allocate(
            ctx: Context,
            tree: SourceTree<K, V>,
            node: SemNode<K>,
            fold: SemFold<V, D>,
            evaluation: SemEvaluation<K>,
        ): Long {
            val slot =
                ctx.allocSemSlot {
                    // Value-threaded tracked reads (#lzcellkernel): every read below
                    // goes through the [Compute] receiver, so the memo slot subscribes
                    // to this node's value cell, its child order slot, and each child
                    // memo slot — attributed to the memo slot being recomputed, not an
                    // ambient frame.
                    @Suppress("UNCHECKED_CAST")
                    val v = getCellAny(tree.value(node.id).id) as V // subscribe to this node's value cell
                    val orderSlot = tree.children(node.id).keys()
                    val children = node.live(slotValue(orderSlot.id) as List<*>)
                    evaluation.prepare(node, children)
                    val ds = ArrayList<Any?>(children.size)
                    for (child in children) ds.add(evaluation.read(this, child))

                    @Suppress("UNCHECKED_CAST")
                    fold.fold(v, ds as List<D>) as Any
                }
            return slot.token
        }
    }
}

/** One node of the tree as it was at build time. */
private class SemNode<K : Any>(
    val id: K,
    val parent: SemNode<K>?,
) {
    val children = LinkedHashMap<K, SemNode<K>>()
    var token = 0L
    val slot: Int get() = nodeId(token)

    /** The children among [ids], in that order. */
    fun live(ids: List<*>): List<SemNode<K>> = ids.mapNotNull { children[it] }
}

/**
 * Computes the stale part of a subtree children first, before the node above it
 * folds. Left to the folds alone, each first read of a child would nest one
 * compute deeper, and the depth of the tree is up to whoever wrote the document.
 */
private class SemEvaluation<K : Any>(
    private val ctx: Context,
    private val tree: SourceTree<K, *>,
) {
    /** Every node by its slot id. */
    val bySlot = HashMap<Int, SemNode<K>>()

    // A node whose fold threw, and what it threw, until its parent has read it.
    private var failedNode: SemNode<K>? = null
    private var failure: Throwable? = null

    fun prepare(
        node: SemNode<K>,
        children: List<SemNode<K>>,
    ) {
        if (failedNode?.parent === node) return
        val stale = ArrayList<SemNode<K>>()
        val open = ArrayList(children)
        while (open.isNotEmpty()) {
            val next = open.removeAt(open.lastIndex)
            if (!ctx.slotNeedsRefresh(next.slot)) continue
            stale.add(next)
            // A refresh looks at what the slot read last before it folds again.
            val below = LinkedHashSet<SemNode<K>>()
            for (dependency in ctx.slotDependencies(next.slot)) {
                bySlot[dependency]?.takeIf { it.parent === next }?.let { below.add(it) }
            }
            below.addAll(next.live(ctx.getSlotRaw(tree.children(next.id).keys().id) as List<*>))
            open.addAll(below)
        }
        for (next in stale.asReversed()) {
            try {
                ctx.getSlotRaw(next.slot)
            } catch (thrown: Throwable) {
                handUp(next, node, thrown)
                return
            }
        }
    }

    /**
     * Fail every node from [failed] up to [top]'s child, as nested reads would:
     * each parent subscribes to the child that failed, so repairing that child
     * reaches whoever reads the root, and later siblings are not computed.
     */
    private fun handUp(
        failed: SemNode<K>,
        top: SemNode<K>,
        thrown: Throwable,
    ) {
        var node = failed
        while (true) {
            failedNode = node
            failure = thrown
            val parent = node.parent!!
            if (parent === top) return
            if (!ctx.slotReads(parent.slot, node.slot)) runCatching { ctx.getSlotRaw(parent.slot) }
            node = parent
        }
    }

    /** Read [child] into the fold running in [compute]; rethrows the failure [prepare] met there. */
    fun read(
        compute: Compute,
        child: SemNode<K>,
    ): Any {
        val thrown = failure
        if (thrown == null || child !== failedNode) return compute.slotValue(child.slot)
        failedNode = null
        failure = null
        compute.track(child.slot)
        throw thrown
    }
}
