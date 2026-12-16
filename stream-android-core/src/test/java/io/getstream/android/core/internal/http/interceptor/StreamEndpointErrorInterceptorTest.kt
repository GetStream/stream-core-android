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

import io.getstream.android.core.api.model.exceptions.StreamEndpointErrorData
import io.getstream.android.core.api.model.exceptions.StreamEndpointException
import io.getstream.android.core.api.model.value.StreamApiKey
import io.getstream.android.core.api.serialization.StreamJsonSerialization
import io.getstream.android.core.internal.socket.connection.StreamConnectionIdHolderImpl
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import okhttp3.Connection
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Test

internal class StreamEndpointErrorInterceptorTest {

    private val request = Request.Builder().url("https://example.test/path").build()

    private fun chainReturning(response: Response) =
        object : Interceptor.Chain {
            override fun call() = throw UnsupportedOperationException()

            override fun connectTimeoutMillis() = 0

            override fun proceed(request: Request): Response = response

            override fun connection(): Connection? = null

            override fun readTimeoutMillis() = 0

            override fun request(): Request = request

            override fun withConnectTimeout(timeout: Int, unit: java.util.concurrent.TimeUnit) =
                this

            override fun withReadTimeout(timeout: Int, unit: java.util.concurrent.TimeUnit) = this

            override fun withWriteTimeout(timeout: Int, unit: java.util.concurrent.TimeUnit) = this

            override fun writeTimeoutMillis() = 0
        }

    @Test
    fun `successful response bypasses error handling`() {
        val response =
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("body".toResponseBody("text/plain".toMediaType()))
                .build()
        val interceptor = StreamEndpointErrorInterceptor(MockJsonSerialization())

        val result = interceptor.intercept(chainReturning(response))

        assertEquals(response, result)
    }

    @Test
    fun `unsuccessful response with parseable error returns api error`() {
        val error = StreamEndpointErrorData(code = 40, message = "Invalid token")
        val response =
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(401)
                .message("Unauthorized")
                .body("{\"code\":40}".toResponseBody("application/json".toMediaType()))
                .build()
        val parser = MockJsonSerialization(result = Result.success(error))
        val interceptor = StreamEndpointErrorInterceptor(parser)

        val exception =
            assertFailsWith<StreamEndpointException> {
                interceptor.intercept(chainReturning(response))
            }

        assertEquals("Failed request: https://example.test/path", exception.message)
        assertEquals(error, exception.apiError)
    }

    @Test
    fun `unsuccessful response with parse failure propagates cause`() {
        val failure = IOException("boom")
        val response =
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(500)
                .message("Server Error")
                .body("oops".toResponseBody("text/plain".toMediaType()))
                .build()
        val parser = MockJsonSerialization(result = Result.failure(failure))
        val interceptor = StreamEndpointErrorInterceptor(parser)

        val exception =
            assertFailsWith<StreamEndpointException> {
                interceptor.intercept(chainReturning(response))
            }

        assertEquals("Failed request: https://example.test/path", exception.message)
        assertEquals(failure, exception.cause)
    }

    @Test
    fun `unsuccessful response is closed before throwing`() {
        listOf(
                Result.success(StreamEndpointErrorData(code = 4)),
                Result.failure<StreamEndpointErrorData>(IOException("boom")),
            )
            .forEach { parsed ->
                val body = ClosableBody("{\"code\":4}")
                val response =
                    Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(400)
                        .message("Bad Request")
                        .body(body)
                        .build()
                val interceptor = StreamEndpointErrorInterceptor(MockJsonSerialization(parsed))

                assertFailsWith<StreamEndpointException> {
                    interceptor.intercept(chainReturning(response))
                }

                assertTrue(body.closed)
            }
    }

    @Test
    fun `exception message omits the query string`() {
        val server = MockWebServer().apply { start() }
        try {
            val holder =
                StreamConnectionIdHolderImpl().apply {
                    setConnectionId("conn-1234-session").getOrThrow()
                }
            val url = server.url("/api/v2/feeds/search?q=private+search+text")

            listOf(
                    Result.success(StreamEndpointErrorData(code = 4)),
                    Result.failure<StreamEndpointErrorData>(IOException("boom")),
                )
                .forEach { parsed ->
                    server.enqueue(MockResponse().setResponseCode(400).setBody("{}"))
                    val apiKey = StreamApiKey.fromString("my_api_key")
                    val failing =
                        OkHttpClient.Builder()
                            .addInterceptor(StreamApiKeyInterceptor(apiKey))
                            .addInterceptor(StreamConnectionIdInterceptor(holder))
                            .addInterceptor(
                                StreamEndpointErrorInterceptor(MockJsonSerialization(parsed))
                            )
                            .build()

                    val exception =
                        assertFailsWith<StreamEndpointException> {
                            failing.newCall(Request.Builder().url(url).build()).execute()
                        }

                    val sent = server.takeRequest().requestUrl!!
                    assertEquals("my_api_key", sent.queryParameter("api_key"))
                    assertEquals("conn-1234-session", sent.queryParameter("connection_id"))
                    assertEquals(
                        "Failed request: ${server.url("/api/v2/feeds/search")}",
                        exception.message,
                    )
                    listOf("?", "api_key", "connection_id", "private").forEach {
                        assertFalse(exception.message!!.contains(it))
                    }
                }
        } finally {
            server.shutdown()
        }
    }

    private class ClosableBody(content: String) : ResponseBody() {
        private val delegate = content.toResponseBody("application/json".toMediaType())
        var closed = false

        override fun contentType() = delegate.contentType()

        override fun contentLength() = delegate.contentLength()

        override fun source() = delegate.source()

        override fun close() {
            closed = true
            delegate.close()
        }
    }

    private class MockJsonSerialization(
        private val result: Result<StreamEndpointErrorData> =
            Result.failure(UnsupportedOperationException())
    ) : StreamJsonSerialization {
        override fun toJson(any: Any): Result<String> =
            Result.failure(UnsupportedOperationException())

        override fun <T : Any> fromJson(raw: String, clazz: Class<T>): Result<T> {
            @Suppress("UNCHECKED_CAST")
            return result as Result<T>
        }
    }
}
