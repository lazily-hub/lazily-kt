package io.github.lazily

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.io.ByteArrayOutputStream

/**
 * lazily IPC wire codec — `msgpack`, the CROSS-LANGUAGE BINARY DEFAULT
 * (`#lzmsgpackseven`).
 *
 * protocol.md § Frame codecs makes `msgpack` MUST-level for every binding, and
 * spells out that shipping *a* MessagePack codec is not implementing it: the
 * codec token names ONE wire — the externally tagged frame (`{"Snapshot": …}`)
 * over named-field maps whose keys are the `json` field names, with the same
 * omit-when-absent rule for optional fields. A private framing that happens to
 * use MessagePack (an internally tagged `{"type": 0, "value": …}` envelope, or a
 * positional array per struct) decodes nothing a conforming peer sends and
 * produces nothing a conforming peer can read, whatever it calls itself.
 *
 * It is built ON the `json` codec's value tree rather than beside it, and that
 * is the point: the two codecs differ only in how a value tree is serialized,
 * never in the SHAPE of that tree. Deriving the msgpack frame from
 * [IpcMessage.toJson] makes the external tags, the field names, and both
 * `NodeKey` rules (`NodeSnapshot`/`NodeAdd` omit an absent key,
 * [CrdtOp] always writes it — `null` when unset) identical by construction. A
 * second hand-written transcription of the same shape is exactly the drift that
 * produces a binding whose two codecs disagree about the wire.
 *
 * Byte payloads are ARRAYS OF INTEGERS, not MessagePack `bin`. That is what the
 * reference encoder produces (`rmp_serde` serializes `Vec<u8>` through serde's
 * default seq impl) and what its decoder accepts, so emitting or accepting `bin`
 * would put lazily-kt outside the wire it claims to speak — [Unpacker] rejects
 * `bin` outright rather than quietly widening the dialect.
 *
 * NOT byte-canonical (§ Frame codecs): a MessagePack map's key order is
 * encoder-defined, so conformance is `decode(encode(m)) == m` plus a decode of a
 * peer's frame, never a golden byte string. This encoder happens to be
 * deterministic (it walks a [JsonObject], which preserves insertion order) —
 * allowed, but not a property any peer may rely on.
 *
 * No dependency is added for this. The subset of MessagePack an `IpcMessage`
 * needs is nil / bool / int / str / array / map; a library would bring its own
 * struct-mapping opinions, and every one of those opinions is a chance to fight
 * the external-tag, named-field, and omit-when-absent rules the token actually
 * names.
 */
object MsgpackCodec {
    /** Serialize a `json`-codec value tree as a MessagePack frame. */
    fun pack(value: JsonElement): ByteArray {
        val out = ByteArrayOutputStream()
        Packer(out).writeValue(value)
        return out.toByteArray()
    }

    /**
     * Schema-less view of a frame's bytes, as the same value tree the `json`
     * codec uses.
     *
     * The named-field rule is a property of the ENCODING, so it is invisible to
     * any assertion over a decoded [IpcMessage]: a positional encoder
     * round-trips every value correctly and is still non-conforming.
     * Conformance runners introspect through this.
     */
    fun unpack(bytes: ByteArray): JsonElement {
        val unpacker = Unpacker(bytes)
        val value = unpacker.readValue()
        if (!unpacker.eof()) fail("trailing bytes after frame")
        return value
    }

    internal fun fail(what: String): Nothing = throw MsgpackCodecException(what)
}

/** Every failure of the `msgpack` frame codec, encode or decode. */
class MsgpackCodecException(
    what: String,
) : RuntimeException("msgpack codec: $what")

/** Encode this frame as `msgpack` — the negotiated cross-language binary default. */
fun IpcMessage.encodeMsgpack(): ByteArray = MsgpackCodec.pack(toJson())

/** Decode a `msgpack` frame into an [IpcMessage]. */
fun IpcMessage.Companion.decodeMsgpack(bytes: ByteArray): IpcMessage = IpcMessage.fromJson(MsgpackCodec.unpack(bytes))

// -- generic value tree -> MessagePack ----------------------------------------

private class Packer(
    private val out: ByteArrayOutputStream,
) {
    fun writeValue(root: JsonElement) {
        // The containers being written, innermost last. A map entry is its name
        // followed by its value; an array element has no name.
        val open = ArrayList<Iterator<Pair<String?, JsonElement>>>()

        fun begin(value: JsonElement) {
            when (value) {
                is JsonNull -> byte(0xc0)
                is JsonPrimitive -> primitive(value)
                is JsonArray -> {
                    arrayHeader(value.size)
                    open.add(value.asSequence().map { null to it }.iterator())
                }
                is JsonObject -> {
                    mapHeader(value.size)
                    open.add(value.asSequence().map { it.key to it.value }.iterator())
                }
            }
        }
        begin(root)
        while (open.isNotEmpty()) {
            val top = open.last()
            if (!top.hasNext()) {
                open.removeAt(open.lastIndex)
                continue
            }
            val (name, value) = top.next()
            if (name != null) str(name)
            begin(value)
        }
    }

    private fun primitive(value: JsonPrimitive) {
        if (value.isString) return str(value.content)
        value.booleanOrNull?.let { return bool(it) }
        // No `IpcMessage` field is floating point (§ IpcMessage: every field is
        // an integer, string, or byte sequence). Refusing here keeps a future
        // double-valued field from silently acquiring a wire form nothing
        // agreed on, rather than encoding one this packer cannot read back.
        value.content.toLongOrNull()?.let { return int(it) }
        val number =
            value.content.toULongOrNull()
                ?: MsgpackCodec.fail("frames carry only integers of at most 64 bits, and no floating-point fields: ${value.content}")
        byte(0xcf)
        raw(number.toLong(), 8)
    }

    private fun bool(value: Boolean) = byte(if (value) 0xc3 else 0xc2)

    private fun int(value: Long) {
        when {
            value >= 0L && value <= 0x7fL -> byte(value.toInt())
            value >= -32L && value < 0L -> byte(value.toInt() and 0xff)
            value >= 0L && value <= 0xffL -> {
                byte(0xcc)
                raw(value, 1)
            }
            value >= 0L && value <= 0xffffL -> {
                byte(0xcd)
                raw(value, 2)
            }
            value >= 0L && value <= 0xffffffffL -> {
                byte(0xce)
                raw(value, 4)
            }
            value >= 0L -> {
                byte(0xcf)
                raw(value, 8)
            }
            value >= Byte.MIN_VALUE.toLong() -> {
                byte(0xd0)
                raw(value, 1)
            }
            value >= Short.MIN_VALUE.toLong() -> {
                byte(0xd1)
                raw(value, 2)
            }
            value >= Int.MIN_VALUE.toLong() -> {
                byte(0xd2)
                raw(value, 4)
            }
            else -> {
                byte(0xd3)
                raw(value, 8)
            }
        }
    }

    private fun str(value: String) {
        val bytes = value.encodeToByteArray()
        when {
            bytes.size < 32 -> byte(0xa0 or bytes.size)
            bytes.size <= 0xff -> {
                byte(0xd9)
                raw(bytes.size.toLong(), 1)
            }
            bytes.size <= 0xffff -> {
                byte(0xda)
                raw(bytes.size.toLong(), 2)
            }
            else -> {
                byte(0xdb)
                raw(bytes.size.toLong(), 4)
            }
        }
        out.write(bytes)
    }

    private fun arrayHeader(count: Int) {
        when {
            count < 16 -> byte(0x90 or count)
            count <= 0xffff -> {
                byte(0xdc)
                raw(count.toLong(), 2)
            }
            else -> {
                byte(0xdd)
                raw(count.toLong(), 4)
            }
        }
    }

    private fun mapHeader(count: Int) {
        when {
            count < 16 -> byte(0x80 or count)
            count <= 0xffff -> {
                byte(0xde)
                raw(count.toLong(), 2)
            }
            else -> {
                byte(0xdf)
                raw(count.toLong(), 4)
            }
        }
    }

    private fun byte(value: Int) = out.write(value and 0xff)

    /** Big-endian [width]-byte tail of [value]. */
    private fun raw(
        value: Long,
        width: Int,
    ) {
        for (shift in (width - 1) downTo 0) {
            out.write(((value ushr (shift * 8)) and 0xffL).toInt())
        }
    }
}

// -- MessagePack -> generic value tree ----------------------------------------

private class Unpacker(
    private val buf: ByteArray,
) {
    private var pos = 0

    fun eof(): Boolean = pos >= buf.size

    /** One container being read: [remaining] items to go, each a key and a value in a map. */
    private class Frame(
        var remaining: Int,
        val items: ArrayList<JsonElement>?,
        val fields: LinkedHashMap<String, JsonElement>?,
    ) {
        /** The map key read before its value; `null` while a key comes next. */
        var key: String? = null

        fun toElement(): JsonElement = items?.let { JsonArray(it) } ?: JsonObject(fields!!)
    }

    // The containers being read, innermost last: how deep a frame nests is up to
    // the peer, so they live on the heap.
    private val open = ArrayList<Frame>()

    fun readValue(): JsonElement {
        while (true) {
            // `null`: the value is a container, now open.
            var value: JsonElement? = readScalarOrOpen()
            while (true) {
                val frame = open.lastOrNull() ?: return value!!
                if (value != null) {
                    add(frame, value)
                    value = null
                }
                if (frame.remaining > 0) break
                open.removeAt(open.lastIndex)
                value = frame.toElement()
            }
        }
    }

    private fun add(
        frame: Frame,
        value: JsonElement,
    ) {
        val key = frame.key
        when {
            frame.items != null -> frame.items.add(value)
            key != null -> {
                frame.fields!![key] = value
                frame.key = null
            }
            value is JsonPrimitive && value.isString -> {
                frame.key = value.content
                return
            }
            else -> MsgpackCodec.fail("named-field maps require string keys, got ${JsonTree.elideDeep(value)}")
        }
        frame.remaining -= 1
    }

    private fun readScalarOrOpen(): JsonElement? {
        val tag = u8()
        return when {
            tag <= 0x7f -> JsonPrimitive(tag.toLong())
            tag >= 0xe0 -> JsonPrimitive(tag.toByte().toLong())
            tag in 0x80..0x8f -> map(tag and 0x0f)
            tag in 0x90..0x9f -> array(tag and 0x0f)
            tag in 0xa0..0xbf -> JsonPrimitive(str(tag and 0x1f))
            tag == 0xc0 -> JsonNull
            tag == 0xc2 -> JsonPrimitive(false)
            tag == 0xc3 -> JsonPrimitive(true)
            // A byte payload arrives as an array of integers on this wire. The
            // reference decoder rejects `bin` in the same position, so accepting
            // it here would make lazily-kt read frames no conforming peer can
            // produce and no conforming peer can read — a private extension
            // wearing the `msgpack` token.
            tag in 0xc4..0xc6 ->
                MsgpackCodec.fail(
                    "byte payloads are arrays of integers on this wire, not msgpack `bin`",
                )
            tag == 0xcc -> JsonPrimitive(uint(1))
            tag == 0xcd -> JsonPrimitive(uint(2))
            tag == 0xce -> JsonPrimitive(uint(4))
            tag == 0xcf -> unsigned64()
            tag == 0xd0 -> JsonPrimitive(uint(1).toByte().toLong())
            tag == 0xd1 -> JsonPrimitive(uint(2).toShort().toLong())
            tag == 0xd2 -> JsonPrimitive(uint(4).toInt().toLong())
            tag == 0xd3 -> JsonPrimitive(uint(8))
            tag == 0xd9 -> JsonPrimitive(str(length(uint(1))))
            tag == 0xda -> JsonPrimitive(str(length(uint(2))))
            tag == 0xdb -> JsonPrimitive(str(length(uint(4))))
            tag == 0xdc -> array(length(uint(2)))
            tag == 0xdd -> array(length(uint(4)))
            tag == 0xde -> map(length(uint(2)))
            tag == 0xdf -> map(length(uint(4)))
            else -> MsgpackCodec.fail("unsupported MessagePack value in frame: 0x${tag.toString(16)}")
        }
    }

    // Nothing is reserved for a declared count: nested headers can each claim
    // the bytes that remain, and the lists grow with what is really read.
    private fun array(count: Int): JsonElement? {
        if (count > buf.size - pos) MsgpackCodec.fail("frame truncated inside an array of $count elements")
        open.add(Frame(count, ArrayList(), null))
        return null
    }

    private fun map(count: Int): JsonElement? {
        if (count > (buf.size - pos) / 2) MsgpackCodec.fail("frame truncated inside a map of $count entries")
        open.add(Frame(count, null, LinkedHashMap()))
        return null
    }

    /** A declared length. No frame this binding can hold is longer than an `Int`. */
    private fun length(declared: Long): Int {
        if (declared > Int.MAX_VALUE) MsgpackCodec.fail("frame declares an impossible length: $declared")
        return declared.toInt()
    }

    private fun u8(): Int {
        if (pos >= buf.size) MsgpackCodec.fail("frame truncated at byte $pos")
        return buf[pos++].toInt() and 0xff
    }

    private fun uint(width: Int): Long {
        var value = 0L
        repeat(width) { value = (value shl 8) or u8().toLong() }
        return value
    }

    /** The exact value, as `json` reads it. The field that takes it decides whether it is in range. */
    @OptIn(ExperimentalSerializationApi::class) // JsonPrimitive(ULong)
    private fun unsigned64(): JsonPrimitive = JsonPrimitive(uint(8).toULong())

    private fun str(len: Int): String {
        if (len > buf.size - pos) MsgpackCodec.fail("frame truncated inside a string of $len bytes")
        val text = buf.decodeToString(pos, pos + len)
        pos += len
        return text
    }
}
