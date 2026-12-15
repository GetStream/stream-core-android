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

package io.getstream.android.core.api.model.config

import io.getstream.android.core.annotations.StreamInternalApi
import io.getstream.android.core.api.model.value.StreamHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient

/**
 * Configuration for HTTP clients in the Stream client.
 *
 * @property httpBuilder The HTTP client builder.
 * @property automaticInterceptors Whether to add automatic interceptors.
 * @property configuredInterceptors The configured interceptors.
 * @property baseUrl The base URL of the Stream HTTP API, or `null` on a configuration created
 *   through the deprecated constructor. The automatic interceptors only act on requests to the same
 *   scheme, host and port, so credentials and client details are not sent to other hosts served by
 *   the same HTTP client. The scope is checked on the request as the automatic interceptors see it,
 *   so a configured interceptor that rewrites the host afterwards is not covered. Must be a valid
 *   `http` or `https` URL, otherwise client creation fails with an [IllegalArgumentException].
 */
@StreamInternalApi
@ConsistentCopyVisibility
public data class StreamHttpConfig
private constructor(
    val httpBuilder: OkHttpClient.Builder,
    val automaticInterceptors: Boolean,
    val configuredInterceptors: Set<Interceptor>,
    val baseUrl: StreamHttpUrl?,
) {
    /**
     * Creates a configuration whose automatic interceptors are limited to [baseUrl].
     *
     * @param httpBuilder The HTTP client builder.
     * @param baseUrl The base URL of the Stream HTTP API.
     * @param automaticInterceptors Whether to add automatic interceptors.
     * @param configuredInterceptors The configured interceptors.
     */
    public constructor(
        httpBuilder: OkHttpClient.Builder,
        baseUrl: StreamHttpUrl,
        automaticInterceptors: Boolean = true,
        configuredInterceptors: Set<Interceptor> = emptySet(),
    ) : this(httpBuilder, automaticInterceptors, configuredInterceptors, baseUrl)

    /**
     * Creates a configuration without a base URL.
     *
     * The automatic interceptors then act on every request made with the HTTP client, whatever the
     * host.
     *
     * @param httpBuilder The HTTP client builder.
     * @param automaticInterceptors Whether to add automatic interceptors.
     * @param configuredInterceptors The configured interceptors.
     */
    @Deprecated(
        "Without a base URL the token, API key and connection ID are sent to every host the " +
            "HTTP client contacts. Pass the base URL of the Stream HTTP API as baseUrl instead."
    )
    public constructor(
        httpBuilder: OkHttpClient.Builder,
        automaticInterceptors: Boolean = true,
        configuredInterceptors: Set<Interceptor> = emptySet(),
    ) : this(httpBuilder, automaticInterceptors, configuredInterceptors, null)

    /**
     * Returns a copy with the given values and the same [baseUrl].
     *
     * @param httpBuilder The HTTP client builder.
     * @param automaticInterceptors Whether to add automatic interceptors.
     * @param configuredInterceptors The configured interceptors.
     * @return The copied configuration.
     */
    public fun copy(
        httpBuilder: OkHttpClient.Builder = this.httpBuilder,
        automaticInterceptors: Boolean = this.automaticInterceptors,
        configuredInterceptors: Set<Interceptor> = this.configuredInterceptors,
    ): StreamHttpConfig =
        StreamHttpConfig(httpBuilder, automaticInterceptors, configuredInterceptors, baseUrl)
}
