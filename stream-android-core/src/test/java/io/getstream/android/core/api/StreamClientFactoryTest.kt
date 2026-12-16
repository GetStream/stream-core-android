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

@file:OptIn(StreamInternalApi::class)

package io.getstream.android.core.api

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleObserver
import io.getstream.android.core.annotations.StreamInternalApi
import io.getstream.android.core.api.authentication.StreamTokenManager
import io.getstream.android.core.api.authentication.StreamTokenProvider
import io.getstream.android.core.api.log.StreamLogger
import io.getstream.android.core.api.log.StreamLoggerProvider
import io.getstream.android.core.api.model.StreamUser
import io.getstream.android.core.api.model.config.StreamClientSerializationConfig
import io.getstream.android.core.api.model.config.StreamHttpConfig
import io.getstream.android.core.api.model.config.StreamSocketConfig
import io.getstream.android.core.api.model.connection.StreamConnectionState
import io.getstream.android.core.api.model.exceptions.StreamEndpointException
import io.getstream.android.core.api.model.value.StreamApiKey
import io.getstream.android.core.api.model.value.StreamHttpClientInfoHeader
import io.getstream.android.core.api.model.value.StreamHttpUrl
import io.getstream.android.core.api.model.value.StreamToken
import io.getstream.android.core.api.model.value.StreamUserId
import io.getstream.android.core.api.model.value.StreamWsUrl
import io.getstream.android.core.api.observers.lifecycle.StreamLifecycleMonitor
import io.getstream.android.core.api.observers.network.StreamNetworkMonitor
import io.getstream.android.core.api.processing.StreamEventAggregator
import io.getstream.android.core.api.processing.StreamSerialProcessingQueue
import io.getstream.android.core.api.processing.StreamSingleFlightProcessor
import io.getstream.android.core.api.recovery.StreamConnectionRecoveryEvaluator
import io.getstream.android.core.api.serialization.StreamEventSerialization
import io.getstream.android.core.api.socket.StreamConnectionIdHolder
import io.getstream.android.core.api.socket.StreamWebSocketFactory
import io.getstream.android.core.api.socket.listeners.StreamClientListener
import io.getstream.android.core.api.socket.monitor.StreamHealthMonitor
import io.getstream.android.core.api.subscribe.StreamSubscriptionManager
import io.getstream.android.core.internal.client.StreamClientImpl
import io.getstream.android.core.internal.http.interceptor.StreamApiKeyInterceptor
import io.getstream.android.core.internal.http.interceptor.StreamAuthInterceptor
import io.getstream.android.core.internal.http.interceptor.StreamClientInfoInterceptor
import io.getstream.android.core.internal.http.interceptor.StreamConnectionIdInterceptor
import io.getstream.android.core.internal.http.interceptor.StreamEndpointErrorInterceptor
import io.getstream.android.core.internal.http.interceptor.StreamScopedInterceptor
import io.getstream.android.core.internal.serialization.StreamCompositeEventSerializationImpl
import io.getstream.android.core.internal.socket.StreamSocketSession
import io.getstream.android.core.internal.socket.StreamWebSocketImpl
import io.getstream.android.core.internal.subscribe.StreamSubscriptionManagerImpl
import io.getstream.android.core.testutil.assertFieldEquals
import io.getstream.android.core.testutil.readPrivateField
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Test

internal class StreamClientFactoryTest {

    private val dispatcher = StandardTestDispatcher()
    private val testScope = TestScope(dispatcher)
    private val productSerializer = mockk<StreamEventSerialization<Any>>(relaxed = true)
    private val serializationConfig = StreamClientSerializationConfig.default(productSerializer)
    private val logProvider =
        object : StreamLoggerProvider {
            override fun taggedLogger(tag: String): StreamLogger =
                object : StreamLogger {
                    override fun log(
                        level: StreamLogger.LogLevel,
                        throwable: Throwable?,
                        message: () -> String,
                    ) {
                        // no-op for tests
                    }
                }
        }

    private data class Dependencies(
        val socketConfig: StreamSocketConfig,
        val user: StreamUser,
        val clientSubscriptionManager: StreamSubscriptionManager<StreamClientListener>,
        val tokenProvider: StreamTokenProvider,
        val tokenManager: StreamTokenManager,
        val singleFlight: StreamSingleFlightProcessor,
        val serialQueue: StreamSerialProcessingQueue,
        val connectionIdHolder: StreamConnectionIdHolder,
        val socketFactory: StreamWebSocketFactory,
        val healthMonitor: StreamHealthMonitor,
        val eventAggregator: StreamEventAggregator<Any>,
        val lifecycleMonitor: StreamLifecycleMonitor,
        val networkMonitor: StreamNetworkMonitor,
        val connectionRecoveryEvaluator: StreamConnectionRecoveryEvaluator,
    )

    private fun createDependencies(): Dependencies =
        Dependencies(
            socketConfig =
                StreamSocketConfig.jwt(
                    url = StreamWsUrl.fromString("wss://test.stream/video"),
                    apiKey = StreamApiKey.fromString("key123"),
                    clientInfoHeader =
                        StreamHttpClientInfoHeader.create(
                            product = "android",
                            productVersion = "1.0",
                            os = "android",
                            apiLevel = 33,
                            deviceModel = "Pixel",
                            app = "test-app",
                            appVersion = "1.0.0",
                        ),
                ),
            user = StreamUser(id = StreamUserId.fromString("user-123")),
            clientSubscriptionManager = mockk(relaxed = true),
            tokenProvider = mockk(relaxed = true),
            tokenManager = mockk(relaxed = true),
            singleFlight = mockk(relaxed = true),
            serialQueue = mockk(relaxed = true),
            connectionIdHolder = mockk(relaxed = true),
            socketFactory = mockk(relaxed = true),
            healthMonitor = mockk(relaxed = true),
            eventAggregator = mockk(relaxed = true),
            lifecycleMonitor = mockk(relaxed = true),
            networkMonitor = mockk(relaxed = true),
            connectionRecoveryEvaluator = mockk(relaxed = true),
        )

    private fun buildClient(
        deps: Dependencies,
        httpConfig: StreamHttpConfig? = null,
    ): StreamClient {
        return createStreamClientInternal(
            context = mockk(relaxed = true),
            user = deps.user,
            products = listOf("feeds"),
            socketConfig = deps.socketConfig,
            clientSubscriptionManager = deps.clientSubscriptionManager,
            tokenProvider = deps.tokenProvider,
            tokenManager = deps.tokenManager,
            singleFlight = deps.singleFlight,
            serialQueue = deps.serialQueue,
            scope = testScope,
            connectionIdHolder = deps.connectionIdHolder,
            socketFactory = deps.socketFactory,
            healthMonitor = deps.healthMonitor,
            eventAggregator = deps.eventAggregator,
            httpConfig = httpConfig,
            serializationConfig = serializationConfig,
            logProvider = logProvider,
            networkMonitor = deps.networkMonitor,
            lifecycleMonitor = deps.lifecycleMonitor,
            connectionRecoveryEvaluator = deps.connectionRecoveryEvaluator,
        )
    }

    private fun createClient(
        httpConfig: StreamHttpConfig? = null
    ): Pair<StreamClient, Dependencies> {
        val deps = createDependencies()
        val client = buildClient(deps = deps, httpConfig = httpConfig)
        return client to deps
    }

    @Test
    fun `StreamClient factory wires core dependencies`() {
        // Given

        // When
        val (client, deps) = createClient()

        // Then
        assertTrue(client is StreamClientImpl<*>)
        assertTrue(client.connectionState.value is StreamConnectionState.Idle)

        // Verify client level wiring
        client.assertFieldEquals("user", deps.user)
        client.assertFieldEquals("tokenManager", deps.tokenManager)
        client.assertFieldEquals("singleFlight", deps.singleFlight)
        client.assertFieldEquals("serialQueue", deps.serialQueue)
        client.assertFieldEquals("connectionIdHolder", deps.connectionIdHolder)
        client.assertFieldEquals("subscriptionManager", deps.clientSubscriptionManager)
        val scope = client.readPrivateField("scope") as CoroutineScope

        assertNotSame(testScope, scope)

        // socket session wiring
        val socketSession = client.readPrivateField("socketSession") as StreamSocketSession<*>
        socketSession.assertFieldEquals("config", deps.socketConfig)
        socketSession.assertFieldEquals("healthMonitor", deps.healthMonitor)
        socketSession.assertFieldEquals("aggregator", deps.eventAggregator)
        socketSession.assertFieldEquals("products", listOf("feeds"))

        val internalSocket = socketSession.readPrivateField("internalSocket")
        assertTrue(internalSocket is StreamWebSocketImpl<*>)

        val eventParser = socketSession.readPrivateField("eventParser")
        assertTrue(eventParser is StreamCompositeEventSerializationImpl<*>)

        val sessionSubscriptionManager = socketSession.readPrivateField("subscriptionManager")
        assertTrue(sessionSubscriptionManager is StreamSubscriptionManager<*>)
    }

    @Test
    fun `StreamClient factory attaches automatic and custom http interceptors`() {
        // Given
        val builder = OkHttpClient.Builder()
        val customInterceptor = Interceptor { chain -> chain.proceed(chain.request()) }
        val httpConfig =
            StreamHttpConfig(
                httpBuilder = builder,
                automaticInterceptors = true,
                configuredInterceptors = setOf(customInterceptor),
            )

        // When
        val (client, deps) = createClient(httpConfig)
        val interceptors = builder.interceptors()

        // Then
        assertEquals(6, interceptors.size)
        assertTrue(interceptors[0] is StreamClientInfoInterceptor)
        assertTrue(interceptors[1] is StreamApiKeyInterceptor)
        assertTrue(interceptors[2] is StreamConnectionIdInterceptor)
        assertTrue(interceptors[3] is StreamEndpointErrorInterceptor)
        assertTrue(interceptors[4] is StreamAuthInterceptor)
        assertEquals(customInterceptor, interceptors[5])

        val clientInfoInterceptor = interceptors[0] as StreamClientInfoInterceptor
        val storedClientInfo = clientInfoInterceptor.readPrivateField("clientInfo")
        when (storedClientInfo) {
            is String -> assertEquals(deps.socketConfig.clientInfoHeader.rawValue, storedClientInfo)
            else -> assertEquals(deps.socketConfig.clientInfoHeader, storedClientInfo)
        }

        val apiKeyInterceptor = interceptors[1] as StreamApiKeyInterceptor
        val storedApiKey = apiKeyInterceptor.readPrivateField("apiKey")
        when (storedApiKey) {
            is String -> assertEquals(deps.socketConfig.apiKey.rawValue, storedApiKey)
            else -> assertEquals(deps.socketConfig.apiKey, storedApiKey)
        }

        val connectionInterceptor = interceptors[2] as StreamConnectionIdInterceptor
        connectionInterceptor.assertFieldEquals("connectionIdHolder", deps.connectionIdHolder)

        val session =
            (client as StreamClientImpl<*>).readPrivateField("socketSession")
                as StreamSocketSession<*>
        val jsonSerialization = session.readPrivateField("jsonSerialization")

        val authInterceptor = interceptors[4] as StreamAuthInterceptor
        authInterceptor.assertFieldEquals("tokenManager", deps.tokenManager)
        authInterceptor.assertFieldEquals("authType", "jwt")
        assertEquals(jsonSerialization, authInterceptor.readPrivateField("jsonParser"))

        val errorInterceptor = interceptors[3] as StreamEndpointErrorInterceptor
        assertEquals(jsonSerialization, errorInterceptor.readPrivateField("jsonParser"))
    }

    @Test
    fun `automatic interceptors refresh the token once and retry on a token error`() {
        withAutomaticChain { server, http, deps ->
            server.enqueue(MockResponse().setResponseCode(401).setBody(errorBody(code = 40)))
            server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))

            http.newCall(Request.Builder().url(server.url("/v1/ping")).build()).execute().use {
                assertTrue(it.isSuccessful)
            }

            assertEquals("t1", server.takeRequest().getHeader("Authorization"))
            assertEquals("t2", server.takeRequest().getHeader("Authorization"))
            assertEquals(2, server.requestCount)
            verify(exactly = 1) { deps.tokenManager.invalidate() }
            coVerify(exactly = 1) { deps.tokenManager.refresh() }
        }
    }

    @Test
    fun `automatic interceptors surface a non-token error without refreshing`() {
        withAutomaticChain { server, http, deps ->
            server.enqueue(MockResponse().setResponseCode(400).setBody(errorBody(code = 4)))

            val error =
                assertFailsWith<StreamEndpointException> {
                    http.newCall(Request.Builder().url(server.url("/v1/ping")).build()).execute()
                }

            assertEquals(4, error.apiError?.code)
            assertEquals(1, server.requestCount)
            verify(exactly = 0) { deps.tokenManager.invalidate() }
            coVerify(exactly = 0) { deps.tokenManager.refresh() }
        }
    }

    @Test
    fun `automatic interceptors retry a token error only once`() {
        withAutomaticChain { server, http, deps ->
            server.enqueue(MockResponse().setResponseCode(401).setBody(errorBody(code = 40)))
            server.enqueue(MockResponse().setResponseCode(401).setBody(errorBody(code = 40)))

            val error =
                assertFailsWith<StreamEndpointException> {
                    http.newCall(Request.Builder().url(server.url("/v1/ping")).build()).execute()
                }

            assertEquals(40, error.apiError?.code)
            assertEquals(2, server.requestCount)
            coVerify(exactly = 1) { deps.tokenManager.refresh() }
        }
    }

    @Test
    fun `automatic interceptors keep the token error code when refresh fails`() {
        withAutomaticChain { server, http, deps ->
            val failure = IllegalStateException("provider down")
            coEvery { deps.tokenManager.refresh() } returns Result.failure(failure)
            server.enqueue(MockResponse().setResponseCode(401).setBody(errorBody(code = 40)))

            val error =
                assertFailsWith<StreamEndpointException> {
                    http.newCall(Request.Builder().url(server.url("/v1/ping")).build()).execute()
                }

            assertEquals(40, error.apiError?.code)
            assertEquals(failure, error.cause)
        }
    }

    @Test
    fun `automatic interceptors refresh once for concurrent token errors`() {
        val requests = 8
        val allRejected = CountDownLatch(requests)
        val answered = AtomicInteger()
        withRealTokenManager { server, http, providerCalls ->
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        if (request.getHeader("Authorization") == "t1") {
                            // Answer once every request was sent with the expired token, one
                            // after another and slower than a refresh, so most token errors
                            // arrive after an earlier refresh already finished.
                            allRejected.countDown()
                            allRejected.await(5, TimeUnit.SECONDS)
                            Thread.sleep(answered.getAndIncrement() * 150L)
                            MockResponse().setResponseCode(401).setBody(errorBody(code = 40))
                        } else {
                            MockResponse().setResponseCode(200).setBody("{}")
                        }
                }
            val pool = Executors.newFixedThreadPool(requests)
            try {
                val calls =
                    List(requests) {
                        pool.submit(
                            Callable {
                                http
                                    .newCall(Request.Builder().url(server.url("/v1/ping")).build())
                                    .execute()
                                    .use { it.isSuccessful }
                            }
                        )
                    }

                assertTrue(calls.all { it.get(15, TimeUnit.SECONDS) })
            } finally {
                pool.shutdownNow()
            }
            assertEquals(1, providerCalls.get())
        }
    }

    @Test
    fun `automatic interceptors reuse a completed refresh for a late token error`() {
        val lateSent = CountDownLatch(1)
        val answerLate = CountDownLatch(1)
        withRealTokenManager { server, http, providerCalls ->
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        if (request.getHeader("Authorization") != "t1") {
                            return MockResponse().setResponseCode(200).setBody("{}")
                        }
                        if (request.path?.startsWith("/late") == true) {
                            lateSent.countDown()
                            answerLate.await(5, TimeUnit.SECONDS)
                        }
                        return MockResponse().setResponseCode(401).setBody(errorBody(code = 40))
                    }
                }
            val pool = Executors.newSingleThreadExecutor()
            try {
                val late =
                    pool.submit(
                        Callable {
                            http
                                .newCall(Request.Builder().url(server.url("/late")).build())
                                .execute()
                                .use { it.isSuccessful }
                        }
                    )
                assertTrue(lateSent.await(5, TimeUnit.SECONDS))

                http.newCall(Request.Builder().url(server.url("/first")).build()).execute().use {
                    assertTrue(it.isSuccessful)
                }
                assertEquals(1, providerCalls.get())

                answerLate.countDown()
                assertTrue(late.get(10, TimeUnit.SECONDS))
            } finally {
                pool.shutdownNow()
            }
            assertEquals(1, providerCalls.get())
        }
    }

    /**
     * Like [withAutomaticChain], with a real token manager holding the expired token `t1` and a
     * provider that returns `t2` and counts its calls.
     */
    private fun withRealTokenManager(block: (MockWebServer, OkHttpClient, AtomicInteger) -> Unit) {
        val providerCalls = AtomicInteger()
        val provider =
            object : StreamTokenProvider {
                override suspend fun loadToken(userId: StreamUserId): StreamToken {
                    providerCalls.incrementAndGet()
                    delay(50)
                    return StreamToken.fromString("t2")
                }
            }
        val refreshScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val base = createDependencies()
        val tokenManager =
            StreamTokenManager(base.user.id, provider, StreamSingleFlightProcessor(refreshScope))
        tokenManager.setToken(StreamToken.fromString("t1"))
        val deps = base.copy(tokenManager = tokenManager)
        every { deps.connectionIdHolder.getConnectionId() } returns Result.success(null)
        val builder = OkHttpClient.Builder()

        val server = MockWebServer().apply { start() }
        try {
            buildClient(deps, scopedConfig(builder, server))
            block(server, builder.build(), providerCalls)
        } finally {
            server.shutdown()
            refreshScope.cancel()
        }
    }

    private fun errorBody(code: Int): String =
        """{"code":$code,"message":"error $code","StatusCode":400,"duration":"1ms"}"""

    private fun scopedConfig(builder: OkHttpClient.Builder, server: MockWebServer) =
        StreamHttpConfig(httpBuilder = builder, baseUrl = StreamHttpUrl(server.url("/").toString()))

    /**
     * Builds the OkHttp client exactly as the [StreamClient] factory wires it, with the server as
     * the base URL.
     */
    private fun withAutomaticChain(block: (MockWebServer, OkHttpClient, Dependencies) -> Unit) {
        val builder = OkHttpClient.Builder()
        val deps = createDependencies()
        every { deps.connectionIdHolder.getConnectionId() } returns Result.success(null)
        coEvery { deps.tokenManager.loadIfAbsent() } returns
            Result.success(StreamToken.fromString("t1"))
        every { deps.tokenManager.invalidate() } returns Result.success(Unit)
        coEvery { deps.tokenManager.refresh() } returns Result.success(StreamToken.fromString("t2"))

        val server = MockWebServer().apply { start() }
        try {
            buildClient(deps, scopedConfig(builder, server))
            block(server, builder.build(), deps)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `automatic interceptors send credentials to the base url`() {
        withScopedChain { baseServer, _, http, _ ->
            baseServer.enqueue(MockResponse().setResponseCode(200).setBody("{}"))

            http.newCall(Request.Builder().url(baseServer.url("/v1/ping")).build()).execute().use {
                assertTrue(it.isSuccessful)
            }

            val recorded = baseServer.takeRequest()
            assertEquals("t1", recorded.getHeader("Authorization"))
            assertEquals("jwt", recorded.getHeader("stream-auth-type"))
            assertEquals("key123", recorded.requestUrl!!.queryParameter("api_key"))
            assertEquals("conn-1", recorded.requestUrl!!.queryParameter("connection_id"))
            assertNotNull(recorded.getHeader("X-Stream-Client"))
        }
    }

    @Test
    fun `automatic interceptors keep credentials away from other origins`() {
        withScopedChain { _, otherServer, http, deps ->
            otherServer.enqueue(MockResponse().setResponseCode(200).setBody("{}"))

            http
                .newCall(Request.Builder().url(otherServer.url("/image.png")).build())
                .execute()
                .use { assertTrue(it.isSuccessful) }

            val recorded = otherServer.takeRequest()
            assertEquals("/image.png", recorded.path)
            assertNull(recorded.getHeader("Authorization"))
            assertNull(recorded.getHeader("stream-auth-type"))
            assertNull(recorded.getHeader("X-Stream-Client"))
            coVerify(exactly = 0) { deps.tokenManager.loadIfAbsent() }
        }
    }

    @Test
    fun `automatic interceptors leave a token error from another origin alone`() {
        withScopedChain { _, otherServer, http, deps ->
            otherServer.enqueue(MockResponse().setResponseCode(401).setBody(errorBody(code = 40)))

            http
                .newCall(Request.Builder().url(otherServer.url("/image.png")).build())
                .execute()
                .use { response ->
                    assertEquals(401, response.code)
                    assertEquals(errorBody(code = 40), response.body?.string())
                }

            assertEquals(1, otherServer.requestCount)
            val recorded = otherServer.takeRequest()
            assertEquals("/image.png", recorded.path)
            assertNull(recorded.getHeader("Authorization"))
            assertNull(recorded.getHeader("X-Stream-Client"))
            coVerify(exactly = 0) { deps.tokenManager.loadIfAbsent() }
            verify(exactly = 0) { deps.tokenManager.invalidate() }
            coVerify(exactly = 0) { deps.tokenManager.refresh() }
        }
    }

    @Test
    fun `new config constructor wraps all five automatic interceptors`() {
        val builder = OkHttpClient.Builder()

        createClient(
            StreamHttpConfig(
                httpBuilder = builder,
                baseUrl = StreamHttpUrl("https://chat.stream-io-api.com"),
            )
        )

        assertEquals(5, builder.interceptors().size)
        assertTrue(builder.interceptors().all { it is StreamScopedInterceptor })
    }

    @Test
    fun `deprecated config constructor keeps sending credentials to every origin`() {
        val unscoped: (OkHttpClient.Builder, MockWebServer) -> StreamHttpConfig = { builder, _ ->
            @Suppress("DEPRECATION") StreamHttpConfig(builder)
        }
        withScopedChain(unscoped) { baseServer, otherServer, http, _ ->
            listOf(baseServer, otherServer).forEach { server ->
                server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))

                http.newCall(Request.Builder().url(server.url("/v1/ping")).build()).execute().use {
                    assertTrue(it.isSuccessful)
                }

                val recorded = server.takeRequest()
                assertEquals("t1", recorded.getHeader("Authorization"))
                assertEquals("key123", recorded.requestUrl!!.queryParameter("api_key"))
                assertEquals("conn-1", recorded.requestUrl!!.queryParameter("connection_id"))
                assertNotNull(recorded.getHeader("X-Stream-Client"))
            }
        }
    }

    @Test
    fun `deprecated config constructor still turns an error from any origin into an exception`() {
        val unscoped: (OkHttpClient.Builder, MockWebServer) -> StreamHttpConfig = { builder, _ ->
            @Suppress("DEPRECATION") StreamHttpConfig(builder)
        }
        withScopedChain(unscoped) { _, otherServer, http, _ ->
            otherServer.enqueue(MockResponse().setResponseCode(400).setBody(errorBody(code = 4)))

            val error =
                assertFailsWith<StreamEndpointException> {
                    http
                        .newCall(Request.Builder().url(otherServer.url("/v1/ping")).build())
                        .execute()
                }

            assertEquals(4, error.apiError?.code)
        }
    }

    @Test
    fun `StreamClient factory rejects an invalid base url`() {
        val httpConfig =
            StreamHttpConfig(
                httpBuilder = OkHttpClient.Builder(),
                baseUrl = StreamHttpUrl("not a url"),
            )

        val error = assertFailsWith<IllegalArgumentException> { createClient(httpConfig) }
        assertTrue(error.message!!.contains("not a url"))
    }

    @Test
    fun `an invalid base url leaves no child job on the caller scope`() {
        val parent = testScope.coroutineContext[Job]!!
        val httpConfig =
            StreamHttpConfig(
                httpBuilder = OkHttpClient.Builder(),
                baseUrl = StreamHttpUrl("not a url"),
            )

        assertFailsWith<IllegalArgumentException> { createClient(httpConfig) }

        assertEquals(0, parent.children.count())
    }

    @Test
    fun `StreamClient factory rejects an invalid base url without automatic interceptors`() {
        val httpConfig =
            StreamHttpConfig(
                httpBuilder = OkHttpClient.Builder(),
                automaticInterceptors = false,
                baseUrl = StreamHttpUrl("wss://chat.stream-io-api.com"),
            )

        assertFailsWith<IllegalArgumentException> { createClient(httpConfig) }
    }

    /**
     * Like [withAutomaticChain], with two servers: by default the base URL is the first one, and
     * the second is another origin (same host, different port).
     */
    private fun withScopedChain(
        config: (OkHttpClient.Builder, MockWebServer) -> StreamHttpConfig = { builder, baseServer ->
            StreamHttpConfig(
                httpBuilder = builder,
                baseUrl = StreamHttpUrl(baseServer.url("/").toString()),
            )
        },
        block: (MockWebServer, MockWebServer, OkHttpClient, Dependencies) -> Unit,
    ) {
        val baseServer = MockWebServer().apply { start() }
        val otherServer = MockWebServer().apply { start() }
        try {
            val builder = OkHttpClient.Builder()
            val deps = createDependencies()
            every { deps.connectionIdHolder.getConnectionId() } returns Result.success("conn-1")
            coEvery { deps.tokenManager.loadIfAbsent() } returns
                Result.success(StreamToken.fromString("t1"))
            buildClient(deps, config(builder, baseServer))
            block(baseServer, otherServer, builder.build(), deps)
        } finally {
            baseServer.shutdown()
            otherServer.shutdown()
        }
    }

    @Test
    fun `StreamClient factory respects disabled automatic interceptors`() {
        // Given
        val builder = OkHttpClient.Builder()
        val customInterceptor = Interceptor { chain -> chain.proceed(chain.request()) }
        val httpConfig =
            StreamHttpConfig(
                httpBuilder = builder,
                automaticInterceptors = false,
                configuredInterceptors = setOf(customInterceptor),
            )

        // When
        createClient(httpConfig)

        // Then
        assertEquals(listOf(customInterceptor), builder.interceptors())
    }

    @Test
    fun `StreamClient factory default subscription manager listener limits`() {
        val context = mockk<android.content.Context>(relaxed = true)
        val fakeAndroidComponents =
            object : io.getstream.android.core.api.components.StreamAndroidComponentsProvider {
                override fun connectivityManager(): Result<android.net.ConnectivityManager> =
                    Result.success(mockk(relaxed = true))

                override fun wifiManager(): Result<android.net.wifi.WifiManager> =
                    Result.success(mockk(relaxed = true))

                override fun telephonyManager(): Result<android.telephony.TelephonyManager> =
                    Result.success(mockk(relaxed = true))

                override fun lifecycle(): Lifecycle =
                    object : Lifecycle() {
                        override fun addObserver(observer: LifecycleObserver) {}

                        override fun removeObserver(observer: LifecycleObserver) {}

                        override val currentState: Lifecycle.State
                            get() = Lifecycle.State.CREATED
                    }
            }
        val tokenProvider =
            object : StreamTokenProvider {
                override suspend fun loadToken(userId: StreamUserId): StreamToken =
                    StreamToken.fromString("token")
            }

        val user =
            StreamUser(
                id = StreamUserId.fromString("user-123"),
                name = "name",
                imageURL = "image",
                customData = mapOf("custom" to "data"),
            )
        val client =
            createStreamClientInternal(
                scope = testScope,
                context = context,
                user = user,
                products = listOf("feeds"),
                socketConfig =
                    StreamSocketConfig.jwt(
                        url = StreamWsUrl.fromString("wss://test.stream/video"),
                        apiKey = StreamApiKey.fromString("key123"),
                        clientInfoHeader =
                            StreamHttpClientInfoHeader.create(
                                product = "android",
                                productVersion = "1.0",
                                os = "android",
                                apiLevel = 33,
                                deviceModel = "Pixel",
                                app = "test-app",
                                appVersion = "1.0.0",
                            ),
                    ),
                tokenProvider = tokenProvider,
                serializationConfig = serializationConfig,
                androidComponentsProvider = fakeAndroidComponents,
                logProvider = logProvider,
            )

        val manager =
            (client as StreamClientImpl<*>).readPrivateField("subscriptionManager")
                as StreamSubscriptionManagerImpl<*>
        manager.assertFieldEquals("maxStrongSubscriptions", 250)
        manager.assertFieldEquals("maxWeakSubscriptions", 250)
    }
}
