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

package io.getstream.android.core.internal.serialization

import io.getstream.android.core.api.log.StreamLogger
import io.getstream.android.core.api.model.event.StreamClientWsEvent
import io.getstream.android.core.api.model.exceptions.StreamEndpointErrorData
import io.getstream.android.core.api.serialization.StreamJsonSerialization
import io.getstream.android.core.internal.model.StreamConnectUserDetailsRequest
import io.getstream.android.core.internal.model.authentication.StreamWSAuthMessageRequest
import io.getstream.android.core.internal.model.events.StreamHealthCheckEvent
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.util.Date
import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamKotlinxJsonSerializationImplTest {

    /** A product model core knows nothing about. */
    data class ProductModel(val x: Int)

    private val serializer = StreamKotlinxJsonSerializationImpl()

    @Test
    fun `toJson serializes core models with the concrete serializer`() {
        val request =
            StreamWSAuthMessageRequest(
                products = listOf("chat"),
                token = "t",
                userDetails = StreamConnectUserDetailsRequest(id = "u"),
            )

        val result = serializer.toJson(request)

        assertEquals(
            """{"products":["chat"],"token":"t","user_details":{"id":"u"}}""",
            result.getOrThrow(),
        )
    }

    @Test
    fun `fromJson deserializes core models`() {
        val result =
            serializer.fromJson(
                """{"code":17,"StatusCode":403}""",
                StreamEndpointErrorData::class.java,
            )

        assertEquals(StreamEndpointErrorData(code = 17, statusCode = 403), result.getOrThrow())
    }

    @Test
    fun `fromJson resolves the event interface by type`() {
        val result =
            serializer.fromJson(
                """{"type":"health.check","connection_id":"c","created_at":0}""",
                StreamClientWsEvent::class.java,
            )

        assertEquals(
            StreamHealthCheckEvent(connectionId = "c", createdAt = Date(0), type = "health.check"),
            result.getOrThrow(),
        )
    }

    @Test
    fun `fromJson failure propagates`() {
        val result = serializer.fromJson("""{ invalid-json """, StreamEndpointErrorData::class.java)

        assertTrue(result.isFailure)
    }

    @Test
    fun `unknown classes fail without reflection`() {
        val toJson = serializer.toJson(ProductModel(1))
        val fromJson = serializer.fromJson("""{"x":1}""", ProductModel::class.java)

        assertTrue(toJson.exceptionOrNull() is SerializationException)
        assertTrue(fromJson.exceptionOrNull() is SerializationException)
    }

    @Test
    fun `composite falls back to the product serializer for product classes`() {
        val external = mockk<StreamJsonSerialization>()
        every { external.toJson(ProductModel(2)) } returns Result.success("""{"x":2}""")
        every { external.fromJson("""{"x":2}""", ProductModel::class.java) } returns
            Result.success(ProductModel(2))
        val composite =
            StreamCompositeJsonSerialization(
                mockk<StreamLogger>(relaxed = true),
                serializer,
                external,
            )

        assertEquals("""{"x":2}""", composite.toJson(ProductModel(2)).getOrThrow())
        assertEquals(
            ProductModel(2),
            composite.fromJson("""{"x":2}""", ProductModel::class.java).getOrThrow(),
        )
        assertEquals(
            StreamEndpointErrorData(code = 1),
            composite.fromJson("""{"code":1}""", StreamEndpointErrorData::class.java).getOrThrow(),
        )
        verify(exactly = 0) { external.fromJson(any(), StreamEndpointErrorData::class.java) }
    }

    @Test
    fun `composite without an external serializer fails for product classes`() {
        val composite =
            StreamCompositeJsonSerialization(mockk<StreamLogger>(relaxed = true), serializer)

        assertFalse(composite.toJson(ProductModel(3)).isSuccess)
    }
}
