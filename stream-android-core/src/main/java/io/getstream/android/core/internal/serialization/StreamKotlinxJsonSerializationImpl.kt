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

import io.getstream.android.core.api.model.connection.StreamConnectedUser
import io.getstream.android.core.api.model.event.StreamClientWsEvent
import io.getstream.android.core.api.model.exceptions.StreamEndpointErrorData
import io.getstream.android.core.api.serialization.StreamJsonSerialization
import io.getstream.android.core.internal.model.StreamConnectUserDetailsRequest
import io.getstream.android.core.internal.model.authentication.StreamWSAuthMessageRequest
import io.getstream.android.core.internal.model.events.StreamClientConnectedEvent
import io.getstream.android.core.internal.model.events.StreamClientConnectionErrorEvent
import io.getstream.android.core.internal.model.events.StreamHealthCheckEvent
import io.getstream.android.core.internal.serialization.kotlinx.StreamClientWsEventSerializer
import io.getstream.android.core.internal.serialization.kotlinx.StreamConnectedUserSerializer
import io.getstream.android.core.internal.serialization.kotlinx.StreamCoreJson
import io.getstream.android.core.internal.serialization.kotlinx.StreamEndpointErrorDataSerializer
import io.getstream.android.core.internal.serialization.kotlinx.toJsonElement
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/**
 * [StreamJsonSerialization] backed by kotlinx.serialization.
 *
 * Handles core's own models only, from a fixed table (no reflection). Any other class fails, so the
 * composite serializer falls back to the product's serializer.
 *
 * @param customDataFallback The product's serializer, used for user custom data values that are
 *   neither JSON-like nor `@Serializable`.
 */
internal class StreamKotlinxJsonSerializationImpl(
    private val json: Json = StreamCoreJson,
    private val customDataFallback: StreamJsonSerialization? = null,
) : StreamJsonSerialization {

    private val known: Map<Class<*>, KSerializer<*>> =
        mapOf(
            StreamClientWsEvent::class.java to StreamClientWsEventSerializer,
            StreamClientConnectedEvent::class.java to StreamClientConnectedEvent.serializer(),
            StreamClientConnectionErrorEvent::class.java to
                StreamClientConnectionErrorEvent.serializer(),
            StreamHealthCheckEvent::class.java to StreamHealthCheckEvent.serializer(),
            StreamWSAuthMessageRequest::class.java to StreamWSAuthMessageRequest.serializer(),
            StreamConnectUserDetailsRequest::class.java to
                StreamConnectUserDetailsRequest.serializer(),
            StreamConnectedUser::class.java to StreamConnectedUserSerializer,
            StreamEndpointErrorData::class.java to StreamEndpointErrorDataSerializer,
        )

    override fun toJson(any: Any): Result<String> = runCatching {
        // The concrete class's serializer: a polymorphic base would add its own discriminator.
        val value = if (any is StreamWSAuthMessageRequest) any.withPortableCustomData() else any
        @Suppress("UNCHECKED_CAST")
        json.encodeToString(serializerFor(value.javaClass) as KSerializer<Any>, value)
    }

    /** Resolves app-provided custom data up front, so values core can't write use the fallback. */
    private fun StreamWSAuthMessageRequest.withPortableCustomData(): StreamWSAuthMessageRequest {
        val custom = userDetails.custom ?: return this
        val fallback =
            customDataFallback?.let { product ->
                { value: Any -> json.parseToJsonElement(product.toJson(value).getOrThrow()) }
            }
        return copy(
            userDetails = userDetails.copy(custom = custom.toJsonElement(json, fallback).jsonObject)
        )
    }

    override fun <T : Any> fromJson(raw: String, clazz: Class<T>): Result<T> = runCatching {
        clazz.cast(json.decodeFromString(serializerFor(clazz), raw))
    }

    private fun serializerFor(clazz: Class<*>): KSerializer<*> =
        known[clazz] ?: throw SerializationException("No core serializer for ${clazz.name}")
}
