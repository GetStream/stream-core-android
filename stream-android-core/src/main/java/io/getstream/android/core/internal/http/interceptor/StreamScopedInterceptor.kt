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

import io.getstream.android.core.api.log.StreamLogger
import io.getstream.android.core.api.model.value.StreamHttpUrl
import java.util.concurrent.ConcurrentHashMap
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response

/**
 * The origin (scheme, host and port) the automatic interceptors are limited to.
 *
 * A base URL that does not match what the HTTP layer really calls would silently strip every
 * request, so the first skip of each distinct origin is logged as a warning. Interceptors sharing
 * one scope warn once between them.
 *
 * @param baseUrl The base URL whose origin is in scope.
 * @param logger Receives the warning for a skipped origin.
 */
internal class StreamRequestScope(private val baseUrl: HttpUrl, private val logger: StreamLogger) {
    private companion object {
        // Bounds the memory used to warn once per origin on clients that reach many hosts.
        const val MAX_REPORTED_ORIGINS = 32
    }

    private val reportedOrigins = ConcurrentHashMap<String, Unit>()

    /** Whether [url] is in scope. Reports the origin of an out-of-scope URL the first time. */
    fun covers(url: HttpUrl): Boolean {
        if (url.isInScopeOf(baseUrl)) {
            return true
        }
        val origin = url.origin()
        if (
            reportedOrigins.size < MAX_REPORTED_ORIGINS &&
                reportedOrigins.putIfAbsent(origin, Unit) == null
        ) {
            logger.w {
                "Stream interceptors skipped for $origin: " +
                    "it is not the base URL origin ${baseUrl.origin()}"
            }
        }
        return false
    }

    // Scheme, host and port only: the path and query may hold sensitive data.
    private fun HttpUrl.origin(): String = "$scheme://$host:$port"
}

/**
 * Limits [delegate] to requests covered by [scope].
 *
 * Any other request proceeds untouched and never reaches [delegate], so what the delegate attaches
 * or does (credentials, client details, error handling, retries) stays with the Stream API even
 * when the OkHttp client is also used for other hosts.
 */
internal class StreamScopedInterceptor(
    private val delegate: Interceptor,
    private val scope: StreamRequestScope,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response =
        if (scope.covers(chain.request().url)) {
            delegate.intercept(chain)
        } else {
            chain.proceed(chain.request())
        }
}

/** Limits this interceptor to [scope], or returns it unchanged when there is no scope. */
internal fun Interceptor.scopedTo(scope: StreamRequestScope?): Interceptor =
    if (scope == null) this else StreamScopedInterceptor(this, scope)

/**
 * Whether a request to this URL targets the same origin (scheme, host and port) as [baseUrl].
 * [HttpUrl] normalises host case and default ports.
 */
internal fun HttpUrl.isInScopeOf(baseUrl: HttpUrl): Boolean =
    scheme == baseUrl.scheme && host == baseUrl.host && port == baseUrl.port

/**
 * Parses the base URL used to scope the interceptors.
 *
 * @throws IllegalArgumentException If the value is not a valid `http` or `https` URL. Failing here
 *   keeps a malformed base URL from silently disabling the scoping.
 */
internal fun StreamHttpUrl.toScopeUrl(): HttpUrl =
    requireNotNull(rawValue.toHttpUrlOrNull()) { "Base URL must be a valid http(s) URL: $rawValue" }
