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

package io.getstream.android.core.internal.model

import io.getstream.android.core.internal.serialization.kotlinx.StreamAnyMapSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal data class StreamConnectUserDetailsRequest(
    @SerialName("id") val id: String,
    @SerialName("image") val image: String? = null,
    @SerialName("invisible") val invisible: Boolean? = null,
    @SerialName("language") val language: String? = null,
    @SerialName("name") val name: String? = null,
    @Serializable(with = StreamAnyMapSerializer::class)
    @SerialName("custom")
    val custom: Map<String, Any?>? = null,
)
