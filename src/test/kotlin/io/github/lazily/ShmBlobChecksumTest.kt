package io.github.lazily

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/**
 * The checksum of a descriptor is a u64 on the wire, and [ShmBlobRef.checksum]
 * holds its 64 bits in a `Long`. Half of all checksums have the top bit set.
 */
class ShmBlobChecksumTest {
    /** The checksum of the payload in `conformance/arena_blob.json`. */
    private val high = 13098019626228322701uL

    private fun blobJson(checksum: String) = """{"offset":40,"len":17,"generation":2,"epoch":5,"checksum":$checksum}"""

    private fun deltaJson(checksum: String) =
        """{"Delta":{"base_epoch":8,"epoch":9,"ops":[{"SlotValue":{"node":7,"payload":{"SharedBlob":${blobJson(checksum)}}}}]}}"""

    private fun snapshotJson(checksum: String) =
        """{"Snapshot":{"epoch":9,"nodes":[{"node":7,"type_tag":"t","state":{"SharedBlob":${blobJson(checksum)}}}],"edges":[],"roots":[7]}}"""

    private fun message(blob: ShmBlobRef) = IpcMessage.ofDelta(Delta(8, 9, listOf(DeltaOp.SlotValue(7, IpcValue.SharedBlob(blob)))))

    private fun blobOf(message: IpcMessage): ShmBlobRef =
        when (message) {
            is IpcMessage.DeltaMessage -> {
                val op = assertIs<DeltaOp.SlotValue>(message.delta.ops.single())
                assertIs<IpcValue.SharedBlob>(op.payload).blob
            }
            is IpcMessage.SnapshotMessage ->
                assertIs<NodeState.SharedBlob>(
                    message.snapshot.nodes
                        .single()
                        .state,
                ).blob
            else -> error("unexpected $message")
        }

    private fun bytes(hex: String) = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    /** [deltaJson] as MessagePack, spelled out by hand. [checksum] is the encoded integer in hex. */
    private fun deltaMsgpack(checksum: String): ByteArray {
        fun str(value: String) = byteArrayOf((0xa0 or value.length).toByte()) + value.encodeToByteArray()

        fun map(size: Int) = byteArrayOf((0x80 or size).toByte())
        return map(1) + str("Delta") + map(3) + str("base_epoch") + bytes("08") + str("epoch") + bytes("09") +
            str("ops") + bytes("91") + map(1) + str("SlotValue") + map(2) + str("node") + bytes("07") +
            str("payload") + map(1) + str("SharedBlob") + map(5) + str("offset") + bytes("28") + str("len") + bytes("11") +
            str("generation") + bytes("02") + str("epoch") + bytes("05") + str("checksum") + bytes(checksum)
    }

    @Test
    fun `json and msgpack carry every u64 checksum`() {
        val encodings =
            mapOf(
                0uL to "00",
                1uL to "01",
                Long.MAX_VALUE.toULong() to "cf7fffffffffffffff",
                (1uL shl 63) to "cf8000000000000000",
                high to "cfb5c583742a6f118d",
                ULong.MAX_VALUE to "cfffffffffffffffff",
            )
        for ((checksum, msgpack) in encodings) {
            val blob = ShmBlobRef(offset = 40, len = 17, generation = 2, epoch = 5, checksum = checksum.toLong())
            assertEquals(deltaJson("$checksum"), message(blob).encodeJson().decodeToString())
            assertContentEquals(deltaMsgpack(msgpack), message(blob).encodeMsgpack(), "msgpack of $checksum")
            assertEquals(blob, blobOf(IpcMessage.decodeJson(deltaJson("$checksum"))))
            assertEquals(blob, blobOf(IpcMessage.decodeMsgpack(deltaMsgpack(msgpack))))

            val snapshot = IpcMessage.decodeJson(snapshotJson("$checksum"))
            assertEquals(blob, blobOf(snapshot))
            assertEquals(snapshotJson("$checksum"), snapshot.encodeJson().decodeToString())
            assertEquals(snapshot, IpcMessage.decodeMsgpack(snapshot.encodeMsgpack()))
        }
    }

    @Test
    fun `a checksum outside u64 is refused`() {
        for (checksum in listOf("-1", "-9223372036854775808", "18446744073709551616", "1.5", "\"1\"", "null", "true", "+1", "[1]")) {
            assertFailsWith<IpcDecodeException.Malformed>(checksum) { IpcMessage.decodeJson(deltaJson(checksum)) }
        }
        for (checksum in listOf("ff", "d38000000000000000", "d3b5c583742a6f118d", "a131", "c0")) {
            assertFailsWith<IpcDecodeException.Malformed>(checksum) { IpcMessage.decodeMsgpack(deltaMsgpack(checksum)) }
        }
    }

    @Test
    fun `the other descriptor fields still refuse a value above the signed range`() {
        val fields = listOf("offset", "len", "generation", "epoch")
        for (field in fields) {
            val blob = (fields + "checksum").joinToString(",", "{", "}") { "\"$it\":${if (it == field) "9223372036854775808" else "1"}" }
            val wire = deltaJson("1").replace(blobJson("1"), blob)
            assertFailsWith<IllegalArgumentException>(field) { IpcMessage.decodeJson(wire) }
            val tree = Json.parseToJsonElement(wire)
            assertFailsWith<IllegalArgumentException>(field) { IpcMessage.decodeMsgpack(MsgpackCodec.pack(tree)) }
        }
    }

    @Test
    fun `msgpack refuses an integer outside both 64 bit ranges`() {
        for (number in listOf("18446744073709551616", "-9223372036854775809", "1.5")) {
            val tree = Json.parseToJsonElement(number)
            assertFailsWith<MsgpackCodecException>(number) { MsgpackCodec.pack(tree) }
        }
    }

    @Test
    fun `a stored blob with a high checksum resolves after each codec`() {
        val payload = "lazily shared-memory blob arena".encodeToByteArray()
        val backend = ShmBackend.withCapacity(256)
        val blob = backend.write(payload)
        assertEquals(high, blob.checksum.toULong())
        val sent = message(blob)
        assertContentEquals(payload, backend.readView(blobOf(IpcMessage.decodeJson(sent.encodeJson()))))
        assertContentEquals(payload, backend.readView(blobOf(IpcMessage.decodeMsgpack(sent.encodeMsgpack()))))
    }
}
