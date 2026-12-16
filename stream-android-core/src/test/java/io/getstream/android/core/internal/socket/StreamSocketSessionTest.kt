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

@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.getstream.android.core.internal.socket

import io.getstream.android.core.api.log.StreamLogger
import io.getstream.android.core.api.model.config.StreamSocketConfig
import io.getstream.android.core.api.model.connection.StreamConnectionState
import io.getstream.android.core.api.model.event.StreamClientWsEvent
import io.getstream.android.core.api.model.exceptions.StreamClientException
import io.getstream.android.core.api.model.exceptions.StreamEndpointErrorData
import io.getstream.android.core.api.model.exceptions.StreamEndpointException
import io.getstream.android.core.api.model.value.StreamWsUrl
import io.getstream.android.core.api.processing.StreamAggregatedEvent
import io.getstream.android.core.api.processing.StreamEventAggregator
import io.getstream.android.core.api.serialization.StreamJsonSerialization
import io.getstream.android.core.api.socket.StreamWebSocket
import io.getstream.android.core.api.socket.listeners.StreamClientListener
import io.getstream.android.core.api.socket.listeners.StreamWebSocketListener
import io.getstream.android.core.api.socket.monitor.StreamHealthMonitor
import io.getstream.android.core.api.subscribe.StreamSubscription
import io.getstream.android.core.api.subscribe.StreamSubscriptionManager
import io.getstream.android.core.internal.model.events.StreamClientConnectedEvent
import io.getstream.android.core.internal.model.events.StreamClientConnectionErrorEvent
import io.getstream.android.core.internal.model.events.StreamHealthCheckEvent
import io.getstream.android.core.internal.serialization.StreamCompositeEventSerializationImpl
import io.getstream.android.core.internal.serialization.StreamCompositeSerializationEvent
import io.getstream.android.core.internal.socket.model.ConnectUserData
import io.getstream.android.core.testing.RecordingLogger
import io.mockk.MockKAnnotations
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import java.io.IOException
import junit.framework.Assert.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class StreamSocketSessionTest {

    private lateinit var logger: StreamLogger
    private lateinit var socket: StreamWebSocket<StreamWebSocketListener>
    private lateinit var json: StreamJsonSerialization
    private lateinit var parser: StreamCompositeEventSerializationImpl<Unit>
    private lateinit var health: StreamHealthMonitor
    private lateinit var aggregator: StreamEventAggregator<Any>
    private lateinit var subs: StreamSubscriptionManager<StreamClientListener>

    private lateinit var session: StreamSocketSession<Unit>

    private val config =
        StreamSocketConfig.jwt(
            url = StreamWsUrl.fromString("wss://example.test/connect"),
            apiKey = mockk(relaxed = true),
            clientInfoHeader = mockk(relaxed = true),
        )

    @Before
    fun setUp() {
        MockKAnnotations.init(this, relaxUnitFun = true)

        logger = mockk(relaxed = true)
        socket = mockk(relaxed = true)
        json = mockk(relaxed = true)
        parser = mockk(relaxed = true)
        health = mockk(relaxed = true)
        aggregator = mockk(relaxed = true)
        subs = mockk(relaxed = true)

        // default: route notifications to a listener so we can assert state
        val stateListener = mockk<StreamClientListener>(relaxed = true)
        every { subs.forEach(any()) } answers
            {
                val block = firstArg<(StreamClientListener) -> Unit>()
                block(stateListener)
                Result.success(Unit)
            }

        every { socket.close(any(), any()) } returns Result.success(Unit)
        every { aggregator.stop() } returns Result.success(Unit)
        every { health.stop() } returns Result.success(Unit)

        session =
            StreamSocketSession(
                logger = logger,
                config = config,
                internalSocket = socket,
                jsonSerialization = json,
                eventParser = parser,
                healthMonitor = health,
                aggregator = aggregator,
                subscriptionManager = subs,
                products = listOf("feeds"),
            )
    }

    @Test
    fun `disconnect() without error emits Disconnected_Manual and cleans up`() = runTest {
        val listener = slot<StreamConnectionState>()
        every { subs.forEach(any()) } answers
            {
                val block = firstArg<(StreamClientListener) -> Unit>()
                val l = mockk<StreamClientListener>(relaxed = true)
                every { l.onState(capture(listener)) } just Runs
                block(l)
                Result.success(Unit)
            }

        val res = session.disconnect()

        assertTrue(res.isSuccess)
        assertTrue(listener.isCaptured && listener.captured is StreamConnectionState.Disconnected)
        verify {
            socket.close(SocketConstants.CLOSE_SOCKET_CODE, SocketConstants.CLOSE_SOCKET_REASON)
        }
        verify { aggregator.stop() }
        verify { health.stop() }
    }

    @Test
    fun `disconnect(error) emits Disconnected state and cleans up`() = runTest {
        val boom = IllegalStateException("boom")
        val listener = slot<StreamConnectionState>()
        every { subs.forEach(any()) } answers
            {
                val block = firstArg<(StreamClientListener) -> Unit>()
                val l = mockk<StreamClientListener>(relaxed = true)
                every { l.onState(capture(listener)) } just Runs
                block(l)
                Result.success(Unit)
            }

        val res = session.disconnect(boom)

        assertTrue(res.isSuccess)
        assertTrue(listener.isCaptured && listener.captured is StreamConnectionState.Disconnected)
        verify {
            socket.close(SocketConstants.CLOSE_SOCKET_CODE, SocketConstants.CLOSE_SOCKET_REASON)
        }
        verify { aggregator.stop() }
        verify { health.stop() }
    }

    @Test
    fun `disconnect uses custom code and reason when provided`() = runTest {
        val customCode = 4321
        val customReason = "Going away"

        val result = session.disconnect(code = customCode, reason = customReason)

        assertTrue(result.isSuccess)
        verify { socket.close(customCode, customReason) }
        verify { aggregator.stop() }
        verify { health.stop() }
    }

    @Test
    fun `disconnect() remains idempotent - state notified once, close can be called twice`() =
        runTest {
            val l = mockk<StreamClientListener>(relaxed = true)
            every { subs.forEach(any()) } answers
                {
                    val block = firstArg<(StreamClientListener) -> Unit>()
                    block(l)
                    Result.success(Unit)
                }

            session.disconnect()
            session.disconnect()

            verify(exactly = 1) { l.onState(ofType(StreamConnectionState.Disconnected::class)) }
            verify(exactly = 2) {
                socket.close(SocketConstants.CLOSE_SOCKET_CODE, SocketConstants.CLOSE_SOCKET_REASON)
            }
            verify(atLeast = 1) { aggregator.stop() }
            verify(atLeast = 1) { health.stop() }
        }

    @Test
    fun `when notifyState fails, disconnect still closes socket and logs error`() = runTest {
        val notifyFailure = RuntimeException("forEach failed")
        every { subs.forEach(any()) } returns Result.failure(notifyFailure)

        val res = session.disconnect()

        assertTrue(res.isSuccess)
        verify { socket.close(any(), any()) }
        verify { aggregator.stop() }
        verify { health.stop() }
        verify { logger.e(notifyFailure, any()) }
    }

    @Test
    fun `onClosed(1000) emits Disconnected_Manual and performs cleanup when not closingByUs`() =
        runTest {
            val clientListener = mockk<StreamClientListener>(relaxed = true)
            every { subs.forEach(any()) } answers
                {
                    val block = firstArg<(StreamClientListener) -> Unit>()
                    block(clientListener)
                    Result.success(Unit)
                }

            val f =
                StreamSocketSession::class.java.getDeclaredField("eventListener").apply {
                    isAccessible = true
                }
            val lifecycleListener = f.get(session) as StreamWebSocketListener

            lifecycleListener.onClosed(1000, "Normal Closure")

            verify { clientListener.onState(StreamConnectionState.Disconnected()) }
            verify { health.stop() }
            verify { aggregator.stop() }
        }

    @Test
    fun `onClosed(1000) emits Disconnected_Manual and performs cleanup`() = runTest {
        val client = mockk<StreamClientListener>(relaxed = true)
        every { subs.forEach(any()) } answers
            {
                val block = firstArg<(StreamClientListener) -> Unit>()
                block(client)
                Result.success(Unit)
            }

        val f =
            StreamSocketSession::class.java.getDeclaredField("eventListener").apply {
                isAccessible = true
            }
        val lifecycleListener = f.get(session) as StreamWebSocketListener

        lifecycleListener.onClosed(1000, "Normal Closure")

        verify { client.onState(StreamConnectionState.Disconnected()) }
        verify { health.stop() }
        verify { aggregator.stop() }
    }

    @Test
    fun `onMessage - when offer returns false, disconnects with Error and cleans up`() = runTest {
        val client = mockk<StreamClientListener>(relaxed = true)
        every { subs.forEach(any()) } answers
            {
                firstArg<(StreamClientListener) -> Unit>().invoke(client)
                Result.success(Unit)
            }

        every { aggregator.offer(any()) } returns false
        every { socket.close(any(), any()) } returns Result.success(Unit)

        val f =
            StreamSocketSession::class.java.getDeclaredField("eventListener").apply {
                isAccessible = true
            }
        val lifecycleListener = f.get(session) as StreamWebSocketListener

        lifecycleListener.onMessage("""{"ignored":"payload"}""")

        verify { health.acknowledgeHeartbeat() }
        verify { client.onState(match { it is StreamConnectionState.Disconnected }) }
        verify { health.stop() }
        verify { aggregator.stop() }
        verify { socket.close(any(), any()) }
    }

    @Test
    fun `lifecycle onMessage - accepted by debounce acknowledges heartbeat and does not disconnect`() {
        val client = mockk<StreamClientListener>(relaxed = true)
        every { subs.forEach(any()) } answers
            {
                firstArg<(StreamClientListener) -> Unit>().invoke(client)
                Result.success(Unit)
            }
        every { aggregator.offer(any()) } returns true
        every { socket.close(any(), any()) } returns Result.success(Unit)

        val f =
            StreamSocketSession::class.java.getDeclaredField("eventListener").apply {
                isAccessible = true
            }
        val listener = f.get(session) as StreamWebSocketListener

        listener.onMessage("""{"whatever":"ok"}""")

        verify { health.acknowledgeHeartbeat() }
        verify(exactly = 0) { socket.close(any(), any()) }
        verify(exactly = 0) { client.onState(any()) }
    }

    @Test
    fun `lifecycle onMessage - drop by debounce triggers disconnect with error`() {
        val client = mockk<StreamClientListener>(relaxed = true)
        every { subs.forEach(any()) } answers
            {
                firstArg<(StreamClientListener) -> Unit>().invoke(client)
                Result.success(Unit)
            }
        every { aggregator.offer(any()) } returns false
        every { socket.close(any(), any()) } returns Result.success(Unit)

        val f =
            StreamSocketSession::class.java.getDeclaredField("eventListener").apply {
                isAccessible = true
            }
        val listener = f.get(session) as StreamWebSocketListener

        listener.onMessage("""{"bad":"msg"}""")

        verify { socket.close(any(), any()) }
        verify { client.onState(any<StreamConnectionState.Disconnected>()) }
        verify { health.stop() }
        verify { aggregator.stop() }
    }

    @Test
    fun `lifecycle onClosed 1000 emits Manual and cleans up`() {
        val client = mockk<StreamClientListener>(relaxed = true)
        every { subs.forEach(any()) } answers
            {
                firstArg<(StreamClientListener) -> Unit>().invoke(client)
                Result.success(Unit)
            }
        every { socket.close(any(), any()) } returns Result.success(Unit)

        val f =
            StreamSocketSession::class.java.getDeclaredField("eventListener").apply {
                isAccessible = true
            }
        val listener = f.get(session) as StreamWebSocketListener

        listener.onClosed(1000, "bye")

        verify { client.onState(StreamConnectionState.Disconnected()) }
        verify { health.stop() }
        verify { aggregator.stop() }
    }

    @Test
    fun `lifecycle onClosed non-1000 emits Error and cleans up`() {
        val client = mockk<StreamClientListener>(relaxed = true)
        every { subs.forEach(any()) } answers
            {
                firstArg<(StreamClientListener) -> Unit>().invoke(client)
                Result.success(Unit)
            }

        val f =
            StreamSocketSession::class.java.getDeclaredField("eventListener").apply {
                isAccessible = true
            }
        val listener = f.get(session) as StreamWebSocketListener

        listener.onClosed(1006, "abnormal")

        verify { client.onState(ofType<StreamConnectionState.Disconnected>()) }
        verify { health.stop() }
        verify { aggregator.stop() }
    }

    @Test
    fun `lifecycle onClosed suppressed when closingByUs is true`() {
        val client = mockk<StreamClientListener>(relaxed = true)
        every { subs.forEach(any()) } answers
            {
                firstArg<(StreamClientListener) -> Unit>().invoke(client)
                Result.success(Unit)
            }

        val flag =
            StreamSocketSession::class.java.getDeclaredField("closingByUs").apply {
                isAccessible = true
            }
        (flag.get(session) as java.util.concurrent.atomic.AtomicBoolean).set(true)

        val f =
            StreamSocketSession::class.java.getDeclaredField("eventListener").apply {
                isAccessible = true
            }
        val listener = f.get(session) as StreamWebSocketListener

        listener.onClosed(1006, "server-closed")

        verify(exactly = 0) { client.onState(any()) }
        verify { health.stop() }
        verify { aggregator.stop() }
    }

    @Test
    fun `disconnect with error emits Disconnected_Error and closes`() {
        val client = mockk<StreamClientListener>(relaxed = true)
        every { subs.forEach(any()) } answers
            {
                firstArg<(StreamClientListener) -> Unit>().invoke(client)
                Result.success(Unit)
            }
        every { socket.close(any(), any()) } returns Result.success(Unit)

        val boom = IllegalStateException("x")
        val res = session.disconnect(boom)

        assertTrue(res.isSuccess)
        verify { client.onState(ofType<StreamConnectionState.Disconnected>()) }
        verify { socket.close(any(), any()) }
        verify { health.stop() }
        verify { aggregator.stop() }
    }

    @Test
    fun `disconnect returns failure if close fails but still cleans up`() {
        val client = mockk<StreamClientListener>(relaxed = true)
        every { subs.forEach(any()) } answers
            {
                firstArg<(StreamClientListener) -> Unit>().invoke(client)
                Result.success(Unit)
            }
        every { socket.close(any(), any()) } returns Result.failure(RuntimeException("close fail"))

        val res = session.disconnect()

        assertTrue(res.isFailure)
        verify { client.onState(StreamConnectionState.Disconnected()) }
        verify { health.stop() }
        verify { aggregator.stop() }
    }

    @Test
    fun `connect fails when handshake subscribe fails - no open`() = runTest {
        val boom = RuntimeException("handshake sub failed")

        every { socket.subscribe(any<StreamWebSocketListener>(), any()) } returns
            Result.failure(boom)
        every { socket.open(config) } answers
            {
                error("open() must not be called when handshake subscribe fails")
            }

        val result = session.connect(connectUserData())

        assertTrue(result.isFailure)
        verify(exactly = 0) { socket.subscribe(any<StreamWebSocketListener>()) }
        verify(exactly = 1) { socket.subscribe(any<StreamWebSocketListener>(), any()) }
        verify(exactly = 0) { socket.open(any()) }
        verify { subs.forEach(any()) } // Opening + Disconnected.Error dispatched
    }

    @Test
    fun `connect returns failure when open fails - no health start, no auth send`() = runTest {
        val handshakeSub = mockk<StreamSubscription>(relaxed = true)

        every { socket.subscribe(any<StreamWebSocketListener>(), any()) } returns
            Result.success(handshakeSub)

        val boom = RuntimeException("open failed")
        every { socket.open(config) } returns Result.failure(boom)

        val result = session.connect(connectUserData())

        assertTrue(result.isFailure)
        verify(exactly = 0) { socket.subscribe(any<StreamWebSocketListener>()) }
        verify(exactly = 1) { socket.subscribe(any<StreamWebSocketListener>(), any()) }
        verify(exactly = 1) { socket.open(config) }
        verify(exactly = 0) { socket.send(any<String>()) }
        verify(exactly = 0) { health.start() }
        verify { subs.forEach(any()) } // Opening + Disconnected.Error
    }

    @Test
    fun `handshake onOpen non-101 causes failure - no auth send`() = runTest {
        val handshakeSub = mockk<StreamSubscription>(relaxed = true)

        var hsListener: StreamWebSocketListener? = null

        every { socket.subscribe(any<StreamWebSocketListener>(), any()) } answers
            {
                hsListener = firstArg()
                Result.success(handshakeSub)
            }
        every { socket.open(config) } answers
            {
                val badResp =
                    Response.Builder()
                        .request(Request.Builder().url("https://x").build())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .build()
                hsListener!!.onOpen(badResp)
                Result.success(Unit)
            }

        val result = session.connect(connectUserData())

        assertTrue(result.isFailure)
        verify(exactly = 1) { socket.open(config) }
        verify(exactly = 0) { parser.serialize(any<StreamCompositeSerializationEvent<Unit>>()) }
        verify(exactly = 0) { socket.send(any<String>()) }
        verify(exactly = 0) { health.start() }
        verify(atLeast = 1) { subs.forEach(any()) } // Opening + Disconnected.Error
    }

    @Test
    fun `handshake onOpen 101 but auth serialize fails - connect fails`() = runTest {
        val handshakeSub = mockk<StreamSubscription>(relaxed = true)

        var hsListener: StreamWebSocketListener? = null

        every { socket.subscribe(any<StreamWebSocketListener>(), any()) } answers
            {
                hsListener = firstArg()
                Result.success(handshakeSub)
            }
        every { socket.open(config) } answers
            {
                val okResp =
                    Response.Builder()
                        .request(Request.Builder().url("https://x").build())
                        .protocol(Protocol.HTTP_1_1)
                        .code(101)
                        .message("OK")
                        .build()
                hsListener!!.onOpen(okResp)
                Result.success(Unit)
            }
        every { parser.serialize(any<StreamCompositeSerializationEvent<Unit>>()) } returns
            Result.failure(IllegalStateException("ser fail"))

        val result = session.connect(connectUserData())

        assertTrue(result.isFailure)
        verify(exactly = 1) { socket.open(config) }
        verify(exactly = 1) { parser.serialize(any<StreamCompositeSerializationEvent<Unit>>()) }
        verify(exactly = 0) { socket.send(any<String>()) }
        verify(exactly = 0) { health.start() }
        verify(atLeast = 1) { subs.forEach(any()) } // Opening + Authenticating + Disconnected.Error
    }

    @Test
    fun `connect fails when handshake subscribe fails - no open, no event listener`() = runTest {
        every { socket.subscribe(any<StreamWebSocketListener>(), any()) } returns
            Result.failure(RuntimeException("handshake sub failed"))

        val result = session.connect(connectUserData())

        assertTrue(result.isFailure)
        verify(exactly = 0) { socket.subscribe(any<StreamWebSocketListener>()) }
        verify(exactly = 1) { socket.subscribe(any<StreamWebSocketListener>(), any()) }
        verify(exactly = 0) { socket.open(any()) }
        verify(exactly = 0) { socket.send(any<String>()) }
        verify(exactly = 0) { health.start() }
        verify(atLeast = 1) { subs.forEach(any()) }
    }

    @Test
    fun `connect fails when open fails - no health start, no auth send`() = runTest {
        every { socket.subscribe(any<StreamWebSocketListener>(), any()) } returns
            Result.success(mockk(relaxed = true))
        every { socket.open(config) } returns Result.failure(RuntimeException("open failed"))

        val result = session.connect(connectUserData())

        assertTrue(result.isFailure)
        verify(exactly = 0) { socket.subscribe(any<StreamWebSocketListener>()) }
        verify(exactly = 1) { socket.subscribe(any<StreamWebSocketListener>(), any()) }
        verify(exactly = 1) { socket.open(config) }
        verify(exactly = 0) { socket.send(any<String>()) }
        verify(exactly = 0) { health.start() }
        verify(atLeast = 1) { subs.forEach(any()) }
    }

    @Test
    fun `connect cancellation invokes cleanup - cancels subs, closes socket, stops processors`() =
        runTest {
            val sub = mockk<StreamSubscription>(relaxed = true)

            every { socket.subscribe(any<StreamWebSocketListener>(), any()) } returns
                Result.success(sub)
            every { socket.open(config) } returns Result.success(Unit)
            every { socket.close(any(), any()) } returns Result.success(Unit)

            val job = async { session.connect(connectUserData()) }

            advanceUntilIdle()
            verify { socket.subscribe(any<StreamWebSocketListener>(), any()) }

            job.cancelAndJoin()
            advanceUntilIdle()

            verify(atLeast = 1) { sub.cancel() }
            verify { socket.close(any(), any()) }
            verify { health.stop() }
            verify { aggregator.stop() }
        }

    @Test
    fun `onHeartbeat sends serialized health-check when already connected`() = runTest {
        var heartbeatCb: (suspend () -> Unit)? = null
        every { health.onHeartbeat(any()) } answers { heartbeatCb = arg(0) }
        every { health.onUnhealthy(any()) } just Runs

        every { socket.subscribe(any<StreamWebSocketListener>(), any()) } returns
            Result.success(mockk(relaxed = true))
        every { socket.subscribe(any<StreamWebSocketListener>()) } returns
            Result.success(mockk(relaxed = true))
        every { socket.open(config) } returns Result.success(Unit)
        every { socket.close(any(), any()) } returns Result.success(Unit)

        val job = async {
            session.connect(
                ConnectUserData(
                    userId = "user-1",
                    token = "tok",
                    image = null,
                    invisible = false,
                    language = null,
                    name = null,
                    custom = emptyMap(),
                )
            )
        }
        advanceUntilIdle()
        val cb = requireNotNull(heartbeatCb) { "Heartbeat callback not registered" }

        val connectedEvt = mockk<StreamClientConnectedEvent>(relaxed = true)
        every { connectedEvt.copy() } returns connectedEvt
        session.javaClass.getDeclaredField("streamClientConnectedEvent").apply {
            isAccessible = true
            set(session, connectedEvt)
        }

        every {
            parser.serialize(
                match<StreamCompositeSerializationEvent<Unit>> { it.core === connectedEvt }
            )
        } returns Result.success("HEALTH_JSON")
        every { socket.send("HEALTH_JSON") } returns Result.success("Unit")

        cb.invoke()

        verify(exactly = 1) {
            parser.serialize(
                match<StreamCompositeSerializationEvent<Unit>> { it.core === connectedEvt }
            )
        }
        verify(exactly = 1) { socket.send("HEALTH_JSON") }

        job.cancelAndJoin()
    }

    @Test
    fun `onHeartbeat does nothing when connected event is null (no serialize, no send)`() =
        runTest {
            var heartbeatCb: (suspend () -> Unit)? = null
            every { health.onHeartbeat(any()) } answers { heartbeatCb = arg(0) }
            every { health.onUnhealthy(any()) } just Runs

            every { socket.subscribe(any<StreamWebSocketListener>(), any()) } returns
                Result.success(mockk(relaxed = true))
            every { socket.subscribe(any<StreamWebSocketListener>()) } returns
                Result.success(mockk(relaxed = true))
            every { socket.open(config) } returns Result.success(Unit)
            every { socket.close(any(), any()) } returns Result.success(Unit)

            val job = async {
                session.connect(
                    ConnectUserData(
                        userId = "user-1",
                        token = "tok",
                        image = null,
                        invisible = false,
                        language = null,
                        name = null,
                        custom = emptyMap(),
                    )
                )
            }
            advanceUntilIdle()

            val cb = requireNotNull(heartbeatCb) { "Heartbeat callback not registered" }

            cb.invoke()

            verify(exactly = 0) { parser.serialize(any<StreamCompositeSerializationEvent<Unit>>()) }
            verify(exactly = 0) { socket.send(any<String>()) }

            job.cancelAndJoin()
        }

    @Test
    fun `onUnhealthy triggers disconnect - notifies error, closes socket, cancels subs, stops processors`() =
        runTest {
            var unhealthyCb: (suspend () -> Unit)? = null
            every { health.onHeartbeat(any()) } just Runs
            every { health.onUnhealthy(any()) } answers { unhealthyCb = arg(0) }

            val emittedStates = mutableListOf<StreamConnectionState>()
            every { subs.forEach(any()) } answers
                {
                    val consumer = arg<(StreamClientListener) -> Unit>(0)
                    val listener =
                        object : StreamClientListener {
                            override fun onState(state: StreamConnectionState) {
                                emittedStates += state
                            }

                            override fun onEvent(event: Any) {}
                        }
                    consumer(listener)
                    Result.success(Unit)
                }

            val hsSub = mockk<StreamSubscription>(relaxed = true)
            every { socket.subscribe(any<StreamWebSocketListener>(), any()) } returns
                Result.success(hsSub)
            every { socket.open(config) } returns Result.success(Unit)
            every { socket.close(any(), any()) } returns Result.success(Unit)

            val job = async {
                session.connect(
                    ConnectUserData(
                        userId = "user-1",
                        token = "tok",
                        image = null,
                        invisible = false,
                        language = null,
                        name = null,
                        custom = emptyMap(),
                    )
                )
            }
            advanceUntilIdle()
            val cb = requireNotNull(unhealthyCb) { "Unhealthy callback not registered" }

            cb.invoke()

            verify(exactly = 1) { socket.close(any(), any()) }
            verify(exactly = 2) { hsSub.cancel() }
            verify(exactly = 1) { health.stop() }
            verify(exactly = 1) { aggregator.stop() }
            assertTrue(emittedStates.any { it is StreamConnectionState.Disconnected })

            job.cancelAndJoin()
        }

    @Test
    fun `onEvent forwards non-health events, ignores health, and emits Disconnected_Error on connection error`() =
        runTest {
            var onEventCb: (suspend (Any) -> Unit)? = null
            every { aggregator.onEvent(any()) } answers { onEventCb = arg(0) }
            every { health.onHeartbeat(any()) } just Runs
            every { health.onUnhealthy(any()) } just Runs

            val seenEvents = mutableListOf<Any>()
            val seenStates = mutableListOf<StreamConnectionState>()
            every { subs.forEach(any()) } answers
                {
                    val consumer = arg<(StreamClientListener) -> Unit>(0)
                    val listener =
                        object : StreamClientListener {
                            override fun onState(state: StreamConnectionState) {
                                seenStates += state
                            }

                            override fun onEvent(event: Any) {
                                seenEvents += event
                            }
                        }
                    consumer(listener)
                    Result.success(Unit)
                }

            every { socket.subscribe(any<StreamWebSocketListener>()) } returns
                Result.success(mockk(relaxed = true))
            every { socket.subscribe(any<StreamWebSocketListener>(), any()) } returns
                Result.success(mockk(relaxed = true))
            every { socket.open(config) } returns Result.success(Unit)
            every { socket.close(any(), any()) } returns Result.success(Unit)

            val normalEvent = mockk<StreamClientWsEvent>(relaxed = true)
            val healthEvent = mockk<StreamHealthCheckEvent>(relaxed = true)
            val errorEvent =
                mockk<StreamClientConnectionErrorEvent>(relaxed = true).also {
                    every { it.error } returns mockk(relaxed = true)
                }

            val job = async {
                session.connect(
                    ConnectUserData(
                        userId = "user-1",
                        token = "tok",
                        image = null,
                        invisible = false,
                        language = null,
                        name = null,
                        custom = emptyMap(),
                    )
                )
            }
            advanceUntilIdle()

            val cb = requireNotNull(onEventCb) { "onEvent not registered" }
            // Simulate individual event delivery (low traffic path)
            cb.invoke(StreamCompositeSerializationEvent.internal<Unit>(normalEvent))
            cb.invoke(StreamCompositeSerializationEvent.internal<Unit>(healthEvent))
            cb.invoke(StreamCompositeSerializationEvent.internal<Unit>(errorEvent))
            advanceUntilIdle()

            // normalEvent + errorEvent dispatched; healthEvent filtered
            assertEquals(2, seenEvents.size)
            assertTrue(seenEvents.contains(normalEvent))
            assertTrue(seenEvents.contains(errorEvent))
            assertTrue(seenStates.any { it is StreamConnectionState.Disconnected })

            job.cancelAndJoin()
        }

    @Test
    fun `onEvent aggregated - core events handled individually, product events grouped`() =
        runTest {
            var onEventCb: (suspend (Any) -> Unit)? = null
            every { aggregator.onEvent(any()) } answers { onEventCb = arg(0) }
            every { health.onHeartbeat(any()) } just Runs
            every { health.onUnhealthy(any()) } just Runs

            val seenEvents = mutableListOf<Any>()
            val seenStates = mutableListOf<StreamConnectionState>()
            every { subs.forEach(any()) } answers
                {
                    val consumer = arg<(StreamClientListener) -> Unit>(0)
                    val listener =
                        object : StreamClientListener {
                            override fun onState(state: StreamConnectionState) {
                                seenStates += state
                            }

                            override fun onEvent(event: Any) {
                                seenEvents += event
                            }
                        }
                    consumer(listener)
                    Result.success(Unit)
                }

            every { socket.subscribe(any<StreamWebSocketListener>()) } returns
                Result.success(mockk(relaxed = true))
            every { socket.subscribe(any<StreamWebSocketListener>(), any()) } returns
                Result.success(mockk(relaxed = true))
            every { socket.open(config) } returns Result.success(Unit)
            every { socket.close(any(), any()) } returns Result.success(Unit)

            val errorEvent =
                mockk<StreamClientConnectionErrorEvent>(relaxed = true).also {
                    every { it.error } returns mockk(relaxed = true)
                }

            val job = async {
                session.connect(
                    ConnectUserData(
                        userId = "user-1",
                        token = "tok",
                        image = null,
                        invisible = false,
                        language = null,
                        name = null,
                        custom = emptyMap(),
                    )
                )
            }
            advanceUntilIdle()

            val cb = requireNotNull(onEventCb) { "onEvent not registered" }
            // Simulate aggregated event delivery (spike path)
            val aggregatedEvent =
                StreamAggregatedEvent(
                    listOf(
                        StreamCompositeSerializationEvent.internal<Unit>(errorEvent),
                        StreamCompositeSerializationEvent.external("product1"),
                        StreamCompositeSerializationEvent.external("product2"),
                    )
                )
            cb.invoke(aggregatedEvent)
            advanceUntilIdle()

            // Connection error causes Disconnected state
            assertTrue(seenStates.any { it is StreamConnectionState.Disconnected })
            // Core error event dispatched individually + product aggregated event dispatched
            assertTrue(seenEvents.any { it is StreamClientConnectionErrorEvent })
            val forwardedAggregate =
                seenEvents.filterIsInstance<StreamAggregatedEvent<*>>().single()
            // Product events preserved in arrival order, core events excluded
            assertEquals(listOf("product1", "product2"), forwardedAggregate.events)

            job.cancelAndJoin()
        }

    @Test
    fun `handshake onMessage Connected triggers success - starts health, emits Connected, cancels handshake sub`() =
        runTest {
            val seenStates = mutableListOf<StreamConnectionState>()
            every { subs.forEach(any()) } answers
                {
                    val consumer = arg<(StreamClientListener) -> Unit>(0)
                    val listener =
                        object : StreamClientListener {
                            override fun onState(state: StreamConnectionState) {
                                seenStates += state
                            }

                            override fun onEvent(event: Any) {
                                /* not needed */
                            }
                        }
                    consumer(listener)
                    Result.success(Unit)
                }

            val lifeSub = mockk<StreamSubscription>(relaxed = true)
            val hsSub = mockk<StreamSubscription>(relaxed = true)

            every { socket.subscribe(any<StreamWebSocketListener>()) } returns
                Result.success(lifeSub)

            var hsListener: StreamWebSocketListener? = null
            every { socket.subscribe(any<StreamWebSocketListener>(), any()) } answers
                {
                    hsListener = firstArg()
                    Result.success(hsSub)
                }

            every { socket.open(config) } answers
                {
                    val connectedEvent =
                        mockk<StreamClientConnectedEvent>(relaxed = true).also {
                            every { it.connectionId } returns "conn-xyz"
                        }
                    every { parser.deserialize("CONNECTED_JSON") } returns
                        Result.success(StreamCompositeSerializationEvent.internal(connectedEvent))
                    hsListener!!.onMessage("CONNECTED_JSON")
                    Result.success(Unit)
                }

            every { socket.close(any(), any()) } returns Result.success(Unit)
            every { socket.send(any<String>()) } returns Result.success("Unit")

            val res =
                async {
                        session.connect(
                            ConnectUserData(
                                userId = "user-123",
                                token = "tok",
                                image = null,
                                invisible = false,
                                language = null,
                                name = null,
                                custom = emptyMap(),
                            )
                        )
                    }
                    .await()

            assertTrue(res.isSuccess)
            verify { health.start() }
            verify { hsSub.cancel() }
            assertTrue(seenStates.any { it is StreamConnectionState.Connected })
            verify { socket.open(config) }
        }

    @Test
    fun `handshake onMessage ConnectionError triggers apiFailure - emits Disconnected_Error, cancels only handshake sub`() =
        runTest {
            val seenStates = mutableListOf<StreamConnectionState>()
            every { subs.forEach(any()) } answers
                {
                    val consumer = arg<(StreamClientListener) -> Unit>(0)
                    val listener =
                        object : StreamClientListener {
                            override fun onState(state: StreamConnectionState) {
                                seenStates += state
                            }

                            override fun onEvent(event: Any) {}
                        }
                    consumer(listener)
                    Result.success(Unit)
                }

            val lifeSub = mockk<StreamSubscription>(relaxed = true)
            val hsSub = mockk<StreamSubscription>(relaxed = true)
            every { socket.subscribe(any<StreamWebSocketListener>()) } returns
                Result.success(lifeSub)

            var hsListener: StreamWebSocketListener? = null
            every { socket.subscribe(any<StreamWebSocketListener>(), any()) } answers
                {
                    hsListener = firstArg()
                    Result.success(hsSub)
                }

            val errEvent = mockk<StreamClientConnectionErrorEvent>(relaxed = true)
            every { errEvent.error } returns mockk(relaxed = true)
            every { parser.deserialize("ERR_JSON") } returns
                Result.success(StreamCompositeSerializationEvent.internal(errEvent))

            every { socket.open(config) } answers
                {
                    hsListener!!.onMessage("ERR_JSON")
                    Result.success(Unit)
                }

            every { socket.close(any(), any()) } returns Result.success(Unit)
            every { socket.send(any<String>()) } returns Result.success("Unit")

            val result =
                async {
                        session.connect(
                            ConnectUserData(
                                userId = "user-err",
                                token = "tok",
                                image = null,
                                invisible = false,
                                language = null,
                                name = null,
                                custom = emptyMap(),
                            )
                        )
                    }
                    .await()

            assertTrue(result.isFailure)
            verify { hsSub.cancel() }
            verify(exactly = 0) { lifeSub.cancel() }
            verify(exactly = 0) { health.start() }
            assertTrue(seenStates.first() is StreamConnectionState.Connecting.Opening)
            assertTrue(seenStates.any { it is StreamConnectionState.Disconnected })
            verify { socket.open(config) }
        }

    @Test
    fun `handshake onFailure emits disconnected error, cancels subscriptions, and returns failure`() =
        runTest {
            val states = mutableListOf<StreamConnectionState>()
            every { subs.forEach(any()) } answers
                {
                    val consumer = arg<(StreamClientListener) -> Unit>(0)
                    val listener =
                        object : StreamClientListener {
                            override fun onState(state: StreamConnectionState) {
                                states += state
                            }

                            override fun onEvent(event: Any) {}
                        }
                    consumer(listener)
                    Result.success(Unit)
                }

            val handshakeSub = mockk<StreamSubscription>(relaxed = true)

            var handshakeListener: StreamWebSocketListener? = null
            every { socket.subscribe(any<StreamWebSocketListener>(), any()) } answers
                {
                    handshakeListener = firstArg()
                    Result.success(handshakeSub)
                }

            val apiError = mockk<StreamEndpointErrorData>(relaxed = true)
            every { json.fromJson(any(), StreamEndpointErrorData::class.java) } returns
                Result.success(apiError)

            every { socket.open(config) } returns Result.success(Unit)

            val job = async { session.connect(connectUserData()) }
            advanceUntilIdle()

            val cause = IllegalStateException("socket failure")
            val errorResponse =
                Response.Builder()
                    .request(Request.Builder().url("https://example.test/failure").build())
                    .protocol(Protocol.HTTP_1_1)
                    .code(500)
                    .message("Server Error")
                    .body("""{"error":"boom"}""".toResponseBody("application/json".toMediaType()))
                    .build()

            handshakeListener?.onFailure(cause, errorResponse)
                ?: error("Handshake listener not installed")

            advanceUntilIdle()

            val result = job.await()

            assertTrue(result.isFailure)
            val exception = result.exceptionOrNull()
            assertTrue(exception is StreamEndpointException)
            assertEquals(cause, (exception as StreamEndpointException).cause)
            assertTrue(exception.apiError === apiError)

            assertTrue(states.first() is StreamConnectionState.Connecting.Opening)
            val disconnected = states.filterIsInstance<StreamConnectionState.Disconnected>().last()
            assertTrue(disconnected.cause === exception)

            verify { handshakeSub.cancel() }
            verify(exactly = 0) { health.start() }
        }

    @Test
    fun `handshake onClosed emits disconnected error, cancels subscriptions, and returns failure`() =
        runTest {
            val states = mutableListOf<StreamConnectionState>()
            every { subs.forEach(any()) } answers
                {
                    val consumer = arg<(StreamClientListener) -> Unit>(0)
                    val listener =
                        object : StreamClientListener {
                            override fun onState(state: StreamConnectionState) {
                                states += state
                            }

                            override fun onEvent(event: Any) {}
                        }
                    consumer(listener)
                    Result.success(Unit)
                }

            val handshakeSub = mockk<StreamSubscription>(relaxed = true)

            var handshakeListener: StreamWebSocketListener? = null
            every { socket.subscribe(any<StreamWebSocketListener>(), any()) } answers
                {
                    handshakeListener = firstArg()
                    Result.success(handshakeSub)
                }

            every { socket.open(config) } returns Result.success(Unit)

            val job = async { session.connect(connectUserData()) }
            advanceUntilIdle()

            handshakeListener?.onClosed(1006, "server closed")
                ?: error("Handshake listener not installed")

            advanceUntilIdle()

            val result = job.await()

            assertTrue(result.isFailure)
            val exception = result.exceptionOrNull()
            assertTrue(exception is IOException)

            assertTrue(states.first() is StreamConnectionState.Connecting.Opening)
            val disconnected = states.filterIsInstance<StreamConnectionState.Disconnected>().last()
            assertTrue(disconnected.cause === exception)

            verify { handshakeSub.cancel() }
            verify(exactly = 0) { health.start() }
        }

    @Test
    fun `connect fails when handshake subscribe fails - emits disconnected, no open`() = runTest {
        val states = mutableListOf<StreamConnectionState>()
        every { subs.forEach(any()) } answers
            {
                val consumer = arg<(StreamClientListener) -> Unit>(0)
                val listener =
                    object : StreamClientListener {
                        override fun onState(state: StreamConnectionState) {
                            states += state
                        }

                        override fun onEvent(event: Any) {}
                    }
                consumer(listener)
                Result.success(Unit)
            }

        val boom = RuntimeException("hs-subscribe failed")
        every { socket.subscribe(any<StreamWebSocketListener>(), any()) } returns
            Result.failure(boom)

        every { socket.open(any()) } answers
            {
                throw IllegalStateException(
                    "open() must not be called when handshake subscribe fails"
                )
            }

        val result =
            async {
                    session.connect(
                        ConnectUserData(
                            userId = "user-hs-fail",
                            token = "tok",
                            image = null,
                            invisible = false,
                            language = null,
                            name = null,
                            custom = emptyMap(),
                        )
                    )
                }
                .await()

        assertTrue(result.isFailure)
        verify { socket.subscribe(any<StreamWebSocketListener>(), any()) }
        verify(exactly = 0) { socket.open(any()) }
        verify(exactly = 0) { health.start() }
        assertTrue(states.first() is StreamConnectionState.Connecting.Opening)
        assertTrue(states.any { it is StreamConnectionState.Disconnected })
    }

    @Test
    fun `handshake onMessage deserialize failure triggers failure - cancels both subs, emits Disconnected_Error`() =
        runTest {
            // Capture state emissions
            val states = mutableListOf<StreamConnectionState>()
            every { subs.forEach(any()) } answers
                {
                    val consumer = arg<(StreamClientListener) -> Unit>(0)
                    val listener =
                        object : StreamClientListener {
                            override fun onState(state: StreamConnectionState) {
                                states += state
                            }

                            override fun onEvent(event: Any) {}
                        }
                    consumer(listener)
                    Result.success(Unit)
                }

            // Handshake subscription captured so we can deliver a message to it
            val hsSub = mockk<StreamSubscription>(relaxed = true)
            var hsListener: StreamWebSocketListener? = null

            // Lifecycle subscribe succeeds
            every { socket.subscribe(any<StreamWebSocketListener>()) } returns
                Result.success(mockk(relaxed = true))

            // Handshake subscribe captures listener
            every { socket.subscribe(any<StreamWebSocketListener>(), any()) } answers
                {
                    hsListener = firstArg()
                    Result.success(hsSub)
                }

            // Parser fails to deserialize the handshake payload
            every { parser.deserialize("BAD_JSON") } returns
                Result.failure(RuntimeException("parse fail"))

            // When open is called, simulate server sending the bad handshake payload
            every { socket.open(config) } answers
                {
                    hsListener!!.onMessage("BAD_JSON")
                    Result.success(Unit)
                }

            every { socket.close(any(), any()) } returns Result.success(Unit)

            val result =
                async {
                        session.connect(
                            ConnectUserData(
                                userId = "user-bad-json",
                                token = "tok",
                                image = null,
                                invisible = false,
                                language = null,
                                name = null,
                                custom = emptyMap(),
                            )
                        )
                    }
                    .await()

            // connect() fails due to deserialize error
            assertTrue(result.isFailure)

            // handshake sub is cancelled on failure
            verify { hsSub.cancel() }

            // Health must NOT start on failure
            verify(exactly = 0) { health.start() }

            // States include Opening and Disconnected
            assertTrue(states.first() is StreamConnectionState.Connecting.Opening)
            assertTrue(states.any { it is StreamConnectionState.Disconnected })

            // Open was invoked as part of the handshake path
            verify { socket.open(config) }
        }

    @Test
    fun `onOpen 101 serializes auth and sends it`() = runTest {
        val lifeSub = mockk<StreamSubscription>(relaxed = true)
        val hsSub = mockk<StreamSubscription>(relaxed = true)

        every { socket.subscribe(any<StreamWebSocketListener>()) } returns Result.success(lifeSub)

        var hsListener: StreamWebSocketListener? = null
        every { socket.subscribe(any<StreamWebSocketListener>(), any()) } answers
            {
                hsListener = firstArg()
                Result.success(hsSub)
            }

        every { parser.serialize(any<StreamCompositeSerializationEvent<Unit>>()) } returns
            Result.success("AUTH_PAYLOAD")
        every { socket.send("AUTH_PAYLOAD") } returns Result.success("Unit")
        every { socket.close(any(), any()) } returns Result.success(Unit)

        every { socket.open(config) } answers
            {
                val resp =
                    Response.Builder()
                        .request(Request.Builder().url("https://example.test").build())
                        .protocol(Protocol.HTTP_1_1)
                        .code(101)
                        .message("OK")
                        .build()
                hsListener?.onOpen(resp) ?: error("Handshake listener not installed")
                Result.success(Unit)
            }

        val job = async { session.connect(connectUserData()) }

        advanceUntilIdle()

        verify(exactly = 1) { parser.serialize(any<StreamCompositeSerializationEvent<Unit>>()) }
        verify(exactly = 1) { socket.send("AUTH_PAYLOAD") }

        job.cancel()
    }

    @Test
    fun `handshake onClosed triggers connect failure with IOException`() =
        runTest(timeout = 1.seconds) {
            val result = testHandshakeFailure { hsListener, _ ->
                hsListener.onClosed(12345, "Closed because yes")
            }

            // Verify that the failure contains an IOException with the expected message
            val exception = result.exceptionOrNull()
            assertTrue(
                "Expected IOException but got ${exception?.javaClass?.simpleName}",
                exception is IOException,
            )
        }

    private suspend fun testHandshakeFailure(
        triggerFailure: (StreamWebSocketListener, StreamSubscription) -> Unit
    ): Result<StreamConnectionState.Connected> {
        val seenStates = mutableListOf<StreamConnectionState>()
        every { subs.forEach(any()) } answers
            {
                val consumer = arg<(StreamClientListener) -> Unit>(0)
                val listener =
                    object : StreamClientListener {
                        override fun onState(state: StreamConnectionState) {
                            seenStates += state
                        }

                        override fun onEvent(event: Any) {}
                    }
                consumer(listener)
                Result.success(Unit)
            }

        val lifeSub = mockk<StreamSubscription>(relaxed = true)
        val hsSub = mockk<StreamSubscription>(relaxed = true)

        every { socket.subscribe(any<StreamWebSocketListener>()) } returns Result.success(lifeSub)

        var hsListener: StreamWebSocketListener? = null
        every { socket.subscribe(any<StreamWebSocketListener>(), any()) } answers
            {
                hsListener = firstArg()
                Result.success(hsSub)
            }

        every { socket.open(config) } answers
            {
                val listener = hsListener ?: error("Handshake listener not installed")
                triggerFailure(listener, hsSub)
                Result.success(Unit)
            }

        every { socket.close() } returns Result.success(Unit)

        val result = session.connect(connectUserData())

        assertTrue(result.isFailure)

        // Verify that the handshake subscription was cancelled
        verify { hsSub.cancel() }

        // Verify that proper connection states were emitted
        assertTrue(seenStates.first() is StreamConnectionState.Connecting.Opening)
        assertTrue(seenStates.any { it is StreamConnectionState.Disconnected })

        // Verify no health monitoring started
        verify(exactly = 0) { health.start() }

        return result
    }

    @Test
    fun `handshake buffers non-auth message and replays it exactly once after eventListener installed`() =
        runTest {
            val offeredMessages = mutableListOf<String>()
            every { aggregator.offer(any()) } answers
                {
                    offeredMessages.add(firstArg())
                    true
                }

            every { health.onHeartbeat(any()) } just Runs
            every { health.onUnhealthy(any()) } just Runs
            every { aggregator.onEvent(any()) } just Runs

            val hsSub = mockk<StreamSubscription>(relaxed = true)
            val eventSub = mockk<StreamSubscription>(relaxed = true)
            var hsListener: StreamWebSocketListener? = null
            var eventListenerInstalled = false

            every { socket.subscribe(any<StreamWebSocketListener>(), any()) } answers
                {
                    hsListener = firstArg()
                    Result.success(hsSub)
                }
            every { socket.subscribe(any<StreamWebSocketListener>()) } answers
                {
                    eventListenerInstalled = true
                    Result.success(eventSub)
                }

            val connectedEvt =
                mockk<StreamClientConnectedEvent>(relaxed = true).also {
                    every { it.connectionId } returns "conn-1"
                }

            val productEvent = mockk<StreamClientWsEvent>(relaxed = true)

            every { parser.deserialize(any()) } answers
                {
                    val msg = firstArg<String>()
                    when (msg) {
                        "PRODUCT_EVENT" ->
                            Result.success(StreamCompositeSerializationEvent.internal(productEvent))
                        "CONNECTED_JSON" ->
                            Result.success(StreamCompositeSerializationEvent.internal(connectedEvt))
                        else -> Result.failure(RuntimeException("unknown"))
                    }
                }

            every { socket.open(config) } answers
                {
                    // Product event arrives BEFORE auth response — must be buffered, not batched
                    assertFalse(eventListenerInstalled)
                    hsListener!!.onMessage("PRODUCT_EVENT")
                    // Nothing should be offered to batcher during handshake
                    assertTrue(offeredMessages.isEmpty())

                    // Auth response completes handshake → triggers eventListener subscribe + replay
                    hsListener!!.onMessage("CONNECTED_JSON")
                    Result.success(Unit)
                }

            every { socket.close(any(), any()) } returns Result.success(Unit)
            every { socket.send(any<String>()) } returns Result.success("Unit")

            val result = async { session.connect(connectUserData()) }.await()

            assertTrue(result.isSuccess)
            // eventListener must be installed before replay
            assertTrue(eventListenerInstalled)
            // Buffered message replayed exactly once through batcher
            assertEquals(1, offeredMessages.count { it == "PRODUCT_EVENT" })
            // No other messages leaked to batcher (connection.ok is NOT replayed)
            assertEquals(1, offeredMessages.size)
            verify { health.start() }
        }

    @Test
    fun `handshake acknowledges heartbeat for all messages including non-auth`() = runTest {
        every { health.onHeartbeat(any()) } just Runs
        every { health.onUnhealthy(any()) } just Runs
        every { aggregator.onEvent(any()) } just Runs

        var hsListener: StreamWebSocketListener? = null
        every { socket.subscribe(any<StreamWebSocketListener>(), any()) } answers
            {
                hsListener = firstArg()
                Result.success(mockk(relaxed = true))
            }
        every { socket.open(config) } returns Result.success(Unit)
        every { socket.close(any(), any()) } returns Result.success(Unit)

        // Non-auth event that won't match
        every { parser.deserialize("SOME_EVENT") } returns
            Result.success(
                StreamCompositeSerializationEvent.internal(
                    mockk<StreamClientWsEvent>(relaxed = true)
                )
            )

        val job = async { session.connect(connectUserData()) }
        advanceUntilIdle()

        hsListener!!.onMessage("SOME_EVENT")

        verify { health.acknowledgeHeartbeat() }
        job.cancelAndJoin()
    }

    @Test
    fun `connect fails when eventListener subscribe fails after handshake`() = runTest {
        every { health.onHeartbeat(any()) } just Runs
        every { health.onUnhealthy(any()) } just Runs
        every { aggregator.onEvent(any()) } just Runs

        val hsSub = mockk<StreamSubscription>(relaxed = true)
        var hsListener: StreamWebSocketListener? = null

        every { socket.subscribe(any<StreamWebSocketListener>(), any()) } answers
            {
                hsListener = firstArg()
                Result.success(hsSub)
            }
        // eventListener subscribe fails
        every { socket.subscribe(any<StreamWebSocketListener>()) } returns
            Result.failure(RuntimeException("event sub failed"))
        every { socket.close(any(), any()) } returns Result.success(Unit)

        val connectedEvt =
            mockk<StreamClientConnectedEvent>(relaxed = true).also {
                every { it.connectionId } returns "conn-1"
            }
        every { parser.deserialize("OK") } returns
            Result.success(StreamCompositeSerializationEvent.internal(connectedEvt))

        every { socket.open(config) } answers
            {
                hsListener!!.onMessage("OK")
                Result.success(Unit)
            }

        val result = async { session.connect(connectUserData()) }.await()

        assertTrue(result.isFailure)
        // Should tear down instead of continuing
        verify { socket.close(any(), any()) }
        verify(exactly = 0) { health.start() }
    }

    @Test
    fun `connect fails when buffered message replay fails`() = runTest {
        every { health.onHeartbeat(any()) } just Runs
        every { health.onUnhealthy(any()) } just Runs
        every { aggregator.onEvent(any()) } just Runs
        every { aggregator.offer(any()) } returns false // replay will fail

        val hsSub = mockk<StreamSubscription>(relaxed = true)
        val eventSub = mockk<StreamSubscription>(relaxed = true)
        var hsListener: StreamWebSocketListener? = null

        every { socket.subscribe(any<StreamWebSocketListener>(), any()) } answers
            {
                hsListener = firstArg()
                Result.success(hsSub)
            }
        every { socket.subscribe(any<StreamWebSocketListener>()) } returns Result.success(eventSub)
        every { socket.close(any(), any()) } returns Result.success(Unit)

        val productEvt = mockk<StreamClientWsEvent>(relaxed = true)
        val connectedEvt =
            mockk<StreamClientConnectedEvent>(relaxed = true).also {
                every { it.connectionId } returns "conn-1"
            }
        every { parser.deserialize("BUFFERED") } returns
            Result.success(StreamCompositeSerializationEvent.internal(productEvt))
        every { parser.deserialize("OK") } returns
            Result.success(StreamCompositeSerializationEvent.internal(connectedEvt))

        every { socket.open(config) } answers
            {
                hsListener!!.onMessage("BUFFERED") // gets buffered
                hsListener!!.onMessage("OK") // triggers success → replay fails
                Result.success(Unit)
            }

        val result = async { session.connect(connectUserData()) }.await()

        assertTrue(result.isFailure)
        verify { socket.close(any(), any()) }
        verify(exactly = 0) { health.start() }
    }

    private fun connectUserData(): ConnectUserData =
        ConnectUserData("u", "t", null, null, false, null, emptyMap())

    private fun sessionWith(logger: StreamLogger) =
        StreamSocketSession(
            logger = logger,
            config = config,
            internalSocket = socket,
            jsonSerialization = json,
            eventParser = parser,
            healthMonitor = health,
            aggregator = aggregator,
            subscriptionManager = subs,
            products = listOf("feeds"),
        )

    @Test
    fun `lifecycle onMessage does not log the message contents`() {
        val recordingLogger = RecordingLogger()
        val session = sessionWith(recordingLogger)
        every { aggregator.offer(any()) } returns true
        val listener =
            StreamSocketSession::class.java.getDeclaredField("eventListener").let {
                it.isAccessible = true
                it.get(session) as StreamWebSocketListener
            }

        listener.onMessage("""{"text":"distinctive-payload-text"}""")

        assertTrue(recordingLogger.messages.isNotEmpty())
        assertFalse(recordingLogger.messages.any { it.contains("distinctive-payload-text") })
    }

    @Test
    fun `handshake and event dispatch do not log message or event contents`() = runTest {
        val recordingLogger = RecordingLogger()
        val session = sessionWith(recordingLogger)
        var onEventCb: (suspend (Any) -> Unit)? = null
        every { aggregator.onEvent(any()) } answers { onEventCb = arg(0) }
        var heartbeat: (suspend () -> Unit)? = null
        every { health.onHeartbeat(any()) } answers { heartbeat = firstArg() }
        every { socket.subscribe(any<StreamWebSocketListener>()) } returns
            Result.success(mockk(relaxed = true))
        var hsListener: StreamWebSocketListener? = null
        every { socket.subscribe(any<StreamWebSocketListener>(), any()) } answers
            {
                hsListener = firstArg()
                Result.success(mockk(relaxed = true))
            }
        val connectedJson = """{"type":"connection.ok","me":"distinctive-payload-text"}"""
        val connectedEvent =
            mockk<StreamClientConnectedEvent>(relaxed = true).also {
                every { it.connectionId } returns "conn-xyz"
                every { it.copy() } returns it
                every { it.toString() } returns "distinctive-connected-event"
            }
        every { parser.deserialize(connectedJson) } returns
            Result.success(StreamCompositeSerializationEvent.internal(connectedEvent))
        every { socket.open(config) } answers
            {
                hsListener!!.onMessage(connectedJson)
                Result.success(Unit)
            }
        every { parser.serialize(any()) } returns Result.success("{}")
        every { socket.send(any<String>()) } returns Result.success("Unit")

        val res = session.connect(ConnectUserData(userId = "user-123", token = "tok"))
        assertTrue(res.isSuccess)

        requireNotNull(heartbeat).invoke()
        val event =
            mockk<StreamClientWsEvent>(relaxed = true).also {
                every { it.toString() } returns "distinctive-individual-event"
            }
        requireNotNull(onEventCb).invoke(StreamCompositeSerializationEvent.internal<Unit>(event))

        val logged = recordingLogger.messages
        assertTrue(logged.any { it.contains("(${connectedJson.length} chars)") })
        assertTrue(logged.any { it.contains("[onInterval] Socket health check sending") })
        assertTrue(logged.any { it.contains("[onEvent] Individual event") })
        assertFalse(logged.any { it.contains("distinctive-payload-text") })
        assertFalse(logged.any { it.contains("distinctive-connected-event") })
        assertFalse(logged.any { it.contains("distinctive-individual-event") })
    }

    @Test
    fun `handshake deserialization failure keeps the parser message out of logs and state`() =
        runTest {
            val recordingLogger = RecordingLogger()
            val session = sessionWith(recordingLogger)
            val states = mutableListOf<StreamConnectionState>()
            every { subs.forEach(any()) } answers
                {
                    val block = firstArg<(StreamClientListener) -> Unit>()
                    val l = mockk<StreamClientListener>(relaxed = true)
                    every { l.onState(any()) } answers
                        {
                            states += firstArg<StreamConnectionState>()
                        }
                    block(l)
                    Result.success(Unit)
                }
            every { socket.subscribe(any<StreamWebSocketListener>()) } returns
                Result.success(mockk(relaxed = true))
            var hsListener: StreamWebSocketListener? = null
            every { socket.subscribe(any<StreamWebSocketListener>(), any()) } answers
                {
                    hsListener = firstArg()
                    Result.success(mockk(relaxed = true))
                }
            val badJson = """{"type":"connection.ok","me":"distinctive-payload-fragment"}"""
            val parserError =
                IllegalArgumentException(
                    "Unexpected JSON token at offset 31\nJSON input: $badJson",
                    IllegalStateException("cause: $badJson"),
                )
            every { parser.deserialize(badJson) } returns Result.failure(parserError)
            every { socket.open(config) } answers
                {
                    hsListener!!.onMessage(badJson)
                    Result.success(Unit)
                }

            val res = session.connect(ConnectUserData(userId = "user-123", token = "tok"))

            val expectedMessage =
                "Failed to deserialize socket message (${badJson.length} chars). IllegalArgumentException"
            val error = res.exceptionOrNull()
            assertTrue(error is StreamClientException)
            assertEquals(expectedMessage, error!!.message)
            assertNull(error.cause)
            val disconnected = states.filterIsInstance<StreamConnectionState.Disconnected>()
            assertEquals(1, disconnected.size)
            assertSame(error, disconnected.single().cause)

            val logged = recordingLogger.messages
            assertTrue(logged.any { it == "[onMessage] $expectedMessage" })
            assertTrue(logged.any { it.startsWith("[failure] Connection failed.") })
            assertTrue(logged.any { it.startsWith("[connect] Failed to connect.") })
            assertTrue(
                logged.any {
                    it == "[notifyState] Notifying state: Disconnected(cause=StreamClientException)"
                }
            )
            assertFalse(logged.any { it.contains("distinctive-payload-fragment") })
            assertFalse(logged.any { it.contains("JSON input") })
        }

    @Test
    fun `state notifications do not log the connected user or the disconnect cause`() = runTest {
        val recordingLogger = RecordingLogger()
        val session = sessionWith(recordingLogger)
        // Failing notifications also exercise the error log line of notifyState.
        every { subs.forEach(any()) } returns Result.failure(RuntimeException("listener boom"))
        every { socket.subscribe(any<StreamWebSocketListener>()) } returns
            Result.success(mockk(relaxed = true))
        var hsListener: StreamWebSocketListener? = null
        every { socket.subscribe(any<StreamWebSocketListener>(), any()) } answers
            {
                hsListener = firstArg()
                Result.success(mockk(relaxed = true))
            }
        val connectedEvent =
            mockk<StreamClientConnectedEvent>(relaxed = true).also {
                every { it.connectionId } returns "conn-xyz"
                every { it.me.id } returns "user-123"
                every { it.me.name } returns "distinctive-user-name"
                every { it.me.image } returns "https://example.test/distinctive-image.png"
                every { it.me.custom } returns mapOf("key" to "distinctive-custom-value")
                every { it.me.teams } returns listOf("distinctive-team")
                every { it.me.blockedUserIds } returns listOf("distinctive-blocked-user")
            }
        every { parser.deserialize("OK") } returns
            Result.success(StreamCompositeSerializationEvent.internal(connectedEvent))
        every { socket.open(config) } answers
            {
                hsListener!!.onOpen(
                    Response.Builder()
                        .request(Request.Builder().url("https://example.test").build())
                        .protocol(Protocol.HTTP_1_1)
                        .code(101)
                        .message("Switching Protocols")
                        .build()
                )
                hsListener!!.onMessage("OK")
                Result.success(Unit)
            }
        every { parser.serialize(any()) } returns Result.success("{}")
        every { socket.send(any<String>()) } returns Result.success("Unit")

        val res = session.connect(ConnectUserData(userId = "user-123", token = "tok"))
        assertEquals("distinctive-user-name", res.getOrThrow().connectedUser.name)
        session.disconnect(IllegalStateException("JSON input: distinctive-payload-fragment"))

        val logged = recordingLogger.messages
        listOf(
                "Opening(userId=user-123)",
                "Authenticating(userId=user-123)",
                "Connected(userId=user-123)",
                "Disconnected(cause=IllegalStateException)",
            )
            .forEach { state ->
                assertTrue(logged.any { it == "[notifyState] Notifying state: $state" })
                assertTrue(
                    logged.any { it.startsWith("[notifyState] Failed to notify state=$state. ") }
                )
            }
        val notifyLines = logged.filter { it.startsWith("[notifyState]") }
        assertFalse(notifyLines.any { it.contains("distinctive") })
        listOf(
                "distinctive-user-name",
                "distinctive-image",
                "distinctive-custom-value",
                "distinctive-team",
                "distinctive-blocked-user",
            )
            .forEach { marker -> assertFalse(logged.any { it.contains(marker) }) }
    }
}
