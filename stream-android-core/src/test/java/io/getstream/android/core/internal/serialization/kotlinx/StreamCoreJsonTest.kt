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
import io.getstream.android.core.api.model.exceptions.StreamEndpointErrorData
import io.getstream.android.core.internal.model.StreamConnectUserDetailsRequest
import io.getstream.android.core.internal.model.authentication.StreamWSAuthMessageRequest
import io.getstream.android.core.internal.model.events.StreamClientConnectedEvent
import io.getstream.android.core.internal.model.events.StreamClientConnectionErrorEvent
import io.getstream.android.core.internal.model.events.StreamHealthCheckEvent
import java.util.Date
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Test

internal class StreamCoreJsonTest {

    private val json = StreamCoreJson

    // --- Polymorphic StreamClientWsEvent ---

    @Test
    fun `polymorphic deserialization resolves health_check`() {
        val raw =
            """{"connection_id":"abc123","created_at":1234567789,"custom":{},"type":"health.check"}"""

        val event = json.decodeFromString(StreamClientWsEventSerializer, raw)

        assertTrue(event is StreamHealthCheckEvent)
        assertEquals("abc123", event.connectionId)
    }

    @Test
    fun `polymorphic deserialization resolves connection_error`() {
        val raw =
            """{"type":"connection.error","connection_id":"c","created_at":0,"error":{"code":40,"StatusCode":401}}"""

        val event = json.decodeFromString(StreamClientWsEventSerializer, raw)

        assertTrue(event is StreamClientConnectionErrorEvent)
        assertEquals(StreamEndpointErrorData(code = 40, statusCode = 401), event.error)
    }

    @Test
    fun `polymorphic throws on unknown or missing type`() {
        assertFailsWith<SerializationException> {
            json.decodeFromString(StreamClientWsEventSerializer, """{"type":"unknown.type"}""")
        }
        assertFailsWith<SerializationException> {
            json.decodeFromString(StreamClientWsEventSerializer, """{"connection_id":"c"}""")
        }
    }

    @Test
    fun `polymorphic encode writes type once and round-trips`() {
        val event =
            StreamHealthCheckEvent(
                connectionId = "cid",
                createdAt = Date(0),
                custom = emptyMap(),
                type = "health.check",
            )

        val encoded = json.encodeToString(StreamClientWsEventSerializer, event)

        assertEquals(1, Regex("\"type\"").findAll(encoded).count())
        assertTrue(encoded.contains(""""type":"health.check""""))
        assertEquals(event, json.decodeFromString(StreamClientWsEventSerializer, encoded))
    }

    // --- Outbound auth request ---

    @Test
    fun `auth request has no injected type key and omits nulls`() {
        val request =
            StreamWSAuthMessageRequest(
                products = listOf("feeds"),
                token = "jwt",
                userDetails =
                    StreamConnectUserDetailsRequest(
                        id = "u1",
                        name = "U1",
                        custom = mapOf("n" to 1, "s" to "x", "gone" to null),
                    ),
            )

        val encoded = json.encodeToString(StreamWSAuthMessageRequest.serializer(), request)

        assertEquals(
            """{"products":["feeds"],"token":"jwt","user_details":{"id":"u1","name":"U1","custom":{"n":1,"s":"x"}}}""",
            encoded,
        )
    }

    // --- Lenient decoding ---

    @Test
    fun `unknown keys are ignored`() {
        val raw = """{"code":4,"message":"m","new_field":{"a":[1,2]},"another":true}"""

        val error = json.decodeFromString(StreamEndpointErrorDataSerializer, raw)

        assertEquals(StreamEndpointErrorData(code = 4, message = "m"), error)
    }

    @Test
    fun `absent fields take their defaults`() {
        val raw =
            """{"created_at":0,"id":"u","language":"en","role":"user","updated_at":0,"teams":[]}"""

        val decoded = json.decodeFromString(StreamConnectedUserSerializer, raw)

        assertEquals(emptyList(), decoded.blockedUserIds)
        assertEquals(emptyMap(), decoded.custom)
        assertNull(decoded.deactivatedAt)
        assertNull(decoded.name)
    }

    @Test
    fun `explicit null for a defaulted non-null field takes the default`() {
        val raw =
            """{"created_at":0,"id":"u","language":"en","role":"user","updated_at":0,"teams":[],"custom":null,"blocked_user_ids":null}"""

        val decoded = json.decodeFromString(StreamConnectedUserSerializer, raw)

        assertEquals(emptyMap(), decoded.custom)
        assertEquals(emptyList(), decoded.blockedUserIds)
    }

    @Test
    fun `missing required field throws`() {
        assertFailsWith<SerializationException> {
            json.decodeFromString(StreamConnectedUserSerializer, """{"id":"u"}""")
        }
    }

    // --- Custom data (Map<String, Any?>) ---

    @Test
    fun `custom data decodes numbers as Double and keeps structure`() {
        val raw =
            """{"created_at":0,"id":"u","language":"en","role":"user","updated_at":0,"teams":[],
            "custom":{"i":1,"d":1.5,"big":12345678901,"s":"x","b":true,"n":null,
            "list":[1,"a",null,{"k":false}],"obj":{"nested":{"x":2}}}}"""

        val custom = json.decodeFromString(StreamConnectedUserSerializer, raw).custom

        assertEquals(1.0, custom["i"])
        assertEquals(1.5, custom["d"])
        assertEquals(12345678901.0, custom["big"])
        assertEquals("x", custom["s"])
        assertEquals(true, custom["b"])
        assertTrue(custom.containsKey("n"))
        assertNull(custom["n"])
        assertEquals(listOf(1.0, "a", null, mapOf("k" to false)), custom["list"])
        assertEquals(mapOf("nested" to mapOf("x" to 2.0)), custom["obj"])
    }

    @Test
    fun `custom data round-trips through the connected user`() {
        val custom =
            mapOf(
                "d" to 2.0,
                "s" to "x",
                "b" to false,
                "list" to listOf(1.0, null, "y"),
                "obj" to mapOf("k" to "v"),
            )
        // Dates are written as millis and read as nanos, so only the epoch round-trips.
        val original =
            StreamConnectedUser(
                createdAt = Date(0),
                id = "u",
                language = "en",
                role = "user",
                updatedAt = Date(0),
                teams = emptyList(),
                custom = custom,
            )

        val decoded =
            json.decodeFromString(
                StreamConnectedUserSerializer,
                json.encodeToString(StreamConnectedUserSerializer, original),
            )

        assertEquals(custom, decoded.custom)
        assertEquals(original.toString(), decoded.toString())
    }

    private enum class Tier {
        GOLD
    }

    @Serializable internal data class Address(@SerialName("city") val city: String)

    private class Opaque

    @Test
    fun `custom data encodes app values`() {
        val element =
            mapOf(
                    "enum" to Tier.GOLD,
                    "char" to 'c',
                    "builder" to StringBuilder("sb"),
                    "date" to Date(5),
                    "ints" to intArrayOf(1, 2),
                    "array" to arrayOf("a", null),
                    "set" to setOf(1L),
                    "keys" to mapOf(1 to "one", 2 to null),
                    "address" to Address("Oslo"),
                    "absent" to null,
                )
                .toJsonElement(json)
                .jsonObject

        assertEquals(
            """{"enum":"GOLD","char":"c","builder":"sb","date":5,"ints":[1,2],"array":["a",null],"set":[1],"keys":{"1":"one"},"address":{"city":"Oslo"}}""",
            element.toString(),
        )
        assertFalse(element.containsKey("absent"))
    }

    @Test
    fun `custom data rejects unsupported values`() {
        val error =
            assertFailsWith<SerializationException> { mapOf("x" to Opaque()).toJsonElement(json) }
        assertTrue(error.message!!.contains(Opaque::class.java.name))
        assertFailsWith<SerializationException> { mapOf("x" to Double.NaN).toJsonElement(json) }
        assertFailsWith<SerializationException> {
            mapOf("x" to Float.POSITIVE_INFINITY).toJsonElement(json)
        }
    }

    @Test
    fun `health check echo keeps field order and drops null custom entries`() {
        val event =
            StreamClientConnectedEvent(
                connectionId = "c",
                me =
                    StreamConnectedUser(
                        createdAt = Date(1),
                        id = "u",
                        language = "en",
                        role = "user",
                        updatedAt = Date(2),
                        teams = emptyList(),
                        custom = mapOf("a" to 1.0, "b" to null),
                        name = "N",
                    ),
                type = "connection.ok",
            )

        val encoded = json.encodeToString(StreamClientConnectedEvent.serializer(), event)

        assertEquals(
            """{"connection_id":"c","me":{"created_at":1,"id":"u","language":"en","role":"user","updated_at":2,"blocked_user_ids":[],"teams":[],"custom":{"a":1.0},"name":"N"},"type":"connection.ok"}""",
            encoded,
        )
        assertTrue(json.parseToJsonElement(encoded) is JsonObject)
    }
}
