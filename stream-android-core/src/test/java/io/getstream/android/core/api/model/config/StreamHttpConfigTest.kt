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

package io.getstream.android.core.api.model.config

import io.getstream.android.core.api.model.value.StreamHttpUrl
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import org.junit.Test

class StreamHttpConfigTest {
    private val builder = OkHttpClient.Builder()
    private val baseUrl = StreamHttpUrl("https://chat.stream-io-api.com")

    @Test
    fun `constructor with a base url keeps it and the defaults`() {
        val config = StreamHttpConfig(httpBuilder = builder, baseUrl = baseUrl)

        assertSame(builder, config.httpBuilder)
        assertEquals(baseUrl, config.baseUrl)
        assertTrue(config.automaticInterceptors)
        assertTrue(config.configuredInterceptors.isEmpty())
    }

    @Test
    fun `deprecated constructor has no base url`() {
        @Suppress("DEPRECATION") val config = StreamHttpConfig(builder)

        assertNull(config.baseUrl)
        assertTrue(config.automaticInterceptors)
        assertTrue(config.configuredInterceptors.isEmpty())
    }

    @Test
    fun `copy keeps the base url`() {
        val interceptor = Interceptor { chain -> chain.proceed(chain.request()) }
        val config = StreamHttpConfig(httpBuilder = builder, baseUrl = baseUrl)

        val copy =
            config.copy(automaticInterceptors = false, configuredInterceptors = setOf(interceptor))

        assertEquals(baseUrl, copy.baseUrl)
        assertSame(builder, copy.httpBuilder)
        assertEquals(false, copy.automaticInterceptors)
        assertEquals(setOf(interceptor), copy.configuredInterceptors)
    }

    @Test
    fun `copy of a deprecated config stays without a base url`() {
        @Suppress("DEPRECATION") val config = StreamHttpConfig(builder)

        assertNull(config.copy(automaticInterceptors = false).baseUrl)
    }

    @Test
    fun `equality reflects the base url`() {
        @Suppress("DEPRECATION") val unscoped = StreamHttpConfig(builder)
        val scoped = StreamHttpConfig(httpBuilder = builder, baseUrl = baseUrl)

        assertNotEquals(unscoped, scoped)
        assertEquals(scoped, StreamHttpConfig(httpBuilder = builder, baseUrl = baseUrl))
        assertEquals(scoped.hashCode(), scoped.copy().hashCode())
        val (first, second, third, fourth) = scoped
        assertSame(builder, first)
        assertEquals(true, second)
        assertEquals(emptySet(), third)
        assertEquals(baseUrl, fourth)
    }
}
