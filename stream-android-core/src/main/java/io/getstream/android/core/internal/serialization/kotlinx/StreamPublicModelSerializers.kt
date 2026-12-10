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

package io.getstream.android.core.internal.serialization.kotlinx

import io.getstream.android.core.api.model.connection.StreamConnectedUser
import io.getstream.android.core.api.model.exceptions.StreamEndpointErrorData
import java.util.Date
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

// The public models are serialized through internal surrogates, so kotlinx.serialization types
// stay out of core's public API.

@Serializable
@SerialName("StreamConnectedUser")
internal class StreamConnectedUserSurrogate(
    @SerialName("created_at") val createdAt: Date,
    @SerialName("id") val id: String,
    @SerialName("language") val language: String,
    @SerialName("role") val role: String,
    @SerialName("updated_at") val updatedAt: Date,
    @SerialName("blocked_user_ids") val blockedUserIds: List<String> = emptyList(),
    @SerialName("teams") val teams: List<String>,
    @Serializable(with = StreamAnyMapSerializer::class)
    @SerialName("custom")
    val custom: Map<String, Any?> = emptyMap(),
    @SerialName("deactivated_at") val deactivatedAt: Date? = null,
    @SerialName("deleted_at") val deletedAt: Date? = null,
    @SerialName("image") val image: String? = null,
    @SerialName("last_active") val lastActive: Date? = null,
    @SerialName("name") val name: String? = null,
)

internal object StreamConnectedUserSerializer : KSerializer<StreamConnectedUser> {
    private val surrogate = StreamConnectedUserSurrogate.serializer()

    override val descriptor: SerialDescriptor = surrogate.descriptor

    override fun deserialize(decoder: Decoder): StreamConnectedUser =
        decoder.decodeSerializableValue(surrogate).run {
            StreamConnectedUser(
                createdAt = createdAt,
                id = id,
                language = language,
                role = role,
                updatedAt = updatedAt,
                blockedUserIds = blockedUserIds,
                teams = teams,
                custom = custom,
                deactivatedAt = deactivatedAt,
                deletedAt = deletedAt,
                image = image,
                lastActive = lastActive,
                name = name,
            )
        }

    override fun serialize(encoder: Encoder, value: StreamConnectedUser) {
        encoder.encodeSerializableValue(
            surrogate,
            with(value) {
                StreamConnectedUserSurrogate(
                    createdAt = createdAt,
                    id = id,
                    language = language,
                    role = role,
                    updatedAt = updatedAt,
                    blockedUserIds = blockedUserIds,
                    teams = teams,
                    custom = custom,
                    deactivatedAt = deactivatedAt,
                    deletedAt = deletedAt,
                    image = image,
                    lastActive = lastActive,
                    name = name,
                )
            },
        )
    }
}

@Serializable
@SerialName("StreamEndpointErrorData")
internal class StreamEndpointErrorDataSurrogate(
    @SerialName("code") val code: Int,
    @SerialName("duration") val duration: String? = null,
    @SerialName("message") val message: String? = null,
    @SerialName("more_info") val moreInfo: String? = null,
    @SerialName("StatusCode") val statusCode: Int? = null,
    @SerialName("details") val details: List<Int>? = null,
    @SerialName("unrecoverable") val unrecoverable: Boolean? = null,
    @SerialName("exception_fields") val exceptionFields: Map<String, String>? = null,
)

internal object StreamEndpointErrorDataSerializer : KSerializer<StreamEndpointErrorData> {
    private val surrogate = StreamEndpointErrorDataSurrogate.serializer()

    override val descriptor: SerialDescriptor = surrogate.descriptor

    override fun deserialize(decoder: Decoder): StreamEndpointErrorData =
        decoder.decodeSerializableValue(surrogate).run {
            StreamEndpointErrorData(
                code = code,
                duration = duration,
                message = message,
                moreInfo = moreInfo,
                statusCode = statusCode,
                details = details,
                unrecoverable = unrecoverable,
                exceptionFields = exceptionFields,
            )
        }

    override fun serialize(encoder: Encoder, value: StreamEndpointErrorData) {
        encoder.encodeSerializableValue(
            surrogate,
            with(value) {
                StreamEndpointErrorDataSurrogate(
                    code = code,
                    duration = duration,
                    message = message,
                    moreInfo = moreInfo,
                    statusCode = statusCode,
                    details = details,
                    unrecoverable = unrecoverable,
                    exceptionFields = exceptionFields,
                )
            },
        )
    }
}
