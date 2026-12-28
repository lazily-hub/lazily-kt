package io.github.lazily

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import java.util.Collections
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The dispose functions of an [AsyncContext] finish when their caller is
 * cancelled: a cleanup that began or is due runs to its end, and the
 * cancellation still reaches the caller.
 */
class DisposeCancelTest {
    private val log: MutableList<String> = Collections.synchronizedList(ArrayList())

    /**
     * Run [block] in a coroutine of its own, and fail instead of hanging when it
     * never ends: a wait that ignores cancellation cannot be timed out from inside.
     */
    private fun bounded(block: suspend CoroutineScope.() -> Unit) =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            withTimeout(20_000) { scope.async(block = block).await() }
        }

    /** Run [block] in a coroutine that is cancelled already, and return what it threw. */
    private suspend fun CoroutineScope.cancelled(block: suspend () -> Unit): Throwable? {
        val caught = CompletableDeferred<Throwable?>()
        async(SupervisorJob()) {
            coroutineContext.cancel(CancellationException("stop"))
            caught.complete(runCatching { block() }.exceptionOrNull())
        }.join()
        return caught.await()
    }

    private fun assertStopped(caught: Throwable?) {
        assertTrue(caught is CancellationException, "the cancellation reaches the caller, got $caught")
        assertEquals("stop", caught.message)
    }

    /** An effect that reads [src], and whose cleanup suspends and then logs [name]. */
    private fun AsyncContext.logged(
        src: AsyncContext.AsyncSource<Int>,
        name: String,
        inCleanup: suspend () -> Unit = {},
    ) = effectAsync {
        get(src)
        suspend {
            yield() // throws when the cleanup itself is cancelled
            inCleanup()
            log += name
        }
    }

    private suspend fun untilTrue(condition: () -> Boolean) = withTimeout(10_000) { while (!condition()) delay(1) }

    // -- one node ---------------------------------------------------------

    @Test
    fun `disposeEffect runs the cleanup in a cancelled coroutine`() =
        bounded {
            val ctx = AsyncContext()
            val src = ctx.source(0)
            val effect = ctx.logged(src, "cleaned")
            ctx.settle()
            assertStopped(cancelled { ctx.disposeEffect(effect) })
            assertEquals(listOf("cleaned"), log)
            assertTrue(ctx.isDisposed(effect))
            assertEquals(0, ctx.dependentCount(src))
            ctx.dispose()
        }

    @Test
    fun `cancellation while the cleanup of an effect runs lets it finish`() =
        bounded {
            val ctx = AsyncContext()
            val cleaning = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val effect =
                ctx.logged(ctx.source(0), "cleaned") {
                    cleaning.complete(Unit)
                    gate.await()
                }
            ctx.settle()
            var after = false
            val job =
                async(SupervisorJob()) {
                    ctx.disposeNode(effect)
                    after = true
                }
            cleaning.await()
            job.cancel()
            gate.complete(Unit)
            job.join()
            assertEquals(listOf("cleaned"), log)
            assertFalse(after, "the caller does not go on after the cancellation")
            ctx.dispose()
        }

    @Test
    fun `disposeEffect waits for the running body in a cancelled coroutine`() =
        bounded {
            val ctx = AsyncContext()
            val running = CompletableDeferred<Unit>()
            val effect = ctx.slowToStop("body ended", running)
            running.await()
            assertStopped(cancelled { ctx.disposeEffect(effect) })
            assertEquals(listOf("body ended"), log)
            ctx.dispose()
        }

    /** An effect whose body needs a while to end after it is cancelled. */
    private fun AsyncContext.slowToStop(
        name: String,
        running: CompletableDeferred<Unit>,
    ) = effectAsync {
        try {
            running.complete(Unit)
            awaitCancellation()
        } finally {
            withContext(NonCancellable) {
                delay(50)
                log += name
            }
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun `disposeSignalNode disposes both halves in a cancelled coroutine`() =
        bounded {
            val ctx = AsyncContext()
            val src = ctx.source(0)
            val signal = ctx.signalAsync { get(src) }
            ctx.settle()
            assertEquals(1, ctx.dependentCount(src))
            assertStopped(cancelled { ctx.disposeSignalNode(signal) })
            assertEquals(0, ctx.dependentCount(src))
            assertTrue(ctx.isDisposed(signal.slot))
            ctx.dispose()
        }

    // These two never waited for anything, so a list of them is disposed to its end.
    @Test
    fun `disposeSlot and disposeCell do not throw in a cancelled coroutine`() =
        bounded {
            val ctx = AsyncContext()
            val src = ctx.source(0)
            val slot = ctx.computedAsync { get(src) }
            ctx.getAsync(slot)
            assertNull(
                cancelled {
                    ctx.disposeSlot(slot)
                    ctx.disposeCell(src)
                },
            )
            assertTrue(ctx.isDisposed(slot))
            assertTrue(ctx.isDisposed(src))
            ctx.dispose()
        }

    // -- the whole context ------------------------------------------------

    @Test
    fun `dispose finishes in a cancelled coroutine`() =
        bounded {
            val ctx = AsyncContext()
            val src = ctx.source(0)
            repeat(3) { ctx.logged(src, "cleaned $it") }
            ctx.settle()
            val running = CompletableDeferred<Unit>()
            ctx.slowToStop("body ended", running)
            running.await()
            assertStopped(cancelled { ctx.dispose() })
            assertEquals(listOf("cleaned 0", "cleaned 1", "cleaned 2", "body ended"), log)
        }

    @Test
    fun `cancellation while dispose runs lets it finish`() =
        bounded {
            val ctx = AsyncContext()
            val src = ctx.source(0)
            val cleaning = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            repeat(3) { i ->
                ctx.logged(src, "cleaned $i") {
                    if (i == 1) {
                        cleaning.complete(Unit)
                        gate.await()
                    }
                }
            }
            ctx.settle()
            var after = false
            val job =
                async(SupervisorJob()) {
                    ctx.dispose()
                    after = true
                }
            cleaning.await()
            job.cancel()
            gate.complete(Unit)
            job.join()
            assertEquals(listOf("cleaned 0", "cleaned 1", "cleaned 2"), log)
            assertFalse(after, "the caller does not go on after the cancellation")
        }

    @Test
    fun `an interrupt during close lets the cleanups finish`() =
        bounded {
            val ctx = AsyncContext()
            val src = ctx.source(0)
            val cleaning = CompletableDeferred<Unit>()
            repeat(3) {
                ctx.logged(src, "cleaned $it") {
                    cleaning.complete(Unit)
                    delay(20)
                }
            }
            ctx.settle()
            val closer = thread { runCatching { ctx.close() } }
            cleaning.await()
            closer.interrupt()
            untilTrue { log.size == 3 }
            assertEquals(listOf("cleaned 0", "cleaned 1", "cleaned 2"), log)
        }

    // -- cleanups that a cancelled run has to do --------------------------

    @Test
    fun `disposal lets the cleanup of a rerun finish`() =
        bounded {
            for (whole in listOf(false, true)) {
                log.clear()
                val ctx = AsyncContext()
                val src = ctx.source(0)
                val cleaning = CompletableDeferred<Unit>()
                val effect =
                    ctx.logged(src, "cleaned") {
                        cleaning.complete(Unit)
                        delay(50)
                    }
                ctx.settle()
                ctx.set(src, 1)
                cleaning.await()
                if (whole) ctx.dispose() else ctx.disposeEffect(effect)
                assertEquals(listOf("cleaned"), log, "whole context: $whole")
                ctx.dispose()
            }
        }

    @Test
    fun `disposal lets the cleanup of a body that ends late finish`() =
        bounded {
            for (whole in listOf(false, true)) {
                log.clear()
                val ctx = AsyncContext()
                val running = CompletableDeferred<Unit>()
                val effect =
                    ctx.effectAsync {
                        withContext(NonCancellable) {
                            running.complete(Unit)
                            delay(50)
                        }
                        suspend {
                            yield()
                            log += "cleaned"
                        }
                    }
                running.await()
                if (whole) ctx.dispose() else ctx.disposeEffect(effect)
                assertEquals(listOf("cleaned"), log, "whole context: $whole")
                ctx.dispose()
            }
        }

    @Test
    fun `disposal ends a running body also when a rerun is due`() =
        bounded {
            val ctx = AsyncContext()
            val src = ctx.source(0)
            val running = CompletableDeferred<Unit>()
            val effect =
                ctx.effectAsync {
                    get(src)
                    try {
                        running.complete(Unit)
                        awaitCancellation()
                    } finally {
                        log += "body ended"
                    }
                }
            running.await()
            ctx.set(src, 1)
            ctx.disposeEffect(effect)
            assertEquals(listOf("body ended"), log)
            ctx.dispose()
        }

    // -- runs that wait for themselves or each other ----------------------

    // Its run cannot be waited for from inside, so none of these must hang.
    @Test
    fun `an effect can dispose itself or its context`() =
        bounded {
            for (whole in listOf(false, true)) {
                for (inCleanup in listOf(false, true)) {
                    log.clear()
                    val ctx = AsyncContext()
                    val src = ctx.source(0)
                    ctx.logged(src, "other")
                    ctx.settle()
                    val go = ctx.source(false)
                    val self = CompletableDeferred<AsyncContext.AsyncEffectHandle>()
                    val left = CompletableDeferred<Throwable?>()
                    val disposeIt: suspend () -> Unit = {
                        val thrown =
                            runCatching { if (whole) ctx.dispose() else ctx.disposeEffect(self.await()) }
                        left.complete(thrown.exceptionOrNull())
                        thrown.getOrThrow()
                    }
                    val effect =
                        ctx.effectAsync {
                            if (get(go) && !inCleanup) disposeIt()
                            suspend { if (inCleanup) disposeIt() }
                        }
                    self.complete(effect)
                    ctx.settle()
                    ctx.set(go, true)
                    val thrown = left.await()
                    val case = "whole context: $whole, in the cleanup: $inCleanup"
                    if (!inCleanup) assertTrue(thrown is CancellationException, "$case, got $thrown")
                    assertTrue(ctx.isDisposed(effect), case)
                    assertEquals(if (whole) listOf("other") else emptyList(), log, case)
                    ctx.dispose()
                    assertEquals(listOf("other"), log, case)
                }
            }
        }

    @Test
    fun `a compute can dispose its context`() =
        bounded {
            val ctx = AsyncContext()
            ctx.logged(ctx.source(0), "other")
            ctx.settle()
            val left = CompletableDeferred<Throwable?>()
            val slot =
                ctx.computedAsync {
                    left.complete(runCatching { ctx.dispose() }.exceptionOrNull())
                    1
                }
            val reader: Deferred<Result<Int>> = async { runCatching { ctx.getAsync(slot) } }
            assertTrue(left.await() is CancellationException)
            reader.await()
            assertEquals(listOf("other"), log)
        }

    @Test
    fun `effects that dispose each other end`() =
        bounded {
            for (withScopes in listOf(false, true)) {
                for (contexts in 1..2) {
                    val ctxs = List(contexts) { AsyncContext() }
                    val home = List(3) { ctxs[it % contexts] }
                    val scopes = home.map { it.scope() }
                    val handles = CompletableDeferred<List<AsyncContext.AsyncEffectHandle>>()
                    val ready = List(3) { CompletableDeferred<Unit>() }
                    val effects =
                        home.mapIndexed { i, ctx ->
                            ctx.effectAsync {
                                val next = (i + 1) % 3
                                val effect = handles.await()[next]
                                // All three begin to dispose, so that each waits for the next.
                                withContext(NonCancellable) {
                                    ready[i].complete(Unit)
                                    ready.forEach { it.await() }
                                    if (withScopes) scopes[next].end() else home[next].disposeEffect(effect)
                                }
                                null
                            }
                        }
                    effects.forEachIndexed { i, effect -> scopes[i].adopt(effect) }
                    handles.complete(effects)
                    ctxs.forEach { it.settle() }
                    ctxs.forEach { it.dispose() }
                    effects.forEachIndexed { i, effect -> assertTrue(home[i].isDisposed(effect)) }
                }
            }
        }
}
