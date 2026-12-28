package io.github.lazily

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * A write that lands while a compute or an effect body is still running
 * (`lazily-spec/docs/async.md` § Dependency tracking: "Edges register
 * immediately, so source invalidation while the future is suspended can cancel
 * or supersede the in-flight computation before it publishes stale data").
 */
class AsyncMidRunWriteTest {
    private fun ctx() = AsyncContext(Dispatchers.Unconfined)

    private fun test(body: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) = runBlocking { withTimeout(20_000) { body() } }

    @Test
    fun `a source written during the first compute is not missed`() =
        test {
            val c = ctx()
            val a = c.source(1)
            val gate = CompletableDeferred<Unit>()
            val s =
                c.computedAsync {
                    val v = get(a)
                    gate.await()
                    v
                }
            val waiter = async(start = CoroutineStart.UNDISPATCHED) { c.getAsync(s) }
            assertEquals(1, c.dependentCount(a), "the edge exists while the compute is suspended")
            c.set(a, 2)
            gate.complete(Unit)
            assertEquals(2, waiter.await())
            assertEquals(2, c.getAsync(s))
            assertEquals(2, c.get(s))
            c.dispose()
        }

    @Test
    fun `a source written through a batch during the first compute is not missed`() =
        test {
            val c = ctx()
            val a = c.source(1)
            val gate = CompletableDeferred<Unit>()
            val s =
                c.computedAsync {
                    val v = get(a)
                    gate.await()
                    v
                }
            val waiter = async(start = CoroutineStart.UNDISPATCHED) { c.getAsync(s) }
            c.batch { it.set(a, 2) }
            gate.complete(Unit)
            assertEquals(2, waiter.await())
            assertEquals(2, c.getAsync(s))
            c.dispose()
        }

    @Test
    fun `a write below an awaited computed supersedes its suspended reader`() =
        test {
            val c = ctx()
            val a = c.source(1)
            val gate = CompletableDeferred<Unit>()
            val upstream = c.computedAsync { get(a) * 10 }
            val s =
                c.computedAsync {
                    val v = getAsync(upstream)
                    gate.await()
                    v
                }
            val waiter = async(start = CoroutineStart.UNDISPATCHED) { c.getAsync(s) }
            c.set(a, 2)
            gate.complete(Unit)
            assertEquals(20, waiter.await())
            assertEquals(20, c.getAsync(s))
            c.dispose()
        }

    @Test
    fun `a dependency first read by a recompute is not missed`() =
        test {
            val c = ctx()
            val useB = c.source(false)
            val b = c.source(1)
            val gate = CompletableDeferred<Unit>()
            val s =
                c.computedAsync {
                    if (get(useB)) {
                        val v = get(b)
                        gate.await()
                        v
                    } else {
                        0
                    }
                }
            assertEquals(0, c.getAsync(s))
            c.set(useB, true)
            val waiter = async(start = CoroutineStart.UNDISPATCHED) { c.getAsync(s) }
            c.set(b, 2)
            gate.complete(Unit)
            assertEquals(2, waiter.await())
            assertEquals(2, c.getAsync(s))
            c.dispose()
        }

    @Test
    fun `a source written during an inline compute is not missed`() =
        test {
            val c = ctx()
            val a = c.source(1)
            var runs = 0
            val s =
                c.computed {
                    val v = get(a)
                    if (runs++ == 0) thread { c.set(a, 2) }.join()
                    v
                }
            assertEquals(2, c.get(s))
            assertEquals(2, c.get(s))
            assertEquals(2, runs)
            c.dispose()
        }

    @Test
    fun `an inline computed that threw on its first run still invalidates its readers`() =
        test {
            val c = ctx()
            val a = c.source(0)
            val s = c.computed { 10 / get(a) }
            val seen = ArrayList<Int?>()
            c.effectAsync {
                seen.add(runCatching { get(s) }.getOrNull())
                null
            }
            c.set(a, 2)
            c.settle()
            assertEquals(listOf(null, 5), seen)
            c.dispose()
        }

    @Test
    fun `a source written during the first effect run schedules a serialized rerun`() =
        test {
            val c = ctx()
            val a = c.source(1)
            val gate = CompletableDeferred<Unit>()
            val log = ArrayList<String>()
            c.effectAsync {
                val v = get(a)
                log.add("body $v")
                gate.await()
                log.add("end $v")
                suspend { log.add("cleanup $v") }
            }
            c.set(a, 2)
            assertEquals(listOf("body 1"), log)
            gate.complete(Unit)
            c.settle()
            assertEquals(listOf("body 1", "end 1", "cleanup 1", "body 2", "end 2"), log)
            c.dispose()
        }

    @Test
    fun `an effect that writes what it read reruns after its own body`() =
        test {
            val c = ctx()
            val a = c.source(1)
            val log = ArrayList<String>()
            c.effectAsync {
                val v = get(a)
                log.add("body $v")
                c.set(a, 2)
                log.add("end $v")
                suspend { log.add("cleanup $v") }
            }
            c.settle()
            assertEquals(listOf("body 1", "end 1", "cleanup 1", "body 2", "end 2"), log)
            c.dispose()
        }

    @Test
    fun `a superseded compute adds no edges`() =
        test {
            val c = ctx()
            val a = c.source(1)
            val late = c.source(1)
            val gate = CompletableDeferred<Unit>()
            val finished = CompletableDeferred<Unit>()
            val s =
                c.computedAsync {
                    val v = get(a)
                    if (v == 1) {
                        // Does not cooperate with its cancellation.
                        withContext(NonCancellable) { gate.await() }
                        get(late)
                        finished.complete(Unit)
                    }
                    v
                }
            val waiter = async(start = CoroutineStart.UNDISPATCHED) { c.getAsync(s) }
            c.set(a, 2)
            assertEquals(2, waiter.await())
            gate.complete(Unit)
            withContext(NonCancellable) { yield() }
            assertEquals(0, c.dependentCount(late))
            assertEquals(1, c.dependencyCount(s))
            assertEquals(2, c.get(s))
            c.dispose()
        }

    @Test
    fun `a finished run adds no edges`() =
        test {
            val c = ctx()
            val a = c.source(1)
            val late = c.source(1)
            c.effectAsync {
                get(a)
                suspend {
                    get(late)
                    Unit
                }
            }
            c.set(a, 2)
            c.settle()
            assertEquals(0, c.dependentCount(late))
            c.dispose()
        }

    @Test
    fun `a compute that outlives its slot does not touch the slot that took its id`() =
        test {
            val c = ctx()
            val late = c.source(1)
            val gate = CompletableDeferred<Unit>()
            val old =
                c.computedAsync {
                    try {
                        gate.await()
                    } catch (_: Throwable) {
                        withContext(NonCancellable) { gate.await() }
                    }
                    get(late)
                    "old"
                }
            val waiter = async(start = CoroutineStart.UNDISPATCHED) { runCatching { c.getAsync(old) } }
            c.disposeSlot(old)
            assertFailsWith<DisposedNodeException> { waiter.await().getOrThrow() }
            val fresh = c.computedAsync { "fresh" }
            assertEquals(old.nodeId, fresh.nodeId, "the id is recycled")
            gate.complete(Unit)
            assertEquals(0, c.dependentCount(late))
            assertEquals("fresh", c.getAsync(fresh))
            c.dispose()
        }

    @Test
    fun `the last of many racing writes is always read`() =
        test {
            repeat(300) {
                val c = AsyncContext(Dispatchers.Default)
                val a = c.source(0)
                val doubled =
                    c.computedAsync {
                        val v = get(a)
                        yield()
                        v * 2
                    }
                val s = c.computedAsync { getAsync(doubled) + 1 }
                val inline = c.computed { get(a) + 1 }
                val writer = async(Dispatchers.Default) { for (i in 1..20) c.set(a, i) }
                val reader =
                    async(Dispatchers.Default) {
                        c.getAsync(s)
                        c.get(inline)
                    }
                writer.await()
                reader.await()
                assertEquals(41, c.getAsync(s))
                assertEquals(21, c.get(inline))
                c.dispose()
            }
        }
}
