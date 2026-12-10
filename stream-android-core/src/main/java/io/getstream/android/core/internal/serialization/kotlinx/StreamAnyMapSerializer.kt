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

package io.getstream.android.core.internal.serialization.kotlinx

import java.util.Date
import kotlinx.serialization.KSerializer
import kotlinx.serialization.PolymorphicSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.serializer

/**
 * Serializer for free-form custom data (`Map<String, Any?>`).
 *
 * Decodes JSON objects to [Map], arrays to [List], strings to [String], booleans to [Boolean] and
 * **all numbers to [Double]**. Encodes `null`, [String], [Boolean], [Number], [Char], [Enum] (by
 * name), [CharSequence], [Date] (epoch millis), [Map], [Iterable], arrays and `@Serializable`
 * classes. `null` map values are omitted; `null` list items are kept.
 */
internal object StreamAnyMapSerializer : KSerializer<Map<String, Any?>> {
    override val descriptor: SerialDescriptor = JsonObject.serializer().descriptor

    override fun deserialize(decoder: Decoder): Map<String, Any?> {
        val input =
            decoder as? JsonDecoder
                ?: throw SerializationException("StreamAnyMapSerializer supports JSON only")
        return input.decodeJsonElement().jsonObject.toAnyMap()
    }

    override fun serialize(encoder: Encoder, value: Map<String, Any?>) {
        val output =
            encoder as? JsonEncoder
                ?: throw SerializationException("StreamAnyMapSerializer supports JSON only")
        output.encodeJsonElement(value.toJsonElement(output.json))
    }
}

internal fun JsonObject.toAnyMap(): Map<String, Any?> =
    entries.associateTo(LinkedHashMap<String, Any?>(size)) { (key, value) -> key to value.toAny() }

internal fun JsonElement.toAny(): Any? =
    when (this) {
        is JsonNull -> null
        is JsonObject -> toAnyMap()
        is JsonArray -> map { it.toAny() }
        is JsonPrimitive ->
            when {
                isString -> content
                else -> booleanOrNull ?: content.toDouble()
            }
    }

/**
 * Converts a custom data value to a [JsonElement]. Values that are neither JSON-like nor
 * `@Serializable` go to [fallback]; without one they fail.
 */
internal fun Any?.toJsonElement(json: Json, fallback: ((Any) -> JsonElement)? = null): JsonElement {
    val value = this ?: return JsonNull
    return when (value) {
        is JsonElement -> value
        is CharSequence -> JsonPrimitive(value.toString())
        is Boolean -> JsonPrimitive(value)
        is Number -> {
            if ((value is Double && !value.isFinite()) || (value is Float && !value.isFinite())) {
                throw SerializationException("Custom data numbers must be finite, was $value")
            }
            JsonPrimitive(value)
        }
        is Char -> JsonPrimitive(value.toString())
        is Enum<*> -> JsonPrimitive(value.name)
        is Date -> JsonPrimitive(value.time)
        is Map<*, *> ->
            JsonObject(
                value.entries
                    .filter { it.value != null }
                    .associateTo(LinkedHashMap<String, JsonElement>(value.size)) { (key, item) ->
                        key.toString() to item.toJsonElement(json, fallback)
                    }
            )
        is Iterable<*> -> JsonArray(value.map { it.toJsonElement(json, fallback) })
        is Array<*> -> JsonArray(value.map { it.toJsonElement(json, fallback) })
        is IntArray -> JsonArray(value.map { JsonPrimitive(it) })
        is LongArray -> JsonArray(value.map { JsonPrimitive(it) })
        is DoubleArray -> JsonArray(value.map { JsonPrimitive(it) })
        is FloatArray -> JsonArray(value.map { JsonPrimitive(it) })
        is BooleanArray -> JsonArray(value.map { JsonPrimitive(it) })
        else -> {
            val serializer =
                runCatching { json.serializersModule.serializer(value.javaClass) }.getOrNull()
            when {
                serializer != null && serializer !is PolymorphicSerializer<*> ->
                    json.encodeToJsonElement(serializer, value)
                fallback != null -> fallback(value)
                else ->
                    throw SerializationException(
                        "Unsupported custom data value of type ${value.javaClass.name}"
                    )
            }
        }
    }
}
