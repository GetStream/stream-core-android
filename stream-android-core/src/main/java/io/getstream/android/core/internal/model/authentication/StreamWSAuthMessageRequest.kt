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

package io.getstream.android.core.internal.model.authentication

import io.getstream.android.core.api.model.event.StreamClientWsEvent
import io.getstream.android.core.internal.model.StreamConnectUserDetailsRequest
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal data class StreamWSAuthMessageRequest(
    @SerialName("products") val products: List<String>,
    @SerialName("token") val token: String,
    @SerialName("user_details") val userDetails: StreamConnectUserDetailsRequest,
) : StreamClientWsEvent {
    override fun toString(): String =
        "StreamWSAuthMessageRequest(products=$products, token=<redacted>, userId=${userDetails.id})"
}
