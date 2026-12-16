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

package io.getstream.android.core.testing

import io.getstream.android.core.api.log.StreamLogger

/**
 * Records every logged message, including the throwable's text and its cause chain, so tests can
 * inspect it.
 */
internal class RecordingLogger : StreamLogger {
    val messages = mutableListOf<String>()

    override fun log(level: StreamLogger.LogLevel, throwable: Throwable?, message: () -> String) {
        messages += listOfNotNull(message(), throwable?.stackTraceToString()).joinToString(" ")
    }
}
