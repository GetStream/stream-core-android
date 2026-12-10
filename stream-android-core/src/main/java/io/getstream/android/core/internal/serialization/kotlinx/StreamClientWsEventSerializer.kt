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

import io.getstream.android.core.api.model.event.StreamClientWsEvent
import io.getstream.android.core.internal.model.events.EVENT_TYPE_CONNECTION_ERROR
import io.getstream.android.core.internal.model.events.EVENT_TYPE_CONNECTION_OK
import io.getstream.android.core.internal.model.events.EVENT_TYPE_HEALTH_CHECK
import io.getstream.android.core.internal.model.events.StreamClientConnectedEvent
import io.getstream.android.core.internal.model.events.StreamClientConnectionErrorEvent
import io.getstream.android.core.internal.model.events.StreamHealthCheckEvent
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonContentPolymorphicSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * Decodes a [StreamClientWsEvent] by its `"type"` field. The subtypes carry `type` as their own
 * property, so encoding writes it once and adds no extra discriminator.
 */
internal object StreamClientWsEventSerializer :
    JsonContentPolymorphicSerializer<StreamClientWsEvent>(StreamClientWsEvent::class) {
    override fun selectDeserializer(
        element: JsonElement
    ): DeserializationStrategy<StreamClientWsEvent> {
        val type = (element.jsonObject["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        return when (type) {
            EVENT_TYPE_CONNECTION_OK -> StreamClientConnectedEvent.serializer()
            EVENT_TYPE_CONNECTION_ERROR -> StreamClientConnectionErrorEvent.serializer()
            EVENT_TYPE_HEALTH_CHECK -> StreamHealthCheckEvent.serializer()
            else -> throw SerializationException("Unknown StreamClientWsEvent type: $type")
        }
    }
}
