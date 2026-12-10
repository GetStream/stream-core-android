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

@file:UseSerializers(StreamDateSerializer::class)

package io.getstream.android.core.internal.model.events

import io.getstream.android.core.annotations.StreamPublishedApi
import io.getstream.android.core.api.model.event.StreamClientWsEvent
import io.getstream.android.core.internal.serialization.kotlinx.StreamAnyMapSerializer
import io.getstream.android.core.internal.serialization.kotlinx.StreamDateSerializer
import java.util.Date
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

/** Represents the "health.check" event type. */
internal const val EVENT_TYPE_HEALTH_CHECK = "health.check"

@StreamPublishedApi
@Serializable
internal data class StreamHealthCheckEvent(
    @SerialName("connection_id") val connectionId: String,
    @SerialName("created_at") val createdAt: Date,
    @Serializable(with = StreamAnyMapSerializer::class)
    @SerialName("custom")
    val custom: Map<String, Any?> = emptyMap(),
    @SerialName("type") val type: String,
) : StreamClientWsEvent
