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

import io.getstream.android.core.api.model.connection.StreamConnectedUser
import io.getstream.android.core.internal.model.events.StreamClientConnectedEvent
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.nullable
import org.junit.Test

internal class StreamDateSerializerTest {

    private val json = StreamCoreJson

    @Test
    fun `connection ok with RFC3339 date strings parses`() {
        // Given: a connection.ok frame as sent by the video coordinator (captured from a real
        // handshake) — all date fields are RFC3339 strings, not epoch millis.
        val raw =
            """
            {"type":"connection.ok","created_at":"2026-07-06T07:47:26.660610521Z",
            "connection_id":"6a397f9d-0a1d-27b1-0200-000002b8ca27",
            "me":{"id":"2T16C16M","name":"2T16C16M","image":"","custom":{"email":"2T16C16M"},
            "language":"","role":"user","teams":[],
            "created_at":"2026-07-06T07:47:26.592958Z",
            "updated_at":"2026-07-06T07:47:26.656029Z",
            "banned":false,"online":true,
            "last_active":"2026-07-06T07:47:26.592958Z",
            "devices":[],"invisible":false,"mutes":[],"channel_mutes":[],
            "unread_count":0,"total_unread_count":0,"unread_channels":0,"unread_threads":0}}
            """
                .trimIndent()

        // When
        val event = json.decodeFromString(StreamClientWsEventSerializer, raw)

        // Then
        assertTrue(event is StreamClientConnectedEvent)
        assertEquals("6a397f9d-0a1d-27b1-0200-000002b8ca27", event.connectionId)
        assertEquals("2T16C16M", event.me.id)
        assertEquals(utcDate("2026-07-06T07:47:26.592"), event.me.createdAt)
        assertEquals(utcDate("2026-07-06T07:47:26.656"), event.me.updatedAt)
        assertEquals(utcDate("2026-07-06T07:47:26.592"), event.me.lastActive)
    }

    @Test
    fun `connection ok with epoch nanos dates parses`() {
        // Given: a connection.ok frame as sent by the v2 gateway used by Feeds (captured from a
        // real handshake) — all date fields are epoch nanoseconds.
        val raw =
            """
            {"type":"connection.ok","created_at":1790947725196662581,
            "connection_id":"6abb765b-0a82-0bb6-0300-000000179c31",
            "me":{"id":"u1","name":"U1","image":"","custom":{},"language":"","role":"user",
            "teams":[],"created_at":1755586996702859000,"updated_at":1765800663371302000,
            "banned":false,"online":true,"last_active":1790947725188417871}}
            """
                .trimIndent()

        // When
        val event = json.decodeFromString(StreamClientWsEventSerializer, raw)

        // Then
        assertTrue(event is StreamClientConnectedEvent)
        assertEquals(utcDate("2025-08-19T07:03:16.702"), event.me.createdAt)
        assertEquals(utcDate("2025-12-15T12:11:03.371"), event.me.updatedAt)
        assertEquals(utcDate("2026-10-02T13:28:45.188"), event.me.lastActive)
    }

    @Test
    fun `zero epoch nanos parses as the epoch`() {
        assertEquals(Date(0), json.decodeFromString(StreamDateSerializer, "0"))
    }

    @Test
    fun `epoch nanos are truncated to millis`() {
        assertEquals(
            Date(1734567890123L),
            json.decodeFromString(StreamDateSerializer, "1734567890123456789"),
        )
        assertEquals(
            Date(123456789L),
            json.decodeFromString(StreamDateSerializer, "123456789000000"),
        )
    }

    @Test
    fun `dates serialize as epoch millis`() {
        // Given
        val user =
            StreamConnectedUser(
                createdAt = Date(1000),
                id = "u",
                language = "en",
                role = "user",
                updatedAt = Date(2000),
                teams = emptyList(),
            )

        // When
        val encoded = json.encodeToString(StreamConnectedUserSerializer, user)

        // Then: outbound wire format is unchanged (millis, even though numeric reads are nanos).
        assertTrue(encoded.contains("\"created_at\":1000"))
        assertTrue(encoded.contains("\"updated_at\":2000"))
        assertEquals(
            "1704000123456",
            json.encodeToString(StreamDateSerializer, Date(1_704_000_123_456L)),
        )
    }

    @Test
    fun `nullable date reads and writes null`() {
        val serializer = StreamDateSerializer.nullable
        assertNull(json.decodeFromString(serializer, "null"))
        assertEquals("null", json.encodeToString(serializer, null))
    }

    @Test
    fun `RFC3339 variants parse`() {
        val expected = Date(1734567890000L) // 2024-12-19T00:24:50Z
        listOf(
                "2024-12-19T00:24:50Z",
                "2024-12-19T00:24:50.000Z",
                "2024-12-19t00:24:50z",
                "2024-12-19T00:24:50.000000000Z",
                "2024-12-19T01:24:50+01:00",
                "2024-12-19T01:24:50+0100",
                "2024-12-19T01:24:50+01",
                "2024-12-18T23:24:50-01:00",
                "20241219T002450Z",
            )
            .forEach {
                assertEquals(expected, json.decodeFromString(StreamDateSerializer, "\"$it\""), it)
            }
        assertEquals(
            Date(1734567840000L),
            json.decodeFromString(StreamDateSerializer, "\"2024-12-19T00:24Z\""),
        )
        assertEquals(
            Date(1734566400000L),
            json.decodeFromString(StreamDateSerializer, "\"2024-12-19\""),
        )
        assertEquals(
            Date(1734567890123L),
            json.decodeFromString(StreamDateSerializer, "\"2024-12-19T00:24:50.1239Z\""),
        )
        assertEquals(
            Date(1734567890100L),
            json.decodeFromString(StreamDateSerializer, "\"2024-12-19T00:24:50.1Z\""),
        )
        // A leap second reads as 59.
        assertEquals(
            Date(1734567899000L),
            json.decodeFromString(StreamDateSerializer, "\"2024-12-19T00:24:60Z\""),
        )
    }

    @Test
    fun `unsupported date token throws`() {
        assertFailsWith<SerializationException> {
            json.decodeFromString(StreamDateSerializer, "true")
        }
        assertFailsWith<SerializationException> {
            json.decodeFromString(StreamDateSerializer, "1.5")
        }
        assertFailsWith<SerializationException> {
            json.decodeFromString(StreamDateSerializer, "{}")
        }
    }

    @Test
    fun `malformed RFC3339 string throws`() {
        listOf(
                "",
                "yesterday",
                "2024-13-01T00:00:00Z",
                "2024-12-19T00:24:50",
                "2024-12-19 00:24:50Z",
            )
            .forEach {
                assertFailsWith<SerializationException>(it) {
                    json.decodeFromString(StreamDateSerializer, "\"$it\"")
                }
            }
    }

    private fun utcDate(isoMillisPrecision: String): Date =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .parse(isoMillisPrecision)!!
}
