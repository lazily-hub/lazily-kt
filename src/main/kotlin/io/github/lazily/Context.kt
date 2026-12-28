package io.github.lazily

// -- Handles -----------------------------------------------------------------
//
// The value-node concept `Cell<T>` and its two concrete kinds `Source` /
// `Computed` live in Cell.kt (the v2 Cell kernel — #lzcellkernel). Effect stays
// here: it is a sink, outside the `Cell` hierarchy.

/** Reference to a registered side-effecting observer. Dispose to stop reruns. */
class Effect
@PublishedApi
internal constructor(
    @PublishedApi internal val token: Long,
) : GraphNode {
    internal val id: Int get() = nodeId(token)
    override val nodeId: Int get() = id
    override val nodeGeneration: Int get() = nodeGeneration(token)
}

// -- Context -----------------------------------------------------------------

private const val INITIAL_NODE_CAPACITY = 16

/**
 * A reactive dependency graph: the lazily-rs `Context` semantics ported to
 * native Kotlin.
 *
 * The kernel is the value-node concept [Cell]`<T>` (see Cell.kt) over two
 * concrete kinds — [Source] (written from outside) and [Computed] (computed from
 * upstream) — plus [Effect] (a side-effecting sink, outside the hierarchy).
 * Reading any cell inside a computation auto-registers a dependency edge; writing
 * a source invalidates dependents.
 *
 * - A [Computed] marks dirty on invalidation and recomputes on the next read
 *   (pull-based, glitch-free: a computed that reads other computeds always
 *   observes values consistent with the current inputs). Every [Computed] is
 *   **guarded** (`==`) — there is no unguarded mode — so an equal recompute
 *   suppresses downstream (matching TC39 `Signal.Computed`).
 * - A [Source] uses a `==` guard: setting an equal value is a no-op.
 * - An **eager** computed (`computed().eager()`) re-materializes its value by the
 *   time the invalidating `set`/`batch` returns. This is the eager construction
 *   that retires the former `Signal`; eagerness is a bit on the node plus the
 *   [eagerBy] side table, not a distinct type.
 * - Effects rerun after any tracked dependency invalidates.
 *
 * Single-threaded by design (mirrors lazily-rs `Context`, which uses `RefCell`).
 * A thread-safe counterpart would mirror `ThreadSafeContext`.
 *
 * Compose with [StateMachine] for a reactive FSM, exactly as in lazily-rs/py/zig.
 */
class Context : ComputeOps {
    private sealed interface Node {
        class Cell(
            var value: Any?,
            val dependents: SmallEdgeList = SmallEdgeList(),
        ) : Node

        class Slot(
            var value: Any? = null,
            var hasValue: Boolean = false,
            val compute: Compute.() -> Any? = { null },
            // Propagate guard as an equality predicate: `true` = equal =
            // suppress downstream. `null` = natural equality (`==`), the guarded
            // `computed` default. A non-null predicate is installed by
            // `computedRippleWhen`, where it is the negation of the caller's
            // `changed` (true = propagate) — see slotAnyWithEquals (#lzcellkernel).
            val equalsFn: ((Any?, Any?) -> Boolean)? = null,
            val dependencies: SmallEdgeList = SmallEdgeList(),
            val dependents: SmallEdgeList = SmallEdgeList(),
            var dirty: Boolean = false,
            var forceRecompute: Boolean = false,
            var inProgress: Boolean = false,
            // "Am I eager?" — an eager computed has an eager puller effect
            // (`computed().eager()`). Free: lands in the padding the other bools
            // already occupy. The puller's id is kept off the node in the
            // [eagerBy] side table (#lzcellkernel §9.3.3), so a lazy computed
            // pays nothing.
            var eager: Boolean = false,
        ) : Node

        class Effect(
            val run: Compute.() -> (() -> Unit)?,
            val dependencies: SmallEdgeList = SmallEdgeList(),
            var cleanup: (() -> Unit)? = null,
            var forceRun: Boolean = false,
        ) : Node
    }

    // Dense node arena indexed directly by id (mirrors lazily-rs
    // `Vec<Option<Node>>` context.rs ~161-175). ids are dense 1..nextId with
    // LIFO recycling via [freeIds], so a direct array index replaces the
    // `HashMap<Int,Node>` lookup and eliminates Int autoboxing on every op.
    private var nodes: Array<Node?> = arrayOfNulls(INITIAL_NODE_CAPACITY)
    private var generations: IntArray = IntArray(INITIAL_NODE_CAPACITY)
    private var nextId: Int = 1
    private val freeIds: ArrayDeque<Int> = ArrayDeque()

    // Execution stack of currently-recomputing slot / running effect ids. Under
    // value-threaded tracking (#lzcellkernel) this does NOT drive edge attribution
    // — that rides *entirely* in the per-recompute [Compute] view, and the ambient
    // compatibility bridge that once consulted this stack from [getSlotAny] /
    // [getCellAny] is deleted. It survives ONLY for the glitch-free reentrancy skip
    // in [notifySlotValueChanged]: a dependent already mid-recompute reads the fresh
    // value directly, so it must not be re-invalidated. (The single-threaded core
    // has no ambient tracking stack; `ThreadSafeContext` / `AsyncContext` keep their
    // own ambient engines, matching lazily-rs.)
    private val executingStack: ArrayDeque<Int> = ArrayDeque()

    // Generation stamps of the recompute/effect frames currently on
    // [executingStack]. A [Compute] view captures the generation of the frame
    // that minted it; [assertComputeValid] rejects a read whose generation has
    // left this stack — the runtime half of the non-escapability fortification
    // (the JVM cannot forbid storing the view at compile time).
    private var computeGenCounter: Long = 0
    private val liveGenerations: ArrayDeque<Long> = ArrayDeque()

    private val pendingEffects: ArrayDeque<Int> = ArrayDeque()
    private val scheduledEffects: MutableSet<Int> = HashSet()
    private var flushingEffects: Boolean = false

    @PublishedApi
    internal var batchDepth: Int = 0
    private val batchedCells: MutableSet<Int> = HashSet()
    private val batchedSlots: MutableSet<Int> = HashSet()

    // "Which effect keeps me eager?" — one entry per EAGER computed, keyed by the
    // computed's slot id, valued by its puller effect id (#lzcellkernel §9.3.3).
    // Owner-keyed, so it MUST be cleared on computed disposal/lazy or LIFO id
    // recycling would alias a stale puller onto an unrelated node — the same
    // hazard `recycled_id_inherits_nothing` guards. A lazy computed is absent.
    private val eagerBy: HashMap<Int, Effect> = HashMap()

    /**
     * Depth of the disposal-driven invalidation cascade (`#lzspecedgeindex`).
     *
     * Non-zero while [detachDependents] is walking the cone left behind by a
     * teardown. That walk exists because detaching edges is not enough: a
     * dependent still holding a value it computed *through* the disposed node
     * would serve it forever instead of erroring (`lazily-rs` 5db90d2;
     * `lazily-js` had the identical defect in 4d20670).
     *
     * While it is set the cascade is **mark-only** — [scheduleEffect] drops the
     * effect entirely. Disposal is not a publish: running an effect here
     * re-enters a compute that reads the node being torn down, which turns
     * `dispose` itself into a throw and breaks teardown idempotence. The
     * contract is "the dependent errors on its next *recompute*", and that
     * recompute is driven by a real write.
     *
     * A depth counter rather than a flag because teardown nests: an effect
     * cleanup run by one disposal may dispose a scope of its own.
     */
    private var disposalDepth: Int = 0

    // -- Creation ----------------------------------------------------------

    /**
     * A [Source] with an initial value — a node written from outside. `set`
     * invalidates dependents on `==` change. Defaults to the keep-latest policy;
     * a policy-carrying source is [mergeCell] (see Merge.kt).
     */
    inline fun <reified T : Any> source(value: T): Source<T> {
        val id = cellAny(value)
        return Source(handleToken(id))
    }

    /** @suppress Renamed to [source] (the Cell kernel — #lzcellkernel). */
    @Deprecated("Renamed to source (the Cell kernel — #lzcellkernel).", ReplaceWith("source(value)"))
    inline fun <reified T : Any> cell(value: T): Source<T> = source(value)

    @PublishedApi
    internal fun cellAny(value: Any): Int {
        val id = allocId()
        nodes[id] = Node.Cell(value)
        return id
    }

    /**
     * A [Computed] computed from upstream — **guarded** (`==`), so an equal
     * recompute suppresses downstream (matching TC39 `Signal.Computed`). Lazy
     * until read; make it eager with `.eager(ctx)`.
     *
     * Every computed cell is guarded; there is no unguarded mode. The former
     * `memo` constructor is removed (it was already an alias of the guarded
     * form), and `computed` — which historically named the *unguarded* form in
     * these bindings — is now the guarded default.
     */
    inline fun <reified T : Any> computed(noinline compute: Compute.() -> T): Computed<T> {
        val id = slotAny { compute() }
        return Computed(handleToken(id))
    }

    /** @suppress Renamed to [computed]. */
    @Deprecated("Renamed to computed (guarded by default; v2 Cell kernel — #lzcellkernel).", ReplaceWith("computed(compute)"))
    inline fun <reified T : Any> slot(noinline compute: Compute.() -> T): Computed<T> = computed(compute)

    /**
     * A **guarded [Computed]** with an explicit change predicate
     * (`#lzcellkernel`).
     *
     * Like [computed], but propagation is gated by `changed(old, new)` instead
     * of the value's natural equality (`equals`): `changed` returns `true` to
     * **propagate** the recompute downstream, and `false` to **suppress** it
     * (treat it as "no meaningful change"). So `computed(f)` is exactly
     * `computedRippleWhen(f) { o, n -> o != n }` (natural equality), and the
     * always-propagate pass-through is `computedRippleWhen(f) { _, _ -> true }`
     * — the identity the deprecated pass-through [slot] name once carried in the
     * other bindings (here [slot] is a guarded alias of [computed]).
     *
     * Use it for a **custom significance policy** — dedup a large value by a
     * version/hash field, epsilon float compare, hysteresis, a monotonic gate,
     * or "propagate every N" when the counter lives in the value.
     *
     * The value is **always computed** (the predicate needs `new`); `changed`
     * gates only the downstream cascade, not the computation. `changed` MUST be
     * a **pure** function of `(old, new)` — reading value-carried state
     * (version/counter/sequence) is fine and stays deterministic; capturing
     * external mutable state is not (it keys off recompute/read frequency under
     * laziness and breaks determinism).
     */
    inline fun <reified T : Any> computedRippleWhen(
        noinline compute: Compute.() -> T,
        noinline changed: (old: T, new: T) -> Boolean,
    ): Computed<T> =
        slotAnyWithEquals(
            { compute() },
            // Internal engine guards on equality (true = equal = suppress);
            // `changed` is its negation (true = propagate).
            { old, new ->
                @Suppress("UNCHECKED_CAST")
                !changed(old as T, new as T)
            },
        ).let { Computed(handleToken(it)) }

    @PublishedApi
    internal fun slotAny(compute: Compute.() -> Any?): Int {
        val id = allocId()
        nodes[id] = Node.Slot(compute = compute)
        return id
    }

    @PublishedApi
    internal fun slotAnyWithEquals(
        compute: Compute.() -> Any?,
        equals: (Any?, Any?) -> Boolean,
    ): Int {
        val id = allocId()
        nodes[id] = Node.Slot(compute = compute, equalsFn = equals)
        return id
    }

    /**
     * Run [run] immediately, then rerun it after any tracked cell/computed it
     * reads invalidates. [run] may return a cleanup closure (`(() -> Unit)?`);
     * cleanup runs before each rerun and on dispose.
     */
    fun effect(run: Compute.() -> (() -> Unit)?): Effect {
        val id = effectAny(run)
        return Effect(handleToken(id))
    }

    @PublishedApi
    internal fun effectAny(run: Compute.() -> (() -> Unit)?): Int {
        val id = allocId()
        nodes[id] = Node.Effect(run = run, forceRun = true)
        scheduleEffect(id, force = false)
        flushEffects()
        return id
    }

    // -- Read --------------------------------------------------------------

    /**
     * Read any [Cell] — the genus read. A [Computed] is refreshed/recomputed
     * if necessary; a [Source] returns its stored value. Auto-subscribes the
     * reading node either way.
     *
     * Dispatches on the **handle's** kind, not the arena node's: a stale handle
     * whose id was recycled (LIFO) onto a node of another kind must throw
     * [DisposedNodeException], not silently read the new occupant
     * (`recycled_id_inherits_nothing`). `getSlotAny` / `getCellAny` each enforce
     * that the live node matches the expected kind.
     */
    inline fun <reified T : Any> get(cell: Cell<T>): T {
        @Suppress("UNCHECKED_CAST")
        return when (cell) {
            is Computed<*> -> getSlotAny(cell.id)
            is Source<*> -> getCellAny(cell.id)
        } as T
    }

    /** @suppress Reads are unified on the genus [get]. */
    @Deprecated("Reads are unified — use `get` on any Cell (#lzcellkernel).", ReplaceWith("get(handle)"))
    inline fun <reified T : Any> getCell(handle: Source<T>): T = get(handle)

    /**
     * The genus read of a computed cell through the [Context] surface
     * (`#lzcellkernel`): refresh if necessary and return the value.
     *
     * The [Context] is the **top-level / untracked** read surface: reading through
     * it registers **no** dependency edge. Dependency tracking is now *solely*
     * value-threaded — the only surface that forms an edge is the per-recompute
     * [Compute] view handed to a compute/effect closure (`getSlotRaw`/`getCellRaw`
     * plus [registerDependencyInternal]). The former ambient **compatibility
     * bridge** — attributing a captured `ctx.get(...)` to the top of [executingStack]
     * — is deleted (`#lzcellkernel`): every domain reader now threads a
     * [ComputeOps] surface, so a read inside a recompute goes through the [Compute]
     * view, and a `ctx.get(...)` at top level (or a snapshot read) registers nothing.
     */
    override fun getSlotAny(id: Int): Any {
        if (nodes[id] !is Node.Slot) throw DisposedNodeException(id, "slot")
        return getSlotRaw(id)
    }

    /** The genus read of a source cell through [Context] — untracked counterpart of [getSlotAny]. */
    override fun getCellAny(id: Int): Any {
        val node = nodes[id] as? Node.Cell ?: throw DisposedNodeException(id, "cell")
        return node.value as Any
    }

    /**
     * The **raw untracked** read of a computed cell: refresh and return, register
     * **no** edge and consult no bridge. The value-threaded [Compute] surface and
     * the [Untracked] escape both read through here.
     */
    internal fun getSlotRaw(id: Int): Any {
        if (nodes[id] !is Node.Slot) throw DisposedNodeException(id, "slot")
        refreshSlot(id)
        val node = nodes[id] as? Node.Slot ?: throw DisposedNodeException(id, "slot")
        check(node.hasValue) { "slot $id has no value" }
        return node.value as Any
    }

    /** The **raw untracked** read of a source cell — counterpart of [getSlotRaw]. */
    internal fun getCellRaw(id: Int): Any {
        val node = nodes[id] as? Node.Cell ?: throw DisposedNodeException(id, "cell")
        return node.value as Any
    }

    /** The untracked read surface over this context (lazily-rs `Compute::untracked`). */
    override fun untracked(): ComputeOps = Untracked(this)

    /** The owning context is itself, for construction ops over the [ComputeOps] surface. */
    override val computeContext: Context get() = this

    /**
     * Validate that a [Compute] view minted for [nodeId] at frame [gen] is still
     * live — its recompute frame has not returned and the node has not been
     * disposed. The runtime half of non-escapability: a stored-and-replayed view
     * (which the JVM cannot forbid at compile time) throws here rather than
     * registering an edge against the wrong or a disposed node.
     */
    internal fun assertComputeValid(
        nodeId: Int,
        gen: Long,
    ) {
        check(liveGenerations.isNotEmpty() && gen in liveGenerations) {
            "lazily: a Compute view was used outside its recompute (escaped or stale); " +
                "tracked reads must go through the view handed to the closure while it runs"
        }
        check(nodes[nodeId] != null) {
            "lazily: the recomputing node $nodeId was disposed mid-recompute"
        }
    }

    /** Value-threaded edge registration used by [Compute] (`#lzcellkernel`). */
    internal fun registerDependencyInternal(
        dependencyId: Int,
        dependentId: Int,
    ) = registerDependency(dependencyId, dependentId)

    // -- Write -------------------------------------------------------------

    /** @suppress Writes are kind-restricted extensions — use `sourceCell.set(ctx, value)` (Cell.kt). */

    /** Write a [Source]; a no-op when the new value is equal to the old value. */
    fun <T : Any> set(
        handle: Source<T>,
        value: T,
    ) = setCellAny(handle.id, value)

    @Deprecated("Writes are unified — use `set` (#lzcellkernel).", ReplaceWith("set(handle, value)"))
    fun <T : Any> setCell(
        handle: Source<T>,
        value: T,
    ) = set(handle, value)

    @PublishedApi
    internal fun setCellAny(
        id: Int,
        value: Any,
    ) {
        // A write that silently vanishes is the same failure mode as a read that
        // silently returns stale.
        val node = nodes[id] as? Node.Cell ?: throw DisposedNodeException(id, "cell")
        if (node.value != value) {
            node.value = value
            if (isBatching()) {
                batchedCells.add(id)
            } else {
                // Store-without-cascade: flush only when the dependent cone holds
                // an Effect; a cell with no active reactor stores its value +
                // dirty-marks lazy slots but pays no flush (§4.0 merge cost law).
                if (invalidateCellDependentsNow(id)) flushEffects()
            }
        }
    }

    // -- Batch -------------------------------------------------------------

    /** Run several cell updates as one invalidation + effect flush at the outermost batch. */
    inline fun batch(run: Context.() -> Unit) {
        batchDepth++
        try {
            run()
        } finally {
            finishBatch()
        }
    }

    @PublishedApi
    internal fun finishBatch() {
        check(batchDepth > 0) { "finishBatch without active batch" }
        batchDepth--
        if (batchDepth == 0) flushBatched()
    }

    private fun flushBatched() {
        // Merged frontier: collect invalidation roots from ALL batched cells +
        // slots into ONE DFS pass (#lzbatchborrow, mirrors lazily-rs
        // flush_batched_invalidations). Avoids N separate DFS walks for N
        // batched cells.
        val stack = ArrayDeque<Int>()
        val forceStack = ArrayDeque<Boolean>()
        for (cellId in batchedCells) {
            val cell = nodes[cellId] as? Node.Cell ?: continue
            for (dep in cell.dependents) {
                stack.addLast(dep)
                forceStack.addLast(true)
            }
        }
        batchedCells.clear()
        for (slotId in batchedSlots) {
            stack.addLast(slotId)
            forceStack.addLast(true)
        }
        batchedSlots.clear()
        runFrontier(stack, forceStack)
        flushEffects()
    }

    private fun isBatching(): Boolean = batchDepth > 0

    /**
     * Batch-aware external invalidation of derived slots (used by demand-driven
     * readers like [QueueCell] reader-kinds that derive from an out-of-graph
     * mutation source). Marks each slot dirty and cascades to dependents, then
     * flushes effects exactly once. Inside a [batch] the flush is deferred to the
     * boundary. A slot with no subscriber cascades to nothing — an unobserved op
     * pays effectively nothing.
     */
    internal fun invalidateSlots(ids: IntArray) {
        if (isBatching()) {
            for (id in ids) batchedSlots.add(id)
            return
        }
        val stack = ArrayDeque<Int>()
        val forceStack = ArrayDeque<Boolean>()
        for (id in ids) {
            stack.addLast(id)
            forceStack.addLast(true)
        }
        val scheduled = runFrontier(stack, forceStack)
        if (scheduled) flushEffects()
    }

    // -- Dispose -----------------------------------------------------------

    /** Dispose an effect: deschedule, drop edges, run its cleanup, recycle the id. */
    fun disposeEffect(handle: Effect) = disposeNode(handle)

    fun isEffectActive(handle: Effect): Boolean = resolve(handle) is Node.Effect

    // -- Disposal + degree introspection (`#lzspecedgeindex`) --------------

    /**
     * Resolve a handle to its live node, or `null` if the handle is stale.
     *
     * A handle is stale when the arena slot is empty, its allocation generation
     * differs, **or** it holds a node of a different kind. The last case is not
     * hypothetical here: ids are recycled LIFO, so a disposed cell's id is handed to the next node created, and a
     * caller still holding the old [Source] would otherwise tear down an
     * unrelated slot. Reading the node's kind out of the arena before acting is
     * exactly what `recycled_id_inherits_nothing.json` requires.
     *
     * The generation comparison closes the same-kind ABA case before any graph,
     * scheduler, or cleanup state is touched.
     */
    private fun resolve(node: GraphNode): Node? {
        val id = node.nodeId
        if (id < 0 || id >= nodes.size) return null
        val n = nodes[id] ?: return null
        if (generations[id] != node.nodeGeneration) return null
        return when (node) {
            is Source<*> -> n as? Node.Cell
            is Computed<*> -> n as? Node.Slot
            is Effect -> n as? Node.Effect
        }
    }

    /**
     * How many nodes currently depend on [node] — the size of its reverse edge
     * set.
     *
     * This is the observable the disposal contract is written against: a
     * subscribe/unsubscribe cycle that disposes what it creates must leave this
     * at its starting value no matter how many cycles run. A binding that leaks
     * reports total-ever-created here instead of live-subscriber count, and pays
     * for it twice — in memory, and in propagation, since every publish walks
     * the whole list.
     *
     * `0` for a disposed node, and for effects, which are pure sinks.
     */
    fun dependentCount(node: GraphNode): Int =
        when (val n = resolve(node)) {
            is Node.Cell -> n.dependents.size
            is Node.Slot -> n.dependents.size
            else -> 0
        }

    /**
     * How many nodes [node] currently depends on — the size of its forward edge
     * set. Counterpart to [dependentCount]: disposal must detach both
     * directions, and a binding that detaches only one leaves a dangling
     * half-edge visible here.
     *
     * `0` for a disposed node, and for cells, which are pure sources.
     */
    fun dependencyCount(node: GraphNode): Int =
        when (val n = resolve(node)) {
            is Node.Slot -> n.dependencies.size
            is Node.Effect -> n.dependencies.size
            else -> 0
        }

    /** Whether [node] has been torn down. A disposed node reads as a [DisposedNodeException]. */
    fun isDisposed(node: GraphNode): Boolean = resolve(node) == null

    /**
     * Tear [node] out of the graph, dispatching on the kind found in the arena.
     *
     * Detaches both edge directions, marks the surviving dependent cone dirty
     * (see [detachDependents]), recycles the id, and makes the node read as a
     * [DisposedNodeException]. Idempotent, and a no-op on a stale handle, so
     * teardown paths compose.
     *
     * Without this a node is permanent. Handles are copyable id/generation values, not owners, so
     * dropping every handle reclaims nothing — and the JVM's tracing GC does not
     * help either, because the arena and the reverse edge set hold *strong*
     * references to every node that ever read a source. A long-lived source's
     * dependent list therefore keeps lengthening under subscribe/unsubscribe
     * churn even though the live subscriber count is constant.
     *
     * Callers must ensure nothing still reads [node] in a live computation: a
     * dependent that does errors on its next recompute.
     */
    fun disposeNode(node: GraphNode) {
        val resolved = resolve(node) ?: return
        disposeResolved(node.nodeId, resolved)
    }

    /** @suppress Kind-agnostic teardown — prefer `computed.dispose(ctx)`. */
    @Deprecated("Use `cell.dispose(ctx)` (#lzcellkernel).", ReplaceWith("handle.dispose(this)"))
    fun disposeSlot(handle: Computed<*>) = disposeNode(handle)

    /** @suppress Kind-agnostic teardown — prefer `sourceCell.dispose(ctx)`. */
    @Deprecated("Use `cell.dispose(ctx)` (#lzcellkernel).", ReplaceWith("handle.dispose(this)"))
    fun disposeCell(handle: Source<*>) = disposeNode(handle)

    /**
     * The single teardown path all three kinds share.
     *
     * The order is load-bearing:
     *
     *  1. Vacate the arena slot first, so a re-entrant disposal (an effect
     *     cleanup that ends its own scope) resolves to `null` and is a no-op
     *     rather than a second teardown, and so the mark-only cascade in step 4
     *     cannot walk back into this node.
     *  2. Detach **upstream** — remove this node from each dependency's
     *     dependent list. Skipping this is the leak the whole disposal contract
     *     exists for.
     *  3. Detach **downstream** — remove this node from each dependent's
     *     dependency list, so no surviving node holds a dangling half-edge. In a
     *     recycling arena this is a correctness requirement, not just hygiene: a
     *     stale forward edge would re-point at whichever node next takes the id.
     *  4. Mark the surviving dependent cone dirty. The step that is easy to omit
     *     and that leaves a live reader frozen on a value it computed *through*
     *     this node.
     *
     * The id is recycled at step 1 and effect cleanups run last, after the node
     * is fully detached, so a cleanup observes a consistent graph.
     */
    private fun disposeResolved(
        id: Int,
        node: Node,
    ) {
        nodes[id] = null
        freeIds.addLast(id)
        when (node) {
            is Node.Cell -> detachDependents(id, node.dependents)
            is Node.Slot -> {
                // A eager computed owns a puller effect: tear it down and clear
                // the owner-keyed side-table entry, or LIFO id recycling would
                // strand the puller and alias its id onto the next node
                // (#lzcellkernel §9.3.4). The bit means disposal always knows.
                if (node.eager) eagerBy.remove(id)?.let { disposeNode(it) }
                for (dep in node.dependencies) removeDependentEdge(dep, id)
                node.dependencies.clear()
                detachDependents(id, node.dependents)
            }
            is Node.Effect -> {
                // Only search the pending queue when the effect is actually in
                // it (`#lzspecedgeindex`). `scheduledEffects` already answers
                // that in O(1), and the unguarded scan was quadratic in fan-out
                // for a reason that is not obvious:
                // `kotlin.collections.ArrayDeque.indexOf` computes
                // `tail = (head + size) % capacity` and takes its wraparound
                // branch on `head >= tail`, which an *empty* deque satisfies
                // (`tail == head`). It then scans `head until capacity` plus
                // `0 until tail` — the whole backing array. The deque never
                // shrinks, so after one wide flush every later dispose scanned
                // width slots looking for an id that could not be there, and
                // tearing down a width-W fan-out cost O(W^2).
                if (scheduledEffects.remove(id)) pendingEffects.remove(id)
                for (dep in node.dependencies) removeDependentEdge(dep, id)
                node.dependencies.clear()
                // Effects are pure sinks: nothing depends on one, so there is no
                // cone to dirty. The cleanup is the observable side effect, and
                // it runs last.
                node.cleanup?.invoke()
            }
        }
    }

    /**
     * Detach every dependent of the node just removed at [id], then dirty the
     * surviving cone **without scheduling anything**.
     *
     * Reuses [runFrontier] — the same iterative DFS every publish walks — rather
     * than a second traversal, so "transitively reached" has exactly one
     * definition in this library and the two cannot drift.
     */
    private fun detachDependents(
        id: Int,
        dependents: SmallEdgeList,
    ) {
        if (dependents.isEmpty()) return
        val snapshot = dependents.toList()
        dependents.clear()
        for (parent in snapshot) removeDependencyEdge(parent, id)
        disposalDepth++
        try {
            val stack = ArrayDeque<Int>()
            val forceStack = ArrayDeque<Boolean>()
            for (parent in snapshot) {
                stack.addLast(parent)
                forceStack.addLast(true)
            }
            runFrontier(stack, forceStack)
        } finally {
            disposalDepth--
        }
    }

    /** Remove [depId] from [parentId]'s forward (dependency) edge set. */
    private fun removeDependencyEdge(
        parentId: Int,
        depId: Int,
    ) {
        when (val parent = nodes[parentId]) {
            is Node.Slot -> removeEdge(parent.dependencies, depId)
            is Node.Effect -> removeEdge(parent.dependencies, depId)
            else -> {}
        }
    }

    /**
     * Open a teardown scope: nodes created through it are disposed when it ends.
     *
     * Grouping bounds *teardown*, not visibility — a scoped node reads
     * parent-owned and sibling-scope-owned nodes freely, and scoping never
     * restricts what an edge may point at.
     *
     * Same caveat as [disposeNode]: ending a scope tears down its nodes even if
     * something outside still names them, and that reader errors on its next
     * recompute. [TeardownScope] is [AutoCloseable], so prefer
     * `ctx.scope().use { ... }` whenever the lifetime is lexical.
     */
    fun scope(): TeardownScope = TeardownScope(this)

    // -- Eager computeds (the eager construction; #lzcellkernel §9.3) -------

    /**
     * Ensure the formula at [id] is eager: attach a puller [Effect] that
     * re-materializes it after each invalidation, mark the eager bit, and record
     * the puller in [eagerBy]. Idempotent — a second call is a no-op, so a
     * formula never accumulates two pullers (the `#lzsignaleager` double-compute
     * cannot be built).
     */
    internal fun makeEager(handle: Computed<*>) {
        val id = handle.id
        val node = resolve(handle) as? Node.Slot ?: throw DisposedNodeException(id, "formula")
        if (node.eager) return
        val effect =
            effectAny {
                getSlotAny(id)
                null
            }
        node.eager = true
        eagerBy[id] = Effect(handleToken(effect))
    }

    /** Make the computed lazy at [id]: dispose its puller, clear the bit and side-table entry. */
    internal fun makeLazy(handle: Computed<*>) {
        val node = resolve(handle) as? Node.Slot ?: return
        val id = handle.id
        if (!node.eager) return
        node.eager = false
        eagerBy.remove(id)?.let { disposeNode(it) }
    }

    /** Whether the formula at [id] is currently eager. */
    internal fun isEager(handle: Computed<*>): Boolean = (resolve(handle) as? Node.Slot)?.eager == true

    /** Whether a computed cell currently has a fresh cached value (testing). */
    fun isSet(handle: Computed<*>): Boolean {
        val node = resolve(handle) as? Node.Slot ?: return false
        return node.hasValue && !node.dirty
    }

    // -- Internals: id + edges --------------------------------------------

    private fun allocId(): Int {
        val recycled = freeIds.removeLastOrNull()
        val id = recycled ?: nextId++
        if (id >= nodes.size) {
            var newCap = nodes.size
            while (newCap <= id) newCap *= 2
            nodes = nodes.copyOf(newCap)
            generations = generations.copyOf(newCap)
        }
        generations[id] = generations[id] + 1
        return id
    }

    @PublishedApi
    internal fun handleToken(id: Int): Long = nodeToken(id, generations[id])

    // Edge containers: see EdgeList.kt. SmallEdgeList inlines the 0-2 edge case
    // (#lzktsmalledgelist), scans for dedup while the degree is small, and
    // promotes to a hash index above EDGE_INDEX_THRESHOLD (#lzspecedgeindex) so
    // that a wide fan-out registers in amortized O(1) per edge instead of
    // degrading to O(n^2). Dedup is built into SmallEdgeList.add.
    private fun addEdge(
        edges: SmallEdgeList,
        id: Int,
    ) {
        edges.add(id)
    }

    private fun removeEdge(
        edges: SmallEdgeList,
        id: Int,
    ) {
        edges.remove(id)
    }

    private fun registerDependency(
        depId: Int,
        parentId: Int,
    ) {
        when (val dep = nodes[depId]) {
            is Node.Cell -> addEdge(dep.dependents, parentId)
            is Node.Slot -> addEdge(dep.dependents, parentId)
            else -> {}
        }
        when (val parent = nodes[parentId]) {
            is Node.Slot -> addEdge(parent.dependencies, depId)
            is Node.Effect -> addEdge(parent.dependencies, depId)
            else -> {}
        }
    }

    private fun removeDependentEdge(
        depId: Int,
        parentId: Int,
    ) {
        when (val dep = nodes[depId]) {
            is Node.Cell -> removeEdge(dep.dependents, parentId)
            is Node.Slot -> removeEdge(dep.dependents, parentId)
            else -> {}
        }
    }

    // -- Internals: refresh / recompute (pull-based, glitch-free) ----------

    /** One slot being refreshed, and the frame of the dependent that pulled it. */
    private class RefreshFrame(
        val id: Int,
        val node: Node.Slot,
        val parent: RefreshFrame?,
    ) {
        /** Index of the dependency to look at next. */
        var next: Int = 0
        var dependencyChanged: Boolean = false
    }

    // Clean cache hit. When the slot holds a value and is neither dirty nor
    // force-recompute, no upstream value can have changed since the last
    // compute — invalidation always sets dirty=true on dependents. The
    // dependency-refresh walk, cycle guard, and dirty-flag clear are all
    // unnecessary then (mirrors lazily-rs context.rs refresh_slot fast path).
    private fun isClean(node: Node.Slot): Boolean = node.hasValue && !node.dirty && !node.forceRecompute

    /** Whether reading slot [id] would do any work. */
    internal fun slotNeedsRefresh(id: Int): Boolean = (nodes[id] as? Node.Slot)?.let { !isClean(it) } ?: false

    /** Whether slot [id] is subscribed to [dependencyId]. */
    internal fun slotReads(
        id: Int,
        dependencyId: Int,
    ): Boolean = (nodes[id] as? Node.Slot)?.let { dependencyId in it.dependencies } ?: false

    /** The nodes slot [id] is subscribed to, in the order a refresh looks at them. */
    internal fun slotDependencies(id: Int): List<Int> = (nodes[id] as? Node.Slot)?.dependencies?.toList().orEmpty()

    private fun openRefresh(
        id: Int,
        node: Node.Slot,
        parent: RefreshFrame?,
    ): RefreshFrame {
        if (node.inProgress) {
            error("lazily: circular dependency detected at slot $id; a computed/memo slot depends on itself")
        }
        node.inProgress = true
        return RefreshFrame(id, node, parent)
    }

    /**
     * Bring slot [id] up to date, dependencies first; returns whether its value
     * changed. The slots being refreshed are linked frames rather than nested
     * calls, so a chain of any length refreshes on a constant stack.
     */
    private fun refreshSlot(id: Int): Boolean {
        val target = nodes[id] as? Node.Slot ?: return false
        if (isClean(target)) return false
        var frame: RefreshFrame? = openRefresh(id, target, null)
        try {
            while (true) {
                val current = frame!!
                val node = current.node
                // #lzktdepslist: iterate the dependency list by index instead of
                // copying it via toList(). Refreshing a dependency never mutates
                // *this* node's dependency list (it clears the dep's own list), so
                // an index view is stable here — saves an ArrayList + N boxed Ints.
                val deps = node.dependencies
                var pulled: RefreshFrame? = null
                while (pulled == null && current.next < deps.size) {
                    val dep = deps[current.next++]
                    val depNode = nodes[dep] as? Node.Slot ?: continue
                    if (!isClean(depNode)) pulled = openRefresh(dep, depNode, current)
                }
                if (pulled != null) {
                    frame = pulled
                    continue
                }
                val changed =
                    if (!node.hasValue || node.forceRecompute || current.dependencyChanged) {
                        recomputeSlotNow(current.id, node)
                    } else {
                        node.dirty = false
                        node.forceRecompute = false
                        false
                    }
                node.inProgress = false
                frame = current.parent ?: return changed
                if (changed) frame.dependencyChanged = true
            }
        } finally {
            while (frame != null) {
                frame.node.inProgress = false
                frame = frame.parent
            }
        }
    }

    private fun recomputeSlotNow(
        id: Int,
        node: Node.Slot,
    ): Boolean {
        for (dep in node.dependencies) removeDependentEdge(dep, id)
        node.dependencies.clear()
        val compute = node.compute
        // Value-thread the recomputing node id into the closure via a per-recompute
        // [Compute] view (#lzcellkernel): reads *through it* attribute their edge to
        // `id`. The execution stack + generation are for the reentrancy skip and the
        // escape guard only — never for edge attribution.
        val gen = ++computeGenCounter
        executingStack.addLast(id)
        liveGenerations.addLast(gen)
        val result: Any? =
            try {
                Compute(this, id, gen).compute()
            } finally {
                liveGenerations.removeLast()
                executingStack.removeLast()
            }
        val unchanged =
            node.hasValue &&
                (node.equalsFn?.invoke(node.value, result) ?: (node.value == result))
        node.dirty = false
        node.forceRecompute = false
        if (unchanged) return false
        val hadValue = node.hasValue
        node.value = result
        node.hasValue = true
        if (hadValue) notifySlotValueChanged(id)
        return hadValue
    }

    private fun notifySlotValueChanged(id: Int) {
        val deps = (nodes[id] as? Node.Slot)?.dependents ?: return
        val stack = ArrayDeque<Int>()
        val forceStack = ArrayDeque<Boolean>()
        for (d in deps) {
            // Skip a dependent that is currently on the tracking stack: it is
            // mid-recompute and reading this slot right now, so it will observe
            // the fresh value directly — re-invalidating it would redundantly
            // re-run it (glitch-free guarantee). This matters when a demand-driven
            // reader Slot recomputes inside the very Effect reading it.
            if (d in executingStack) continue
            stack.addLast(d)
            forceStack.addLast(true)
        }
        runFrontier(stack, forceStack)
    }

    // -- Internals: invalidation propagation ------------------------------

    /**
     * Iterative DFS frontier dirty-marking (#lzbatchborrow, mirrors lazily-rs
     * mark_frontier_locked). Roots carry their seeded `force` flag (true for
     * invalidation/clear roots, false for transitive descendants). Marks
     * dirty/forceRecompute in place and iterates each node's dependents directly
     * — the marking walk never mutates a dependents edge set, so no per-node
     * snapshot copy is needed. Effects are scheduled inline; returns true iff at
     * least one Effect was scheduled (store-without-cascade gate).
     */
    private fun runFrontier(
        stack: ArrayDeque<Int>,
        forceStack: ArrayDeque<Boolean>,
    ): Boolean {
        var scheduled = false
        while (stack.isNotEmpty()) {
            val id = stack.removeLast()
            val force = forceStack.removeLast()
            when (val node = nodes[id]) {
                is Node.Slot -> {
                    val shouldPropagate = !node.dirty || (force && !node.forceRecompute)
                    node.dirty = true
                    if (force) node.forceRecompute = true
                    if (shouldPropagate) {
                        for (dep in node.dependents) {
                            stack.addLast(dep)
                            forceStack.addLast(false)
                        }
                    }
                }
                is Node.Effect -> {
                    scheduleEffect(id, force)
                    scheduled = true
                }
                else -> {}
            }
        }
        return scheduled
    }

    /** Returns true iff at least one Effect was scheduled (store-without-cascade
     *  fast path: a false result means no flush is owed). */
    private fun invalidateCellDependentsNow(id: Int): Boolean {
        val deps = (nodes[id] as? Node.Cell)?.dependents ?: return false
        val stack = ArrayDeque<Int>()
        val forceStack = ArrayDeque<Boolean>()
        for (d in deps) {
            stack.addLast(d)
            forceStack.addLast(true)
        }
        return runFrontier(stack, forceStack)
    }

    // -- Internals: effect scheduling / flush ------------------------------

    private fun scheduleEffect(
        id: Int,
        force: Boolean,
    ) {
        // Disposal is not a publish — see [disposalDepth]. Dropped entirely, not
        // deferred: leaving the effect *queued* only postpones the damage, since
        // it would then fire on the next unrelated flush as a spurious rerun no
        // publish asked for.
        if (disposalDepth > 0) return
        val node = nodes[id] as? Node.Effect ?: return
        if (force) node.forceRun = true
        if (scheduledEffects.add(id)) pendingEffects.addLast(id)
    }

    private fun flushEffects() {
        if (flushingEffects) return
        flushingEffects = true
        try {
            while (true) {
                val id = pendingEffects.removeFirstOrNull() ?: return
                scheduledEffects.remove(id)
                runEffect(id)
            }
        } finally {
            flushingEffects = false
        }
    }

    private fun runEffect(id: Int) {
        if (!effectShouldRun(id)) return
        val node = nodes[id] as? Node.Effect ?: return
        for (dep in node.dependencies) removeDependentEdge(dep, id)
        node.dependencies.clear()
        val cleanup = node.cleanup
        node.cleanup = null
        node.forceRun = false
        val run = node.run
        cleanup?.invoke()
        // Effects track through their own [Compute] view, exactly like computeds.
        val gen = ++computeGenCounter
        executingStack.addLast(id)
        liveGenerations.addLast(gen)
        val nextCleanup =
            try {
                Compute(this, id, gen).run()
            } finally {
                liveGenerations.removeLast()
                executingStack.removeLast()
            }
        val current = nodes[id] as? Node.Effect
        if (current != null) {
            current.cleanup = nextCleanup
        } else {
            nextCleanup?.invoke()
        }
    }

    private fun effectShouldRun(id: Int): Boolean {
        val node = nodes[id] as? Node.Effect ?: return false
        if (node.forceRun) return true
        return node.dependencies.any { nodes[it] is Node.Slot && refreshSlot(it) }
    }
}

/**
 * A teardown scope over a [Context]: nodes created through it are disposed when
 * it ends (`#lzspecedgeindex`).
 *
 * ## Why this is not "scope-ends-on-drop"
 *
 * `lazily-rs` ends a scope in `Drop`, so the scope's lifetime *is* the block's
 * and there is nothing to forget. Kotlin has no destructor and no deterministic
 * finalization — `Cleaner`/`finalize` are best-effort and GC-timed — so that
 * shape does not transfer, and a scope whose teardown depended on the collector
 * would be strictly worse than no scope at all: the leak it exists to prevent
 * would come back non-deterministically, and only under load.
 *
 * The end therefore has to be a statement, and Kotlin already has the right two
 * spellings for it:
 *
 *  - **`use`.** This class is [AutoCloseable] and [close] is [end], so
 *    `ctx.scope().use { scope -> ... }` is the direct analogue of the Rust block
 *    scope, ends in a `finally`, and needs no bespoke `withScope` helper — it is
 *    the idiom Kotlin already uses everywhere a lifetime is lexical, and it
 *    composes with every other resource in a `use` chain.
 *  - **[end].** For the case `use` cannot express: a scope whose lifetime is a
 *    *connection*, a *subscription*, or a *route* — opened in one callback and
 *    ended in another, across an asynchronous gap. That is the primary use of
 *    scopes, so it cannot be bracket-only.
 *
 * Structured concurrency was the third candidate and is deliberately **not** the
 * primary shape: tying teardown to a `CoroutineScope`'s completion binds the
 * graph's lifetime to a *coroutine's*, which is the wrong lifetime for exactly
 * the connection/subscription case above, and it would drag `kotlinx.coroutines`
 * into the synchronous [Context]. [AsyncTeardownScope] is where suspension
 * genuinely enters the picture, and it is a separate type for that reason.
 *
 * Both endings are idempotent, so they compose: a scope ended early inside a
 * `use` block is not ended twice.
 *
 * ## What it stores
 *
 * Just the handles, in creation order. Teardown walks them in **reverse**
 * creation order — dependents before what they read — so the scope never
 * transiently dangles inside itself while tearing down. Graph state is
 * order-independent (`disposeAll_order_independent` in lazily-formal), but
 * effect *cleanups* are side effects and their order is observable; ending a
 * scope is proved observationally equal to disposing each member
 * (`disposeScope_eq_disposeAll`).
 */
class TeardownScope internal constructor(
    /** The context this scope belongs to. */
    val ctx: Context,
) : AutoCloseable {
    private val owned = ArrayList<GraphNode>()
    private var ended = false

    /** How many nodes this scope currently owns. */
    val size: Int get() = owned.size

    /** Whether this scope owns nothing — never populated, [disarm]ed, or [end]ed. */
    fun isEmpty(): Boolean = owned.isEmpty()

    /** Whether this scope owns at least one node. */
    fun isNotEmpty(): Boolean = owned.isNotEmpty()

    /** Whether [end] has already run. */
    val isEnded: Boolean get() = ended

    /**
     * Take ownership of an existing [node] so this scope disposes it at
     * end-of-life.
     *
     * The factories below are the ordinary path; this exists for nodes built by
     * a helper that does not know about scopes. A node adopted twice by the same
     * scope is disposed once (disposal is idempotent), and adopting into an
     * already-ended scope is a no-op rather than an immediate disposal — the
     * scope's moment has passed.
     */
    fun <T : GraphNode> adopt(node: T): T {
        if (!ended) owned.add(node)
        return node
    }

    /** A [Source] owned by this scope. */
    inline fun <reified T : Any> source(value: T): Source<T> = adopt(ctx.source(value))

    /** @suppress Renamed to [source]. */
    @Deprecated("Renamed to source (#lzcellkernel).", ReplaceWith("source(value)"))
    inline fun <reified T : Any> cell(value: T): Source<T> = source(value)

    /** A guarded [Computed] owned by this scope. */
    inline fun <reified T : Any> computed(noinline compute: Compute.() -> T): Computed<T> = adopt(ctx.computed(compute))

    /**
     * A [Computed] owned by this scope, guarded by a custom change predicate.
     * See [Context.computedRippleWhen]: `changed(old, new) == true` propagates
     * downstream, `false` suppresses. `changed` MUST be pure in `(old, new)`.
     */
    inline fun <reified T : Any> computedRippleWhen(
        noinline compute: Compute.() -> T,
        noinline changed: (old: T, new: T) -> Boolean,
    ): Computed<T> = adopt(ctx.computedRippleWhen(compute, changed))

    /** @suppress Renamed to [computed]. */
    @Deprecated("Renamed to computed (#lzcellkernel).", ReplaceWith("computed(compute)"))
    inline fun <reified T : Any> slot(noinline compute: Compute.() -> T): Computed<T> = computed(compute)

    /** An effect owned by this scope. */
    fun effect(run: Compute.() -> (() -> Unit)?): Effect = adopt(ctx.effect(run))

    /**
     * An eager [Computed] owned by this scope — the eager construction. Owns the
     * computed; disposing it tears down the puller too (via the eager bit).
     */
    inline fun <reified T : Any> eagerComputed(noinline compute: Compute.() -> T): Computed<T> = adopt(ctx.computed(compute).eager(ctx))

    /**
     * Cancel this scope's teardown: ending it afterwards disposes nothing, and
     * its nodes revert to plain context ownership — the state every unscoped
     * node is already in.
     *
     * The nodes themselves are untouched. They keep their values, keep their
     * edges in both directions, keep propagating, and remain individually
     * disposable. The only thing that changes is whether this scope fires at
     * end-of-life, which is what the name says — the same sense as defusing a
     * guard.
     */
    fun disarm() {
        owned.clear()
    }

    /**
     * Dispose every node this scope owns, in reverse creation order.
     *
     * Idempotent, and safe over members whose own dependencies were already
     * disposed: teardown flows from the scope's owned set, not from
     * reachability.
     *
     * An error of an effect cleanup does not stop the teardown. The first one is
     * thrown when all nodes are gone, with the others as suppressed exceptions.
     */
    fun end() {
        if (ended) return
        ended = true
        // Reverse creation order: dependents before what they read.
        var first: Throwable? = null
        for (i in owned.indices.reversed()) {
            try {
                ctx.disposeNode(owned[i])
            } catch (error: Throwable) {
                if (first == null) {
                    first = error
                } else if (error !== first) {
                    first.addSuppressed(error)
                }
            }
        }
        owned.clear()
        first?.let { throw it }
    }

    /** [end], so `ctx.scope().use { ... }` is the lexical form. */
    override fun close() = end()

    override fun toString(): String = if (ended) "TeardownScope(ended)" else "TeardownScope(${owned.size} owned)"
}
