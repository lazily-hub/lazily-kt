package io.github.lazily

import kotlinx.serialization.SerializationException
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Frames a peer controls,
 * nested or chained [DEEP] levels: no walk may use a call per level, and none
 * may cost a pass over the input per level. [DeepCodecReferenceTest] checks the same walks
 * against recursive ones.
 */
class DeepCodecTest {
    // -- MessagePack --------------------------------------------------------------

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    private val nestedArrays = ByteArray(DEEP + 1) { if (it < DEEP) 0x91.toByte() else 5 }
    private val nestedMaps = ByteArray(3 * DEEP + 1) { if (it == 3 * DEEP) 5 else intArrayOf(0x81, 0xa1, 0x61)[it % 3].toByte() }

    /** `{"ResyncRequest": {"x": value, "from_epoch": 9}}`; decoders skip `x`. */
    private fun withUnknownField(value: ByteArray): ByteArray =
        bytes(0x81, 0xad) + "ResyncRequest".encodeToByteArray() + bytes(0x82, 0xa1, 'x'.code) + value +
            bytes(0xaa) + "from_epoch".encodeToByteArray() + bytes(9)

    @Test
    fun nested_msgpack_round_trips_as_a_value_tree() {
        for (frame in listOf(nestedArrays, nestedMaps)) assertContentEquals(frame, MsgpackCodec.pack(MsgpackCodec.unpack(frame)))
    }

    @Test
    fun nested_msgpack_is_not_a_frame() {
        assertFailsWith<IpcDecodeException> { IpcMessage.decodeMsgpack(nestedArrays) }
        assertFailsWith<IpcDecodeException> { IpcMessage.decodeMsgpack(nestedMaps) }
        for (frame in listOf(nestedArrays.copyOf(DEEP), nestedMaps.copyOf(3 * DEEP), bytes(0x81) + nestedArrays + bytes(5))) {
            assertFailsWith<MsgpackCodecException> { IpcMessage.decodeMsgpack(frame) }
        }
    }

    @Test
    fun an_unknown_msgpack_field_may_nest() {
        val expected = IpcMessage.ofResyncRequest(ResyncRequest(9))
        for (value in listOf(bytes(1), nestedArrays, nestedMaps)) {
            assertEquals(expected, IpcMessage.decodeMsgpack(withUnknownField(value)))
        }
    }

    /** `{"Delta": {"base_epoch": 1, "epoch": 2, "ops": value}}`. */
    private fun withKnownField(value: ByteArray): ByteArray =
        bytes(0x81, 0xa5) + "Delta".encodeToByteArray() + bytes(0x83, 0xaa) + "base_epoch".encodeToByteArray() + bytes(1, 0xa5) +
            "epoch".encodeToByteArray() + bytes(2, 0xa3) + "ops".encodeToByteArray() + value

    @Test
    fun a_msgpack_length_past_the_frame_reserves_nothing() {
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val lengths =
            listOf(0xdf, 0xdd, 0xdb, 0xc6).flatMap { tag -> listOf(0x7f, 0xff).map { bytes(tag, it, 0xff, 0xff, 0xff) } } +
                ByteArray(3 * DEEP) { if (it % 3 == 0) 0xdc.toByte() else -1 }
        for (length in lengths) {
            for (frame in listOf(length, withUnknownField(length), withKnownField(length))) {
                val before = threads.currentThreadAllocatedBytes
                assertFailsWith<MsgpackCodecException> { IpcMessage.decodeMsgpack(frame) }
                val allocated = threads.currentThreadAllocatedBytes - before
                assertTrue(allocated < 1_000_000 + 200L * frame.size, "$allocated bytes for a frame of ${frame.size}")
            }
        }
    }

    @Test
    fun wide_node_ids_survive_msgpack() {
        val nodes = listOf(200L, 201L, 40_000L, 40_001L, 70_000L, 70_001L, 1_099_511_627_776L, 202L)
        val delta = IpcMessage.ofDelta(Delta(300, 301, nodes.map { DeltaOp.Invalidate(it) }))
        assertEquals(delta, IpcMessage.decodeMsgpack(delta.encodeMsgpack()))
    }

    // -- JSON -----------------------------------------------------------------------

    private val arrays = "[".repeat(DEEP) + "]".repeat(DEEP)
    private val objects = "{\"a\":".repeat(DEEP) + "1" + "}".repeat(DEEP)

    @Test
    fun nested_json_is_not_a_frame() {
        for (text in listOf(arrays, objects, "{\"Delta\":$objects}", "{\"Delta\":{\"base_epoch\":$arrays,\"epoch\":1,\"ops\":[]}}")) {
            assertFailsWith<IpcDecodeException>(text.take(20)) { IpcMessage.decodeJson(text) }
        }
        for (text in listOf("[".repeat(DEEP), "{\"a\":".repeat(DEEP), "$arrays]", "[$arrays,]", "[$arrays 1]")) {
            assertFailsWith<SerializationException>(text.take(20)) { IpcMessage.decodeJson(text) }
        }
        assertFailsWith<IllegalStateException> { CommandMessage.decodeJson(arrays) }
        assertFailsWith<IllegalStateException> { CapabilityHandshake.decodeJson(arrays) }
        assertNull(StateProjectionBridgeSupport.projectionSummary(arrays))
    }

    @Test
    fun an_unknown_json_field_may_nest() {
        val expected = IpcMessage.ofResyncRequest(ResyncRequest(9))
        for (value in listOf("1", arrays, objects)) {
            assertEquals(expected, IpcMessage.decodeJson("{\"ResyncRequest\":{\"x\":$value,\"from_epoch\":9}}"))
        }
    }

    @Test
    fun nested_json_is_not_a_receipt() {
        val receipt =
            """{"receipt_id":"r","causation_id":"c","observer":"o","generation":7,"outcome":"applied","reason":null,"payload_hash":null}"""

        fun frame(receipt: String) = "{\"CausalReceipts\":{\"receipts\":[$receipt]}}"
        for (depth in listOf(20_000, 200_000)) {
            val arrays = "[".repeat(depth) + "]".repeat(depth)
            val objects = "{\"a\":".repeat(depth) + "1" + "}".repeat(depth)
            for (nested in listOf(arrays, objects)) {
                val refused =
                    listOf(nested, "{\"CausalReceipts\":$nested}", "{\"CausalReceipts\":{\"receipts\":$nested}}", frame(nested)) +
                        listOf("\"r\"", "7", "\"applied\"", "null").map { frame(receipt.replaceFirst(":$it", ":$nested")) } +
                        frame(receipt.replaceFirst("{", "{\"x\":$nested,"))
                for (text in refused) {
                    val message = assertFailsWith<IllegalArgumentException>(text.take(60)) { ReceiptMessage.decodeJson(text) }.message!!
                    assertTrue(message.length < 1_000, message.take(60))
                    assertFailsWith<IllegalArgumentException> { ReceiptMessage.decodeJson(text.encodeToByteArray()) }
                }
            }
            for (text in listOf("[".repeat(depth), "{\"a\":".repeat(depth), "$arrays]")) {
                assertFailsWith<SerializationException>(text.take(20)) { ReceiptMessage.decodeJson(text) }
            }
        }
    }

    /** The refusal of a value of ordinary depth quotes it in full. */
    @Test
    fun a_refused_receipt_value_is_quoted() {
        val error = assertFailsWith<IllegalArgumentException> { ReceiptMessage.decodeJson("""{"CausalReceipts":{"receipts":{"a":[1,"b"]}}}""") }
        assertEquals("""CausalReceipts.receipts: expected an array, got {"a":[1,"b"]}""", error.message)
    }

    @Test
    fun a_nested_payload_is_relayed_unchanged() {
        for (payload in listOf(arrays, objects)) {
            val sent = "{\"type\":\"relay\",\"to\":1,\"payload\":$payload}"
            assertEquals(sent, ClientMessage.fromJsonString(sent).toJsonString())
            val forwarded = "{\"type\":\"relay\",\"from\":1,\"payload\":$payload}"
            assertEquals(forwarded, ServerMessage.fromJsonString(forwarded).toJsonString())
        }
    }

    private companion object {
        const val DEEP = 50_000
    }
}
