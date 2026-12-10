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

package io.getstream.android.core.api.model.connection

import io.getstream.android.core.annotations.StreamPublishedApi
import java.util.Date
import kotlin.collections.Map

/**
 * Represents the user that is connected to the client.
 *
 * @property createdAt The date and time when the user was created.
 * @property id The unique identifier of the user.
 * @property language The language of the user.
 * @property role The role of the user.
 * @property updatedAt The date and time when the user was last updated.
 * @property blockedUserIds The list of user IDs that are blocked by the user.
 * @property teams The list of teams that the user belongs to.
 * @property custom The custom data associated with the user.
 * @property deactivatedAt The date and time when the user was deactivated.
 * @property deletedAt The date and time when the user was deleted.
 * @property image The URL of the user's profile image.
 * @property lastActive The date and time when the user was last active.
 * @property name The name of the user.
 */
@StreamPublishedApi
public class StreamConnectedUser(
    public val createdAt: Date,
    public val id: String,
    public val language: String,
    public val role: String,
    public val updatedAt: Date,
    public val blockedUserIds: List<String> = emptyList(),
    public val teams: List<String>,
    public val custom: Map<String, Any?> = emptyMap(),
    public val deactivatedAt: Date? = null,
    public val deletedAt: Date? = null,
    public val image: String? = null,
    public val lastActive: Date? = null,
    public val name: String? = null,
) {
    /**
     * Returns a string representation of the [StreamConnectedUser] object.
     *
     * @return A string.
     */
    override fun toString(): String =
        "StreamConnectedUser(createdAt=$createdAt, id=$id, language=$language, role=$role, updatedAt=$updatedAt, blockedUserIds=$blockedUserIds, teams=$teams, custom=$custom, deactivatedAt=$deactivatedAt, deletedAt=$deletedAt, image=$image, lastActive=$lastActive, name=$name)"
}
