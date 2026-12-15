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

package io.getstream.android.core.internal.http.interceptor

import io.getstream.android.core.api.authentication.StreamTokenManager
import io.getstream.android.core.api.model.exceptions.StreamEndpointErrorData
import io.getstream.android.core.api.model.value.StreamApiKey
import io.getstream.android.core.api.model.value.StreamHttpUrl
import io.getstream.android.core.api.model.value.StreamToken
import io.getstream.android.core.api.serialization.StreamJsonSerialization
import io.getstream.android.core.internal.socket.connection.StreamConnectionIdHolderImpl
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Before
import org.junit.Test

class StreamBaseUrlScopeTest {
    private lateinit var baseServer: MockWebServer
    private lateinit var otherServer: MockWebServer
    private lateinit var baseUrl: HttpUrl

    @Before
    fun setUp() {
        baseServer = MockWebServer().apply { start() }
        otherServer = MockWebServer().apply { start() }
        baseUrl = baseServer.url("/")
    }

    @After
    fun tearDown() {
        baseServer.shutdown()
        otherServer.shutdown()
    }

    // --- Origin match ---

    @Test
    fun `every url is in scope when there is no base url`() {
        assertTrue("https://example.com/v1/ping".toHttpUrl().isInScopeOf(null))
    }

    @Test
    fun `same scheme host and port is in scope whatever the path`() {
        val base = "https://chat.stream-io-api.com/api/v2/".toHttpUrl()

        assertTrue("https://chat.stream-io-api.com/other/path?x=1".toHttpUrl().isInScopeOf(base))
    }

    @Test
    fun `host case and default port are normalised`() {
        val base = "https://chat.stream-io-api.com".toHttpUrl()

        assertTrue("https://CHAT.Stream-IO-Api.com:443/v1/ping".toHttpUrl().isInScopeOf(base))
    }

    @Test
    fun `scheme mismatch is out of scope`() {
        val base = "https://chat.stream-io-api.com".toHttpUrl()

        assertFalse("http://chat.stream-io-api.com/v1/ping".toHttpUrl().isInScopeOf(base))
        assertFalse("http://chat.stream-io-api.com:443/v1/ping".toHttpUrl().isInScopeOf(base))
    }

    @Test
    fun `host mismatch is out of scope`() {
        val base = "https://chat.stream-io-api.com".toHttpUrl()

        assertFalse("https://example.com/v1/ping".toHttpUrl().isInScopeOf(base))
        assertFalse("https://evil.chat.stream-io-api.com/v1/ping".toHttpUrl().isInScopeOf(base))
    }

    @Test
    fun `port mismatch is out of scope`() {
        val base = "https://chat.stream-io-api.com".toHttpUrl()

        assertFalse("https://chat.stream-io-api.com:8443/v1/ping".toHttpUrl().isInScopeOf(base))
    }

    @Test
    fun `toScopeUrl parses a valid base url`() {
        val parsed = StreamHttpUrl("https://chat.stream-io-api.com/api/v2/").toScopeUrl()

        assertEquals("https://chat.stream-io-api.com/api/v2/".toHttpUrl(), parsed)
    }

    @Test
    fun `toScopeUrl rejects a value that is not an http url`() {
        assertFailsWith<IllegalArgumentException> { StreamHttpUrl("not a url").toScopeUrl() }
        assertFailsWith<IllegalArgumentException> {
            StreamHttpUrl("wss://chat.stream-io-api.com").toScopeUrl()
        }
    }

    // --- API key ---

    @Test
    fun `api key is added for the base url`() {
        val client = client(StreamApiKeyInterceptor(StreamApiKey.fromString("key123"), baseUrl))

        val recorded = execute(client, baseServer, "/v1/resources?x=1")

        assertEquals("key123", recorded.requestUrl!!.queryParameter("api_key"))
        assertEquals("1", recorded.requestUrl!!.queryParameter("x"))
    }

    @Test
    fun `api key is not added for another origin`() {
        val client = client(StreamApiKeyInterceptor(StreamApiKey.fromString("key123"), baseUrl))

        val recorded = execute(client, otherServer, "/image.png?x=1")

        assertEquals("/image.png?x=1", recorded.path)
    }

    // --- Connection ID ---

    @Test
    fun `connection id is added for the base url`() {
        val holder = StreamConnectionIdHolderImpl().apply { setConnectionId("abc123").getOrThrow() }
        val client = client(StreamConnectionIdInterceptor(holder, baseUrl))

        val recorded = execute(client, baseServer, "/v1/resources?x=1")

        assertEquals("abc123", recorded.requestUrl!!.queryParameter("connection_id"))
        assertEquals("1", recorded.requestUrl!!.queryParameter("x"))
    }

    @Test
    fun `connection id is not added for another origin`() {
        val holder = StreamConnectionIdHolderImpl().apply { setConnectionId("abc123").getOrThrow() }
        val client = client(StreamConnectionIdInterceptor(holder, baseUrl))

        val recorded = execute(client, otherServer, "/image.png?x=1")

        assertEquals("/image.png?x=1", recorded.path)
    }

    // --- Auth ---

    @Test
    fun `auth headers are added for the base url`() {
        val tokenManager = mockk<StreamTokenManager>()
        coEvery { tokenManager.loadIfAbsent() } returns Result.success(StreamToken.fromString("t1"))
        val client = client(StreamAuthInterceptor(tokenManager, mockk(), "jwt", baseUrl))

        val recorded = execute(client, baseServer, "/v1/ping")

        assertEquals("jwt", recorded.getHeader("stream-auth-type"))
        assertEquals("t1", recorded.getHeader("Authorization"))
    }

    @Test
    fun `auth headers are not added and no token is loaded for another origin`() {
        val tokenManager = mockk<StreamTokenManager>()
        val client = client(StreamAuthInterceptor(tokenManager, mockk(), "jwt", baseUrl))

        val recorded = execute(client, otherServer, "/image.png")

        assertNull(recorded.getHeader("stream-auth-type"))
        assertNull(recorded.getHeader("Authorization"))
        coVerify(exactly = 0) { tokenManager.loadIfAbsent() }
    }

    @Test
    fun `token error from another origin does not refresh or retry`() {
        val tokenManager = mockk<StreamTokenManager>()
        val json = mockk<StreamJsonSerialization>()
        val tokenError = mockk<StreamEndpointErrorData>().also { every { it.code } returns 40 }
        every { json.fromJson(any(), StreamEndpointErrorData::class.java) } returns
            Result.success(tokenError)
        val client = client(StreamAuthInterceptor(tokenManager, json, "jwt", baseUrl))
        otherServer.enqueue(MockResponse().setResponseCode(401).setBody("""{"code":40}"""))

        val request = Request.Builder().url(otherServer.url("/image.png")).build()
        client.newCall(request).execute().use { assertEquals(401, it.code) }

        assertEquals(1, otherServer.requestCount)
        assertNull(otherServer.takeRequest().getHeader("Authorization"))
        coVerify(exactly = 0) { tokenManager.loadIfAbsent() }
        verify(exactly = 0) { tokenManager.invalidate() }
        coVerify(exactly = 0) { tokenManager.refresh() }
    }

    // --- Helpers ---

    private fun client(interceptor: Interceptor): OkHttpClient =
        OkHttpClient.Builder().addInterceptor(interceptor).build()

    private fun execute(
        client: OkHttpClient,
        server: MockWebServer,
        path: String,
    ): RecordedRequest {
        server.enqueue(MockResponse().setResponseCode(200))
        client.newCall(Request.Builder().url(server.url(path)).build()).execute().close()
        return server.takeRequest()
    }
}
