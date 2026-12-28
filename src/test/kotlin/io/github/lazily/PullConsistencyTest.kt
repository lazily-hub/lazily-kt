package io.github.lazily

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/** One graph of integers on one of the contexts; nodes are numbered in the order they are made. */
private abstract class IntGraph : AutoCloseable {
    abstract fun source(value: Int): Int

    abstract fun computed(body: (read: (Int) -> Int) -> Int): Int

    /** Runs an effect that reads [ids] and hands what it read to [seen]. */
    abstract fun watch(
        ids: List<Int>,
        seen: (List<Int>) -> Unit,
    )

    abstract fun set(
        id: Int,
        value: Int,
    )

    abstract fun batch(writes: () -> Unit)

    /** The untracked read. */
    abstract fun read(id: Int): Int

    /** Waits for effects that run on their own. */
    open fun settle() = Unit

    override fun close() = Unit
}

private class PlainGraph : IntGraph() {
    val ctx = Context()
    val nodes = ArrayList<Any>()

    @Suppress("UNCHECKED_CAST")
    private fun ComputeOps.readNode(id: Int): Int =
        when (val node = nodes[id]) {
            is Source<*> -> get(node as Source<Int>)
            else -> get(node as Computed<Int>)
        }

    override fun source(value: Int): Int = nodes.size.also { nodes.add(ctx.source(value)) }

    override fun computed(body: ((Int) -> Int) -> Int): Int = nodes.size.also { nodes.add(ctx.computed { body { readNode(it) } }) }

    fun computedWithUntracked(body: (read: (Int) -> Int, untracked: (Int) -> Int) -> Int): Int =
        nodes.size.also { nodes.add(ctx.computed { body({ readNode(it) }, { untracked().readNode(it) }) }) }

    override fun watch(
        ids: List<Int>,
        seen: (List<Int>) -> Unit,
    ) {
        ctx.effect {
            seen(ids.map { readNode(it) })
            null
        }
    }

    @Suppress("UNCHECKED_CAST")
    override fun set(
        id: Int,
        value: Int,
    ) = ctx.set(nodes[id] as Source<Int>, value)

    override fun batch(writes: () -> Unit) = ctx.batch { writes() }

    override fun read(id: Int): Int = ctx.untracked().readNode(id)
}

private class LockedGraph : IntGraph() {
    val ctx = ThreadSafeContext()
    val nodes = ArrayList<Any>()

    @Suppress("UNCHECKED_CAST")
    private fun ThreadSafeContext.readNode(id: Int): Int =
        when (val node = nodes[id]) {
            is ThreadSafeSource<*> -> get(node as ThreadSafeSource<Int>)
            else -> get(node as ThreadSafeComputed<Int>)
        }

    override fun source(value: Int): Int = nodes.size.also { nodes.add(ctx.source(value)) }

    override fun computed(body: ((Int) -> Int) -> Int): Int = nodes.size.also { nodes.add(ctx.computed { body { readNode(it) } }) }

    override fun watch(
        ids: List<Int>,
        seen: (List<Int>) -> Unit,
    ) {
        ctx.effect {
            seen(ids.map { readNode(it) })
            null
        }
    }

    @Suppress("UNCHECKED_CAST")
    override fun set(
        id: Int,
        value: Int,
    ) = ctx.set(nodes[id] as ThreadSafeSource<Int>, value)

    override fun batch(writes: () -> Unit) = ctx.batch { writes() }

    override fun read(id: Int): Int = ctx.readNode(id)
}

/** [inline]: computeds with a synchronous body, else memoised suspending ones. */
private class SuspendingGraph(
    private val inline: Boolean,
) : IntGraph() {
    // A compute blocks its thread while it reads another node, see [computed]. On
    // the default dispatcher, with one thread per core, all of them could wait for
    // a compute that no thread is left to run.
    private val threads = Executors.newCachedThreadPool().asCoroutineDispatcher()
    val ctx = AsyncContext(threads)
    val nodes = ArrayList<Any>()

    @Suppress("UNCHECKED_CAST")
    override fun source(value: Int): Int = nodes.size.also { nodes.add(ctx.source(value)) }

    @Suppress("UNCHECKED_CAST")
    override fun computed(body: ((Int) -> Int) -> Int): Int =
        nodes.size.also {
            nodes.add(
                if (inline) {
                    ctx.computed {
                        body { id ->
                            when (val node = nodes[id]) {
                                is AsyncContext.AsyncSource<*> -> get(node as AsyncContext.AsyncSource<Int>)
                                else -> get(node as AsyncContext.AsyncComputed<Int>)!!
                            }
                        }
                    }
                } else {
                    ctx.memoAsync {
                        val compute = this
                        body { id -> runBlocking { compute.readNode(id) } }
                    }
                },
            )
        }

    @Suppress("UNCHECKED_CAST")
    private suspend fun AsyncComputeContext.readNode(id: Int): Int =
        when (val node = nodes[id]) {
            is AsyncContext.AsyncSource<*> -> get(node as AsyncContext.AsyncSource<Int>)
            else -> if (inline) get(node as AsyncContext.AsyncComputed<Int>)!! else getAsync(node as AsyncContext.AsyncComputed<Int>)
        }

    override fun watch(
        ids: List<Int>,
        seen: (List<Int>) -> Unit,
    ) {
        ctx.effectAsync {
            seen(ids.map { readNode(it) })
            null
        }
        settle()
    }

    @Suppress("UNCHECKED_CAST")
    override fun set(
        id: Int,
        value: Int,
    ) = ctx.set(nodes[id] as AsyncContext.AsyncSource<Int>, value)

    override fun batch(writes: () -> Unit) = ctx.batch { writes() }

    @Suppress("UNCHECKED_CAST")
    override fun read(id: Int): Int =
        when (val node = nodes[id]) {
            is AsyncContext.AsyncSource<*> -> ctx.get(node as AsyncContext.AsyncSource<Int>)
            else ->
                if (inline) {
                    ctx.get(node as AsyncContext.AsyncComputed<Int>)!!
                } else {
                    runBlocking { ctx.getAsync(node as AsyncContext.AsyncComputed<Int>) }
                }
        }

    override fun settle() = runBlocking { ctx.settle() }

    override fun close() {
        ctx.close()
        threads.close()
    }
}

/**
 * A read must return what a plain recomputation from the sources returns,
 * whatever was read, and so refreshed, on the way there.
 */
class PullConsistencyTest {
    private val graphs =
        linkedMapOf<String, () -> IntGraph>(
            "Context" to ::PlainGraph,
            "ThreadSafeContext" to ::LockedGraph,
            "AsyncContext, inline" to { SuspendingGraph(inline = true) },
            "AsyncContext, suspending" to { SuspendingGraph(inline = false) },
        )

    private fun onEach(check: (IntGraph) -> Unit) {
        val wrong =
            graphs.mapNotNull { (name, make) ->
                runCatching { make().use(check) }.exceptionOrNull()?.let { "$name: $it" }
            }
        assertEquals(emptyList(), wrong)
    }

    /** `sum` refreshes `parity` and comes out equal: `both` must still see that `parity` changed. */
    private fun IntGraph.sumAndParity(): Pair<Int, Int> {
        val s = source(0)
        val parity = computed { read -> read(s) % 2 }
        val sum = computed { read -> (read(parity) + read(s)) % 2 }
        return s to computed { read -> 10 * read(sum) + read(parity) }
    }

    @Test
    fun a_dependency_refreshed_by_another_one_still_counts() =
        onEach { graph ->
            val (s, both) = graph.sumAndParity()
            assertEquals(0, graph.read(both))
            graph.set(s, 3)
            assertEquals(1, graph.read(both))
        }

    @Test
    fun a_dependency_refreshed_by_another_one_still_reruns_an_effect() =
        onEach { graph ->
            val (s, both) = graph.sumAndParity()
            val (parity, sum) = listOf(s + 1, s + 2)
            val byNode = ConcurrentLinkedQueue<List<Int>>()
            val direct = ConcurrentLinkedQueue<List<Int>>()
            graph.watch(listOf(both)) { byNode.add(it) }
            graph.watch(listOf(sum, parity)) { direct.add(it) }
            graph.set(s, 3)
            graph.settle()

            // The async context may run an effect again on equal input.
            fun runs(seen: Collection<List<Int>>) = if (graph is SuspendingGraph) seen.distinct() else seen.toList()
            assertEquals(listOf(listOf(0), listOf(1)), runs(byNode))
            assertEquals(listOf(listOf(0, 0), listOf(0, 1)), runs(direct))
        }

    @Test
    fun a_first_read_from_outside_registers_dependencies() =
        onEach { graph ->
            val s = graph.source(1)
            val inner = graph.computed { read -> read(s) + 1 }
            val outer = graph.computed { read -> read(inner) + 1 }
            assertEquals(3, graph.read(outer))
            graph.set(s, 5)
            assertEquals(7, graph.read(outer))
            assertEquals(6, graph.read(inner))
        }

    @Test
    fun a_first_read_inside_an_untracked_window_registers_dependencies() {
        val graph = PlainGraph()
        val s = graph.source(1)
        val other = graph.source(0)
        val inner = graph.computed { read -> read(s) + 1 }
        val outer = graph.computedWithUntracked { read, untracked -> 100 * read(other) + untracked(inner) }
        assertEquals(2, graph.read(outer))
        graph.set(s, 5)
        assertEquals(2, graph.read(outer))
        assertEquals(6, graph.read(inner))
        graph.set(other, 1)
        assertEquals(106, graph.read(outer))
    }

    /** `(first * read(a) + read(b)) % modulus`, where `b` is only read when `a` is not 0 if [lazy]. */
    private class Formula(
        val a: Int,
        val b: Int,
        val first: Int,
        val modulus: Int,
        val lazy: Boolean,
    ) {
        fun value(read: (Int) -> Int): Int {
            val left = read(a)
            return if (lazy && left == 0) 0 else (first * left + read(b)) % modulus
        }
    }

    @Test
    fun random_graphs_agree_with_a_plain_recomputation() =
        onEach { graph ->
            repeat(if (graph is SuspendingGraph) 300 else 2_000) { seed ->
                val random = Random(seed)
                val offset = graph.source(0)
                val values = HashMap<Int, Int>()
                val sources = List(random.nextInt(1, 4)) { graph.source(0).also { id -> values[id] = 0 } }
                val formulas = LinkedHashMap<Int, Formula>()

                fun plain(id: Int): Int = values[id] ?: formulas.getValue(id).value(::plain)
                repeat(random.nextInt(3, 9)) {
                    val known = sources + formulas.keys
                    val formula =
                        Formula(known.random(random), known.random(random), random.nextInt(1, 3), random.nextInt(2, 4), random.nextInt(4) == 0)
                    formulas[graph.computed(formula::value)] = formula
                }
                val watched = List(random.nextInt(4)) { formulas.keys.random(random) }
                val last = AtomicReference(emptyList<Int>())
                if (watched.isNotEmpty()) graph.watch(watched) { last.set(it) }
                repeat(12) { step ->
                    // Inside a batch a computed may still have its value from before the batch.
                    fun check(
                        share: Int,
                        compare: Boolean,
                    ) =
                        formulas.keys.filter { random.nextInt(9) < share }.shuffled(random).forEach { id ->
                            val value = graph.read(id)
                            if (compare) assertEquals(plain(id), value, "graph $seed, step $step: ${id - offset}")
                        }

                    fun write() {
                        val id = sources.random(random)
                        values[id] = random.nextInt(6)
                        graph.set(id, values.getValue(id))
                    }
                    if (random.nextInt(4) == 0) {
                        graph.batch {
                            repeat(3) {
                                write()
                                check(1, compare = false)
                            }
                        }
                    } else {
                        write()
                    }
                    graph.settle()
                    assertEquals(watched.map(::plain), last.get(), "graph $seed, step $step: effect")
                    check(3, compare = true)
                }
            }
        }
}
