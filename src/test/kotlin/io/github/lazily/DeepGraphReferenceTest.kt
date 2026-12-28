package io.github.lazily

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The walks [DeepGraphTest] takes deep, on small random input, against the plain
 * recursive or repeated-pass form each of them replaced: same results, order
 * and failures.
 */
class DeepGraphReferenceTest {
    private fun <T> Random.pick(items: List<T>): T = items[nextInt(items.size)]

    /** What [body] returned, or the type and message of what it threw. */
    private fun outcome(body: () -> Any?): Any? = runCatching(body).getOrElse { "${it::class.simpleName}: ${it.message}" }

    /** One slot per node whose compute reads its children's slots, however deep that nests. */
    private fun nestedSlots(
        ctx: Context,
        source: SourceTree<Int, Int>,
        id: Int,
        fold: SemFold<Int, String>,
        slots: MutableMap<Int, Computed<String>>,
    ): Computed<String> {
        val children = source.children(id).keysNow().associateWith { nestedSlots(ctx, source, it, fold, slots) }
        val slot =
            ctx.computed {
                val value = source.get(id, this)
                val ids = get(source.children(id).keys())
                fold.fold(value, ids.mapNotNull { children[it]?.let { child -> get(child) } })
            }
        slots[id] = slot
        return slot
    }

    @Test
    fun semantic_trees() {
        repeat(3_000) { seed ->
            // Two copies of one script: the same edits, reads and fold failures.
            val logs = List(2) { ArrayList<Any?>() }
            for ((side, log) in logs.withIndex()) {
                val random = Random(seed)
                val ctx = Context()
                val source = SourceTree<Int, Int>(ctx)
                source.addRoot(0, 1)
                val size = random.nextInt(2, 14)
                val parents = HashMap<Int, Int>()
                for (i in 1 until size) {
                    parents[i] = random.nextInt(i)
                    source.insertChild(parents.getValue(i), i, random.nextInt(4))
                }
                val fold =
                    SemFold<Int, String> { value, children ->
                        log += "fold $value $children"
                        check(value != 0) { "zero below $children" }
                        "$value(${children.joinToString("")})".takeLast(12)
                    }
                val read: (ComputeOps, Int) -> String?
                if (side == 0) {
                    val slots = HashMap<Int, Computed<String>>()
                    nestedSlots(ctx, source, 0, fold, slots)
                    read = { ops, id -> ops.getSlotAny(slots.getValue(id).id) as String }
                } else {
                    val tree = SemTree.build(ctx, source, 0, fold)
                    read = { ops, id -> tree.nodeValue(ops, id) }
                }
                ctx.effect {
                    log += "effect" to outcome { read(this, 0) }
                    null
                }
                repeat(12) {
                    val node = random.nextInt(size)
                    val value = random.nextInt(4)
                    val index = random.nextInt(3)
                    when (random.nextInt(4)) {
                        // An effect refreshes what it read before it reruns, so a write can throw.
                        0, 1 -> log += "set" to outcome { source.setValue(node, value) }
                        2 ->
                            parents[node]?.let { parent ->
                                val last = source.children(parent).keysNow().size - 1
                                log += "move" to outcome { source.moveChildTo(parent, node, index.coerceAtMost(last)) }
                            }
                        3 -> log += "read" to outcome { read(ctx, node) }
                    }
                }
            }
            assertEquals(logs[0], logs[1], "seed $seed")
        }
    }

    @Test
    fun chart_descendants() {
        repeat(200) { seed ->
            val random = Random(seed)
            val ids = List(random.nextInt(1, 15)) { "s$it" }
            val def =
                ChartDef.fromJson(
                    JsonObject(
                        mapOf(
                            "initial" to JsonPrimitive("s0"),
                            "states" to
                                JsonObject(
                                    ids.withIndex().associate { (i, id) ->
                                        id to JsonObject(if (i == 0) emptyMap() else mapOf("parent" to JsonPrimitive(ids[random.nextInt(i)])))
                                    },
                                ),
                        ),
                    ),
                )
            val config = ids.filter { random.nextBoolean() }.toSet()
            for (anc in ids) {
                assertEquals(config.filter { def.isProperDescendant(it, anc) }.toSet(), def.properDescendants(config, anc).toSet())
                assertEquals(def.ancestorsInclusive(anc).size - 1, def.depth(anc))
            }
        }
    }

    private fun op(
        name: String,
        args: List<JsonElement>,
    ) = JsonObject(mapOf("op" to JsonPrimitive(name), "args" to JsonArray(args)))

    private fun randomExpr(
        random: Random,
        depth: Int,
    ): JsonElement {
        fun arg() = randomExpr(random, depth - 1)
        return when (if (depth == 0) random.nextInt(5) else random.nextInt(4, 13)) {
            0 -> JsonPrimitive(random.pick(listOf("", " a ", "b")))
            1 -> JsonPrimitive(random.pick(listOf(0L, 5L, Long.MAX_VALUE, Long.MIN_VALUE)))
            2 -> JsonPrimitive(random.nextBoolean())
            3 -> op("lit", listOf(JsonPrimitive(random.nextInt(3))))
            4 -> op("ref", listOf(JsonPrimitive(random.pick(listOf("int", "bool", "text")))))
            5, 6 -> op("if", listOf(if (random.nextInt(4) > 0) JsonPrimitive(random.nextBoolean()) else arg(), arg(), arg()))
            7 -> op("eq", listOf(arg(), arg()))
            8 -> op("concat", List(random.nextInt(4)) { arg() })
            9 -> op("trim", listOf(arg()))
            10 -> op("call", listOf(JsonPrimitive("not"), arg()))
            11 -> op("call", listOf<JsonElement>(JsonPrimitive("add")) + List(random.nextInt(2, 4)) { arg() })
            else -> op("call", listOf(JsonPrimitive("len"), arg()))
        }
    }

    private val signals = mapOf("int" to 2L, "bool" to true, "text" to "é😀")

    private fun recursiveEval(value: JsonElement): Any? {
        if (value is JsonPrimitive) return if (value.isString) value.content else value.content.toBooleanStrictOrNull() ?: value.content.toLong()
        val args = (value as JsonObject).getValue("args").jsonArray

        fun text(arg: JsonElement) = recursiveEval(arg).toString()

        fun flag(
            arg: JsonElement,
            message: String,
        ): Boolean =
            when (val held = recursiveEval(arg)) {
                is Boolean -> held
                else -> error(message)
            }
        return when ((value.getValue("op") as JsonPrimitive).content) {
            "lit" -> recursiveEval(args[0])
            "ref" -> signals[(args[0] as JsonPrimitive).content]
            "if" -> recursiveEval(if (flag(args[0], "if condition must be a boolean")) args[1] else args[2])
            "eq" -> recursiveEval(args[0]) == recursiveEval(args[1])
            "concat" -> args.joinToString("") { text(it) }
            "trim" -> text(args[0]).trim()
            else ->
                when ((args[0] as JsonPrimitive).content) {
                    "not" -> !flag(args[1], "not expects a boolean")
                    "len" -> (recursiveEval(args[1]) as? String ?: error("len expects a string")).let { it.codePointCount(0, it.length).toLong() }
                    else ->
                        args.drop(1).fold(0L) { sum, arg ->
                            val n = recursiveEval(arg) as? Long ?: error("add expects integers")
                            runCatching { Math.addExact(sum, n) }.getOrElse { error("add overflow") }
                        }
                }
        }
    }

    @Test
    fun view_expressions() {
        val random = Random(1)
        var failures = 0
        repeat(5_000) {
            val expr = op("concat", listOf(randomExpr(random, random.nextInt(5))))
            val doc =
                JsonObject(
                    mapOf(
                        "id" to JsonPrimitive("v"),
                        "root" to JsonPrimitive("n"),
                        "signals" to
                            JsonObject(
                                mapOf(
                                    "int" to JsonObject(mapOf("initial" to JsonPrimitive(2))),
                                    "bool" to JsonObject(mapOf("initial" to JsonPrimitive(true))),
                                    "text" to JsonObject(mapOf("initial" to JsonPrimitive("é😀"))),
                                ),
                            ),
                        "nodes" to JsonObject(mapOf("n" to JsonObject(mapOf("role" to JsonPrimitive("text"), "text" to expr)))),
                    ),
                )
            val expected =
                runCatching { recursiveEval(expr) }.getOrElse {
                    failures += 1
                    "IllegalStateException: n.text: ${it.message}"
                }
            assertEquals(expected, outcome { View.install(Context(), doc).expressionsJson().getValue("n.text") }, expr.toString())
        }
        assertTrue(failures in 500..4_500, "$failures failures")
    }
}
