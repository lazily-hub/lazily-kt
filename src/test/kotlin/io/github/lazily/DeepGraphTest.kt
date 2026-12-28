package io.github.lazily

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Semantic trees, charts and views a document controls,
 * nested or chained [DEEP] levels: no walk may use a call per level, and none
 * may cost a pass over the input per level. [DeepGraphReferenceTest] checks the same walks
 * against recursive ones.
 */
class DeepGraphTest {
    // -- Semantic tree and the graph under it -----------------------------------

    private fun sumTree(ctx: Context): Pair<SourceTree<Int, Int>, SemTree<Int, Int>> {
        val source = SourceTree<Int, Int>(ctx)
        source.addRoot(0, 1)
        for (i in 1 until DEEP) source.insertChild(i - 1, i, 1)
        return source to SemTree.build(ctx, source, 0) { value, children: List<Int> -> value + children.sum() }
    }

    @Test
    fun a_nested_semantic_tree() {
        val ctx = Context()
        val (source, tree) = sumTree(ctx)
        assertEquals(DEEP, tree.value(ctx))
        source.setValue(DEEP - 1, 5)
        assertEquals(DEEP + 4, tree.value(ctx))
        for (i in 0 until DEEP) source.setValue(i, 2)
        assertEquals(2 * DEEP, tree.value(ctx))
    }

    @Test
    fun a_failing_fold_at_the_bottom_reaches_the_root_and_can_be_repaired() {
        val ctx = Context()
        val source = SourceTree<Int, Int>(ctx)
        source.addRoot(0, 1)
        for (i in 1 until DEEP) source.insertChild(i - 1, i, if (i == DEEP - 1) -1 else 1)
        val tree =
            SemTree.build(ctx, source, 0) { value, children: List<Int> ->
                require(value > 0) { "bad value" }
                value + children.sum()
            }
        val seen = ArrayList<Int?>()
        ctx.effect {
            seen += runCatching { tree.value(this) }.getOrNull()
            null
        }
        assertEquals("bad value", assertFailsWith<IllegalArgumentException> { tree.value(ctx) }.message)
        source.setValue(DEEP - 1, 1)
        assertEquals(DEEP, tree.value(ctx))
        source.setValue(DEEP - 1, 2)
        assertEquals(listOf(null, DEEP + 1), seen)
    }

    @Test
    fun a_chain_of_computeds_refreshes() {
        val ctx = Context()
        val source = ctx.source(1)
        var last = ctx.computed { get(source) }
        repeat(DEEP) {
            val previous = last
            last = ctx.computed { get(previous) + 1 }
            ctx.get(last)
        }
        ctx.set(source, 2)
        assertEquals(DEEP + 2, ctx.get(last))
    }

    // -- Charts -----------------------------------------------------------------

    private fun s(value: String) = JsonPrimitive(value)

    private fun obj(vararg fields: Pair<String, JsonElement>) = JsonObject(linkedMapOf(*fields))

    private fun chart(vararg states: Pair<String, JsonElement>) =
        ChartDef.fromJson(obj("initial" to s(states[0].first), "states" to obj(*states)))

    @Test
    fun a_nested_chart() {
        val def =
            chart(
                *Array(DEEP) { i ->
                    val fields = LinkedHashMap<String, JsonElement>()
                    if (i > 0) fields["parent"] = s("s${i - 1}")
                    if (i < DEEP - 1) fields["initial"] = s("s${i + 1}")
                    if (i == 0) fields["on"] = obj("again" to s("s1"))
                    "s$i" to JsonObject(fields)
                },
            )
        val ctx = Context()
        val chart = StateChart(ctx, def)
        assertEquals(listOf("s${DEEP - 1}"), chart.activeLeaves(ctx))
        assertTrue(chart.send(ctx, "again"))
        assertEquals(listOf("s${DEEP - 1}"), chart.activeLeaves(ctx))
        assertEquals(DEEP, chart.configuration(ctx).size)
    }

    @Test
    fun a_cycle_of_parents_is_refused() {
        val error =
            assertFailsWith<IllegalStateException> {
                chart("r" to obj(), "a" to obj("parent" to s("b")), "b" to obj("parent" to s("a")))
            }
        assertEquals("state a: parents form a cycle", error.message)
    }

    @Test
    fun a_cycle_of_initial_states_is_refused() {
        val def =
            chart(
                "r" to obj("initial" to s("idle")),
                "idle" to obj("parent" to s("r"), "on" to obj("go" to s("a"))),
                "a" to obj("parent" to s("r"), "initial" to s("b")),
                "b" to obj("parent" to s("a"), "initial" to s("a")),
                "leaf" to obj("parent" to s("b")),
            )
        val ctx = Context()
        val chart = StateChart(ctx, def)
        assertFailsWith<IllegalStateException> { chart.send(ctx, "go") }
        assertEquals(listOf("idle"), chart.activeLeaves(ctx))
        assertFailsWith<IllegalStateException> {
            StateChart(ctx, chart("r" to obj("initial" to s("a")), "a" to obj("parent" to s("r"), "initial" to s("r")), "l" to obj("parent" to s("a"))))
        }
    }

    // -- Views ------------------------------------------------------------------

    private fun op(
        name: String,
        vararg args: JsonElement,
    ) = obj("op" to s(name), "args" to JsonArray(args.toList()))

    private fun install(nodes: Map<String, JsonElement>) =
        View.install(
            Context(),
            obj("id" to s("v"), "root" to s("n0"), "signals" to obj("s" to obj("initial" to JsonPrimitive(1))), "nodes" to JsonObject(nodes)),
        )

    private fun nest(
        inner: JsonElement,
        wrap: (JsonElement) -> JsonElement,
    ): JsonElement {
        var out = inner
        repeat(DEEP) { out = wrap(out) }
        return out
    }

    @Test
    fun a_chain_of_view_children() {
        val view =
            install(
                (0 until DEEP).associate { i ->
                    val children = if (i < DEEP - 1) listOf(s("n${i + 1}")) else emptyList()
                    "n$i" to obj("role" to s("region"), "children" to JsonArray(children))
                },
            )
        assertEquals(List(DEEP) { "n$it" }, view.layoutJson().map { it["id"] })
    }

    @Test
    fun nested_view_expressions_and_effects() {
        val text = nest(op("ref", s("s"))) { op("concat", it) }
        val hidden = nest(op("eq", op("ref", s("s")), JsonPrimitive(7))) { op("if", JsonPrimitive(true), it, JsonPrimitive(false)) }
        val effect = nest(op("set", s("s"), op("call", s("add"), nest(JsonPrimitive(3)) { op("call", s("add"), it, JsonPrimitive(0)) }, JsonPrimitive(4)))) { op("batch", it) }
        val view = install(mapOf("n0" to obj("role" to s("button"), "text" to text, "hidden" to hidden, "effects" to obj("activate" to effect))))
        assertEquals(mapOf<String, Any?>("n0.text" to "1", "n0.hidden" to false), view.expressionsJson())
        assertEquals(listOf(mapOf<String, Any?>("op" to "set", "signal" to "s", "value" to 7L)), view.dispatchJson("n0", "activate", JsonNull))
        assertEquals(mapOf<String, Any?>("n0.text" to "7", "n0.hidden" to true), view.expressionsJson())
    }

    @Test
    fun a_refused_nested_value_is_named_without_rendering_it() {
        val nested = nest(JsonPrimitive(1)) { obj("a" to it) }
        val error =
            assertFailsWith<IllegalStateException> {
                chart("r" to obj("on" to obj("go" to obj("target" to s("r"), "internal" to nested))))
            }
        assertTrue(error.message!!.length < 1_000)
    }

    private companion object {
        const val DEEP = 50_000
    }
}
