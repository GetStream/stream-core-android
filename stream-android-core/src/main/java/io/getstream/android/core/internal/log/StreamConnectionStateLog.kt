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

package io.getstream.android.core.internal.log

import io.getstream.android.core.api.model.connection.StreamConnectionState

/**
 * Renders a [StreamConnectionState] for log lines.
 *
 * Only the state name, the user id and the class of a disconnect cause are included. The connected
 * user's profile and the cause's message stay out of the logs.
 */
internal fun StreamConnectionState.toLogString(): String =
    when (this) {
        is StreamConnectionState.Idle -> "Idle"
        is StreamConnectionState.Connecting.Opening -> "Opening(userId=$userId)"
        is StreamConnectionState.Connecting.Authenticating -> "Authenticating(userId=$userId)"
        is StreamConnectionState.Connected -> "Connected(userId=${connectedUser.id})"
        is StreamConnectionState.Disconnected ->
            "Disconnected(cause=${cause?.javaClass?.simpleName})"
    }
