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

package io.getstream.android.core.internal.http.interceptor

import io.getstream.android.core.api.model.value.StreamHttpUrl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Whether a request to this URL may carry Stream credentials.
 *
 * With no [baseUrl] every request is in scope. Otherwise the request must target the same origin
 * (scheme, host and port) as [baseUrl], so credentials never reach another host that happens to
 * share the OkHttp client. [HttpUrl] normalises host case and default ports.
 */
internal fun HttpUrl.isInScopeOf(baseUrl: HttpUrl?): Boolean =
    baseUrl == null || (scheme == baseUrl.scheme && host == baseUrl.host && port == baseUrl.port)

/**
 * Parses the base URL used to scope credentials.
 *
 * @throws IllegalArgumentException If the value is not a valid `http` or `https` URL. Failing here
 *   keeps a malformed base URL from silently disabling the scoping.
 */
internal fun StreamHttpUrl.toScopeUrl(): HttpUrl =
    requireNotNull(rawValue.toHttpUrlOrNull()) { "Base URL must be a valid http(s) URL" }
