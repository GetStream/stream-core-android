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
 * @param httpBuilder The HTTP client builder.
 * @param automaticInterceptors Whether to add automatic interceptors.
 * @param configuredInterceptors The configured interceptors.
 * @param baseUrl The base URL of the Stream HTTP API. The automatic interceptors that attach
 *   credentials (token, API key, connection ID) only act on requests to the same scheme, host and
 *   port, so the credentials are not sent to other hosts served by the same HTTP client. Must be a
 *   valid `http` or `https` URL, otherwise client creation fails with an
 *   [IllegalArgumentException]. Blank on a config created through the deprecated constructor.
 */
@StreamInternalApi
public data class StreamHttpConfig(
    val httpBuilder: OkHttpClient.Builder,
    val automaticInterceptors: Boolean = true,
    val configuredInterceptors: Set<Interceptor> = emptySet(),
    val baseUrl: StreamHttpUrl,
) {
    // Set only by the deprecated constructor. Not part of copy(): a copy has to name a base URL.
    private var unscoped = false

    /**
     * Creates a configuration without a base URL.
     *
     * The automatic interceptors then attach the credentials to every request made with the HTTP
     * client, whatever the host.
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
    ) : this(httpBuilder, automaticInterceptors, configuredInterceptors, StreamHttpUrl("")) {
        unscoped = true
    }

    /** The base URL the credentials are limited to, or `null` when they go to every host. */
    internal val credentialScope: StreamHttpUrl?
        get() = baseUrl.takeUnless { unscoped }
}
