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

import java.util.Calendar
import java.util.Date
import java.util.GregorianCalendar
import java.util.TimeZone
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Serializer for [Date] fields on core's models.
 *
 * Reads both encodings the gateways use. The v2 gateway (`/api/v2/connect`, used by Feeds) sends
 * dates as epoch nanoseconds (e.g. `"created_at": 1755586996702859000`); the video coordinator
 * sends RFC3339 strings (e.g. `"created_at": "2026-07-06T07:47:26.592958Z"`). No gateway sends
 * numeric dates in any other unit.
 *
 * Writes epoch millis, so the wire format of outbound messages is unchanged.
 */
internal object StreamDateSerializer : KSerializer<Date> {
    private const val NANOS_PER_MILLI = 1_000_000L

    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("io.getstream.android.core.Date", PrimitiveKind.LONG)

    override fun deserialize(decoder: Decoder): Date {
        val input =
            decoder as? JsonDecoder
                ?: throw SerializationException("StreamDateSerializer supports JSON only")
        val element = input.decodeJsonElement()
        val primitive = element as? JsonPrimitive
        if (primitive != null && primitive.isString) {
            return StreamRfc3339.parse(primitive.content)
        }
        val nanos =
            primitive?.longOrNull
                ?: throw SerializationException(
                    "Expected a date as epoch nanoseconds or an RFC3339 string but was $element"
                )
        return Date(nanos / NANOS_PER_MILLI)
    }

    override fun serialize(encoder: Encoder, value: Date) {
        encoder.encodeLong(value.time)
    }
}

/**
 * Minimal RFC3339 / ISO-8601 parser (no `java.time`, which needs API 26).
 *
 * Accepts `yyyy-MM-dd`, or `yyyy-MM-ddTHH:mm[:ss[.fraction]]` followed by `Z` or `±HH[[:]mm]`, with
 * or without the `-`/`:` separators. Fractions are truncated to milliseconds.
 */
internal object StreamRfc3339 {
    private val pattern =
        Regex(
            "(\\d{4})-?(\\d{2})-?(\\d{2})" +
                "(?:[Tt](\\d{2}):?(\\d{2})(?::?(\\d{2})(?:[.,](\\d+))?)?" +
                "([Zz]|[+-]\\d{2}(?::?\\d{2})?))?"
        )

    private const val MILLIS_DIGITS = 3
    private const val MILLIS_PER_MINUTE = 60_000
    private const val MINUTES_PER_HOUR = 60
    private const val MAX_SECOND = 59

    fun parse(value: String): Date {
        val match =
            pattern.matchEntire(value)
                ?: throw SerializationException("Not an RFC3339 date: \"$value\"")
        val groups = match.groupValues
        return try {
            val calendar =
                GregorianCalendar(TimeZone.getTimeZone("UTC")).apply {
                    isLenient = false
                    clear()
                    set(Calendar.YEAR, groups[1].toInt())
                    set(Calendar.MONTH, groups[2].toInt() - 1)
                    set(Calendar.DAY_OF_MONTH, groups[3].toInt())
                    if (groups[4].isNotEmpty()) {
                        set(Calendar.HOUR_OF_DAY, groups[4].toInt())
                        set(Calendar.MINUTE, groups[5].toInt())
                        // A leap second (60) is read as 59, as most parsers do.
                        set(
                            Calendar.SECOND,
                            groups[6].ifEmpty { "0" }.toInt().coerceAtMost(MAX_SECOND),
                        )
                        set(Calendar.MILLISECOND, millis(groups[7]))
                    }
                }
            Date(calendar.timeInMillis - offsetMillis(groups[8]))
        } catch (e: IllegalArgumentException) {
            throw SerializationException("Not an RFC3339 date: \"$value\"", e)
        }
    }

    private fun millis(fraction: String): Int =
        if (fraction.isEmpty()) 0
        else fraction.take(MILLIS_DIGITS).padEnd(MILLIS_DIGITS, '0').toInt()

    private fun offsetMillis(zone: String): Long {
        if (zone.isEmpty() || zone == "Z" || zone == "z") return 0
        val sign = if (zone[0] == '-') -1 else 1
        val digits = zone.substring(1).replace(":", "")
        val hours = digits.substring(0, 2).toInt()
        val minutes = if (digits.length > 2) digits.substring(2).toInt() else 0
        return sign * (hours * MINUTES_PER_HOUR + minutes).toLong() * MILLIS_PER_MINUTE
    }
}
