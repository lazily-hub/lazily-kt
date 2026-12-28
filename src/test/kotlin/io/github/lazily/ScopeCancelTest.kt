package io.github.lazily

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * An async scope finishes when its coroutine is cancelled: every cleanup runs to
 * its end, and the cancellation still reaches the caller.
 */
class ScopeCancelTest {
    private class Boom : RuntimeException("body")

    /** A source, and effects that read it and record their runs and cleanups. */
    private class Graph {
        val ctx = AsyncContext(Dispatchers.Unconfined)
        val src = ctx.source(0)
        val cleaned = ArrayList<Int>()
        val effects = ArrayList<AsyncContext.AsyncEffectHandle>()
        var runs = 0

        /** Three effects. [inCleanup] runs inside each cleanup. */
        suspend fun fill(
            scope: AsyncTeardownScope,
            inCleanup: suspend (Int) -> Unit = {},
        ) {
            repeat(3) { i ->
                effects +=
                    scope.effectAsync {
                        get(src)
                        runs++
                        suspend {
                            yield() // throws when the cleanup itself is cancelled
                            inCleanup(i)
                            cleaned += i
                        }
                    }
            }
            ctx.settle()
            assertEquals(3, ctx.dependentCount(src))
        }

        suspend fun assertGone() {
            assertEquals(listOf(2, 1, 0), cleaned, "every cleanup ran to its end once, the last effect first")
            assertTrue(effects.all(ctx::isDisposed), "every effect is disposed")
            assertEquals(0, ctx.dependentCount(src), "nothing reads the source")
            val before = runs
            ctx.set(src, 1)
            ctx.settle()
            assertEquals(before, runs, "no effect runs again")
            ctx.dispose()
        }
    }

    /**
     * Run [block] in a coroutine of its own, and fail instead of hanging when it
     * never ends: a wait that ignores cancellation cannot be timed out from inside.
     */
    private fun bounded(block: suspend CoroutineScope.() -> Unit) =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            withTimeout(30_000) { scope.async(block = block).await() }
        }

    @Test
    fun `cancellation while the scope is open runs every cleanup`() =
        bounded {
            val graph = Graph()
            val open = CompletableDeferred<Unit>()
            val reason = CancellationException("stop")
            var caught: Throwable? = null
            var after = false
            val job =
                async(SupervisorJob()) {
                    try {
                        graph.ctx.withScope { scope ->
                            graph.fill(scope)
                            open.complete(Unit)
                            awaitCancellation()
                        }
                        @Suppress("UNREACHABLE_CODE")
                        after = true
                    } catch (e: Throwable) {
                        caught = e
                        throw e
                    }
                }
            open.await()
            job.cancel(reason)
            job.join()
            assertTrue(job.isCancelled)
            assertFalse(after)
            assertTrue(caught is CancellationException)
            assertEquals("stop", caught?.message)
            graph.assertGone()
        }

    @Test
    fun `cancellation while the cleanups run lets them finish`() =
        bounded {
            val graph = Graph()
            val cleaning = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            var caught: Throwable? = null
            var after = false
            val job =
                async(SupervisorJob()) {
                    try {
                        graph.ctx.withScope { scope ->
                            graph.fill(scope) { i ->
                                if (i == 1) {
                                    cleaning.complete(Unit)
                                    gate.await()
                                }
                            }
                        }
                        after = true
                    } catch (e: Throwable) {
                        caught = e
                        throw e
                    }
                }
            cleaning.await()
            job.cancel(CancellationException("stop"))
            gate.complete(Unit)
            job.join()
            assertFalse(after, "the caller does not go on after the cancellation")
            assertEquals("stop", caught?.message)
            graph.assertGone()
        }

    @Test
    fun `an error of the body reaches the caller also when it is cancelled`() =
        bounded {
            val graph = Graph()
            val error = Boom()
            var caught: Throwable? = null
            val job =
                async(SupervisorJob()) {
                    try {
                        graph.ctx.withScope { scope ->
                            graph.fill(scope)
                            coroutineContext.cancel()
                            throw error
                        }
                    } catch (e: Throwable) {
                        caught = e
                    }
                }
            job.join()
            assertSame(error, caught)
            graph.assertGone()
        }

    @Test
    fun `a timeout ends the scope`() =
        bounded {
            val graph = Graph()
            val result =
                withTimeoutOrNull(200) {
                    graph.ctx.withScope { scope ->
                        withContext(NonCancellable) { graph.fill(scope) }
                        awaitCancellation()
                    }
                }
            assertNull(result)
            graph.assertGone()
        }

    @Test
    fun `end finishes in a coroutine that is already cancelled`() =
        bounded {
            val graph = Graph()
            val scope = graph.ctx.scope()
            graph.fill(scope)
            val caught = CompletableDeferred<Throwable?>()
            async(SupervisorJob()) {
                coroutineContext.cancel()
                caught.complete(runCatching { scope.end() }.exceptionOrNull())
                scope.end() // a second end does nothing
            }.join()
            assertTrue(caught.await() is CancellationException)
            assertTrue(scope.isEnded)
            assertTrue(scope.isEmpty())
            graph.assertGone()
        }

    @Test
    fun `an effect that is still running is waited for`() =
        bounded {
            val ctx = AsyncContext(Dispatchers.Default)
            val src = ctx.source(0)
            val running = CompletableDeferred<Unit>()
            val log = ArrayList<String>()
            val job =
                async(SupervisorJob()) {
                    ctx.withScope { scope ->
                        scope.effectAsync {
                            get(src)
                            suspend { log += "first" }
                        }
                        ctx.settle()
                        scope.effectAsync {
                            get(src)
                            try {
                                running.complete(Unit)
                                awaitCancellation()
                            } finally {
                                withContext(NonCancellable) {
                                    repeat(100) { yield() }
                                    log += "second"
                                }
                            }
                        }
                        awaitCancellation()
                    }
                }
            running.await()
            job.cancel()
            job.join()
            assertEquals(listOf("second", "first"), log)
            assertEquals(0, ctx.dependentCount(src))
            ctx.dispose()
        }

    // Its run cannot be waited for from inside, so this must not hang.
    @Test
    fun `an effect can end the scope that owns it`() =
        bounded {
            for (inCleanup in listOf(false, true)) {
                val graph = Graph()
                val scope = graph.ctx.scope()
                graph.fill(scope)
                val go = graph.ctx.source(false)
                var ended = 0
                val effect =
                    scope.effectAsync {
                        val now = get(go)
                        if (now && !inCleanup) {
                            ended++
                            scope.end()
                        }
                        suspend {
                            if (inCleanup) {
                                ended++
                                scope.end()
                            }
                        }
                    }
                graph.ctx.settle()
                val run =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        graph.ctx.set(go, true)
                        graph.ctx.settle()
                    }
                run.await()
                assertEquals(1, ended)
                assertTrue(graph.ctx.isDisposed(effect))
                assertEquals(0, graph.ctx.dependentCount(go))
                graph.assertGone()
            }
        }
}
