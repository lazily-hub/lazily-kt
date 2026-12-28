package io.github.lazily

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith

/**
 * An integer this binding cannot hold is refused, never replaced by another one.
 * `JsonPrimitive.long` of kotlinx.serialization wraps instead: it reads 2^64 as
 * 0 and 2^64 + 1 as 1.
 */
class WireIntegerRangeTest {
    private val outOfRange =
        listOf(
            "9223372036854775808", // 2^63
            "18446744073709551615", // 2^64 - 1
            "18446744073709551616", // 2^64
            "18446744073709551617", // 2^64 + 1
            "27670116110564327424", // 2^64 + 2^63
            "36893488147419103232", // 2^65
            "340282366920938463463374607431768211456", // 2^128
            "-9223372036854775809", // -2^63 - 1
            "-18446744073709551615", // -2^64 + 1
            "-18446744073709551616", // -2^64
            "-18446744073709551617", // -2^64 - 1
            "-340282366920938463463374607431768211456", // -2^128
        )

    /** Spellings that kotlinx reads through a double or through the wrapped digits. */
    private val inexact = listOf("18446744073709551616e0", "9007199254740993e0", "9223372036854775807e0", "1.5", "1e19")

    /** Every message type, with 1 in each integer field that is not generated code. */
    private val stamp = """{"wall_time":1,"logical":1,"peer":1}"""
    private val ipc =
        listOf(
            """{"Snapshot":{"epoch":1,"nodes":[{"node":1,"type_tag":"t","state":{"SharedBlob":""" +
                """{"offset":1,"len":1,"generation":1,"epoch":1,"checksum":7}}}],""" +
                """"edges":[{"dependent":1,"dependency":1}],"roots":[1,1]}}""",
            """{"Delta":{"base_epoch":1,"epoch":1,"ops":[{"Invalidate":{"node":1}}]}}""",
            """{"CrdtSync":{"frontier":[[1,$stamp]],"ops":[{"node":1,"key":null,"stamp":$stamp,"state":{"Inline":[7]}}]}}""",
            """{"ResyncRequest":{"from_epoch":1}}""",
            """{"OutboxAck":{"through_epoch":1}}""",
        )
    private val commands =
        listOf(
            """{"CommandSubmit":{"command_id":"c","causation_id":"c","source":"s","target":"t","namespace":"n","name":"n",""" +
                """"authority_generation":1,"idempotency_key":"k","deadline_ms":1,""" +
                """"policy":{"dedupe":"none","supersede":false,"cancel_on_preempt":false},""" +
                """"payload_type":"p","payload_hash":"h","payload":{"Inline":[7]},"required_features":[]}}""",
            """{"CommandCancel":{"command_id":"c","causation_id":"c","source":"s","authority_generation":1,"reason":null}}""",
            """{"CommandEvents":{"events":[{"event_id":"e","command_id":"c","kind":"started","generation":1,"detail":null}]}}""",
            """{"CommandProjection":{"generation":1,"commands":[{"command_id":"c","status":"running","terminal":false,""" +
                """"generation":1,"reason":null,"terminal_receipt_id":null,"last_event_id":null}]}}""",
        )
    private val client =
        listOf(
            """{"type":"join","peer":1}""",
            """{"type":"offer","to":1,"sdp":"s"}""",
            """{"type":"answer","to":1,"sdp":"s"}""",
            """{"type":"ice","to":1,"candidate":"c"}""",
            """{"type":"relay","to":1,"payload":"p"}""",
        )
    private val server =
        listOf(
            """{"type":"welcome","peer":1,"peers":[]}""",
            """{"type":"welcome","peer":5,"peers":[1,3]}""",
            """{"type":"peer-joined","peer":1}""",
            """{"type":"peer-left","peer":1}""",
            """{"type":"offer","from":1,"sdp":"s"}""",
            """{"type":"answer","from":1,"sdp":"s"}""",
            """{"type":"ice","from":1,"candidate":"c"}""",
            """{"type":"relay","from":1,"payload":"p"}""",
        )
    private val capability =
        """{"protocol_id":"lazily-ipc","protocol_major_version":1,"codec":"json","max_frame_size":1,""" +
            """"fragmentation_supported":false,"ordered_reliable":true,"peer_id":1,"session_id":"s","features":[]}"""

    /** [text] once per integer field, with [literal] in that field and 1 in the others. */
    private fun variants(
        text: String,
        literal: String,
    ): List<String> {
        val fields = Regex("(?<=[:\\[,])1(?=[,\\]}])").findAll(text).toList()
        check(fields.isNotEmpty()) { "no integer field in $text" }
        return fields.map { text.replaceRange(it.range, literal) }
    }

    /** Read each integer field of [wires] at both ends of the range, then past them. */
    private fun check(
        wires: List<String>,
        negative: Boolean = true,
        roundTrip: (String) -> String,
    ) {
        val accepted = mutableListOf<String>()
        for (wire in wires) {
            assertEquals(wire, roundTrip(wire))
            for (literal in listOfNotNull("0", "9223372036854775807", "-9223372036854775808".takeIf { negative })) {
                for (variant in variants(wire, literal)) assertEquals(variant, roundTrip(variant))
            }
            for (literal in outOfRange + inexact) {
                for (variant in variants(wire, literal)) {
                    runCatching { roundTrip(variant) }.onSuccess { accepted += "$variant\n    read as $it" }
                }
            }
        }
        assertEquals("", accepted.joinToString("\n"), "accepted ${accepted.size} frames")
    }

    @Test
    fun `a snapshot epoch of 2^64 is refused`() {
        for (epoch in listOf("18446744073709551616", "\"18446744073709551616\"")) {
            assertFailsWith<IllegalArgumentException>(epoch) {
                IpcMessage.decodeJson("""{"Snapshot":{"epoch":$epoch,"nodes":[],"edges":[],"roots":[]}}""")
            }
        }
    }

    @Test
    fun `every ipc integer is exact or refused`() {
        // The generated Delta decoder also refuses every negative number.
        val (delta, rest) = ipc.partition { "\"Delta\"" in it }
        check(rest) { IpcMessage.decodeJson(it).encodeJson().decodeToString() }
        check(delta, negative = false) { IpcMessage.decodeJson(it).encodeJson().decodeToString() }
    }

    @Test
    fun `every command integer is exact or refused`() = check(commands) { CommandMessage.decodeJson(it).encodeJson().decodeToString() }

    @Test
    fun `every client signaling peer id is exact or refused`() =
        check(client) { ClientMessage.fromJson(Json.parseToJsonElement(it)).toJson().toString() }

    @Test
    fun `every server signaling peer id is exact or refused`() {
        check(server) { ServerMessage.fromJson(Json.parseToJsonElement(it)).toJson().toString() }
    }

    @Test
    fun `every handshake integer is exact or refused`() =
        check(listOf(capability), negative = false) { CapabilityHandshake.decodeJson(it).encodeJson() }

    @Test
    fun `a view integer is exact or refused`() {
        val view = """{"id":"v","root":"r","signals":{"n":{"initial":1}},"nodes":{"r":{"role":"region"}}}"""

        fun initial(literal: String): Any? =
            View.install(Context(), Json.parseToJsonElement(variants(view, literal).single())).signalsJson()["n"]
        for (value in listOf(0L, Long.MAX_VALUE, Long.MIN_VALUE)) assertEquals(value, initial("$value"))
        for (literal in outOfRange + inexact) assertFails(literal) { initial(literal) }
    }
}
