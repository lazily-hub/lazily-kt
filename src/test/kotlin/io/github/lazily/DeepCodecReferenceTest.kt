package io.github.lazily

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonArray
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The walks [DeepCodecTest] takes deep, on small random input, against the plain
 * recursive or repeated-pass form each of them replaced: same results, order
 * and failures.
 */
class DeepCodecReferenceTest {
    private fun <T> Random.pick(items: List<T>): T = items[nextInt(items.size)]

    private fun randomJson(
        random: Random,
        depth: Int,
    ): String {
        val space = random.pick(listOf("", "", " ", "\n\t"))
        val body =
            when (random.nextInt(if (depth == 0) 3 else 6)) {
                0 -> random.pick(listOf("0", "-1.50e+3", "18446744073709551615", "true", "null", "bare", "9".repeat(30)))
                1, 2 -> random.pick(listOf("\"\"", "\"a\\\"[\"", "\"\\\\\"", "\"\\u00e9}\"", "\"null\""))
                3, 4 -> (0 until random.nextInt(4)).joinToString(",", "[", "]") { randomJson(random, depth - 1) }
                else ->
                    (0 until random.nextInt(4)).joinToString(",", "{", "}") {
                        "$space${random.pick(listOf("\"a\"", "\"\"", "\"b\\n\""))}$space:${randomJson(random, depth - 1)}"
                    }
            }
        return "$space$body$space"
    }

    /** Text nested past the library's share must read, and fail to read, like the same text alone. */
    @Test
    fun json_text() {
        val random = Random(1)
        val json = Json {}
        val levels = 201
        var failures = 0
        repeat(10_000) {
            var text = randomJson(random, random.nextInt(4))
            if (random.nextInt(3) == 0) {
                val at = random.nextInt(text.length + 1)
                text = text.take(at) + random.pick(listOf("", ",", ":", "[", "]", "{", "}", "\"", "\\", "x")) + text.drop(at + random.nextInt(2))
            }
            val expected = runCatching { json.parseToJsonElement(text) }.getOrNull()
            // `]` or `,` can close or extend the wrapping arrays, which the text alone cannot.
            val wrapped = runCatching { JsonTree.parse(json, "[".repeat(levels) + text + "]".repeat(levels)) }.getOrNull()
            if (expected == null) {
                failures += 1
                var inner = wrapped
                repeat(levels) { inner = (inner as? JsonArray)?.singleOrNull() }
                assertEquals(null, inner, text)
            } else if (wrapped == null) {
                // kotlinx reads on after a container it has closed: `[1]2]` is `[1,2]` to it.
                val structure = text.replace(Regex("\"(\\\\.|[^\"\\\\])*\""), "s")
                assertTrue(Regex("[\\]}]\\s*[^\\s,\\]}]").containsMatchIn(structure), "refused: $text")
            } else {
                var inner: JsonElement = wrapped
                repeat(levels) { inner = inner.jsonArray.single() }
                assertEquals(expected, inner, text)
                val encoded = JsonTree.encode(json, wrapped)
                assertEquals("[".repeat(levels) + JsonTree.encode(json, expected) + "]".repeat(levels), encoded, text)
            }
        }
        assertTrue(failures > 500, "$failures failures")
    }
}
