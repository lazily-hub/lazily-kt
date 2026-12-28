package io.github.lazily

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A scope that ends disposes every member, also when a cleanup throws. The
 * caller gets the first error.
 */
class ScopeThrowsTest {
    private class Boom(
        message: String,
    ) : RuntimeException(message)

    /**
     * What the tests need of a context and one scope. [fill] adds a source, a
     * computed and one effect for each entry of `errors`; the cleanup of an
     * effect throws its entry, unless the entry is `null`.
     */
    private abstract class Plane(
        val name: String,
    ) {
        val cleaned = ArrayList<Int>()
        lateinit var runs: IntArray

        abstract fun fill(errors: List<Throwable?>)

        abstract fun end()

        abstract fun use(errors: List<Throwable?>)

        abstract fun size(): Int

        abstract fun allDisposed(): Boolean

        abstract fun dependents(): Int

        abstract fun write()

        fun body(
            i: Int,
            error: Throwable?,
        ): () -> Unit {
            runs[i]++
            return {
                cleaned.add(i)
                if (error != null) throw error
            }
        }

        fun assertGone() {
            assertEquals(runs.indices.reversed().toList(), cleaned, "$name: every cleanup ran once, the last effect first")
            assertTrue(allDisposed(), "$name: every member is disposed")
            assertEquals(0, dependents(), "$name: nothing reads the source")
            write()
            assertTrue(runs.all { it == 1 }, "$name: no effect runs again")
        }
    }

    private class Sync : Plane("Context") {
        private val ctx = Context()
        private val src = ctx.source(0)
        private val scope = ctx.scope()
        private val nodes = ArrayList<GraphNode>()

        override fun fill(errors: List<Throwable?>) {
            runs = IntArray(errors.size)
            nodes.add(scope.source(0))
            nodes.add(scope.computed { get(src) }.also { ctx.get(it) })
            errors.forEachIndexed { i, error ->
                nodes.add(
                    scope.effect {
                        get(src)
                        body(i, error)
                    },
                )
            }
        }

        override fun end() = scope.end()

        override fun use(errors: List<Throwable?>) = scope.use { fill(errors) }

        override fun size() = scope.size

        override fun allDisposed() = nodes.all(ctx::isDisposed)

        override fun dependents() = ctx.dependentCount(src)

        override fun write() = ctx.set(src, 1)
    }

    private class Locked : Plane("ThreadSafeContext") {
        private val ctx = ThreadSafeContext()
        private val src = ctx.source(0)
        private val scope = ctx.scope()
        private val nodes = ArrayList<ThreadSafeGraphNode>()

        override fun fill(errors: List<Throwable?>) {
            runs = IntArray(errors.size)
            nodes.add(scope.source(0))
            nodes.add(scope.computed { get(src) }.also { ctx.get(it) })
            errors.forEachIndexed { i, error ->
                nodes.add(
                    scope.effect {
                        get(src)
                        body(i, error)
                    },
                )
            }
        }

        override fun end() = scope.end()

        override fun use(errors: List<Throwable?>) = scope.use { fill(errors) }

        override fun size() = scope.size

        override fun allDisposed() = nodes.all(ctx::isDisposed)

        override fun dependents() = ctx.dependentCount(src)

        override fun write() = ctx.set(src, 1)
    }

    private fun planes() = listOf(Sync(), Locked())

    @Test
    fun `end disposes every member when a cleanup throws`() {
        for (plane in planes()) {
            val error = Boom("cleanup")
            plane.fill(listOf(null, error, null))
            assertSame(error, assertFailsWith<Boom> { plane.end() })
            assertEquals(0, plane.size(), plane.name)
            plane.end() // a second end does nothing
            plane.assertGone()
        }
    }

    @Test
    fun `the first of several errors reaches the caller`() {
        for (plane in planes()) {
            // The last effect is disposed first. The others are attached to its error.
            val (third, second, first) = listOf("third", "second", "first").map(::Boom)
            plane.fill(listOf(third, second, first))
            assertSame(first, assertFailsWith<Boom> { plane.end() })
            assertEquals(listOf<Throwable>(second, third), first.suppressed.toList(), plane.name)
            plane.assertGone()
        }
    }

    @Test
    fun `cleanups that throw the same error do not hide it`() {
        for (plane in planes()) {
            val error = Boom("shared")
            plane.fill(listOf(error, error))
            assertSame(error, assertFailsWith<Boom> { plane.end() })
            plane.assertGone()
        }
    }

    @Test
    fun `use disposes every member when a cleanup throws`() {
        for (plane in planes()) {
            val error = Boom("cleanup")
            assertSame(error, assertFailsWith<Boom> { plane.use(listOf(null, error, null)) })
            plane.assertGone()
        }
    }

    // The async plane ignores the error of a cleanup, so none reaches the caller.
    @Test
    fun `async teardown finishes when cleanups throw`() =
        runBlocking {
            for (what in listOf("scope", "context")) {
                val ctx = AsyncContext(Dispatchers.Unconfined)
                val src = ctx.source(0)
                val scope = ctx.scope()
                var cleaned = 0
                val effects =
                    List(3) {
                        scope.effectAsync {
                            get(src)
                            suspend {
                                cleaned++
                                throw Boom("cleanup")
                            }
                        }
                    }
                ctx.settle()
                if (what == "scope") scope.end() else ctx.dispose()
                assertEquals(3, cleaned, what)
                for (effect in effects) assertTrue(ctx.isDisposed(effect), what)
                assertEquals(0, ctx.dependentCount(src), what)
                ctx.dispose()
            }
        }
}
