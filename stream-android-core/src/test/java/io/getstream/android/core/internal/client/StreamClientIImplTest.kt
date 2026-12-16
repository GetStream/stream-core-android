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

package io.getstream.android.core.internal.client

import io.getstream.android.core.api.authentication.StreamTokenManager
import io.getstream.android.core.api.log.StreamLogger
import io.getstream.android.core.api.model.StreamTypedKey
import io.getstream.android.core.api.model.StreamUser
import io.getstream.android.core.api.model.connection.StreamConnectedUser
import io.getstream.android.core.api.model.connection.StreamConnectionState
import io.getstream.android.core.api.model.connection.lifecycle.StreamLifecycleState
import io.getstream.android.core.api.model.connection.network.StreamNetworkInfo
import io.getstream.android.core.api.model.connection.network.StreamNetworkState
import io.getstream.android.core.api.model.connection.recovery.Recovery
import io.getstream.android.core.api.model.event.StreamClientWsEvent
import io.getstream.android.core.api.model.exceptions.StreamEndpointErrorData
import io.getstream.android.core.api.model.exceptions.StreamEndpointException
import io.getstream.android.core.api.model.value.StreamToken
import io.getstream.android.core.api.model.value.StreamUserId
import io.getstream.android.core.api.observers.lifecycle.StreamLifecycleListener
import io.getstream.android.core.api.observers.lifecycle.StreamLifecycleMonitor
import io.getstream.android.core.api.observers.network.StreamNetworkMonitor
import io.getstream.android.core.api.observers.network.StreamNetworkMonitorListener
import io.getstream.android.core.api.processing.StreamSerialProcessingQueue
import io.getstream.android.core.api.processing.StreamSingleFlightProcessor
import io.getstream.android.core.api.recovery.StreamConnectionRecoveryEvaluator
import io.getstream.android.core.api.socket.StreamConnectionIdHolder
import io.getstream.android.core.api.socket.listeners.StreamClientListener
import io.getstream.android.core.api.subscribe.StreamSubscription
import io.getstream.android.core.api.subscribe.StreamSubscriptionManager
import io.getstream.android.core.api.subscribe.StreamSubscriptionManager.Options
import io.getstream.android.core.internal.observers.StreamNetworkAndLifeCycleMonitor
import io.getstream.android.core.internal.observers.StreamNetworkAndLifecycleMonitorListener
import io.getstream.android.core.internal.recovery.StreamConnectionRecoveryEvaluatorImpl
import io.getstream.android.core.internal.socket.StreamSocketSession
import io.getstream.android.core.internal.socket.model.ConnectUserData
import io.getstream.android.core.testing.RecordingLogger
import io.getstream.android.core.testing.TestLogger
import io.mockk.Awaits
import io.mockk.MockKAnnotations
import io.mockk.coEvery
import io.mockk.coJustRun
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.verify
import java.util.Date
import kotlin.time.ExperimentalTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalTime::class)
class StreamClientIImplTest {

    private var user: StreamUser =
        StreamUser(
            id = StreamUserId.fromString("u1"),
            name = "name",
            imageURL = "image",
            customData = mapOf("custom" to "data"),
        )
    private lateinit var tokenManager: StreamTokenManager
    private lateinit var singleFlight: StreamSingleFlightProcessor
    private lateinit var serialQueue: StreamSerialProcessingQueue
    private lateinit var connectionIdHolder: StreamConnectionIdHolder
    private lateinit var socketSession: StreamSocketSession<Unit>
    private lateinit var logger: StreamLogger

    private lateinit var subscriptionManager: StreamSubscriptionManager<StreamClientListener>

    // Backing state flow for MutableStreamClientState.connectionState
    private lateinit var connFlow: MutableStateFlow<StreamConnectionState>
    private lateinit var networkFlow: MutableStateFlow<StreamNetworkState>

    @Before
    fun setUp() {
        MockKAnnotations.init(this, relaxUnitFun = true)

        tokenManager = mockk(relaxed = true)
        serialQueue = mockk(relaxed = true)
        connectionIdHolder = mockk(relaxed = true)
        socketSession = mockk(relaxed = true)
        logger = mockk(relaxed = true)
        subscriptionManager = mockk(relaxed = true)
        every { socketSession.subscribe(any(), any()) } returns
            Result.success(mockk(relaxed = true))

        // SingleFlight: execute the lambda and wrap into Result
        singleFlight = mockk(relaxed = true)
        coEvery { singleFlight.clear(any()) } just Awaits
        coEvery { singleFlight.run(any(), any<suspend () -> Any>()) } coAnswers
            {
                val block = secondArg<suspend () -> Any>()
                try {
                    Result.success(block())
                } catch (t: Throwable) {
                    Result.failure(t)
                }
            }

        // Mutable client state: expose real StateFlows that update() mutates
        connFlow = MutableStateFlow(StreamConnectionState.Disconnected())
        networkFlow = MutableStateFlow(StreamNetworkState.Unknown)

        every { connectionIdHolder.clear() } returns Result.success(Unit)
        every { subscriptionManager.forEach(any()) } returns Result.success(Unit)
    }

    private fun createClient(
        scope: CoroutineScope,
        networkAndLifeCycleMonitor: StreamNetworkAndLifeCycleMonitor = mockNetworkMonitor(),
        connectionRecoveryEvaluator: StreamConnectionRecoveryEvaluator = mockk(relaxed = true),
    ) =
        StreamClientImpl(
            user = user,
            tokenManager = tokenManager,
            singleFlight = singleFlight,
            serialQueue = serialQueue,
            connectionIdHolder = connectionIdHolder,
            socketSession = socketSession,
            logger = logger,
            mutableConnectionState = connFlow,
            scope = scope,
            subscriptionManager = subscriptionManager,
            networkAndLifeCycleMonitor = networkAndLifeCycleMonitor,
            connectionRecoveryEvaluator = connectionRecoveryEvaluator,
        )

    private fun mockNetworkMonitor(): StreamNetworkAndLifeCycleMonitor =
        mockk(relaxed = true) {
            every { start() } returns Result.success(Unit)
            every { stop() } returns Result.success(Unit)
            every { subscribe(any(), any()) } returns
                Result.success(mockk<StreamSubscription>(relaxed = true))
        }

    private fun capturingNetworkMonitor(
        onListener: (StreamNetworkAndLifecycleMonitorListener) -> Unit
    ): StreamNetworkAndLifeCycleMonitor =
        mockk(relaxed = true) {
            every { start() } returns Result.success(Unit)
            every { stop() } returns Result.success(Unit)
            every { subscribe(any(), any()) } answers
                {
                    onListener(firstArg())
                    Result.success(mockk<StreamSubscription>(relaxed = true))
                }
        }

    private fun stubSubscriptionManager(configure: (StreamClientListener) -> Unit = {}) {
        every { subscriptionManager.forEach(any()) } answers
            {
                val block = firstArg<(StreamClientListener) -> Unit>()
                val external = mockk<StreamClientListener>(relaxed = true)
                configure(external)
                block(external)
                Result.success(Unit)
            }
    }

    private class TestLifecycleMonitor : StreamLifecycleMonitor {
        private val listeners = mutableSetOf<StreamLifecycleListener>()
        private var started = false

        override fun start(): Result<Unit> = Result.success(Unit).also { started = true }

        override fun stop(): Result<Unit> =
            Result.success(Unit).also {
                started = false
                listeners.clear()
            }

        override fun subscribe(
            listener: StreamLifecycleListener,
            options: Options,
        ): Result<StreamSubscription> {
            listeners += listener
            return Result.success(
                object : StreamSubscription {
                    override fun cancel() {
                        listeners -= listener
                    }
                }
            )
        }

        override fun getCurrentState(): StreamLifecycleState = StreamLifecycleState.Unknown

        fun emitBackground() {
            if (!started) return
            listeners.forEach { it.onBackground() }
        }

        fun emitForeground() {
            if (!started) return
            listeners.forEach { it.onForeground() }
        }
    }

    private class TestNetworkMonitor : StreamNetworkMonitor {
        private var listener: StreamNetworkMonitorListener? = null
        private var started = false

        override fun start(): Result<Unit> = Result.success(Unit).also { started = true }

        override fun stop(): Result<Unit> =
            Result.success(Unit).also {
                started = false
                listener = null
            }

        override fun subscribe(
            listener: StreamNetworkMonitorListener,
            options: Options,
        ): Result<StreamSubscription> {
            this.listener = listener
            return Result.success(
                object : StreamSubscription {
                    override fun cancel() {
                        if (this@TestNetworkMonitor.listener === listener) {
                            this@TestNetworkMonitor.listener = null
                        }
                    }
                }
            )
        }

        fun emitConnected(snapshot: StreamNetworkInfo.Snapshot?) {
            if (!started) return
            runBlocking { listener?.onNetworkConnected(snapshot) }
        }

        fun emitLost(permanent: Boolean) {
            if (!started) return
            runBlocking { listener?.onNetworkLost(permanent) }
        }
    }

    private class ImmediateSingleFlightProcessor : StreamSingleFlightProcessor {
        override suspend fun <T> run(key: StreamTypedKey<T>, block: suspend () -> T): Result<T> =
            runCatching {
                block()
            }

        override fun <T> has(key: StreamTypedKey<T>): Boolean = false

        override fun <T> cancel(key: StreamTypedKey<T>): Result<Unit> = Result.success(Unit)

        override fun clear(cancelRunning: Boolean): Result<Unit> = Result.success(Unit)

        override fun stop(): Result<Unit> = Result.success(Unit)
    }

    @Test
    fun `connect short-circuits when already connected`() = runTest {
        val connectedUser = mockk<StreamConnectedUser>(relaxed = true)
        connFlow.value = StreamConnectionState.Connected(connectedUser, "cid-123")
        val client = createClient(this)

        val res = client.connect()

        assertTrue(res.isSuccess)
        assertSame(connectedUser, res.getOrThrow())

        // No socket session subscribe/connect or token fetch when already connected
        coVerify(exactly = 0) { socketSession.connect(any()) }
        coVerify(exactly = 0) { tokenManager.loadIfAbsent() }
    }

    @Test
    fun `disconnect performs cleanup - updates state, clears ids, cancels handle, stops processors`() =
        runTest {
            val networkMonitor = mockNetworkMonitor()
            val client = createClient(this, networkMonitor)
            // Make singleFlight actually run the provided block and return success
            coEvery { singleFlight.run(any(), any<suspend () -> Any>()) } coAnswers
                {
                    val block = secondArg<suspend () -> Any>()
                    block() // execute disconnect body
                    Result.success(Unit)
                }
            coJustRun { singleFlight.clear(true) }

            // Pretend we already have a live subscription handle inside the client
            val fakeHandle = mockk<StreamSubscription>(relaxed = true)
            val handleField =
                client.javaClass.getDeclaredField("socketSessionHandle").apply {
                    isAccessible = true
                }
            handleField.set(client, fakeHandle)

            val networkHandle = mockk<StreamSubscription>(relaxed = true)
            val networkHandleField =
                client.javaClass.getDeclaredField("networkAndLifecycleMonitorHandle").apply {
                    isAccessible = true
                }
            networkHandleField.set(client, networkHandle)

            every { connectionIdHolder.clear() } returns Result.success(Unit)
            every { socketSession.disconnect() } returns Result.success(Unit)
            coEvery { serialQueue.stop(any()) } returns Result.success(Unit) // default-arg path
            justRun { tokenManager.invalidate() }

            val result = client.disconnect()

            assertTrue(result.isSuccess)

            // State moved to Manual
            assertTrue(connFlow.value is StreamConnectionState.Disconnected)

            verify { connectionIdHolder.clear() }
            verify { socketSession.disconnect() }
            verify { fakeHandle.cancel() } // the previous handle is cancelled
            verify { tokenManager.invalidate() }
            coVerify { serialQueue.stop(any()) }
            coVerify { singleFlight.clear(true) }
            verify { networkMonitor.stop() }
            verify { networkHandle.cancel() }

            // Handle is nulled
            assertNull(handleField.get(client))
            assertNull(networkHandleField.get(client))
        }

    @Test
    fun `subscribe delegates to subscriptionManager`() = runTest {
        val listener = mockk<StreamClientListener>(relaxed = true)
        val sub = mockk<StreamSubscription>(relaxed = true)
        every { subscriptionManager.subscribe(listener) } returns Result.success(sub)
        val client = createClient(this)

        val res = client.subscribe(listener)

        assertTrue(res.isSuccess)
        assertSame(sub, res.getOrThrow())
        verify { subscriptionManager.subscribe(listener) }
    }

    @Test
    fun `connect success - subscribes once, calls session connect, updates state and connectionId, returns user`() =
        runTest {
            val client = createClient(this)
            // single-flight executes block and returns its result
            coEvery { singleFlight.run(any(), any<suspend () -> StreamConnectedUser>()) } coAnswers
                {
                    val block = secondArg<suspend () -> StreamConnectedUser>()
                    Result.success(block.invoke())
                }

            // subscribe once to the socket session
            val fakeHandle = mockk<StreamSubscription>(relaxed = true)
            every { socketSession.subscribe(any<StreamClientListener>(), any()) } returns
                Result.success(fakeHandle)

            // token resolves
            val token = StreamToken.fromString("tok")
            coEvery { tokenManager.loadIfAbsent() } returns Result.success(token)

            // session connect succeeds
            val connectedUser = mockk<StreamConnectedUser>(relaxed = true)
            val connectedState = StreamConnectionState.Connected(connectedUser, "conn-1")
            coEvery { socketSession.connect(any()) } returns Result.success(connectedState)

            every { connectionIdHolder.setConnectionId("conn-1") } returns Result.success("conn-1")
            val expectedConnectUserData =
                ConnectUserData(
                    userId = user.id.rawValue,
                    token = token.rawValue,
                    name = user.name,
                    image = user.imageURL,
                    custom = user.customData,
                )

            val result = client.connect()

            // result is the connected user
            assertTrue(result.isSuccess)
            assertSame(connectedUser, result.getOrNull())

            // state is updated to Connected
            assertTrue(connFlow.value is StreamConnectionState.Connected)

            // interactions
            verify(exactly = 1) { socketSession.subscribe(any<StreamClientListener>(), any()) }
            coVerify(exactly = 1) { tokenManager.loadIfAbsent() }
            coVerify(exactly = 1) { socketSession.connect(expectedConnectUserData) }
            verify(exactly = 1) { connectionIdHolder.setConnectionId("conn-1") }
        }

    @Test
    fun `connect early-exit when already connected - returns existing user and does not hit session or token`() =
        runTest {
            val client = createClient(this)
            // Make single-flight run the block
            coEvery { singleFlight.run(any(), any<suspend () -> StreamConnectedUser>()) } coAnswers
                {
                    val block = secondArg<suspend () -> StreamConnectedUser>()
                    Result.success(block.invoke())
                }

            // Pretend we are already connected
            val existingUser = mockk<StreamConnectedUser>(relaxed = true)
            connFlow.update { StreamConnectionState.Connected(existingUser, "existing-conn") }

            val result = client.connect()

            assertTrue(result.isSuccess)
            assertSame(existingUser, result.getOrNull())

            // No new subscribe, no token load, no session connect, no connectionId set
            coVerify(exactly = 0) { tokenManager.loadIfAbsent() }
            coVerify(exactly = 0) { socketSession.connect(any()) }
            verify(exactly = 0) { connectionIdHolder.setConnectionId(any()) }
        }

    @Test
    fun `connect fails when token manager fails - emits Disconnected state and returns failure`() =
        runTest {
            val client = createClient(this)
            // single-flight executes block
            coEvery { singleFlight.run(any(), any<suspend () -> StreamConnectedUser>()) } coAnswers
                {
                    val block = secondArg<suspend () -> StreamConnectedUser>()
                    try {
                        Result.success(block.invoke())
                    } catch (t: Throwable) {
                        Result.failure(t)
                    }
                }

            // subscribe is attempted before token load
            every { socketSession.subscribe(any<StreamClientListener>(), any()) } returns
                Result.success(mockk(relaxed = true))

            val boom = RuntimeException("no token")
            coEvery { tokenManager.loadIfAbsent() } returns Result.failure(boom)

            val result = client.connect()

            assertTrue(result.isFailure)
            // state should be Disconnected (error case)
            val state = connFlow.value
            assertTrue(state is StreamConnectionState.Disconnected)

            // verify no session connect or connection id set
            verify(exactly = 1) { socketSession.subscribe(any<StreamClientListener>(), any()) }
            coVerify(exactly = 1) { tokenManager.loadIfAbsent() }
            coVerify(exactly = 0) { socketSession.connect(any()) }
            verify(exactly = 0) { connectionIdHolder.setConnectionId(any()) }
        }

    @Test
    fun `connect fails when socket session connect fails - emits Disconnected state and returns failure`() =
        runTest {
            val client = createClient(this)
            // single-flight executes block
            coEvery { singleFlight.run(any(), any<suspend () -> StreamConnectedUser>()) } coAnswers
                {
                    val block = secondArg<suspend () -> StreamConnectedUser>()
                    try {
                        Result.success(block.invoke())
                    } catch (t: Throwable) {
                        Result.failure(t)
                    }
                }

            // subscribe created
            every { socketSession.subscribe(any<StreamClientListener>(), any()) } returns
                Result.success(mockk(relaxed = true))

            // token ok
            val token = StreamToken.fromString("tok")
            coEvery { tokenManager.loadIfAbsent() } returns Result.success(token)

            // session connect fails
            val boom = IllegalStateException("connect failed")
            coEvery { socketSession.connect(any()) } returns Result.failure(boom)

            val result = client.connect()

            assertTrue(result.isFailure)
            // state should be Disconnected (error case)
            val state = connFlow.value
            assertTrue(state is StreamConnectionState.Disconnected)

            // verify interactions
            verify(exactly = 1) { socketSession.subscribe(any<StreamClientListener>(), any()) }
            coVerify(exactly = 1) { tokenManager.loadIfAbsent() }
            coVerify(exactly = 1) { socketSession.connect(match { it.token == "tok" }) }
            verify(exactly = 0) { connectionIdHolder.setConnectionId(any()) }
        }

    @Test
    fun `recovery connect triggers another connect attempt`() = runTest {
        var networkListener: StreamNetworkAndLifecycleMonitorListener? = null
        val networkMonitor = capturingNetworkMonitor { networkListener = it }
        val recoveryEvaluator = mockk<StreamConnectionRecoveryEvaluator>()
        val expectedRecovery = Recovery.Connect(StreamNetworkInfo.Snapshot())
        coEvery { recoveryEvaluator.evaluate(any(), any(), any()) } returns
            Result.success(expectedRecovery)
        val recoveries = mutableListOf<Recovery>()
        stubSubscriptionManager { external ->
            every { external.onRecovery(any()) } answers { recoveries += firstArg<Recovery>() }
        }

        val error = RuntimeException("no token")
        coEvery { tokenManager.loadIfAbsent() } returnsMany
            listOf(Result.failure(error), Result.failure(error))
        every { socketSession.subscribe(any<StreamClientListener>(), any()) } returns
            Result.success(mockk(relaxed = true))

        val client = createClient(this, networkMonitor, recoveryEvaluator)

        client.connect().onFailure {}
        advanceUntilIdle()

        val listener = networkListener ?: error("Network listener not registered")
        val networkState = StreamNetworkState.Available(StreamNetworkInfo.Snapshot())
        listener.onNetworkAndLifecycleState(networkState, StreamLifecycleState.Foreground)
        advanceUntilIdle()

        coVerify(exactly = 2) { tokenManager.loadIfAbsent() }
        coVerify(exactly = 1) { recoveryEvaluator.evaluate(any(), any(), any()) }
        assertTrue(recoveries.contains(expectedRecovery))
    }

    @Test
    fun `recovery disconnect closes the socket session`() = runTest {
        var networkListener: StreamNetworkAndLifecycleMonitorListener? = null
        val networkMonitor = capturingNetworkMonitor { networkListener = it }
        val recoveryEvaluator = mockk<StreamConnectionRecoveryEvaluator>()
        val expectedRecovery = Recovery.Disconnect(StreamNetworkState.Disconnected)
        coEvery { recoveryEvaluator.evaluate(any(), any(), any()) } returns
            Result.success(expectedRecovery)
        val recoveries = mutableListOf<Recovery>()
        stubSubscriptionManager { external ->
            every { external.onRecovery(any()) } answers { recoveries += firstArg<Recovery>() }
        }

        val error = RuntimeException("no token")
        coEvery { tokenManager.loadIfAbsent() } returns Result.failure(error)
        every { socketSession.disconnect() } returns Result.success(Unit)
        every { socketSession.subscribe(any<StreamClientListener>(), any()) } returns
            Result.success(mockk(relaxed = true))

        val client = createClient(this, networkMonitor, recoveryEvaluator)

        client.connect().onFailure {}
        advanceUntilIdle()

        val listener = networkListener ?: error("Network listener not registered")
        listener.onNetworkAndLifecycleState(
            StreamNetworkState.Disconnected,
            StreamLifecycleState.Background,
        )
        advanceUntilIdle()

        coVerify(exactly = 1) { recoveryEvaluator.evaluate(any(), any(), any()) }
        verify(exactly = 1) { socketSession.disconnect() }
        assertTrue(recoveries.contains(expectedRecovery))
    }

    @Test
    fun `recovery disconnects when backgrounding during long connect`() = runTest {
        var networkListener: StreamNetworkAndLifecycleMonitorListener? = null
        val networkMonitor = capturingNetworkMonitor { networkListener = it }
        val recoveryEvaluator = mockk<StreamConnectionRecoveryEvaluator>()
        val expectedRecovery = Recovery.Disconnect("background")
        coEvery { recoveryEvaluator.evaluate(any(), any(), any()) } returns
            Result.success(expectedRecovery)
        coEvery { socketSession.disconnect() } returns Result.success(Unit)
        coEvery { socketSession.subscribe(any<StreamClientListener>(), any()) } returns
            Result.success(mockk(relaxed = true))
        coEvery { tokenManager.loadIfAbsent() } returns
            Result.success(StreamToken.fromString("tok"))
        coEvery { socketSession.connect(any()) } coAnswers
            {
                suspendCancellableCoroutine<Result<StreamConnectionState.Connected>> {}
            }

        val client = createClient(this, networkMonitor, recoveryEvaluator)

        val connectJob = launch { client.connect().onFailure {} }
        advanceUntilIdle()

        val listener = networkListener ?: error("Network listener not registered")
        listener.onNetworkAndLifecycleState(
            StreamNetworkState.Disconnected,
            StreamLifecycleState.Background,
        )
        advanceUntilIdle()

        coVerify(exactly = 1) { recoveryEvaluator.evaluate(any(), any(), any()) }
        verify(exactly = 1) { socketSession.disconnect() }

        connectJob.cancel()
    }

    @Test
    fun `backgrounding while initial connect is pending cancels the session`() = runTest {
        val lifecycleMonitor = TestLifecycleMonitor()
        val networkMonitor = TestNetworkMonitor()
        val downstreamSubscriptionManager =
            StreamSubscriptionManager<StreamNetworkAndLifecycleMonitorListener>(TestLogger)
        val monitor =
            StreamNetworkAndLifeCycleMonitor(
                logger = TestLogger,
                lifecycleMonitor = lifecycleMonitor,
                networkMonitor = networkMonitor,
                mutableNetworkState = MutableStateFlow(StreamNetworkState.Unknown),
                mutableLifecycleState = MutableStateFlow(StreamLifecycleState.Unknown),
                subscriptionManager = downstreamSubscriptionManager,
            )
        val recoveryEvaluator =
            StreamConnectionRecoveryEvaluatorImpl(TestLogger, ImmediateSingleFlightProcessor())

        val firstConnectDeferred = CompletableDeferred<Result<StreamConnectionState.Connected>>()
        val connectedUser = mockk<StreamConnectedUser>(relaxed = true)
        val connectedState = StreamConnectionState.Connected(connectedUser, "conn-2")
        coEvery { tokenManager.loadIfAbsent() } returns
            Result.success(StreamToken.fromString("tok"))
        every { socketSession.subscribe(any<StreamClientListener>(), any()) } returns
            Result.success(mockk(relaxed = true))
        every { socketSession.disconnect() } returns Result.success(Unit)
        var firstCall = true
        coEvery { socketSession.connect(any()) } coAnswers
            {
                if (firstCall) {
                    firstCall = false
                    connFlow.update { StreamConnectionState.Connecting.Opening(user.id.rawValue) }
                    firstConnectDeferred.await()
                } else {
                    Result.success(connectedState)
                }
            }

        val client = createClient(this, monitor, recoveryEvaluator)

        val connectJob = launch { client.connect().onFailure {} }
        advanceUntilIdle()

        lifecycleMonitor.emitBackground()
        advanceUntilIdle()

        verify(exactly = 1) { socketSession.disconnect() }

        connectJob.cancel()
        firstConnectDeferred.cancel()
    }

    @Test
    fun `background disconnect followed by foreground reconnect succeeds unless client disconnects`() =
        runTest {
            val lifecycleMonitor = TestLifecycleMonitor()
            val networkMonitor = TestNetworkMonitor()
            val downstreamSubscriptionManager =
                StreamSubscriptionManager<StreamNetworkAndLifecycleMonitorListener>(TestLogger)
            val monitor =
                StreamNetworkAndLifeCycleMonitor(
                    logger = TestLogger,
                    lifecycleMonitor = lifecycleMonitor,
                    networkMonitor = networkMonitor,
                    mutableNetworkState = MutableStateFlow(StreamNetworkState.Unknown),
                    mutableLifecycleState = MutableStateFlow(StreamLifecycleState.Unknown),
                    subscriptionManager = downstreamSubscriptionManager,
                )
            val recoveryEvaluator =
                StreamConnectionRecoveryEvaluatorImpl(TestLogger, ImmediateSingleFlightProcessor())

            val connectedUser = mockk<StreamConnectedUser>(relaxed = true)
            val connectedState = StreamConnectionState.Connected(connectedUser, "conn-42")
            coEvery { tokenManager.loadIfAbsent() } returns
                Result.success(StreamToken.fromString("tok"))
            every { socketSession.subscribe(any<StreamClientListener>(), any()) } returns
                Result.success(mockk(relaxed = true))
            every { socketSession.disconnect() } returns Result.success(Unit)
            coEvery { socketSession.connect(any()) } returnsMany
                listOf(Result.success(connectedState), Result.success(connectedState))
            every { connectionIdHolder.setConnectionId("conn-42") } returns
                Result.success("conn-42")

            val client = createClient(this, monitor, recoveryEvaluator)

            client.connect().onFailure {}
            advanceUntilIdle()

            lifecycleMonitor.emitBackground()
            advanceUntilIdle()
            verify(exactly = 1) { socketSession.disconnect() }
            assertEquals(StreamConnectionState.Disconnected(), connFlow.value)

            lifecycleMonitor.emitForeground()
            networkMonitor.emitConnected(StreamNetworkInfo.Snapshot())
            advanceTimeBy(1000)
            advanceUntilIdle()

            coVerify(exactly = 2) { socketSession.connect(any()) }
        }

    @Test
    fun `reconnects when the socket drops before any recovery evaluation saw it connected`() =
        runTest {
            val lifecycleMonitor = TestLifecycleMonitor()
            val networkMonitor = TestNetworkMonitor()
            val monitor =
                StreamNetworkAndLifeCycleMonitor(
                    logger = TestLogger,
                    lifecycleMonitor = lifecycleMonitor,
                    networkMonitor = networkMonitor,
                    mutableNetworkState = MutableStateFlow(StreamNetworkState.Unknown),
                    mutableLifecycleState = MutableStateFlow(StreamLifecycleState.Unknown),
                    subscriptionManager =
                        StreamSubscriptionManager<StreamNetworkAndLifecycleMonitorListener>(
                            TestLogger
                        ),
                )
            val recoveryEvaluator =
                StreamConnectionRecoveryEvaluatorImpl(TestLogger, ImmediateSingleFlightProcessor())

            val connectedState = StreamConnectionState.Connected(mockk(relaxed = true), "conn-1")
            val firstConnect = CompletableDeferred<Result<StreamConnectionState.Connected>>()
            var socketListener: StreamClientListener? = null
            coEvery { tokenManager.loadIfAbsent() } returns
                Result.success(StreamToken.fromString("tok"))
            every { socketSession.subscribe(any<StreamClientListener>(), any()) } answers
                {
                    socketListener = firstArg()
                    Result.success(mockk(relaxed = true))
                }
            every { socketSession.disconnect() } returns Result.success(Unit)
            every { connectionIdHolder.setConnectionId(any()) } returns Result.success("conn-1")
            var connectCalls = 0
            coEvery { socketSession.connect(any()) } coAnswers
                {
                    connectCalls++
                    if (connectCalls == 1) {
                        connFlow.update {
                            StreamConnectionState.Connecting.Opening(user.id.rawValue)
                        }
                        firstConnect.await()
                    } else {
                        Result.success(connectedState)
                    }
                }

            val client = createClient(this, monitor, recoveryEvaluator)

            // The only network and lifecycle evaluation of the session happens while opening.
            val connectJob = launch { client.connect() }
            advanceUntilIdle()
            lifecycleMonitor.emitForeground()
            networkMonitor.emitConnected(StreamNetworkInfo.Snapshot())
            advanceTimeBy(1000)
            advanceUntilIdle()

            firstConnect.complete(Result.success(connectedState))
            connectJob.join()
            advanceTimeBy(1000)
            advanceUntilIdle()

            // The socket fails before the network loss is evaluated, as on a real device.
            val listener = socketListener ?: error("Socket listener not registered")
            listener.onState(StreamConnectionState.Disconnected(RuntimeException("abort")))
            networkMonitor.emitLost(permanent = false)
            advanceTimeBy(1000)
            advanceUntilIdle()

            networkMonitor.emitConnected(StreamNetworkInfo.Snapshot())
            advanceTimeBy(1000)
            advanceUntilIdle()

            coVerify(exactly = 2) { socketSession.connect(any()) }
        }

    @Test
    fun `recovery error notifies subscribers`() = runTest {
        var networkListener: StreamNetworkAndLifecycleMonitorListener? = null
        val networkMonitor = capturingNetworkMonitor { networkListener = it }
        val recoveryEvaluator = mockk<StreamConnectionRecoveryEvaluator>()
        val boom = RuntimeException("recovery error")
        val expectedRecovery = Recovery.Error(boom)
        coEvery { recoveryEvaluator.evaluate(any(), any(), any()) } returns
            Result.success(expectedRecovery)

        val reported = mutableListOf<Throwable>()
        val recoveries = mutableListOf<Recovery>()
        stubSubscriptionManager { external ->
            every { external.onError(any()) } answers { reported += firstArg<Throwable>() }
            every { external.onRecovery(any()) } answers { recoveries += firstArg<Recovery>() }
        }

        val tokenError = RuntimeException("token")
        coEvery { tokenManager.loadIfAbsent() } returns Result.failure(tokenError)
        every { socketSession.subscribe(any<StreamClientListener>(), any()) } returns
            Result.success(mockk(relaxed = true))

        val client = createClient(this, networkMonitor, recoveryEvaluator)

        client.connect().onFailure {}
        advanceUntilIdle()

        val listener = networkListener ?: error("Network listener not registered")
        listener.onNetworkAndLifecycleState(
            StreamNetworkState.Disconnected,
            StreamLifecycleState.Background,
        )
        advanceUntilIdle()

        assertTrue(reported.contains(boom))
        assertTrue(recoveries.contains(expectedRecovery))
        every { subscriptionManager.forEach(any()) } returns Result.success(Unit)
    }

    @Test
    fun `recovery null results in no action`() = runTest {
        var networkListener: StreamNetworkAndLifecycleMonitorListener? = null
        val networkMonitor = capturingNetworkMonitor { networkListener = it }
        val recoveryEvaluator = mockk<StreamConnectionRecoveryEvaluator>()
        coEvery { recoveryEvaluator.evaluate(any(), any(), any()) } returns Result.success(null)
        val recoveries = mutableListOf<Recovery>()
        stubSubscriptionManager { external ->
            every { external.onRecovery(any()) } answers { recoveries += firstArg<Recovery>() }
        }

        val tokenError = RuntimeException("token")
        coEvery { tokenManager.loadIfAbsent() } returns Result.failure(tokenError)
        every { socketSession.subscribe(any<StreamClientListener>(), any()) } returns
            Result.success(mockk(relaxed = true))

        val client = createClient(this, networkMonitor, recoveryEvaluator)

        client.connect().onFailure {}
        advanceUntilIdle()

        val listener = networkListener ?: error("Network listener not registered")
        listener.onNetworkAndLifecycleState(
            StreamNetworkState.Disconnected,
            StreamLifecycleState.Background,
        )
        advanceUntilIdle()

        coVerify(exactly = 1) { tokenManager.loadIfAbsent() }
        verify(exactly = 0) { socketSession.disconnect() }
        assertTrue(recoveries.isEmpty())
    }

    @Test
    fun `recovery failure notifies subscribers`() = runTest {
        var networkListener: StreamNetworkAndLifecycleMonitorListener? = null
        val networkMonitor = capturingNetworkMonitor { networkListener = it }
        val recoveryEvaluator = mockk<StreamConnectionRecoveryEvaluator>()
        val boom = IllegalStateException("recovery failure")
        coEvery { recoveryEvaluator.evaluate(any(), any(), any()) } returns Result.failure(boom)

        val reported = mutableListOf<Throwable>()
        every { subscriptionManager.forEach(any()) } answers
            {
                val block = firstArg<(StreamClientListener) -> Unit>()
                val external = mockk<StreamClientListener>(relaxed = true)
                every { external.onError(any()) } answers { reported += firstArg<Throwable>() }
                block(external)
                Result.success(Unit)
            }

        val tokenError = RuntimeException("token")
        coEvery { tokenManager.loadIfAbsent() } returns Result.failure(tokenError)
        every { socketSession.subscribe(any<StreamClientListener>(), any()) } returns
            Result.success(mockk(relaxed = true))

        val client = createClient(this, networkMonitor, recoveryEvaluator)

        client.connect().onFailure {}
        advanceUntilIdle()

        val listener = networkListener ?: error("Network listener not registered")
        listener.onNetworkAndLifecycleState(
            StreamNetworkState.Disconnected,
            StreamLifecycleState.Background,
        )
        advanceUntilIdle()

        assertTrue(reported.contains(boom))
        every { subscriptionManager.forEach(any()) } returns Result.success(Unit)
    }

    @Test
    fun `subscription onState updates client state and forwards to subscribers`() = runTest {
        val client = createClient(this)
        // Make single-flight execute the block
        coEvery { singleFlight.run(any(), any<suspend () -> StreamConnectedUser>()) } coAnswers
            {
                val block = secondArg<suspend () -> StreamConnectedUser>()
                try {
                    Result.success(block.invoke())
                } catch (t: Throwable) {
                    Result.failure(t)
                }
            }

        // Capture the internal listener the client registers with the socket session
        var capturedListener: StreamClientListener? = null
        every { socketSession.subscribe(any<StreamClientListener>(), any()) } answers
            {
                capturedListener = firstArg()
                Result.success(mockk(relaxed = true))
            }

        // Record what the external subscribers receive via subscriptionManager.forEach {
        // it.onState(state) }
        val receivedStates = mutableListOf<StreamConnectionState>()
        every { subscriptionManager.forEach(any()) } answers
            {
                val block = firstArg<(StreamClientListener) -> Unit>()
                val external = mockk<StreamClientListener>(relaxed = true)
                every { external.onState(any()) } answers
                    {
                        receivedStates += firstArg<StreamConnectionState>()
                    }
                block(external)
                Result.success(Unit)
            }

        // Force connect() to bail early after subscribe (so we don't need a real socket connect)
        coEvery { tokenManager.loadIfAbsent() } returns
            Result.failure(RuntimeException("stop here"))

        // Trigger subscription installation
        client.connect()
        advanceUntilIdle()

        // Act: invoke onState on the captured internal listener
        val state = StreamConnectionState.Disconnected()
        capturedListener!!.onState(state)

        // Assert client state updated and callback forwarded
        assertTrue(client.connectionState.value is StreamConnectionState.Disconnected)
        assertTrue(receivedStates.contains(state))
        verify(atLeast = 1) { subscriptionManager.forEach(any()) }
    }

    @Test
    fun `subscription onEvent forwards to subscribers`() = runTest {
        val client = createClient(this)
        // Make single-flight execute the block
        coEvery { singleFlight.run(any(), any<suspend () -> StreamConnectedUser>()) } coAnswers
            {
                val block = secondArg<suspend () -> StreamConnectedUser>()
                try {
                    Result.success(block.invoke())
                } catch (t: Throwable) {
                    Result.failure(t)
                }
            }

        // Capture internal listener
        var capturedListener: StreamClientListener? = null
        every { socketSession.subscribe(any<StreamClientListener>(), any()) } answers
            {
                capturedListener = firstArg()
                Result.success(mockk(relaxed = true))
            }

        // Record forwarded events
        val forwardedEvents = mutableListOf<StreamClientWsEvent>()
        every { subscriptionManager.forEach(any()) } answers
            {
                val block = firstArg<(StreamClientListener) -> Unit>()
                val external = mockk<StreamClientListener>(relaxed = true)
                every { external.onEvent(any<StreamClientWsEvent>()) } answers
                    {
                        forwardedEvents += firstArg<StreamClientWsEvent>()
                    }
                block(external)
                Result.success(Unit)
            }

        // Stop connect after subscribe
        coEvery { tokenManager.loadIfAbsent() } returns
            Result.failure(RuntimeException("stop here"))

        // Trigger subscription installation
        client.connect()
        advanceUntilIdle()

        // Act: invoke onEvent on the captured internal listener
        val event = mockk<StreamClientWsEvent>(relaxed = true)
        capturedListener!!.onEvent(event)

        // Assert it was forwarded to subscribers
        assertTrue(forwardedEvents.contains(event))
        verify(atLeast = 1) { subscriptionManager.forEach(any()) }
    }

    @Test
    fun `subscription onEvent does not log the event contents`() = runTest {
        val recordingLogger = RecordingLogger()
        logger = recordingLogger
        val client = createClient(this)
        coEvery { singleFlight.run(any(), any<suspend () -> StreamConnectedUser>()) } coAnswers
            {
                val block = secondArg<suspend () -> StreamConnectedUser>()
                try {
                    Result.success(block.invoke())
                } catch (t: Throwable) {
                    Result.failure(t)
                }
            }
        var capturedListener: StreamClientListener? = null
        every { socketSession.subscribe(any<StreamClientListener>(), any()) } answers
            {
                capturedListener = firstArg()
                Result.success(mockk(relaxed = true))
            }
        coEvery { tokenManager.loadIfAbsent() } returns
            Result.failure(RuntimeException("stop here"))
        client.connect()
        advanceUntilIdle()

        capturedListener!!.onEvent(mapOf("text" to "distinctive-payload-text"))

        assertTrue(recordingLogger.messages.any { it.startsWith("[client#onEvent]") })
        assertFalse(recordingLogger.messages.any { it.contains("distinctive-payload-text") })
    }

    @Test
    fun `subscription onError forwards to subscribers`() = runTest {
        val client = createClient(this)
        coEvery { singleFlight.run(any(), any<suspend () -> StreamConnectedUser>()) } coAnswers
            {
                val block = secondArg<suspend () -> StreamConnectedUser>()
                try {
                    Result.success(block.invoke())
                } catch (t: Throwable) {
                    Result.failure(t)
                }
            }

        var capturedListener: StreamClientListener? = null
        every { socketSession.subscribe(any<StreamClientListener>(), any()) } answers
            {
                capturedListener = firstArg()
                Result.success(mockk(relaxed = true))
            }

        val reported = mutableListOf<Throwable>()
        every { subscriptionManager.forEach(any()) } answers
            {
                val block = firstArg<(StreamClientListener) -> Unit>()
                val external = mockk<StreamClientListener>(relaxed = true)
                every { external.onError(any()) } answers { reported += firstArg<Throwable>() }
                block(external)
                Result.success(Unit)
            }

        coEvery { tokenManager.loadIfAbsent() } returns Result.failure(RuntimeException("stop"))

        client.connect().onFailure {}
        advanceUntilIdle()

        val error = RuntimeException("socket failure")
        capturedListener!!.onError(error)

        assertTrue(reported.contains(error))
        every { subscriptionManager.forEach(any()) } returns Result.success(Unit)
    }

    @Test
    fun `connect retries when token error occurs`() = runTest {
        val client = createClient(this)

        val token = StreamToken.fromString("tok-1")
        val refreshedToken = StreamToken.fromString("tok-2")
        coEvery { tokenManager.loadIfAbsent() } returns Result.success(token)
        justRun { tokenManager.invalidate() }
        coEvery { tokenManager.refresh() } returns Result.success(refreshedToken)

        val endpointError = StreamEndpointException(apiError = StreamEndpointErrorData(code = 40))
        val connectedUser = mockk<StreamConnectedUser>(relaxed = true)
        val connectedState = StreamConnectionState.Connected(connectedUser, "conn-42")
        coEvery { socketSession.connect(match { it.token == token.rawValue }) } returns
            Result.failure(endpointError)
        coEvery { socketSession.connect(match { it.token == refreshedToken.rawValue }) } returns
            Result.success(connectedState)
        every { socketSession.subscribe(any<StreamClientListener>(), any()) } returns
            Result.success(mockk(relaxed = true))
        every { connectionIdHolder.setConnectionId("conn-42") } returns Result.success("conn-42")

        client.connect().onFailure {}

        verify { tokenManager.invalidate() }
        coVerify { tokenManager.refresh() }
        coVerify(exactly = 2) { socketSession.connect(any()) }
    }

    @Test
    fun `connect and state updates do not log the connected user or the disconnect cause`() =
        runTest {
            val recordingLogger = RecordingLogger()
            logger = recordingLogger
            val client = createClient(this)
            val connectedUser =
                StreamConnectedUser(
                    createdAt = Date(0L),
                    id = "u1",
                    language = "en",
                    role = "user",
                    updatedAt = Date(0L),
                    blockedUserIds = listOf("distinctive-blocked-user"),
                    teams = listOf("distinctive-team"),
                    custom = mapOf("key" to "distinctive-custom-value"),
                    image = "https://example.test/distinctive-image.png",
                    name = "distinctive-user-name",
                )
            val connectedState = StreamConnectionState.Connected(connectedUser, "conn-1")
            var capturedListener: StreamClientListener? = null
            every { socketSession.subscribe(any<StreamClientListener>(), any()) } answers
                {
                    capturedListener = firstArg()
                    Result.success(mockk(relaxed = true))
                }
            coEvery { tokenManager.loadIfAbsent() } returns
                Result.success(StreamToken.fromString("tok"))
            coEvery { socketSession.connect(any()) } returns Result.success(connectedState)
            every { connectionIdHolder.setConnectionId("conn-1") } returns Result.success("conn-1")

            assertSame(connectedUser, client.connect().getOrThrow())
            capturedListener!!.onState(connectedState)
            capturedListener!!.onState(
                StreamConnectionState.Disconnected(
                    IllegalStateException("JSON input: distinctive-payload-fragment")
                )
            )
            advanceUntilIdle()

            val logged = recordingLogger.messages
            assertTrue(logged.any { it == "Connected to socket: Connected(userId=u1)" })
            assertTrue(logged.any { it == "[client#onState]: Connected(userId=u1)" })
            assertTrue(
                logged.any { it == "[client#onState]: Disconnected(cause=IllegalStateException)" }
            )
            assertEquals(emptyList<String>(), logged.filter { it.contains("distinctive") })
        }

    @Test
    fun `recovery does not log the network snapshot`() = runTest {
        val recordingLogger = RecordingLogger()
        logger = recordingLogger
        var networkListener: StreamNetworkAndLifecycleMonitorListener? = null
        val networkMonitor = capturingNetworkMonitor { networkListener = it }
        val snapshot =
            StreamNetworkInfo.Snapshot(
                signal =
                    StreamNetworkInfo.Signal.Wifi(
                        rssiDbm = -40,
                        level0to4 = 4,
                        ssid = "distinctive-ssid",
                        bssid = "distinctive-bssid",
                        frequencyMhz = 5180,
                    )
            )
        val networkState = StreamNetworkState.Available(snapshot)
        val recoveryEvaluator = mockk<StreamConnectionRecoveryEvaluator>()
        coEvery { recoveryEvaluator.evaluate(any(), any(), any()) } returnsMany
            listOf(
                Result.success(Recovery.Connect(snapshot)),
                Result.success(Recovery.Disconnect(networkState)),
            )
        stubSubscriptionManager()
        coEvery { tokenManager.loadIfAbsent() } returns Result.failure(RuntimeException("no token"))
        every { socketSession.disconnect() } returns Result.success(Unit)
        every { socketSession.subscribe(any<StreamClientListener>(), any()) } returns
            Result.success(mockk(relaxed = true))
        val client = createClient(this, networkMonitor, recoveryEvaluator)
        client.connect().onFailure {}
        advanceUntilIdle()
        val listener = networkListener ?: error("Network listener not registered")

        listener.onNetworkAndLifecycleState(networkState, StreamLifecycleState.Foreground)
        advanceUntilIdle()
        listener.onNetworkAndLifecycleState(networkState, StreamLifecycleState.Background)
        advanceUntilIdle()

        val logged = recordingLogger.messages
        assertEquals(2, logged.count { it == "[debounce] Delivering settled value" })
        assertTrue(logged.any { it == "[recovery] Connecting: Snapshot" })
        assertTrue(logged.any { it == "[recovery] Disconnecting: Available" })
        assertEquals(emptyList<String>(), logged.filter { it.contains("distinctive") })
    }
}
