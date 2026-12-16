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

@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.getstream.android.core.internal.socket

import io.getstream.android.core.api.log.StreamLogger
import io.getstream.android.core.api.model.config.StreamSocketConfig
import io.getstream.android.core.api.model.connection.StreamConnectedUser
import io.getstream.android.core.api.model.connection.StreamConnectionState
import io.getstream.android.core.api.model.exceptions.StreamClientException
import io.getstream.android.core.api.model.exceptions.StreamEndpointErrorData
import io.getstream.android.core.api.model.exceptions.StreamEndpointException
import io.getstream.android.core.api.processing.StreamAggregatedEvent
import io.getstream.android.core.api.processing.StreamEventAggregator
import io.getstream.android.core.api.serialization.StreamJsonSerialization
import io.getstream.android.core.api.socket.StreamWebSocket
import io.getstream.android.core.api.socket.listeners.StreamClientListener
import io.getstream.android.core.api.socket.listeners.StreamWebSocketListener
import io.getstream.android.core.api.socket.monitor.StreamHealthMonitor
import io.getstream.android.core.api.subscribe.StreamSubscription
import io.getstream.android.core.api.subscribe.StreamSubscriptionManager
import io.getstream.android.core.api.utils.toErrorData
import io.getstream.android.core.internal.log.toLogString
import io.getstream.android.core.internal.model.StreamConnectUserDetailsRequest
import io.getstream.android.core.internal.model.authentication.StreamWSAuthMessageRequest
import io.getstream.android.core.internal.model.events.StreamClientConnectedEvent
import io.getstream.android.core.internal.model.events.StreamClientConnectionErrorEvent
import io.getstream.android.core.internal.model.events.StreamHealthCheckEvent
import io.getstream.android.core.internal.serialization.StreamCompositeEventSerializationImpl
import io.getstream.android.core.internal.serialization.StreamCompositeSerializationEvent
import io.getstream.android.core.internal.socket.model.ConnectUserData
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Response

@OptIn(ExperimentalAtomicApi::class)
internal class StreamSocketSession<T>(
    private val logger: StreamLogger,
    private var config: StreamSocketConfig,
    private val internalSocket: StreamWebSocket<StreamWebSocketListener>,
    private val jsonSerialization: StreamJsonSerialization,
    private val eventParser: StreamCompositeEventSerializationImpl<T>,
    private val healthMonitor: StreamHealthMonitor,
    private val aggregator: StreamEventAggregator<*>,
    private val subscriptionManager: StreamSubscriptionManager<StreamClientListener>,
    private val products: List<String>,
) : StreamSubscriptionManager<StreamClientListener> by subscriptionManager {
    private var socketSubscription: StreamSubscription? = null
    private var streamClientConnectedEvent: StreamClientConnectedEvent? = null

    /** Prevent duplicate notifications/cleanup cascades when we closed the socket ourselves. */
    private val closingByUs = AtomicBoolean(false)

    /** Idempotent cleanup guard. */
    private val cleaned = AtomicBoolean(false)

    private fun notifyState(state: StreamConnectionState): Result<Unit> {
        logger.d { "[notifyState] Notifying state: ${state.toLogString()}" }
        return subscriptionManager
            .forEach { it.onState(state) }
            .onFailure { e ->
                logger.e(e) {
                    "[notifyState] Failed to notify state=${state.toLogString()}. ${e.message}"
                }
            }
    }

    private val eventListener =
        object : StreamWebSocketListener {
            override fun onMessage(text: String) {
                logger.v { "[onMessage] Socket message (${text.length} chars)" }
                healthMonitor.acknowledgeHeartbeat()
                val accepted = aggregator.offer(text)
                if (!accepted) {
                    val error =
                        IllegalStateException(
                            "Failed to offer message to event aggregator. Message dropped (${text.length} bytes)"
                        )
                    logger.e(error) {
                        "[onMessage] Message dropped by event aggregator (${text.length} bytes)"
                    }
                    disconnect(error)
                } else {
                    logger.v { "[onMessage] Message accepted (${text.length} chars)" }
                }
            }

            override fun onFailure(t: Throwable, response: Response?) {
                logger.e(t) { "[onFailure] Socket failure. ${t.message}" }
                notifyState(StreamConnectionState.Disconnected(t))
            }

            override fun onClosed(code: Int, reason: String) {
                logger.e { "[onClosed] Socket closed. Code: $code, Reason: $reason" }
                if (!closingByUs.get()) {
                    if (code == 1000) {
                        notifyState(StreamConnectionState.Disconnected())
                    } else {
                        notifyState(
                            StreamConnectionState.Disconnected(
                                IOException("Socket closed. Code: $code, Reason: $reason")
                            )
                        )
                    }
                }
                cleanup()
            }
        }

    /**
     * Terminates the active socket session and performs a best-effort shutdown of all components.
     *
     * The method emits a `StreamConnectionState.Disconnected` state (embedding [error] when
     * provided), cancels the active socket subscription, closes the underlying [StreamWebSocket],
     * and stops the health monitor and event aggregator. Subsequent invocations are idempotent:
     * listeners are only notified on the first call while the socket close is still attempted every
     * time.
     *
     * @param error Optional cause that is propagated to subscribers via
     *   `StreamConnectionState.Disconnected(error)`.
     * @param code Close code forwarded to [StreamWebSocket.close]. Defaults to the standard manual
     *   shutdown code used by the SDK.
     * @param reason Reason string forwarded to [StreamWebSocket.close]. Defaults to the standard
     *   human-readable explanation used by the SDK.
     * @return The result returned by [StreamWebSocket.close] after cleanup completes.
     */
    fun disconnect(
        error: Throwable? = null,
        code: Int = SocketConstants.CLOSE_SOCKET_CODE,
        reason: String = SocketConstants.CLOSE_SOCKET_REASON,
    ): Result<Unit> {
        logger.d {
            "[disconnect] Disconnecting socket, code: $code, reason: $reason, error: $error"
        }
        if (!closingByUs.getAndSet(true)) {
            val newState =
                if (error == null) {
                    StreamConnectionState.Disconnected()
                } else {
                    StreamConnectionState.Disconnected(error)
                }
            notifyState(newState)
        }
        // Cancel subscriptions before closing to avoid duplicate callbacks.
        socketSubscription?.cancel()
        val closeRes =
            internalSocket
                .close(code, reason)
                .onSuccess { logger.d { "[disconnect] Socket closed" } }
                .onFailure { throwable ->
                    logger.e { "[disconnect] Failed to close socket. ${throwable.message}" }
                }
        cleanup()
        return closeRes
    }

    /**
     * Opens the socket and completes the Stream authentication handshake for the provided user.
     *
     * The call subscribes to lifecycle events, opens the underlying [StreamWebSocket], performs the
     * auth handshake, starts the health monitor once connected, and emits all intermediate
     * [StreamConnectionState] updates to registered [StreamClientListener] instances. When the
     * coroutine is cancelled or any step fails, all temporary subscriptions are cleaned up and the
     * failure is propagated via the returned [Result].
     *
     * @param data Payload describing the user being connected and the products being authorised.
     * @return `Result.success` with the established [StreamConnectionState.Connected] when the
     *   handshake finishes, or `Result.failure` containing the encountered error.
     */
    suspend fun connect(data: ConnectUserData): Result<StreamConnectionState.Connected> =
        suspendCancellableCoroutine { continuation ->
            var handshakeSubscription: StreamSubscription? = null
            val pendingMessages = mutableListOf<String>()

            // Ensure we clean up if the caller cancels the connect coroutine
            continuation.invokeOnCancellation { cause ->
                logger.d { "[connect] Cancelled: ${cause?.message}" }
                socketSubscription?.cancel()
                handshakeSubscription?.cancel()
                internalSocket.close(
                    SocketConstants.CLOSE_SOCKET_CODE,
                    SocketConstants.CLOSE_SOCKET_REASON,
                )
                cleanup()
            }

            val completeFailure: (t: Throwable) -> Unit = { t ->
                logger.e(t) { "[connect] Failed to connect. ${t.message}" }
                notifyState(StreamConnectionState.Disconnected(t))
                if (continuation.isActive) {
                    continuation.resume(Result.failure(t))
                }
            }

            logger.d { "[connect] Connecting to socket: $data" }
            cleaned.set(false)
            closingByUs.set(false)

            // Health hooks
            healthMonitor.onHeartbeat {
                val healthCheckEvent = streamClientConnectedEvent?.copy()
                if (healthCheckEvent != null) {
                    logger.v { "[onInterval] Socket health check sending" }
                    eventParser
                        .serialize(StreamCompositeSerializationEvent.internal(healthCheckEvent))
                        .onSuccess { text -> internalSocket.send(text) }
                        .onFailure {
                            logger.e(it) {
                                "[onInterval] Socket health check failed. ${it.message}"
                            }
                        }
                } else {
                    logger.e { "[onInterval] Socket health check not run. Connected event is null" }
                }
            }

            healthMonitor.onUnhealthy {
                disconnect(StreamClientException("Socket did not receive any events."))
            }

            // Event aggregator handler — receives individual or aggregated events
            aggregator.onEvent { event ->
                when (event) {
                    is StreamAggregatedEvent<*> -> handleAggregatedEvent(event)
                    is StreamCompositeSerializationEvent<*> -> {
                        @Suppress("UNCHECKED_CAST")
                        handleSingleCompositeEvent(event as StreamCompositeSerializationEvent<T>)
                    }
                }
            }

            aggregator.start().onFailure { throwable ->
                completeFailure(throwable)
                return@suspendCancellableCoroutine
            }

            // Success/Failure continuations
            val success: (StreamConnectedUser, String) -> Unit = success@{ user, connectionId ->
                handshakeSubscription?.cancel()

                // Subscribe eventListener for steady-state operation
                val eventSubscription =
                    internalSocket.subscribe(eventListener).getOrElse { err ->
                        logger.e(err) { "[success] Failed to subscribe event listener" }
                        disconnect(err)
                        if (continuation.isActive) {
                            continuation.resume(Result.failure(err))
                        }
                        return@success
                    }
                socketSubscription = eventSubscription

                // Replay messages buffered during handshake
                for (message in pendingMessages) {
                    if (!aggregator.offer(message)) {
                        val err =
                            IllegalStateException(
                                "Failed to replay buffered message during handshake transition"
                            )
                        logger.e(err) { "[success] Buffered message replay failed" }
                        disconnect(err)
                        if (continuation.isActive) {
                            continuation.resume(Result.failure(err))
                        }
                        return@success
                    }
                }
                pendingMessages.clear()

                if (continuation.isActive) {
                    healthMonitor.start()
                    val connected = StreamConnectionState.Connected(user, connectionId)
                    notifyState(connected) // emit state before completing
                    continuation.resume(Result.success(connected))
                }
                logger.v { "[success] Connection successful" }
            }

            val failure: (Throwable) -> Unit = { throwable ->
                logger.e(throwable) { "[failure] Connection failed. ${throwable.message}" }
                handshakeSubscription?.cancel()
                socketSubscription?.cancel()
                completeFailure(throwable)
            }

            val apiFailure: (StreamEndpointErrorData) -> Unit = { apiError ->
                val error = StreamEndpointException("Connection error", apiError)
                logger.e(error) { "[apiFailure] Connection error: $apiError" }
                handshakeSubscription?.cancel()
                completeFailure(error)
            }

            // Notify listeners: Opening (block until dispatched)
            notifyState(StreamConnectionState.Connecting.Opening(data.userId))

            // Only the handshake listener is subscribed initially.
            // eventListener subscribes after handshake succeeds (in the success callback)
            // to avoid dual-listener processing of the same message.
            val connectListener =
                object : StreamWebSocketListener {
                    override fun onOpen(response: Response) {
                        if (response.code == 101) {
                            logger.d { "[onOpen] Socket opened" }
                            // Move to authenticating and send auth
                            notifyState(
                                StreamConnectionState.Connecting.Authenticating(data.userId)
                            )
                            val authRequest =
                                StreamWSAuthMessageRequest(
                                    products = products,
                                    token = data.token,
                                    userDetails =
                                        StreamConnectUserDetailsRequest(
                                            id = data.userId,
                                            image = data.image,
                                            invisible = data.invisible,
                                            language = data.language,
                                            name = data.name,
                                            custom = data.custom,
                                        ),
                                )
                            eventParser
                                .serialize(StreamCompositeSerializationEvent.internal(authRequest))
                                .mapCatching {
                                    logger.v {
                                        "[onOpen] Sending auth request (${it.length} bytes)"
                                    }
                                    internalSocket.send(it)
                                }
                                .onFailure {
                                    logger.e(it) {
                                        "[onOpen] Failed to serialize auth request. ${it.message}"
                                    }
                                    failure(it)
                                }
                        } else {
                            val err =
                                IllegalStateException(
                                    "Failed to open socket. Code: ${response.code}"
                                )
                            logger.e(err) {
                                "[onOpen] Socket failed to open. Code: ${response.code}"
                            }
                            failure(err)
                        }
                    }

                    override fun onMessage(text: String) {
                        logger.d { "[onMessage] Socket message (${text.length} chars)" }
                        healthMonitor.acknowledgeHeartbeat()
                        eventParser
                            .deserialize(text)
                            .onSuccess { event ->
                                when (val coreEvent = event.core) {
                                    is StreamClientConnectedEvent -> {
                                        logger.v { "[onMessage] Handling connected event" }
                                        val me = coreEvent.me
                                        val connectedUser =
                                            StreamConnectedUser(
                                                me.createdAt,
                                                me.id,
                                                me.language,
                                                me.role,
                                                me.updatedAt,
                                                me.blockedUserIds,
                                                me.teams,
                                                me.custom,
                                                me.deactivatedAt,
                                                me.deletedAt,
                                                me.image,
                                                me.lastActive,
                                                me.name,
                                            )
                                        streamClientConnectedEvent = coreEvent
                                        success(connectedUser, coreEvent.connectionId)
                                    }

                                    is StreamClientConnectionErrorEvent -> {
                                        logger.e {
                                            "[onMessage] Socket connection recoverable error"
                                        }
                                        apiFailure(coreEvent.error)
                                    }

                                    else -> {
                                        logger.v {
                                            "[onMessage] Buffering non-auth message during handshake"
                                        }
                                        pendingMessages.add(text)
                                    }
                                }
                            }
                            .onFailure {
                                // Parser messages quote the input, so the parser exception is
                                // neither logged nor passed on, not even as a cause.
                                val error =
                                    StreamClientException(
                                        "Failed to deserialize socket message (${text.length} chars). ${it.javaClass.simpleName}"
                                    )
                                logger.e { "[onMessage] ${error.message}" }
                                failure(error)
                            }
                    }

                    override fun onFailure(t: Throwable, response: Response?) {
                        val apiError = response?.toErrorData(jsonSerialization)?.getOrNull()
                        val exception =
                            StreamEndpointException(
                                message = "Socket failed during connection",
                                cause = t,
                                apiError = apiError,
                            )
                        logger.e(exception) {
                            "[onFailure] Socket failure during connection: ${exception.message}"
                        }
                        failure(exception)
                    }

                    override fun onClosed(code: Int, reason: String) {
                        val exception =
                            IOException(
                                "Socket closed during connection. Code: $code, Reason: $reason"
                            )
                        logger.e(exception) {
                            "[onClosed] Socket closed during connection. Code: $code, Reason: $reason"
                        }
                        failure(exception)
                    }
                }

            val hsRes =
                internalSocket.subscribe(
                    connectListener,
                    StreamSubscriptionManager.Options(
                        retention = StreamSubscriptionManager.Options.Retention.KEEP_UNTIL_CANCELLED
                    ),
                )
            if (hsRes.isFailure) {
                failure(hsRes.exceptionOrNull()!!)
                return@suspendCancellableCoroutine
            }
            handshakeSubscription = hsRes.getOrNull()
            socketSubscription = handshakeSubscription

            // Open socket
            val openRes = internalSocket.open(config)
            if (openRes.isFailure) {
                failure(openRes.exceptionOrNull()!!)
                return@suspendCancellableCoroutine
            }
        }

    /** Handles a single deserialized composite event (individual dispatch path — low traffic). */
    private fun handleSingleCompositeEvent(event: StreamCompositeSerializationEvent<T>) {
        logger.v {
            "[onEvent] Individual event: ${(event.core ?: event.product)?.javaClass?.simpleName}"
        }
        val coreEvent = event.core
        val productEvent = event.product

        if (coreEvent != null && coreEvent is StreamClientConnectionErrorEvent) {
            notifyState(
                StreamConnectionState.Disconnected(
                    StreamEndpointException("Connection error", coreEvent.error)
                )
            )
        }
        subscriptionManager
            .forEach { listener ->
                coreEvent?.takeUnless { it is StreamHealthCheckEvent }?.let { listener.onEvent(it) }

                productEvent?.let { listener.onEvent(it) }
            }
            .onFailure { e -> logger.e(e) { "[onEvent] Listener dispatch failed. ${e.message}" } }
    }

    /**
     * Handles an aggregated event (spike dispatch path — high traffic).
     *
     * Core events are processed individually (connection errors need immediate handling). Product
     * events are collected in arrival order into a [StreamAggregatedEvent] and dispatched as a
     * single call to listeners.
     */
    private fun handleAggregatedEvent(aggregated: StreamAggregatedEvent<*>) {
        @Suppress("UNCHECKED_CAST")
        val typed = aggregated as StreamAggregatedEvent<StreamCompositeSerializationEvent<T>>
        val productEvents = mutableListOf<T>()

        for (composite in typed.events) {
            val coreEvent = composite.core
            val productEvent = composite.product

            // Handle core events individually — they're rare and need immediate processing
            if (coreEvent != null && coreEvent is StreamClientConnectionErrorEvent) {
                notifyState(
                    StreamConnectionState.Disconnected(
                        StreamEndpointException("Connection error", coreEvent.error)
                    )
                )
            }
            coreEvent
                ?.takeUnless { it is StreamHealthCheckEvent }
                ?.let { core ->
                    subscriptionManager
                        .forEach { listener -> listener.onEvent(core) }
                        .onFailure { e ->
                            logger.e(e) { "[onEvent] Listener dispatch failed. ${e.message}" }
                        }
                }

            // Collect product events for aggregated dispatch
            if (productEvent != null) {
                productEvents.add(productEvent)
            }
        }

        // Dispatch aggregated product events as a single call
        if (productEvents.isNotEmpty()) {
            logger.v { "[onEvent] Aggregated: ${productEvents.size} total events" }
            val productAggregated = StreamAggregatedEvent(productEvents)
            subscriptionManager
                .forEach { listener -> listener.onEvent(productAggregated) }
                .onFailure { e ->
                    logger.e(e) { "[onEvent] Listener dispatch failed. ${e.message}" }
                }
        }
    }

    private fun cleanup() {
        if (!cleaned.compareAndSet(false, true)) {
            return
        }
        logger.d { "[cleanup] Cleaning up socket" }
        healthMonitor.stop()
        aggregator.stop().onFailure { throwable ->
            logger.e(throwable) {
                "[cleanup] Failed to stop event aggregator. ${throwable.message}"
            }
        }
        socketSubscription?.cancel()
        socketSubscription = null
        streamClientConnectedEvent = null
    }
}
