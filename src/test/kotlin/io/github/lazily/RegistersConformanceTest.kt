package io.github.lazily

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Replays `lazily-spec/conformance/collections/registers_convergence.json`: LWW
 * resolves on `(wall_time, logical, peer)`, MV keeps concurrent values and only
 * those, the PN counter merges tallies by maximum, and a merge reports whether
 * the observed value changed.
 */
class RegistersConformanceTest {
    private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content

    private fun JsonObject.long(key: String) = getValue(key).jsonPrimitive.long

    private fun JsonObject.stamp() = WireStamp(long("wall"), long("logical"), long("peer"))

    private fun emptyLike(register: CrdtRegister<*>): CrdtRegister<*> =
        when (register) {
            is LwwRegister -> LwwRegister(CrdtCodec.string)
            is MvRegister -> MvRegister(CrdtCodec.string)
            is PnCounter -> PnCounter()
        }

    @Suppress("UNCHECKED_CAST")
    private fun merge(
        into: CrdtRegister<*>,
        from: CrdtRegister<*>,
    ): Boolean =
        when (into) {
            is LwwRegister -> (into as LwwRegister<String>).merge(from as LwwRegister<String>)
            is MvRegister -> (into as MvRegister<String>).merge(from as MvRegister<String>)
            is PnCounter -> into.merge(from as PnCounter)
        }

    @Suppress("UNCHECKED_CAST")
    private fun write(
        register: CrdtRegister<*>,
        step: JsonObject,
        time: Long,
    ) {
        val op = step.string("op")
        when {
            register is LwwRegister && op == "set" -> (register as LwwRegister<String>).merge(step.string("value"), step.stamp())
            // The corpus gives MV writes no stamp: what counts is what the writer had seen.
            register is MvRegister && op == "set" ->
                (register as MvRegister<String>).set(step.string("value"), WireStamp(time, 0, step.long("peer")))
            register is PnCounter && op == "incr" -> register.increment(step.long("peer"), step.long("amount"))
            register is PnCounter && op == "decr" -> register.decrement(step.long("peer"), step.long("amount"))
            else -> error("op `$op` is not defined for ${register::class.simpleName}")
        }
    }

    @Test
    fun `conformance registers convergence`() {
        val path = "collections/registers_convergence.json"
        val fixture = Json.parseToJsonElement(ConformanceFixtures.read(path)).jsonObject
        assertEquals("Registers", fixture.string("model"))
        val visited = LinkedHashSet<String>()
        for ((index, scenario) in ConformanceScenarios.indexed(path, fixture)) {
            val seed = scenario.getValue("seed").jsonObject
            val first =
                when (val kind = scenario.string("register")) {
                    "lww" -> LwwRegister(CrdtCodec.string).also { it.merge(seed.string("value"), seed.stamp()) }
                    "mv" -> MvRegister(CrdtCodec.string)
                    "pncounter" -> PnCounter()
                    else -> error("unknown register kind `$kind`")
                }
            val replicas = linkedMapOf<String, CrdtRegister<*>>("a" to first)
            var changed: Boolean? = null
            scenario.getValue("steps").jsonArray.forEachIndexed { time, element ->
                val step = element.jsonObject
                when {
                    "fork" in step -> replicas[step.string("fork")] = emptyLike(first).also { merge(it, first) }
                    "merge" in step -> {
                        val merge = step.getValue("merge").jsonObject
                        changed = merge(replicas.getValue(merge.string("into")), replicas.getValue(merge.string("from")))
                    }
                    else -> write(replicas.getValue(step.string("on")), step, time.toLong())
                }
            }

            val site = "$path|scenarios[$index].expect"
            visited += site
            val keys = AssertionKeys(site, scenario.getValue("expect").jsonObject, path)

            fun observed(
                key: String,
                observe: (CrdtRegister<*>) -> JsonElement,
            ) = keys.obj(key)?.let { want ->
                keys.assertKeyValue(key) { JsonObject(want.keys.associateWith { observe(replicas.getValue(it)) }) }
            }
            observed("value_on") { register ->
                when (val value = register.value()) {
                    is Long -> JsonPrimitive(value)
                    else -> JsonPrimitive(value as String)
                }
            }
            // A set: the corpus pins no order, and lists its own values sorted.
            observed("values_on") { register -> JsonArray((register as MvRegister<*>).values().map { it as String }.sorted().map(::JsonPrimitive)) }
            observed("stamp_on") { register ->
                val stamp = register.lastStamp()!!
                buildJsonObject {
                    put("wall", stamp.wallTime)
                    put("logical", stamp.logical)
                    put("peer", stamp.peer)
                }
            }
            keys.assertBoolean("changed") { changed ?: error("no merge ran") }
            keys.requireAllSatisfied()
        }
        assertEquals(ConformanceFixtures.blockSitesOf(path, fixture).keys, visited)
        assertEquals(9, visited.size)
    }
}
