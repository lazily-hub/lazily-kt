package io.github.lazily

import kotlinx.serialization.json.JsonPrimitive

private val integerDigits = Regex("-?[0-9]+")

/**
 * The integer this scalar spells, or `null` when a `Long` does not hold it exactly.
 *
 * Use this for every integer a peer or a document controls. The `long` and
 * `longOrNull` of kotlinx.serialization wrap on overflow: they read 2^64 as 0
 * and 2^64 + 1 as 1. They also read an exponent through a `Double`, which
 * rounds, so only plain digits are an integer here.
 */
internal fun JsonPrimitive.exactLongOrNull(): Long? = content.takeIf { integerDigits.matches(it) }?.toLongOrNull()

/** [exactLongOrNull], refusing with the exception type that `JsonPrimitive.long` throws. */
internal fun JsonPrimitive.exactLong(): Long =
    exactLongOrNull() ?: throw NumberFormatException("expected an integer from -2^63 to 2^63 - 1, got $this")
