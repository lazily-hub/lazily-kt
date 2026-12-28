package io.github.lazily

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * Chains of computeds in the thread-safe and the async context, 20,000 and
 * 200,000 long: no walk of the graph may use a call per level. [DeepGraphTest]
 * does the same for [Context].
 */
@Timeout(240)
class DeepContextTest {
    private val lengths = listOf(20_000, 200_000)

    /** The computeds of a chain, first one first, each read as soon as it is made. */
    private fun ThreadSafeContext.chain(
        length: Int,
        bottom: ThreadSafeContext.() -> Int,
    ): List<ThreadSafeComputed<Int>> {
        val chain = arrayListOf(computed(bottom))
        while (chain.size < length) {
            val previous = chain.last()
            chain += computed { get(previous) + 1 }
            get(chain.last())
        }
        return chain
    }

    private fun AsyncContext.inlineChain(
        length: Int,
        bottom: AsyncComputeContext.() -> Int,
    ): List<AsyncContext.AsyncComputed<Int>> {
        val chain = arrayListOf(computed(bottom))
        while (chain.size < length) {
            val previous = chain.last()
            chain += computed { get(previous)!! + 1 }
            get(chain.last())
        }
        return chain
    }

    // -- ThreadSafeContext --------------------------------------------------------

    @Test
    fun a_thread_safe_chain_refreshes() {
        for (length in lengths) {
            val ctx = ThreadSafeContext()
            val source = ctx.source(1)
            val top = ctx.chain(length) { get(source) }.last()
            val seen = ArrayList<Int>()
            ctx.effect {
                seen += get(top)
                null
            }
            ctx.set(source, 2)
            ctx.batch { set(source, 3) }
            assertEquals(listOf(length, length + 1, length + 2), seen)
            assertEquals(length + 2, ctx.get(top))
        }
    }

    @Test
    fun a_failure_at_the_bottom_of_a_thread_safe_chain_can_be_repaired() {
        for (length in lengths) {
            val ctx = ThreadSafeContext()
            val source = ctx.source(1)
            val top = ctx.chain(length) { get(source).also { require(it > 0) { "bad value" } } }.last()
            ctx.set(source, -1)
            repeat(2) { assertEquals("bad value", assertFailsWith<IllegalArgumentException> { ctx.get(top) }.message) }
            ctx.set(source, 5)
            assertEquals(length + 4, ctx.get(top))
        }
    }

    // -- AsyncContext ---------------------------------------------------------------

    private fun withAsync(
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
        body: suspend CoroutineScope.(AsyncContext) -> Unit,
    ) = runBlocking {
        val ctx = AsyncContext(dispatcher)
        try {
            body(ctx)
        } finally {
            ctx.dispose()
        }
    }

    @Test
    fun a_suspending_chain_refreshes() {
        for (dispatcher in listOf(Dispatchers.Default, Dispatchers.Unconfined)) {
            for (length in lengths) {
                withAsync(dispatcher) { ctx ->
                    val source = ctx.source(1)
                    var top = ctx.computedAsync { get(source) }
                    repeat(length - 1) {
                        val previous = top
                        top = ctx.computedAsync { getAsync(previous) + 1 }
                    }
                    assertEquals(length, ctx.getAsync(top))
                    ctx.set(source, 2)
                    assertNull(ctx.get(top))
                    assertEquals(length + 1, ctx.getAsync(top))
                    ctx.batch { it.set(source, 3) }
                    assertEquals(length + 2, ctx.getAsync(top))
                }
            }
        }
    }

    @Test
    fun an_inline_chain_refreshes() {
        for (length in lengths) {
            withAsync { ctx ->
                val source = ctx.source(1)
                val top = ctx.inlineChain(length) { get(source) }.last()
                val seen = CopyOnWriteArrayList<Int?>()
                ctx.effectAsync {
                    seen += get(top)
                    null
                }
                ctx.settle()
                ctx.set(source, 2)
                ctx.settle()
                assertEquals(listOf<Int?>(length, length + 1), seen)
                ctx.set(source, 3)
                assertEquals(length + 2, ctx.getAsync(top))
            }
        }
    }

    @Test
    fun a_failure_at_the_bottom_of_an_inline_chain_can_be_repaired() {
        for (length in lengths) {
            withAsync { ctx ->
                val source = ctx.source(1)
                var runs = 0
                val top =
                    ctx
                        .inlineChain(length) {
                            runs += 1
                            get(source).also { require(it > 0) { "bad value" } }
                        }.last()
                ctx.set(source, -1)
                runs = 0
                assertEquals("bad value", assertFailsWith<IllegalArgumentException> { ctx.get(top) }.message)
                assertEquals(1, runs)
                ctx.set(source, 5)
                assertEquals(length + 4, ctx.get(top))
            }
        }
    }

    @Test
    fun the_source_of_an_async_chain_is_disposed() {
        for (length in lengths) {
            withAsync { ctx ->
                val source = ctx.source(1)
                val chain = ctx.inlineChain(length) { get(source) }
                ctx.disposeNode(source)
                assertEquals(0, chain.count { ctx.isSet(it) })
                assertFailsWith<DisposedNodeException> { ctx.get(chain.last()) }
            }
        }
    }

    /** Every level reads the one below it twice over, so the paths double at each level. */
    @Test
    fun a_write_visits_each_node_of_a_ladder_once() {
        withAsync(Dispatchers.Unconfined) { ctx ->
            val source = ctx.source(1)
            var top = ctx.computed { get(source) }
            repeat(60) {
                val below = top
                val left = ctx.computed { get(below)!! % 1_000 }
                val right = ctx.computed { get(below)!! % 1_000 }
                top = ctx.computed { get(left)!! + get(right)!! }
                ctx.get(top)
            }
            val before = ctx.get(top)
            ctx.set(source, 0)
            assertEquals(0, ctx.get(top))
            ctx.set(source, 1)
            assertEquals(before, ctx.get(top))
        }
    }

    @Test
    fun an_effect_never_sees_half_of_a_write() {
        withAsync(Dispatchers.Unconfined) { ctx ->
            val source = ctx.source(1)
            val left = ctx.computed { get(source) }
            val right = ctx.computed { get(source) }
            val seen = ArrayList<Pair<Int?, Int?>>()
            ctx.effectAsync {
                seen += get(left) to get(right)
                null
            }
            ctx.set(source, 2)
            assertEquals(listOf<Pair<Int?, Int?>>(1 to 1, 2 to 2), seen)
        }
    }

    /** A reader that a write wakes up must not keep a value from before the write. */
    @Test
    fun a_waiter_never_resolves_from_half_of_a_write() {
        withAsync(Dispatchers.Unconfined) { ctx ->
            val gate = CompletableDeferred<Unit>()
            val source = ctx.source(0)
            val left =
                ctx.computedAsync {
                    val held = get(source)
                    if (held == 1) gate.await()
                    held
                }
            val right = ctx.computed { get(source) }
            val both = ctx.computedAsync { 10 * get(right)!! + getAsync(left) }
            assertEquals(0, ctx.getAsync(both))
            ctx.set(source, 1)
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { ctx.getAsync(both) }
            ctx.set(source, 2)
            assertEquals(22, waiting.await())
            assertEquals(22, ctx.getAsync(both))
        }
    }

    /**
     * Known dependencies first, or every read nested: the same values and the same
     * failures, also when a formula reads other nodes than the last time.
     */
    @Test
    fun walking_inline_computeds_agrees_with_nested_reads() {
        repeat(2_000) { seed ->
            val logs =
                listOf(0, Int.MAX_VALUE).map { nested ->
                    val random = Random(seed)
                    val log = ArrayList<Any?>()
                    withAsync { ctx ->
                        ctx.nestedReads = nested
                        val sources = List(3) { ctx.source(random.nextInt(4)) }
                        val nodes = ArrayList<AsyncContext.AsyncComputed<Int>>()
                        repeat(random.nextInt(2, 12)) { index ->
                            val from = sources.random(random)
                            val a = random.nextInt(index + 1)
                            val b = random.nextInt(index + 1)
                            val catches = random.nextInt(4) == 0
                            nodes +=
                                ctx.computed {
                                    fun node(id: Int): Int =
                                        if (id == index) {
                                            get(from)
                                        } else if (catches) {
                                            runCatching { get(nodes[id])!! }.getOrDefault(7)
                                        } else {
                                            get(nodes[id])!!
                                        }
                                    val own = get(from)
                                    check(own != 3) { "node $index" }
                                    if (own == 0) node(a) else (node(a) + 2 * node(b)) % 5
                                }
                        }
                        repeat(15) {
                            ctx.set(sources.random(random), random.nextInt(4))
                            val node = nodes.random(random)
                            log += runCatching { ctx.get(node) }.getOrElse { it.message }
                        }
                    }
                    log
                }
            assertEquals(logs[1], logs[0], "seed $seed")
        }
    }
}
