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

package io.getstream.android.core.internal.socket

import io.getstream.android.core.api.log.StreamLogger
import io.getstream.android.core.api.model.config.StreamSocketConfig
import io.getstream.android.core.api.model.value.StreamWsUrl
import io.getstream.android.core.api.processing.StreamEventAggregator
import io.getstream.android.core.api.serialization.StreamEventSerialization
import io.getstream.android.core.api.serialization.StreamJsonSerialization
import io.getstream.android.core.api.socket.StreamWebSocket
import io.getstream.android.core.api.socket.listeners.StreamClientListener
import io.getstream.android.core.api.socket.listeners.StreamWebSocketListener
import io.getstream.android.core.api.socket.monitor.StreamHealthMonitor
import io.getstream.android.core.api.subscribe.StreamSubscription
import io.getstream.android.core.api.subscribe.StreamSubscriptionManager
import io.getstream.android.core.internal.serialization.StreamClientEventSerializationImpl
import io.getstream.android.core.internal.serialization.StreamCompositeEventSerializationImpl
import io.getstream.android.core.internal.serialization.StreamCompositeJsonSerialization
import io.getstream.android.core.internal.serialization.StreamKotlinxJsonSerializationImpl
import io.getstream.android.core.internal.socket.model.ConnectUserData
import io.mockk.every
import io.mockk.mockk
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Test

/**
 * Connects through the real serialization stack, with user custom data that core can't write
 * itself.
 */
class StreamSocketSessionCustomDataTest {

    /** An app object that is neither JSON-like nor `@Serializable`. */
    private class AppProfile(val tier: String)

    private val config =
        StreamSocketConfig.jwt(
            url = StreamWsUrl.fromString("wss://example.test/connect"),
            apiKey = mockk(relaxed = true),
            clientInfoHeader = mockk(relaxed = true),
        )

    private val connectedJson =
        """{"type":"connection.ok","connection_id":"conn-1","me":{"id":"u","language":"",
        "role":"user","teams":[],"created_at":"2026-07-06T07:47:26.592958Z",
        "updated_at":"2026-07-06T07:47:26.656029Z","custom":{"profile":{"tier":"gold"}}}}"""

    private fun session(
        socket: StreamWebSocket<StreamWebSocketListener>,
        product: StreamJsonSerialization?,
    ): StreamSocketSession<Unit> {
        val logger = mockk<StreamLogger>(relaxed = true)
        val json =
            StreamCompositeJsonSerialization(
                logger,
                StreamKotlinxJsonSerializationImpl(customDataFallback = product),
                product,
            )
        val subs = mockk<StreamSubscriptionManager<StreamClientListener>>(relaxed = true)
        every { subs.forEach(any()) } returns Result.success(Unit)
        val aggregator = mockk<StreamEventAggregator<Any>>(relaxed = true)
        every { aggregator.stop() } returns Result.success(Unit)
        val health = mockk<StreamHealthMonitor>(relaxed = true)
        every { health.stop() } returns Result.success(Unit)
        return StreamSocketSession(
            logger = logger,
            config = config,
            internalSocket = socket,
            jsonSerialization = json,
            eventParser =
                StreamCompositeEventSerializationImpl(
                    internal = StreamClientEventSerializationImpl(json),
                    external = mockk<StreamEventSerialization<Unit>>(relaxed = true),
                ),
            healthMonitor = health,
            aggregator = aggregator,
            subscriptionManager = subs,
            products = listOf("feeds"),
        )
    }

    /** A socket that opens, records what is sent and answers the auth request with [reply]. */
    private fun socket(sent: MutableList<String>, reply: String?) =
        mockk<StreamWebSocket<StreamWebSocketListener>>(relaxed = true).also { socket ->
            var listener: StreamWebSocketListener? = null
            every { socket.subscribe(any<StreamWebSocketListener>()) } returns
                Result.success(mockk<StreamSubscription>(relaxed = true))
            every { socket.subscribe(any<StreamWebSocketListener>(), any()) } answers
                {
                    listener = firstArg()
                    Result.success(mockk<StreamSubscription>(relaxed = true))
                }
            every { socket.close(any(), any()) } returns Result.success(Unit)
            every { socket.open(config) } answers
                {
                    listener!!.onOpen(
                        Response.Builder()
                            .request(Request.Builder().url("https://x").build())
                            .protocol(Protocol.HTTP_1_1)
                            .code(101)
                            .message("Switching Protocols")
                            .build()
                    )
                    Result.success(Unit)
                }
            every { socket.send(any<String>()) } answers
                {
                    val text = firstArg<String>()
                    sent += text
                    reply?.let { listener!!.onMessage(it) }
                    Result.success(text)
                }
        }

    private val user =
        ConnectUserData(
            userId = "u",
            token = "jwt",
            custom = mapOf("plan" to "pro", "profile" to AppProfile("gold")),
        )

    @Test
    fun `custom data core cannot write connects through the product serializer`() = runTest {
        val product = mockk<StreamJsonSerialization>()
        every { product.toJson(any<AppProfile>()) } answers
            {
                Result.success("""{"tier":"${firstArg<AppProfile>().tier}"}""")
            }
        val sent = mutableListOf<String>()

        val result = session(socket(sent, connectedJson), product).connect(user)

        assertTrue(result.isSuccess, "connect failed: ${result.exceptionOrNull()}")
        assertEquals("conn-1", result.getOrThrow().connectionId)
        assertEquals(
            """{"products":["feeds"],"token":"jwt","user_details":{"id":"u","invisible":false,""" +
                """"custom":{"plan":"pro","profile":{"tier":"gold"}}}}""",
            sent.single(),
        )
    }

    @Test
    fun `custom data core cannot write fails the connect without a product serializer`() = runTest {
        val sent = mutableListOf<String>()

        val result = session(socket(sent, connectedJson), product = null).connect(user)

        assertTrue(result.isFailure)
        assertTrue(sent.isEmpty())
    }
}
