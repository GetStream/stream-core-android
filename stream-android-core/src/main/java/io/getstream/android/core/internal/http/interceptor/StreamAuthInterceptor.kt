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

import io.getstream.android.core.api.authentication.StreamTokenManager
import io.getstream.android.core.api.model.exceptions.StreamEndpointErrorData
import io.getstream.android.core.api.model.exceptions.StreamEndpointException
import io.getstream.android.core.api.model.value.StreamToken
import io.getstream.android.core.api.serialization.StreamJsonSerialization
import io.getstream.android.core.api.utils.toErrorData
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response

/**
 * An OkHttp [Interceptor] that attaches Stream auth headers and performs a single retry with a
 * refreshed token when the server indicates the token is invalid/expired.
 *
 * Behavior:
 * 1. Loads a token (blocking) from [StreamTokenManager] and adds:
 *     - `stream-auth-type: <authType>`
 *     - `Authorization: <token>`
 * 2. Executes the request.
 * 3. If the response is unsuccessful, it attempts to parse the body as [StreamEndpointErrorData].
 *     - If the error code is a token error (40, 41 or 42), it retries **once** with a new token.
 *       When another request already replaced the rejected token, that token is reused; otherwise
 *       the token is invalidated and refreshed. Token errors are handled one at a time, so
 *       concurrent token errors cause a single refresh.
 *     - Otherwise, it returns the failed response unchanged.
 *
 * Notes:
 * - Must run inside [StreamEndpointErrorInterceptor] (added to the OkHttp builder after it), so it
 *   sees the raw error response; the error interceptor then turns any remaining failure into a
 *   [StreamEndpointException].
 * - OkHttp interceptors are synchronous; token loading/refresh uses [runBlocking] by design.
 * - Error body peeking is capped to avoid unbounded memory use.
 *
 * @param tokenManager Provides, invalidates, and refreshes tokens.
 * @param jsonParser JSON parser used to decode error payloads when requests fail.
 * @param authType The value set on the `stream-auth-type` header (e.g., "jwt").
 */
internal class StreamAuthInterceptor(
    private val tokenManager: StreamTokenManager,
    private val jsonParser: StreamJsonSerialization,
    private val authType: String,
    /**
     * When set, only requests to this origin are authenticated; others pass through untouched,
     * without loading a token or retrying.
     */
    private val baseUrl: HttpUrl? = null,
) : Interceptor {
    private companion object {
        const val HEADER_STREAM_AUTH_TYPE = "stream-auth-type"
        const val HEADER_AUTHORIZATION = "Authorization"

        // never sent, only used internally
        const val HEADER_RETRIED_ON_AUTH = "x-stream-retried-on-auth"
        const val PEEK_ERROR_BYTES_MAX = 1_000_000L // 1 MB
    }

    private val refreshLock = Any()

    override fun intercept(chain: Interceptor.Chain): Response {
        if (!chain.request().url.isInScopeOf(baseUrl)) {
            return chain.proceed(chain.request())
        }

        val token =
            runBlocking { tokenManager.loadIfAbsent() }
                .getOrEndpointException("Failed to load token.")
        val original = chain.request()
        val authed = original.withAuthHeaders(authType, token.rawValue)

        val first = chain.proceed(authed)
        if (first.isSuccessful) {
            return first
        }

        // Peek only; do NOT consume
        val errorData = first.toErrorData(jsonParser)

        val alreadyRetried = original.header(HEADER_RETRIED_ON_AUTH) == "present"

        if (errorData.isSuccess) {
            val error = errorData.getOrEndpointException("Failed to parse error body.")

            // Only handle token errors here
            if (isTokenInvalidErrorCode(error.code) && !alreadyRetried) {
                // refresh & retry once
                first.close()
                val next = tokenForRetry(rejected = token, error = error)

                val retried =
                    original
                        .withAuthHeaders(authType, next.rawValue)
                        .newBuilder()
                        .header(HEADER_RETRIED_ON_AUTH, "present")
                        .build()

                return chain.proceed(retried) // pass result (ok or error) downstream
            }

            // Non-token error, or token error but we already retried:
            // pass the original failed response downstream; DO NOT throw here.
            return first
        } else {
            // Unknown/invalid error body → pass through
            return first
        }
    }

    /**
     * Returns the token to retry with after [rejected] failed with a token error. Runs under
     * [refreshLock], so concurrent token errors refresh once: when the current token is no longer
     * [rejected], another request already refreshed it and it is reused.
     */
    private fun tokenForRetry(rejected: StreamToken, error: StreamEndpointErrorData): StreamToken =
        synchronized(refreshLock) {
            val current =
                runBlocking { tokenManager.loadIfAbsent() }
                    .getOrEndpointException("Failed to load token.", error)
            if (current.rawValue != rejected.rawValue) {
                return@synchronized current
            }
            tokenManager.invalidate().getOrEndpointException("Failed to invalidate token", error)
            runBlocking { tokenManager.refresh() }
                .getOrEndpointException("Failed to refresh token", error)
        }

    private fun Request.withAuthHeaders(authType: String, bearer: String): Request =
        newBuilder()
            .addHeader(HEADER_STREAM_AUTH_TYPE, authType)
            .addHeader(HEADER_AUTHORIZATION, bearer)
            .build()

    fun isTokenInvalidErrorCode(code: Int): Boolean = code == 40 || code == 41 || code == 42

    private fun <T> Result<T>.getOrEndpointException(
        message: String = "",
        apiError: StreamEndpointErrorData? = null,
    ): T = getOrElse { throw StreamEndpointException(message, apiError, it) }
}
