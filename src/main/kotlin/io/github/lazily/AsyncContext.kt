package io.github.lazily

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * An async reactive graph — the Kotlin counterpart of `lazily-rs::AsyncContext`
 * and the [`lazily-spec`][spec] Async Reactive Context contract.
 *
 * It is a **separate** reactive surface from the synchronous [Context]: futures
 * introduce in-flight state, cancellation, stale completion, and dependency
 * tracking across suspension points that the synchronous graph does not have.
 * It is **compute, not protocol** — only resolved slot values cross IPC/FFI as
 * ordinary cell payloads.
 *
 * Conformance (see `lazily-spec/docs/async.md`):
 * - The async slot state machine `Empty` / `Computing` / `Resolved` / `Error`,
 *   including the stale `Computing → Computing` discard, is implemented exactly.
 * - Revision tracking discards every stale completion; a stale value is never
 *   published.
 * - All five cancellation properties hold, and [dispose] awaits cleanups.
 * - [getAsync] re-resolves through both benign-race windows without throwing.
 * - Dependencies are tracked through the [AsyncComputeContext] (not a
 *   thread-local) and registered **before** the awaited read.
 * - Async effect reruns are serialized, cleanup-before-body ordered, and
 *   executor-scheduled rather than inline.
 * - [batch] is synchronous at the mutation boundary; async reruns fire only
 *   after the outermost batch exits.
 *
 * User compute/effect/cleanup coroutines MUST be cancellation-safe: a hard
 * clear, invalidation, or [dispose] cancels in-flight work at an `.await`
 * boundary.
 *
 * [spec]: https://github.com/lazily-hub/lazily-spec/blob/main/docs/async.md
 */
private const val INITIAL_NODE_CAPACITY = 16

/** Bound on [AsyncContext.settle]'s re-check loop. */
private const val SETTLE_ROUNDS = 256

/** Default of [AsyncContext.nestedReads]. */
private const val NESTED_READS = 200

class AsyncContext(
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    // #lzktasynccontextmodernize: ReentrantLock + flat Array arena, mirroring
    // ThreadSafeContext (ReentrantLock) and Context (dense `Array<Node?>`). The
    // former `synchronized(Any())` + `HashMap<Int, AsyncNode>` paid both a JVM
    // monitor tax and per-node HashMap boxing on every op; the flat arena
    // indexes directly by id with no autoboxing, and ReentrantLock matches the
    // thread-safe counterpart.
    private val lock = ReentrantLock()
    private var nextId = 1
    private val freeIds: ArrayDeque<Int> = ArrayDeque()
    private var batchDepth = 0
    private val batchedCells = LinkedHashSet<Int>()
    private val pendingEffects = ArrayDeque<Int>()
    private val scheduledEffects = LinkedHashSet<Int>()
    private var nodes: Array<AsyncNode?> = arrayOfNulls(INITIAL_NODE_CAPACITY)
    private var generations: IntArray = IntArray(INITIAL_NODE_CAPACITY)

    /**
     * Depth of the disposal-driven invalidation cascade (`#lzspecedgeindex`).
     * See `Context.disposalDepth`. Only read or written under [lock].
     *
     * The async graph makes semantic 2 *more* load-bearing than the synchronous
     * one, not less: an effect scheduled here is dispatched to a coroutine that
     * resumes after `dispose` has returned, so the spurious rerun would surface
     * detached in time from the teardown that caused it.
     */
    private var disposalDepth = 0

    /**
     * How many inline computeds may nest their reads before a read looks at the
     * known dependencies first, see [computeInOrder]. A variable for tests.
     */
    internal var nestedReads = NESTED_READS

    // -- Handles ----------------------------------------------------------

    /** A mutable input cell — the synchronous input layer. */
    open inner class AsyncSource<T> internal constructor(
        internal val id: Int,
        override val nodeGeneration: Int,
    ) : AsyncGraphNode {
        override val nodeId: Int get() = id
    }

    /** A computed/memoized async slot. */
    open inner class AsyncComputed<T> internal constructor(
        internal val id: Int,
        override val nodeGeneration: Int,
    ) : AsyncGraphNode {
        override val nodeId: Int get() = id
    }

    @Deprecated("Use AsyncSource", ReplaceWith("AsyncSource<T>"))
    inner class AsyncCellHandle<T> internal constructor(
        id: Int,
        generation: Int,
    ) : AsyncSource<T>(id, generation)

    @Deprecated("Use AsyncComputed", ReplaceWith("AsyncComputed<T>"))
    inner class AsyncSlotHandle<T> internal constructor(
        id: Int,
        generation: Int,
    ) : AsyncComputed<T>(id, generation)

    /** An async effect handle. */
    inner class AsyncEffectHandle internal constructor(
        internal val id: Int,
        override val nodeGeneration: Int,
    ) : AsyncGraphNode {
        override val nodeId: Int get() = id
    }

    /**
     * An eager async derived value (memo slot + puller effect).
     *
     * Retained only as staged compatibility while this plane migrates eagerness
     * onto [AsyncComputed].
     */
    @Deprecated(
        "Retired by the Cell kernel (#lzcellkernel); retained for compatibility until " +
            "the async plane exposes eager AsyncComputed.",
    )
    inner class AsyncSignalHandle<T> internal constructor(
        internal val slot: AsyncComputed<T>,
        internal val effect: AsyncEffectHandle,
    ) {
        /** Snapshot the value if resolved, else null. */
        fun get(ctx: AsyncContext): Any? = ctx.doGet(slot.id)

        /** Await the up-to-date value, driving recomputation if needed. */
        suspend fun getAsync(ctx: AsyncContext): Any? = ctx.doGetAsync(slot.id)

        /** Stop eager recomputation; the backing value stays readable (lazy). */
        suspend fun dispose(ctx: AsyncContext) = ctx.disposeEffect(effect)
    }

    // -- Lifecycle --------------------------------------------------------

    /**
     * Cancel all in-flight computations, run stored effect cleanups, and await
     * their completion. Satisfies cancellation contract #4. The [AsyncContext]
     * is unusable afterwards.
     *
     * Cancelling the caller does not stop this. The cancellation is thrown once
     * everything has ended.
     */
    suspend fun dispose() {
        val cleanups = ArrayList<suspend () -> Unit>()
        locked {
            for (node in nodes) {
                if (node is AsyncNode.Effect) node.cleanup?.let { cleanups.add(it) }
            }
            pendingEffects.clear()
            scheduledEffects.clear()
            nodes = arrayOfNulls(INITIAL_NODE_CAPACITY)
            nextId = 1
            freeIds.clear()
        }
        for (cleanup in cleanups) finishCleanup(cleanup)
        val all = scope.coroutineContext.job
        all.cancel()
        // One by one: the caller can be one of them, and cannot wait for itself.
        awaitRuns(all.children.toList())
        currentCoroutineContext().ensureActive()
    }

    /** Run [cleanup] to its end, also in a coroutine that is or gets cancelled. */
    private suspend fun finishCleanup(cleanup: suspend () -> Unit) {
        withContext(NonCancellable) {
            try {
                cleanup()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Wait until [runs] have ended, also in a coroutine that is or gets cancelled.
     * A run that is the caller itself, or that waits here for the caller, is
     * skipped: neither would ever end.
     */
    private suspend fun awaitRuns(runs: List<Job>) {
        val self = currentCoroutineContext()[RunMarker]?.job
        withContext(NonCancellable) {
            for (run in runs) {
                if (self == null) {
                    run.join()
                } else if (RunWaits.begin(self, run)) {
                    try {
                        run.join()
                    } finally {
                        RunWaits.end(self, run)
                    }
                }
            }
        }
    }

    /** Synchronous disposal (blocks on [dispose]). */
    override fun close() = runBlocking { dispose() }

    /**
     * Await quiescence: every scheduled effect flushed and every in-flight
     * effect run settled.
     *
     * The synchronous contexts are quiescent the moment an op returns; this one
     * is not, because effect reruns are executor-scheduled by contract rather
     * than inline. Without a way to await that, any assertion about *whether an
     * effect ran* is a race, and a conformance replay against this context
     * would be measuring its own scheduling luck.
     *
     * Loops because a settling effect can schedule another. Bounded so a
     * genuinely non-terminating effect cycle surfaces as a stuck graph rather
     * than as a hang inside `settle`.
     */
    suspend fun settle() {
        repeat(SETTLE_ROUNDS) {
            val jobs =
                locked {
                    nodes.filterIsInstance<AsyncNode.Effect>().mapNotNull { it.runs.lastOrNull() }
                }
            val queued = locked { pendingEffects.isNotEmpty() }
            if (!queued && jobs.all { it.isCompleted }) return
            for (job in jobs) {
                try {
                    job.join()
                } catch (_: Throwable) {
                }
            }
            yield()
        }
    }

    // -- Internals: lock + id arena ---------------------------------------

    private inline fun <T> locked(action: () -> T): T = lock.withLock(action)

    /**
     * Allocate a dense id and grow the [nodes] arena on overflow, mirroring
     * `Context.allocId` / `ThreadSafeContext.allocId`. ids are recycled LIFO
     * via [freeIds] (mirrors the lazily-rs free-list).
     */
    private fun allocId(): Int {
        val id = freeIds.removeLastOrNull() ?: nextId++
        if (id >= nodes.size) {
            var newCap = nodes.size
            while (newCap <= id) newCap *= 2
            nodes = nodes.copyOf(newCap)
            generations = generations.copyOf(newCap)
        }
        generations[id] = generations[id] + 1
        return id
    }

    // -- Cells (synchronous input layer) ----------------------------------

    fun <T : Any> source(value: T): AsyncSource<T> = locked {
        val id = allocId()
        nodes[id] = AsyncNode.Cell(value, LinkedHashSet())
        AsyncSource<T>(id, generations[id])
    }

    @Deprecated("Renamed to source (#lzcellkernel).", ReplaceWith("source(value)"))
    fun <T : Any> cell(value: T): AsyncSource<T> = source(value)

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> get(handle: AsyncSource<T>): T {
        locked {
            val node =
                nodes[handle.id] as? AsyncNode.Cell
                    ?: throw DisposedNodeException(handle.id, "cell")
            return node.value as T
        }
    }

    @Deprecated("Reads are unified — use get (#lzcellkernel).", ReplaceWith("get(handle)"))
    fun <T : Any> getCell(handle: AsyncSource<T>): T = get(handle)

    fun <T : Any> set(
        handle: AsyncSource<T>,
        value: T,
    ) {
        val superseded = ArrayList<Superseded>()
        locked {
            val node =
                nodes[handle.id] as? AsyncNode.Cell
                    ?: throw DisposedNodeException(handle.id, "cell")
            if (node.value == value) return
            node.value = value
            if (batchDepth > 0) {
                batchedCells.add(handle.id)
                return
            }
            invalidateLocked(node.dependents, HashSet(), superseded)
        }
        superseded.forEach(Superseded::release)
        flushEffects()
    }

    @Deprecated("Writes are unified — use set (#lzcellkernel).", ReplaceWith("set(handle, value)"))
    fun <T : Any> setCell(
        handle: AsyncSource<T>,
        value: T,
    ) = set(handle, value)

    // -- Async slots ------------------------------------------------------

    /**
     * Create an async computed slot. [compute] returns the value; it is
     * re-resolved on the next [getAsync] after a dependency invalidates.
     */
    fun <T : Any> computedAsync(compute: suspend AsyncComputeContext.() -> T): AsyncComputed<T> =
        slotAsyncWithEquals(compute, equals = null)

    /**
     * Create a guarded computed whose body is synchronous, while its node lives
     * on the async graph. Queue-family reader kinds derive from in-memory state
     * and have nothing to await, so they resolve inline on [get] just like the
     * equivalent readers on [Context] and [ThreadSafeContext].
     */
    fun <T : Any> computed(compute: AsyncComputeContext.() -> T): AsyncComputed<T> = locked {
        val id = allocId()
        nodes[id] =
            AsyncNode.Slot(
                state = SlotState.Empty,
                value = null,
                revision = 0L,
                compute = { error("synchronous computed reached async compute path") },
                syncCompute = { compute(it) },
                equals = { a, b -> a == b },
                dependencies = LinkedHashSet(),
                dependents = LinkedHashSet(),
                inFlight = null,
                job = null,
            )
        AsyncComputed<T>(id, generations[id])
    }

    /**
     * Create an async memoized slot. Like [computedAsync] but an equal
     * recomputation (per [equals]) does not advance the published value.
     */
    fun <T : Any> memoAsync(
        equals: (Any?, Any?) -> Boolean = { a, b -> a == b },
        compute: suspend AsyncComputeContext.() -> T,
    ): AsyncComputed<T> = slotAsyncWithEquals(compute, equals)

    private fun <T : Any> slotAsyncWithEquals(
        compute: suspend AsyncComputeContext.() -> T,
        equals: ((Any?, Any?) -> Boolean)?,
    ): AsyncComputed<T> = locked {
        val id = allocId()
        nodes[id] =
            AsyncNode.Slot(
                state = SlotState.Empty,
                value = null,
                revision = 0L,
                compute = { compute() },
                syncCompute = null,
                equals = equals,
                dependencies = LinkedHashSet(),
                dependents = LinkedHashSet(),
                inFlight = null,
                job = null,
            )
        AsyncComputed<T>(id, generations[id])
    }

    /** Synchronous cached read; the value if `Resolved`, else null. */
    @Suppress("UNCHECKED_CAST")
    fun <T : Any> get(handle: AsyncComputed<T>): T? = doGet(handle.id) as T?

    /**
     * The cached value, computed here and now if the slot computes inline.
     * [depth] counts the inline computes this read is nested in.
     */
    internal fun doGet(
        slotId: Int,
        depth: Int = 0,
    ): Any? = if (depth < nestedReads) computeInline(slotId, depth, null) else computeInOrder(slotId, depth)

    private fun computeInline(
        slotId: Int,
        depth: Int,
        failed: FailedRead?,
    ): Any? {
        var known = failed
        while (true) {
            val pending =
                locked {
                    val slot = nodes[slotId] as? AsyncNode.Slot ?: return null
                    if (slot.state is SlotState.Resolved) return slot.value
                    val compute = slot.syncCompute ?: return null
                    compute to AsyncRun(slotId, slot, slot.revision)
                }
            val run = pending.second
            val value =
                try {
                    pending.first(AsyncComputeContext(this, run, depth + 1, known))
                } catch (thrown: Throwable) {
                    // What it read stays registered: a write there can end the failure.
                    locked { run.finished = true }
                    throw thrown
                }
            known = null
            val published =
                locked {
                    val current = finishLocked(run)
                    val slot = nodes.getOrNull(slotId) as? AsyncNode.Slot
                    if (slot == null || slot !== run.node) return null
                    if (slot.state is SlotState.Resolved) return@locked slot.value
                    if (!current) return@locked RETRY_SYNC_COMPUTE
                    slot.value = value
                    slot.state = SlotState.Resolved
                    value
                }
            if (published !== RETRY_SYNC_COMPUTE) return published
        }
    }

    /** One inline slot without a value, and what it read the last time. */
    private class InlineFrame(
        val id: Int,
        val dependencies: List<Int>,
    ) {
        /** Index of the dependency to look at next. */
        var next: Int = 0
        var failed: FailedRead? = null
    }

    /** A frame for [slotId] if reading it would compute it inline. */
    private fun inlineFrame(slotId: Int): InlineFrame? =
        locked {
            val slot = nodes[slotId] as? AsyncNode.Slot
            if (slot?.syncCompute == null || slot.state is SlotState.Resolved) return null
            InlineFrame(slotId, slot.dependencies.toList())
        }

    /**
     * Read [slotId] after computing what it is known to read, deepest first, so
     * that no compute finds a stale one to nest in. Left to the computes alone, a
     * write below a long chain would nest one compute per level.
     *
     * A compute that throws ends the walk of its reader's dependencies: the reader
     * runs next and meets the failure where it reads that slot, as it would nested.
     */
    private fun computeInOrder(
        slotId: Int,
        depth: Int,
    ): Any? {
        val open = arrayListOf(inlineFrame(slotId) ?: return computeInline(slotId, depth, null))
        val visited = hashSetOf(slotId)
        while (true) {
            val frame = open.last()
            var pulled: InlineFrame? = null
            while (pulled == null && frame.failed == null && frame.next < frame.dependencies.size) {
                val dependency = frame.dependencies[frame.next++]
                if (visited.add(dependency)) pulled = inlineFrame(dependency)
            }
            if (pulled != null) {
                open.add(pulled)
                continue
            }
            open.removeAt(open.lastIndex)
            val reader = open.lastOrNull() ?: return computeInline(slotId, depth, frame.failed)
            try {
                computeInline(frame.id, depth, frame.failed)
            } catch (thrown: Throwable) {
                reader.failed = FailedRead(frame.id, thrown)
            }
        }
    }

    /**
     * Await a slot value, spawning async compute if needed. Re-resolves through
     * the two benign-race windows (resolved-since-`get()` and superseded
     * notifier) without throwing. Concurrent callers attach to the same
     * in-flight result instead of spawning duplicate futures.
     */
    @Suppress("UNCHECKED_CAST")
    suspend fun <T : Any> getAsync(handle: AsyncComputed<T>): T = doGetAsync(handle.id) as T

    private suspend fun doGetAsync(slotId: Int): Any? {
        while (true) {
            // A disposed slot is an error, never a null. Checked before the
            // fast path so `read_after_dispose` cannot be mistaken for
            // "resolved to nothing yet" (`#lzspecedgeindex`).
            locked {
                if (nodes[slotId] !is AsyncNode.Slot) {
                    throw DisposedNodeException(slotId, "slot")
                }
            }
            // Fast path: value already published.
            doGet(slotId)?.let { return it }

            var recv: CompletableDeferred<Outcome>? = null
            locked {
                val slot =
                    nodes[slotId] as? AsyncNode.Slot
                        ?: throw DisposedNodeException(slotId, "slot")
                when (val state = slot.state) {
                    is SlotState.Computing -> recv = slot.inFlight
                    SlotState.Empty, SlotState.Error -> recv = spawnComputeLocked(slotId)
                    is SlotState.Resolved -> {
                        // Window (1): resolved since the fast-path check above.
                        return slot.value
                    }
                }
            }
            // Await the shared in-flight result. Dropping this waiter does not
            // cancel the shared compute (it runs on the context scope).
            while (true) {
                val outcome = recv!!.await()
                when (outcome) {
                    is Outcome.Resolved -> return outcome.value
                    is Outcome.Failed -> throw outcome.error
                    Outcome.Retry -> break // world changed — re-resolve from current state.
                }
            }
        }
    }

    /**
     * Spawn (or attach to) the in-flight compute for [slotId]. Caller holds [lock].
     * Returns the shared completion deferred future waiters attach to.
     */
    private fun spawnComputeLocked(slotId: Int): CompletableDeferred<Outcome> {
        val slot = nodes[slotId] as? AsyncNode.Slot ?: error("not a slot node")
        val state = slot.state
        if (state is SlotState.Computing) {
            return slot.inFlight ?: error("computing without in-flight future")
        }
        val compute = slot.compute
        val run = AsyncRun(slotId, slot, slot.revision)
        val completion = CompletableDeferred<Outcome>()
        slot.inFlight = completion
        slot.state = SlotState.Computing(slot.revision)
        // Lazy, so that the job is attached before the compute can run: a write
        // that supersedes the compute from its first read on finds it to cancel.
        val job =
            launchRun {
                val computeCtx = AsyncComputeContext(this@AsyncContext, run)
                val result: Result<Any?> =
                    try {
                        Result.success(compute(computeCtx))
                    } catch (e: Throwable) {
                        Result.failure(e)
                    }
                locked {
                    if (!finishLocked(run)) {
                        // Slot removed, or stale completion (Computing ->
                        // Computing): discard, signal retry.
                        completion.complete(Outcome.Retry)
                        return@launchRun
                    }
                    result
                        .onSuccess { value ->
                            slot.state = SlotState.Resolved
                            slot.value = value
                            slot.inFlight = null
                            slot.job = null
                            completion.complete(Outcome.Resolved(value))
                        }.onFailure { err ->
                            slot.state = SlotState.Error
                            slot.inFlight = null
                            slot.job = null
                            completion.complete(Outcome.Failed(err))
                        }
                }
            }
        slot.job = job
        job.start()
        return completion
    }

    /** A run of a compute or an effect: [body], not started yet. */
    private fun launchRun(body: suspend CoroutineScope.() -> Unit): Job {
        val marker = RunMarker()
        return scope.launch(marker, CoroutineStart.LAZY, body).also { marker.job = it }
    }

    // -- Async effects ----------------------------------------------------

    /**
     * Create an async effect. [effect] returns an optional suspend [cleanup];
     * the cleanup completes before the next body starts and on [disposeEffect].
     * Reruns are serialized per effect and executor-scheduled.
     */
    fun effectAsync(effect: suspend AsyncComputeContext.() -> (suspend () -> Unit)?): AsyncEffectHandle {
        val handle =
            locked {
                val id = allocId()
                nodes[id] =
                    AsyncNode.Effect(
                        effectFn = effect,
                        cleanup = null,
                        dependencies = LinkedHashSet(),
                        runs = ArrayList(1),
                        forceRun = true,
                    )
                scheduleEffectLocked(id)
                AsyncEffectHandle(id, generations[id])
            }
        flushEffects()
        return handle
    }

    /** Dispose an async effect: drop pending reruns, cancel in-flight run, run cleanup. */
    suspend fun disposeEffect(handle: AsyncEffectHandle) = disposeNode(handle)

    // -- Disposal + degree introspection (`#lzspecedgeindex`) --------------
    //
    // The async mirror of the `Context` plane. Two things differ, both forced by
    // the execution model rather than chosen:
    //
    //  * teardown **suspends**. Disposing a node cancels its in-flight compute
    //    or effect run and awaits that cancellation before running the cleanup,
    //    so a cleanup never races the body it is undoing. That is why
    //    [AsyncTeardownScope.end] is `suspend` and the scope is not
    //    `AutoCloseable`: `use` cannot await, and a `close` that blocked on
    //    `runBlocking` inside a coroutine would deadlock a confined dispatcher.
    //  * the disposal cascade is marked under the lock but the cancel/cleanup
    //    tail runs outside it, so a user cleanup cannot deadlock the graph.

    /** Resolve a handle to its live node, or `null` if stale. Caller holds [lock]. */
    private fun resolveLocked(node: AsyncGraphNode): AsyncNode? {
        val id = node.nodeId
        if (id < 0 || id >= nodes.size) return null
        val n = nodes[id] ?: return null
        if (generations[id] != node.nodeGeneration) return null
        return when (node) {
            is AsyncSource<*> -> n as? AsyncNode.Cell
            is AsyncComputed<*> -> n as? AsyncNode.Slot
            is AsyncEffectHandle -> n as? AsyncNode.Effect
        }
    }

    /** Size of [node]'s reverse edge set. See `Context.dependentCount`. */
    fun dependentCount(node: AsyncGraphNode): Int =
        locked {
            when (val n = resolveLocked(node)) {
                is AsyncNode.Cell -> n.dependents.size
                is AsyncNode.Slot -> n.dependents.size
                else -> 0
            }
        }

    /** Size of [node]'s forward edge set. See `Context.dependencyCount`. */
    fun dependencyCount(node: AsyncGraphNode): Int =
        locked {
            when (val n = resolveLocked(node)) {
                is AsyncNode.Slot -> n.dependencies.size
                is AsyncNode.Effect -> n.dependencies.size
                else -> 0
            }
        }

    /** Whether [node] has been torn down. See `Context.isDisposed`. */
    fun isDisposed(node: AsyncGraphNode): Boolean = locked { resolveLocked(node) == null }

    /** What a locked teardown leaves for the suspending tail to finish. */
    private class DisposePlan(
        @JvmField val superseded: List<Superseded>,
        @JvmField val cleanup: (suspend () -> Unit)?,
        /** The runs of a disposed effect, or `null` when there is nothing to wait for. */
        @JvmField val runs: List<Job>?,
    )

    /**
     * Tear [node] out of the graph. See `Context.disposeNode` for the shared
     * contract; the graph mutation happens under [lock] and the cancellation and
     * cleanup happen after it is released.
     *
     * Cancelling the caller does not stop this. For an effect, the cancellation is
     * thrown once its run and its cleanup have ended. So a caller that can be
     * cancelled disposes several effects with an [AsyncTeardownScope], or under
     * [NonCancellable].
     */
    suspend fun disposeNode(node: AsyncGraphNode) {
        val plan =
            locked {
                val resolved = resolveLocked(node) ?: return@locked null
                disposeLocked(node.nodeId, resolved)
            } ?: return
        plan.superseded.forEach(Superseded::release)
        val runs = plan.runs ?: return
        runs.forEach(Job::cancel)
        awaitRuns(runs)
        plan.cleanup?.let { finishCleanup(it) }
        // Also stops an effect that disposed itself.
        currentCoroutineContext().ensureActive()
    }

    /** Tear down an async slot. See [disposeNode]. */
    suspend fun disposeSlot(handle: AsyncComputed<*>) = disposeNode(handle)

    /** Tear down a source cell. See [disposeNode]. */
    suspend fun disposeCell(handle: AsyncSource<*>) = disposeNode(handle)

    /** Tear down both halves of a signal, puller first. */
    suspend fun disposeSignalNode(handle: AsyncSignalHandle<*>) {
        withContext(NonCancellable) {
            disposeNode(handle.effect)
            disposeNode(handle.slot)
        }
        currentCoroutineContext().ensureActive()
    }

    /**
     * The shared teardown path; caller holds [lock]. Order matches
     * `Context.disposeResolved`: vacate the arena slot, detach upstream, detach
     * downstream, then dirty the surviving cone mark-only.
     */
    private fun disposeLocked(
        id: Int,
        node: AsyncNode,
    ): DisposePlan {
        nodes[id] = null
        freeIds.addLast(id)
        var cleanup: (suspend () -> Unit)? = null
        var runs: List<Job>? = null
        val superseded = ArrayList<Superseded>()
        val dependents: List<Int> =
            when (node) {
                is AsyncNode.Cell -> node.dependents.toList()
                is AsyncNode.Slot -> {
                    for (dep in node.dependencies) detachDependentLocked(dep, id)
                    // Supersede anyone awaiting this slot: they re-resolve, find the
                    // arena slot empty, and get the DisposedNodeException.
                    superseded.add(Superseded(node.job, node.inFlight))
                    node.dependents.toList()
                }
                is AsyncNode.Effect -> {
                    pendingEffects.remove(id)
                    scheduledEffects.remove(id)
                    // The upstream detach the pre-disposal `disposeEffect` skipped
                    // for cells and slots alike. Leaving it out was a real leak: an
                    // effect removed from the context still sat in `dependents` for
                    // every dependency it had read, so async subscribe/unsubscribe
                    // churn grew each source's dependent set without bound.
                    for (dep in node.dependencies) detachDependentLocked(dep, id)
                    cleanup = node.cleanup
                    runs = node.runs.toList()
                    emptyList()
                }
            }
        if (dependents.isNotEmpty()) {
            for (d in dependents) detachDependencyLocked(d, id)
            disposalDepth++
            try {
                // Effects reached by the walk are deliberately left alone —
                // disposal is not a publish. Slots are invalidated so a
                // dependent cannot serve a value it computed through the
                // node being torn down.
                invalidateLocked(dependents, HashSet(), superseded)
            } finally {
                disposalDepth--
            }
        }
        return DisposePlan(superseded, cleanup, runs)
    }

    /** Remove [dependentId] from [depId]'s reverse edge set. Caller holds [lock]. */
    private fun detachDependentLocked(
        depId: Int,
        dependentId: Int,
    ) {
        (nodes[depId] as? AsyncNode.Slot)?.dependents?.remove(dependentId)
        (nodes[depId] as? AsyncNode.Cell)?.dependents?.remove(dependentId)
    }

    /** Remove [depId] from [parentId]'s forward edge set. Caller holds [lock]. */
    private fun detachDependencyLocked(
        parentId: Int,
        depId: Int,
    ) {
        (nodes[parentId] as? AsyncNode.Slot)?.dependencies?.remove(depId)
        (nodes[parentId] as? AsyncNode.Effect)?.dependencies?.remove(depId)
    }

    /** Open a teardown scope. See [AsyncTeardownScope]. */
    fun scope(): AsyncTeardownScope = AsyncTeardownScope(this)

    /**
     * Run [body] with a teardown scope ended when it returns, even on a throw or a
     * cancellation — the suspending analogue of `ctx.scope().use { ... }`. An error
     * of [body] reaches the caller; otherwise a cancellation does, also one that
     * arrives while the scope ends.
     *
     * `use` is not available here because [AsyncTeardownScope.end] suspends, and
     * `AutoCloseable.close` cannot. This is the bracket in its place.
     */
    suspend fun <R> withScope(body: suspend (AsyncTeardownScope) -> R): R {
        val scope = scope()
        val result =
            try {
                body(scope)
            } catch (error: Throwable) {
                try {
                    scope.end()
                } catch (_: CancellationException) {
                    // The scope has ended all the same, and [error] came first.
                }
                throw error
            }
        scope.end()
        return result
    }

    // -- Signal (eager) ---------------------------------------------------

    /**
     * Eager async derived value (memo slot + puller effect).
     *
     * Retained only as staged compatibility while this plane migrates eagerness
     * onto [AsyncComputed].
     */
    @Deprecated(
        "Retired by the Cell kernel (#lzcellkernel); retained for compatibility until " +
            "the async plane exposes eager AsyncComputed.",
    )
    fun <T : Any> signalAsync(compute: suspend AsyncComputeContext.() -> T): AsyncSignalHandle<T> {
        val slot = memoAsync(compute = compute)
        val effect =
            effectAsync {
                getAsync(slot)
                val none: (suspend () -> Unit)? = null
                none
            }
        return AsyncSignalHandle(slot, effect)
    }

    // -- Batch (synchronous boundary) -------------------------------------

    /** Synchronous batch boundary; async reruns are scheduled at the outermost exit. */
    fun <R> batch(run: (AsyncContext) -> R): R {
        locked { batchDepth += 1 }
        return try {
            run(this)
        } finally {
            val superseded = ArrayList<Superseded>()
            val drained =
                locked {
                    batchDepth -= 1
                    if (batchDepth > 0 || batchedCells.isEmpty()) return@locked false
                    // One frontier over every batched cell and one flush, like the
                    // synchronous `Context.flushBatched`. A flush per cell would launch
                    // one puller run per write and let the signal materialize more
                    // than once per batch under async scheduling (#lzsignaleager
                    // clause 3, #lzcellkernel).
                    val visited = HashSet<Int>()
                    for (cellId in batchedCells) {
                        val cell = nodes[cellId] as? AsyncNode.Cell ?: continue
                        invalidateLocked(cell.dependents, visited, superseded)
                    }
                    batchedCells.clear()
                    true
                }
            if (drained) {
                superseded.forEach(Superseded::release)
                flushEffects()
            }
        }
    }

    // -- Internal: invalidation, dependency edges, effect scheduling -------

    /**
     * Clear several derived roots atomically on the async graph: readers never
     * observe a partially-cleared set, and effects are dispatched after the lock
     * is released.
     */
    internal fun invalidateSlots(ids: IntArray) {
        if (ids.isEmpty()) return
        val superseded = ArrayList<Superseded>()
        locked { invalidateLocked(ids.asList(), HashSet(), superseded) }
        superseded.forEach(Superseded::release)
        flushEffects()
    }

    /** Whether a derived node currently has a fresh cached value (testing). */
    fun isSet(handle: AsyncComputed<*>): Boolean =
        locked {
            val slot = nodes[handle.id] as? AsyncNode.Slot ?: return@locked false
            slot.state is SlotState.Resolved
        }

    /** The in-flight compute of an invalidated slot, and those who wait for it. */
    private class Superseded(
        private val job: Job?,
        private val inFlight: CompletableDeferred<Outcome>?,
    ) {
        fun release() {
            job?.cancel()
            inFlight?.complete(Outcome.Retry)
        }
    }

    /**
     * Clear every slot reachable from [dependents], each once, and schedule the
     * effects on the way; the effects among [dependents] come last. Caller holds
     * [lock], and releases [superseded] and flushes the effects when the whole
     * walk is done and the lock is free: either can resume a reader on this very
     * thread, which must not find the part of the cone still to be cleared.
     */
    private fun invalidateLocked(
        dependents: Collection<Int>,
        visited: MutableSet<Int>,
        superseded: MutableList<Superseded>,
    ) {
        val stack = ArrayDeque<Int>()
        dependents.filterTo(stack) { nodes[it] is AsyncNode.Slot }
        stack.reverse()
        while (stack.isNotEmpty()) {
            val slotId = stack.removeLast()
            val slot = nodes[slotId] as? AsyncNode.Slot ?: continue
            if (!visited.add(slotId)) continue
            // Bump revision, clear cached state, supersede in-flight waiters.
            slot.revision += 1
            slot.state = SlotState.Empty
            slot.value = null
            if (slot.job != null || slot.inFlight != null) superseded.add(Superseded(slot.job, slot.inFlight))
            slot.job = null
            slot.inFlight = null
            val children = ArrayList<Int>()
            for (dependent in slot.dependents) {
                if (nodes[dependent] is AsyncNode.Effect) scheduleEffectLocked(dependent) else children.add(dependent)
            }
            for (child in children.asReversed()) stack.addLast(child)
        }
        for (dependent in dependents) scheduleEffectLocked(dependent)
    }

    /**
     * Record that [run] reads [dependencyId], before it does. The edge exists from
     * here on, so a write that lands while the run is still going is not missed. A
     * run that is over or superseded adds none: its node may be another by now.
     */
    internal fun registerRead(
        run: AsyncRun,
        dependencyId: Int,
    ) {
        locked {
            if (!isCurrentLocked(run)) return
            run.reads.add(dependencyId)
            registerDependencyLocked(dependencyId, run.id)
        }
    }

    /** Whether what [run] reads and returns still counts. Caller holds [lock]. */
    private fun isCurrentLocked(run: AsyncRun): Boolean {
        val node = nodes.getOrNull(run.id)
        if (run.finished || node !== run.node) return false
        return node !is AsyncNode.Slot || (node.revision == run.revision && node.state !is SlotState.Resolved)
    }

    /**
     * End [run]. If it is still current, drop the edges of earlier runs that it did
     * not read again, and return true. Its own are registered already; one that is
     * gone by now belonged to a node disposed since. Caller holds [lock].
     */
    private fun finishLocked(run: AsyncRun): Boolean {
        val current = isCurrentLocked(run)
        run.finished = true
        if (!current) return false
        val node = nodes[run.id]
        val old =
            when (node) {
                is AsyncNode.Slot -> node.dependencies
                is AsyncNode.Effect -> node.dependencies
                else -> return true
            }
        for (id in old) if (id !in run.reads) detachDependentLocked(id, run.id)
        // In the order of this run's reads, which [computeInOrder] follows.
        val kept = run.reads.filterTo(LinkedHashSet()) { it in old }
        when (node) {
            is AsyncNode.Slot -> node.dependencies = kept
            is AsyncNode.Effect -> node.dependencies = kept
            else -> {}
        }
        return true
    }

    private fun registerDependencyLocked(
        dependencyId: Int,
        dependentId: Int,
    ) {
        if (dependencyId == dependentId) return
        (nodes[dependentId] as? AsyncNode.Slot)?.dependencies?.add(dependencyId)
        (nodes[dependentId] as? AsyncNode.Effect)?.dependencies?.add(dependencyId)
        (nodes[dependencyId] as? AsyncNode.Slot)?.dependents?.add(dependentId)
        (nodes[dependencyId] as? AsyncNode.Cell)?.dependents?.add(dependentId)
    }

    private fun scheduleEffectLocked(id: Int) {
        // Disposal is not a publish — see [disposalDepth].
        if (disposalDepth > 0) return
        val node = nodes[id] as? AsyncNode.Effect ?: return
        node.forceRun = true
        if (scheduledEffects.add(id)) pendingEffects.add(id)
    }

    private fun flushEffects() {
        val runs =
            locked {
                val planned = pendingEffects.mapNotNull(::planEffectLocked)
                pendingEffects.clear()
                scheduledEffects.clear()
                planned
            }
        runs.forEach(Job::start)
    }

    /**
     * The next run of effect [id], not started yet. It is the node's run from here
     * on, so a write during its body schedules a run that waits for it. Caller holds
     * [lock], and starts the job once the lock is free.
     */
    private fun planEffectLocked(id: Int): Job? {
        val node = nodes[id] as? AsyncNode.Effect ?: return null
        if (!node.forceRun) return null
        node.forceRun = false
        // Emptied when read: a lazy job keeps its block, so a plain capture would
        // chain every past run of the effect to the latest.
        val previous = AtomicReference(node.runs.lastOrNull())
        val runJob =
            launchRun {
                // Serialized per effect: wait for the previous run to settle.
                previous.getAndSet(null)?.join()
                val prevCleanup =
                    locked {
                        // A disposed node's cleanup belongs to its disposal.
                        if (nodes.getOrNull(id) !== node) return@launchRun
                        node.cleanup?.also { node.cleanup = null }
                    }
                // Cleanup-before-body. A disposal that cancels this run finds no
                // cleanup in the node any more, and waits for this one instead.
                if (prevCleanup != null) finishCleanup(prevCleanup)
                if (!isActive) return@launchRun
                val run = AsyncRun(id, node, revision = 0L)
                val computeCtx = AsyncComputeContext(this@AsyncContext, run)
                val effectFn = node.effectFn
                val newCleanup: (suspend () -> Unit)? =
                    try {
                        computeCtx.effectFn()
                    } catch (_: Throwable) {
                        null
                    }
                val disposed =
                    locked {
                        val current = finishLocked(run)
                        if (current) node.cleanup = newCleanup
                        !current
                    }
                // Disposed mid-run — undo this run's side effects (outside the lock).
                if (disposed && newCleanup != null) finishCleanup(newCleanup)
            }
        node.runs.removeAll(Job::isCompleted)
        node.runs.add(runJob)
        return runJob
    }

    /** Snapshot of a slot's state machine, for tests/diagnostics. */
    enum class SlotStateView { Empty, Computing, Resolved, Error, None }

    fun slotState(handle: AsyncComputed<*>): SlotStateView =
        locked {
            val slot =
                nodes[handle.id] as? AsyncNode.Slot
                    ?: return SlotStateView.None
            when (slot.state) {
                is SlotState.Empty -> SlotStateView.Empty
                is SlotState.Computing -> SlotStateView.Computing
                is SlotState.Resolved -> SlotStateView.Resolved
                is SlotState.Error -> SlotStateView.Error
            }
        }
}

/**
 * Passed to async compute/effect callbacks. Dependencies are recorded through
 * this context (not a thread-local) and registered **before** the awaited read,
 * so source invalidation while a future is suspended can supersede it.
 */
class AsyncComputeContext internal constructor(
    private val ctx: AsyncContext,
    private val run: AsyncRun,
    /** How many inline computes this one is nested in. */
    private val depth: Int = 0,
    /** A dependency that was computed before this compute, and threw. */
    private val failed: FailedRead? = null,
) {
    /** Read a source synchronously, recording it as a dependency. */
    fun <T : Any> get(handle: AsyncContext.AsyncSource<T>): T {
        ctx.registerRead(run, handle.id)
        return ctx.get(handle)
    }

    /**
     * Read an inline-resolving computed while recording its edge. This is
     * intended for [AsyncContext.computed] nodes; a genuinely suspending
     * [AsyncContext.computedAsync] can still be pending and must use [getAsync].
     */
    fun <T : Any> get(handle: AsyncContext.AsyncComputed<T>): T? {
        ctx.registerRead(run, handle.id)
        if (failed?.id == handle.id) throw failed.thrown
        @Suppress("UNCHECKED_CAST")
        return ctx.doGet(handle.id, depth) as T?
    }

    @Deprecated("Reads are unified — use get (#lzcellkernel).", ReplaceWith("get(handle)"))
    fun <T : Any> getCell(handle: AsyncContext.AsyncSource<T>): T = get(handle)

    /** Await a slot value, recording it as a dependency before awaiting. */
    suspend fun <T : Any> getAsync(handle: AsyncContext.AsyncComputed<T>): T {
        ctx.registerRead(run, handle.id)
        return ctx.getAsync(handle)
    }

    /** Await a retired signal compatibility handle, recording its backing slot as a dependency. */
    @Deprecated(
        "Signal handles are retired by the Cell kernel (#lzcellkernel); retained for staged compatibility.",
    )
    suspend fun <T : Any> getAsync(signal: AsyncContext.AsyncSignalHandle<T>): T {
        ctx.registerRead(run, signal.slot.id)
        return ctx.getAsync(signal.slot)
    }
}

// -- Internal node / state / outcome models -----------------------------

private sealed class AsyncNode {
    class Cell(
        @JvmField var value: Any?,
        @JvmField val dependents: MutableSet<Int>,
    ) : AsyncNode()

    class Slot(
        @JvmField var state: SlotState,
        @JvmField var value: Any?,
        @JvmField var revision: Long,
        @JvmField val compute: suspend AsyncComputeContext.() -> Any?,
        @JvmField val syncCompute: ((AsyncComputeContext) -> Any?)?,
        @JvmField val equals: ((Any?, Any?) -> Boolean)?,
        @JvmField var dependencies: MutableSet<Int>,
        @JvmField val dependents: MutableSet<Int>,
        @JvmField var inFlight: CompletableDeferred<Outcome>?,
        @JvmField var job: Job?,
    ) : AsyncNode()

    class Effect(
        @JvmField val effectFn: suspend AsyncComputeContext.() -> (suspend () -> Unit)?,
        @JvmField var cleanup: (suspend () -> Unit)?,
        @JvmField var dependencies: MutableSet<Int>,
        /** The runs that may not have ended, oldest first; each waits for the one before. */
        @JvmField val runs: MutableList<Job>,
        @JvmField var forceRun: Boolean,
    ) : AsyncNode()
}

private sealed class SlotState {
    data object Empty : SlotState()

    data class Computing(
        val revision: Long,
    ) : SlotState()

    data object Resolved : SlotState()

    data object Error : SlotState()
}

private sealed class Outcome {
    data class Resolved(
        val value: Any?,
    ) : Outcome()

    data class Failed(
        val error: Throwable,
    ) : Outcome()

    data object Retry : Outcome()
}

private object RETRY_SYNC_COMPUTE

/** Marks the coroutine [job] of a run, and the coroutines started in it. */
private class RunMarker : AbstractCoroutineContextElement(RunMarker) {
    lateinit var job: Job

    companion object Key : CoroutineContext.Key<RunMarker>
}

/**
 * Which runs wait for which others to end, in all contexts. These waits ignore
 * cancellation, so a circle of them, such as two effects that dispose each other,
 * would never end.
 */
private object RunWaits {
    private val waits = HashMap<Job, MutableList<Job>>()

    /** Record that [waiter] waits for [target], or return false if that closes a circle. */
    @Synchronized
    fun begin(
        waiter: Job,
        target: Job,
    ): Boolean {
        val open = arrayListOf(target)
        val seen = HashSet<Job>()
        while (open.isNotEmpty()) {
            val job = open.removeAt(open.lastIndex)
            if (job === waiter) return false
            if (seen.add(job)) waits[job]?.let(open::addAll)
        }
        waits.getOrPut(waiter) { ArrayList() }.add(target)
        return true
    }

    @Synchronized
    fun end(
        waiter: Job,
        target: Job,
    ) {
        val targets = waits.getValue(waiter)
        targets.remove(target)
        if (targets.isEmpty()) waits.remove(waiter)
    }
}

/** One run of the compute or effect body of [node], which had [id] when it began. */
internal class AsyncRun(
    val id: Int,
    /** Only compared: an id is recycled, the node is not. */
    val node: Any,
    val revision: Long,
) {
    /** What the body read so far. Guarded, like [finished], by the context's lock. */
    val reads = LinkedHashSet<Int>()
    var finished = false
}

/** What computing slot [id] threw. */
internal class FailedRead(
    val id: Int,
    val thrown: Throwable,
)

/**
 * A teardown scope over an [AsyncContext]: nodes created through it are disposed
 * when it ends (`#lzspecedgeindex`).
 *
 * See [TeardownScope] for why a scope's end is an explicit statement in Kotlin
 * rather than a destructor. The difference here is that [end] **suspends**,
 * because async teardown cancels in-flight computes and awaits their
 * cancellation before running cleanups. That rules out [AutoCloseable]/`use`:
 * `close` cannot suspend, and a `close` that bridged with `runBlocking` would
 * deadlock on a confined dispatcher — exactly where a caller would reach for it.
 * [AsyncContext.withScope] is the bracket in `use`'s place.
 *
 * Structured concurrency is the obvious third option and is deliberately not the
 * primary shape. `Job.invokeOnCompletion` would end the scope when a *coroutine*
 * finishes, but the lifetime a scope usually tracks is a connection or a
 * subscription, which outlives the coroutine that opened it and is closed by a
 * peer rather than by returning. It also cannot await: `invokeOnCompletion` runs
 * a non-suspending callback, so the cleanup ordering [end] guarantees would be
 * lost. Callers who genuinely want job-scoped teardown can still write
 * `job.invokeOnCompletion { launch { scope.end() } }` — that is a policy for the
 * caller to choose, not a semantic for the library to impose.
 */
class AsyncTeardownScope internal constructor(
    /** The context this scope belongs to. */
    val ctx: AsyncContext,
) {
    private val owned = ArrayList<AsyncGraphNode>()
    private var ended = false

    /** How many nodes this scope currently owns. */
    val size: Int get() = owned.size

    /** Whether this scope owns nothing. */
    fun isEmpty(): Boolean = owned.isEmpty()

    /** Whether this scope owns at least one node. */
    fun isNotEmpty(): Boolean = owned.isNotEmpty()

    /** Whether [end] has already run. */
    val isEnded: Boolean get() = ended

    /** Take ownership of an existing node. See `TeardownScope.adopt`. */
    fun <T : AsyncGraphNode> adopt(node: T): T {
        if (!ended) owned.add(node)
        return node
    }

    /** A source owned by this scope. */
    fun <T : Any> source(value: T): AsyncContext.AsyncSource<T> = adopt(ctx.source(value))

    @Deprecated("Renamed to source (#lzcellkernel).", ReplaceWith("source(value)"))
    fun <T : Any> cell(value: T): AsyncContext.AsyncSource<T> = source(value)

    /** An async computed slot owned by this scope. */
    fun <T : Any> computedAsync(compute: suspend AsyncComputeContext.() -> T): AsyncContext.AsyncComputed<T> =
        adopt(ctx.computedAsync(compute))

    /** An async memoized slot owned by this scope. */
    fun <T : Any> memoAsync(
        equals: (Any?, Any?) -> Boolean = { a, b -> a == b },
        compute: suspend AsyncComputeContext.() -> T,
    ): AsyncContext.AsyncComputed<T> = adopt(ctx.memoAsync(equals, compute))

    /** An async effect owned by this scope. */
    fun effectAsync(effect: suspend AsyncComputeContext.() -> (suspend () -> Unit)?): AsyncContext.AsyncEffectHandle =
        adopt(ctx.effectAsync(effect))

    /** Cancel this scope's teardown. See `TeardownScope.disarm`. */
    fun disarm() {
        owned.clear()
    }

    /**
     * Dispose every owned node in reverse creation order, awaiting each node's
     * cancellation and cleanup before moving to the next.
     *
     * Sequential rather than concurrent on purpose: reverse creation order is
     * only observable if the cleanups actually run in that order, and
     * `disposeScope_eq_disposeAll` compares against a sequential fold.
     *
     * Cancelling the caller does not stop this: a member left behind would stay
     * subscribed, with nothing to dispose it. The cleanups run to their end, and
     * then the cancellation is thrown.
     */
    suspend fun end() {
        if (ended) return
        ended = true
        withContext(NonCancellable) {
            for (i in owned.indices.reversed()) ctx.disposeNode(owned[i])
            owned.clear()
        }
        currentCoroutineContext().ensureActive()
    }

    override fun toString(): String = if (ended) "AsyncTeardownScope(ended)" else "AsyncTeardownScope(${owned.size} owned)"
}
