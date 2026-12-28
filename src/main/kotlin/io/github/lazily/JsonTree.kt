package io.github.lazily

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * JSON text <-> [JsonElement] for text a peer or a document controls.
 *
 * kotlinx.serialization reads and writes nested arrays with one call per level,
 * so a frame of nothing but `[` ends in a [StackOverflowError], which no handler
 * of a decode error catches. Text and trees within [LIBRARY_NESTING] go to
 * kotlinx unchanged. Deeper ones are walked here with an explicit stack, and
 * kotlinx still reads and writes every key and scalar, so the result does not
 * depend on which side did the walk. Only malformed text can tell them apart:
 * kotlinx reads `[1]2]` as `[1,2]`, and the walk here refuses it.
 */
internal object JsonTree {
    /** Nesting left to kotlinx's own recursion. */
    private const val LIBRARY_NESTING = 200

    /** Nesting an error message still spells out. */
    private const val DIAGNOSTIC_NESTING = 64

    fun parse(
        json: Json,
        text: String,
    ): JsonElement = if (nestsDeeperThan(text, LIBRARY_NESTING)) DeepReader(json, text).read() else json.parseToJsonElement(text)

    fun encode(
        json: Json,
        element: JsonElement,
    ): String =
        if (nestsDeeperThan(element, LIBRARY_NESTING)) {
            encodeDeep(json, element)
        } else {
            json.encodeToString(JsonElement.serializer(), element)
        }

    /**
     * [element] with every container nested deeper than any wire shape reaches
     * replaced by a placeholder. Decoders quote the offending value in their
     * errors, and rendering a tree recurses.
     */
    fun elideDeep(element: JsonElement): JsonElement = elide(element, DIAGNOSTIC_NESTING)

    private fun elide(
        element: JsonElement,
        levels: Int,
    ): JsonElement =
        when {
            !nestsDeeperThan(element, levels) -> element
            levels == 0 -> JsonPrimitive("...")
            element is JsonArray -> JsonArray(element.map { elide(it, levels - 1) })
            element is JsonObject -> JsonObject(element.mapValues { elide(it.value, levels - 1) })
            else -> element
        }

    /** Whether containers nest more than [levels] deep. Recurses at most [levels] calls. */
    private fun nestsDeeperThan(
        element: JsonElement,
        levels: Int,
    ): Boolean =
        when (element) {
            is JsonPrimitive -> false
            is JsonArray -> levels == 0 || element.any { nestsDeeperThan(it, levels - 1) }
            is JsonObject -> levels == 0 || element.values.any { nestsDeeperThan(it, levels - 1) }
        }

    private fun nestsDeeperThan(
        text: String,
        levels: Int,
    ): Boolean {
        if (text.length <= levels) return false
        var depth = 0
        var inString = false
        var i = 0
        while (i < text.length) {
            when (text[i]) {
                '"' -> inString = !inString
                '\\' -> if (inString) i += 1
                '[', '{' -> if (!inString && ++depth > levels) return true
                ']', '}' -> if (!inString) depth -= 1
            }
            i += 1
        }
        return false
    }

    private fun encodeDeep(
        json: Json,
        root: JsonElement,
    ): String {
        val out = StringBuilder()
        val open = ArrayList<OpenContainer>()

        fun begin(element: JsonElement) {
            when (element) {
                is JsonPrimitive -> out.append(json.encodeToString(JsonElement.serializer(), element))
                is JsonArray -> {
                    out.append('[')
                    open.add(OpenContainer(element.iterator(), null))
                }
                is JsonObject -> {
                    out.append('{')
                    open.add(OpenContainer(null, element.entries.iterator()))
                }
            }
        }
        begin(root)
        while (open.isNotEmpty()) {
            val top = open.last()
            val more = top.elements?.hasNext() ?: top.entries!!.hasNext()
            if (!more) {
                out.append(if (top.elements != null) ']' else '}')
                open.removeAt(open.lastIndex)
                continue
            }
            if (!top.first) out.append(',')
            top.first = false
            if (top.elements != null) {
                begin(top.elements.next())
            } else {
                val (name, value) = top.entries!!.next()
                out.append(json.encodeToString(JsonElement.serializer(), JsonPrimitive(name))).append(':')
                begin(value)
            }
        }
        return out.toString()
    }

    /** Exactly one of [elements] and [entries] is set. */
    private class OpenContainer(
        val elements: Iterator<JsonElement>?,
        val entries: Iterator<Map.Entry<String, JsonElement>>?,
        var first: Boolean = true,
    )
}

/** Strict JSON reader that keeps the open containers on the heap. */
private class DeepReader(
    private val json: Json,
    private val text: String,
) {
    /** One container being read: a list, or a map and the key whose value comes next. */
    private class Frame(
        val items: ArrayList<JsonElement>?,
        val fields: LinkedHashMap<String, JsonElement>?,
    ) {
        var key = ""
        val close: Char get() = if (items != null) ']' else '}'

        fun add(value: JsonElement) {
            items?.add(value) ?: fields!!.put(key, value)
        }

        fun toElement(): JsonElement = items?.let { JsonArray(it) } ?: JsonObject(fields!!)
    }

    private var pos = 0

    fun read(): JsonElement {
        val open = ArrayList<Frame>()
        while (true) {
            var value: JsonElement
            when (peek()) {
                '[' -> {
                    pos += 1
                    val frame = Frame(ArrayList(), null)
                    if (peek() != ']') {
                        open.add(frame)
                        continue
                    }
                    pos += 1
                    value = frame.toElement()
                }
                '{' -> {
                    pos += 1
                    val frame = Frame(null, LinkedHashMap())
                    if (peek() != '}') {
                        frame.key = key()
                        open.add(frame)
                        continue
                    }
                    pos += 1
                    value = frame.toElement()
                }
                else -> value = scalar()
            }
            // Hand the finished value to the innermost open container, closing
            // every container that ends with it.
            while (true) {
                if (open.isEmpty()) {
                    if (peek() != null) fail("expected the end of the text")
                    return value
                }
                val frame = open.last()
                frame.add(value)
                val next = peek()
                if (next == ',') {
                    pos += 1
                    if (frame.fields != null) frame.key = key()
                    break
                }
                if (next != frame.close) fail("expected ',' or '${frame.close}'")
                pos += 1
                open.removeAt(open.lastIndex)
                value = frame.toElement()
            }
        }
    }

    /** The next character after white space, not consumed; `null` at the end. */
    private fun peek(): Char? {
        while (pos < text.length && text[pos] in " \t\n\r") pos += 1
        return text.getOrNull(pos)
    }

    private fun key(): String {
        if (peek() != '"') fail("expected a quoted key")
        val name = (scalar() as JsonPrimitive).content
        if (peek() != ':') fail("expected ':'")
        pos += 1
        return name
    }

    /** One string or bare literal, delimited here and read by kotlinx. */
    private fun scalar(): JsonElement {
        val start = pos
        if (peek() == '"') {
            pos += 1
            while (pos < text.length && text[pos] != '"') pos += if (text[pos] == '\\') 2 else 1
            if (pos >= text.length) fail("unterminated string")
            pos += 1
        } else {
            while (pos < text.length && text[pos] !in ",:{}[]\" \t\n\r") pos += 1
            if (pos == start) fail("expected a value")
        }
        return json.parseToJsonElement(text.substring(start, pos))
    }

    private fun fail(what: String): Nothing = throw SerializationException("Unexpected JSON at offset $pos: $what")
}
