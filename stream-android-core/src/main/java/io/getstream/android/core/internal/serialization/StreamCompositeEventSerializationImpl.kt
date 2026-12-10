/*
 * Copyright (c) 2014-2026 Stream.io Inc. All rights reserved.
 *
 * Licensed under the Stream License;
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    https://github.com/GetStream/stream-core-android/blob/main/LICENSE
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.getstream.android.core.internal.serialization

import io.getstream.android.core.api.model.event.StreamClientWsEvent
import io.getstream.android.core.api.serialization.StreamEventSerialization
import io.getstream.android.core.api.utils.runCatchingCancellable

/**
 * Represents a composite event that can be either a [StreamClientWsEvent] or a product-specific
 * event.
 *
 * @param T The type of the product-specific event.
 */
internal class StreamCompositeSerializationEvent<T>
private constructor(val core: StreamClientWsEvent? = null, val product: T? = null) {
    companion object {
        /**
         * Creates a new [StreamCompositeSerializationEvent] with the given [event].
         *
         * @param event The event to wrap.
         * @return A new [StreamCompositeSerializationEvent] with the given [event].
         */
        fun <T> internal(event: StreamClientWsEvent) =
            StreamCompositeSerializationEvent<T>(core = event)

        /**
         * Creates a new [StreamCompositeSerializationEvent] with the given [event].
         *
         * @param event The event to wrap.
         * @return A new [StreamCompositeSerializationEvent] with the given [event].
         */
        fun <T> external(event: T) = StreamCompositeSerializationEvent(product = event)

        /**
         * Creates a new [StreamCompositeSerializationEvent] with the given [event].
         *
         * @param event The event to wrap.
         * @return A new [StreamCompositeSerializationEvent] with the given [event].
         */
        fun <T> both(event: StreamClientWsEvent, product: T) =
            StreamCompositeSerializationEvent(core = event, product = product)
    }
}

/**
 * Serializes and deserializes [StreamCompositeSerializationEvent] objects.
 *
 * @param T The type of the product-specific event.
 */
internal class StreamCompositeEventSerializationImpl<T>(
    private val internal: StreamEventSerialization<StreamClientWsEvent>,
    private val external: StreamEventSerialization<T>,
    private val internalTypes: Set<String> =
        setOf("connection.ok", "connection.error", "health.check"),
    private val alsoExternal: Set<String> = emptySet(),
) {
    /**
     * Serializes the given [data] into a [String].
     *
     * @param data The data to serialize.
     * @return `Result.success(String)` when encoding succeeds, or `Result.failure(Throwable)` when
     *   the process fails.
     */
    fun serialize(data: StreamCompositeSerializationEvent<T>): Result<String> {
        data.core?.let {
            return internal.serialize(it)
        }
        data.product?.let {
            return external.serialize(it)
        }
        return Result.failure(NullPointerException())
    }

    /**
     * Deserializes the given [raw] string into a [StreamCompositeSerializationEvent].
     *
     * @param raw The string to deserialize.
     * @return `Result.success(StreamCompositeSerializationEvent)` when decoding succeeds, or
     *   `Result.failure(Throwable)` when the process fails.
     */
    fun deserialize(raw: String): Result<StreamCompositeSerializationEvent<T>> =
        runCatchingCancellable {
            val type = peekType(raw)
            when (type) {
                null -> {
                    val ext = external
                    ext.deserialize(raw).map { StreamCompositeSerializationEvent.external(it) }
                }

                in alsoExternal -> {
                    val coreSer = internal
                    val extSer = external
                    val core = coreSer.deserialize(raw).getOrThrow()
                    val prod = extSer.deserialize(raw).getOrThrow()
                    Result.success(StreamCompositeSerializationEvent.both(core, prod))
                }

                in internalTypes -> {
                    val coreSer = internal
                    coreSer.deserialize(raw).map { StreamCompositeSerializationEvent.internal(it) }
                }

                else -> {
                    val ext = external
                    ext.deserialize(raw).map { StreamCompositeSerializationEvent.external(it) }
                }
            }.getOrThrow()
        }

    /**
     * Returns the string value of the root object's `"type"` key, or `null` when [raw] is not a
     * JSON object, has no string `"type"` at the root, or is malformed. Scans without building a
     * tree, since it runs for every socket frame.
     */
    internal fun peekType(raw: String): String? =
        try {
            StreamJsonTypeScanner(raw).rootType()
        } catch (_: IllegalArgumentException) {
            null
        }
}

/** Single-pass scanner that reads the root `"type"` string of a JSON object. */
private class StreamJsonTypeScanner(private val raw: String) {
    private var pos = 0

    fun rootType(): String? {
        skipWhitespace()
        if (next() != '{') return null
        skipWhitespace()
        if (peek() == '}') return null
        var type: String? = null
        while (true) {
            skipWhitespace()
            if (peek() != '"') return null
            val name = readString()
            skipWhitespace()
            require(next() == ':')
            skipWhitespace()
            if (type == null && name == "type" && peek() == '"') {
                type = readString()
            } else {
                skipValue()
            }
            skipWhitespace()
            // Read the whole object, so a malformed frame yields null.
            when (next()) {
                ',' -> Unit
                '}' -> return type
                else -> return null
            }
        }
    }

    private fun peek(): Char {
        require(pos < raw.length)
        return raw[pos]
    }

    private fun next(): Char = peek().also { pos++ }

    private fun skipWhitespace() {
        while (pos < raw.length && raw[pos].isWhitespace()) pos++
    }

    private fun readString(): String {
        require(next() == '"')
        val out = StringBuilder()
        while (true) {
            when (val c = next()) {
                '"' -> return out.toString()
                '\\' ->
                    when (val e = next()) {
                        'n' -> out.append('\n')
                        't' -> out.append('\t')
                        'r' -> out.append('\r')
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000C')
                        'u' -> {
                            require(pos + HEX_DIGITS <= raw.length)
                            out.append(
                                raw.substring(pos, pos + HEX_DIGITS).toInt(HEX_RADIX).toChar()
                            )
                            pos += HEX_DIGITS
                        }
                        else -> out.append(e)
                    }
                else -> out.append(c)
            }
        }
    }

    private fun skipValue() {
        when (peek()) {
            '"' -> readString()
            '{',
            '[' -> skipContainer()
            else -> {
                val start = pos
                while (pos < raw.length && raw[pos] !in VALUE_END) pos++
                require(pos > start)
            }
        }
    }

    private fun skipContainer() {
        var depth = 0
        do {
            when (peek()) {
                '"' -> {
                    readString()
                    continue
                }
                '{',
                '[' -> depth++
                '}',
                ']' -> depth--
            }
            pos++
        } while (depth > 0)
    }

    private companion object {
        const val HEX_DIGITS = 4
        const val HEX_RADIX = 16
        val VALUE_END = charArrayOf(',', '}', ']', ' ', '\n', '\r', '\t')
    }
}
