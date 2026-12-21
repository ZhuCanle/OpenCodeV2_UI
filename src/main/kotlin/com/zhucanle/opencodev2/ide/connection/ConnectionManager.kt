package com.zhucanle.opencodev2.ide.connection

import com.zhucanle.opencodev2.ide.api.OpenCodeApiClient
import com.zhucanle.opencodev2.ide.api.SseAuthException
import com.zhucanle.opencodev2.ide.api.SseEventListener
import com.zhucanle.opencodev2.ide.api.models.OpenCodeEvent
import com.zhucanle.opencodev2.ide.diagnostics.ConnectionState
import com.zhucanle.opencodev2.ide.diagnostics.ConnectionStats
import com.zhucanle.opencodev2.ide.diagnostics.Failure
import com.zhucanle.opencodev2.ide.diagnostics.FailureKind
import com.zhucanle.opencodev2.ide.diagnostics.StreamState
import com.zhucanle.opencodev2.ide.diagnostics.validatedVersion
import com.zhucanle.opencodev2.ide.util.ReconnectPolicy
import com.zhucanle.opencodev2.ide.util.ServiceEndpoint

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProcessCanceledException

import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask

/** UI transitions run on the EDT. Only publication and stream callbacks serialize with invalidation;
 * discovery, probes and TTY writes never hold the state lock. */
internal class ConnectionManager(
    private val adapters: ConnectionAdapters,
    private val expired: () -> Boolean
) {
    @Volatile var current = ConnectionContext(0, false, false, null, null)
        private set
    @Volatile private var disposed = false
    @Volatile var connected = false
        private set
    private val jobs = mutableSetOf<FutureTask<Unit>>()
    private var listener: SseEventListener? = null
    private val policy = ReconnectPolicy()
    private var everConnected = false
    private var credentialsRejected = false
    private var initialFailureReported = false
    private var attempted = false
    @Volatile private var attempt = 0L
    @Volatile var successfulStreams = 0L
        private set
    @Volatile var stats = ConnectionStats()
        private set

    @Synchronized
    fun discoveryFailed(context: ConnectionContext, lastStream: Long): Boolean {
        if (!valid(context) || credentialsRejected || connected || successfulStreams != lastStream) return false
        stats = stats.copy(
            state = if (context.endpoint == null) ConnectionState.FAILED else stats.state,
            failure = Failure(FailureKind.DISCOVERY)
        )
        return true
    }

    fun valid(context: ConnectionContext) = !disposed && current === context && !expired()

    fun begin(
        local: Boolean, web: Boolean, directory: String?, endpoint: ServiceEndpoint? = null,
        remoteRoot: String? = null, binary: String? = null
    ) = start(local, web, directory, endpoint, remoteRoot, binary, continuing = false)

    @Synchronized
    private fun start(
        local: Boolean, web: Boolean, directory: String?, endpoint: ServiceEndpoint?,
        remoteRoot: String? = null, binary: String? = null, continuing: Boolean
    ): ConnectionContext {
        if (disposed) return current
        if (!continuing) attempted = false
        current = ConnectionContext(current.generation + 1, local, web, directory, endpoint, remoteRoot, binary)
        val state = when {
            endpoint != null -> ConnectionState.CONNECTING
            local -> ConnectionState.DISCOVERING
            else -> ConnectionState.IDLE
        }
        stats = stats.copy(state = state, stream = StreamState.CLOSED, version = null)
        synchronized(jobs) { jobs.toList() }.forEach { it.cancel(true) }
        listener?.disconnect()
        listener = null
        connected = false
        everConnected = false
        credentialsRejected = false
        initialFailureReported = false
        policy.reset()
        return current
    }

    /** Check and replace under the same lock as authentication rejection. Only manual
     * recovery may clear a rejected generation, even if discovery found another port. */
    @Synchronized
    fun acceptLocalDiscovery(
        context: ConnectionContext,
        lastStream: Long,
        endpoint: ServiceEndpoint,
        binary: String
    ): ConnectionContext? {
        if (!valid(context) || !context.local || credentialsRejected || connected ||
            successfulStreams != lastStream || endpoint == context.endpoint) return null
        return start(true, context.web, context.directory, endpoint, binary = binary, continuing = true)
    }

    @Synchronized
    fun restart(context: ConnectionContext): ConnectionContext {
        if (!valid(context)) return current
        return start(context.local, context.web, context.directory, context.endpoint.takeUnless { context.local },
            context.remoteRoot, continuing = true)
    }

    @Synchronized
    fun dispose() {
        begin(false, false, null)
        disposed = true
    }

    fun ui(context: ConnectionContext, action: () -> Unit) {
        adapters.ui(Runnable { if (valid(context)) action() })
    }

    fun worker(context: ConnectionContext, delay: Long = 0, action: () -> Unit) {
        val task = object : FutureTask<Unit>({ if (valid(context)) action() }, Unit) {
            override fun done() {
                synchronized(jobs) { jobs.remove(this) }
                if (isCancelled) return
                try {
                    get()
                } catch (error: ExecutionException) {
                    val cause = error.cause ?: error
                    if (cause is CancellationException || cause is ProcessCanceledException) return
                    // Exceptions from transports and CLI processes may contain credentials.
                    logger.warn("OpenCode connection job failed: ${cause.javaClass.simpleName}")
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }
        // TurnTracker can enqueue work while holding its barrier lock. It must not need
        // the stream lock, since losing a stream also clears TurnTracker.
        synchronized(jobs) {
            if (!valid(context)) return
            jobs.add(task)
        }
        adapters.schedule(delay, task)
    }

    interface Events {
        fun seeded(ids: List<String>, version: String?)
        fun event(event: OpenCodeEvent)
        fun opened()
        fun lost()
        fun rejected()
        fun initialFailure(status: Int?)
        fun recover(action: ReconnectPolicy.Action)
    }

    /** Each attempt owns exactly one handshake. A new stream always re-seeds ownership. */
    fun connect(context: ConnectionContext, client: OpenCodeApiClient, directory: String, events: Events) =
        connectAttempt(context, client, directory, events, null)

    private fun connectAttempt(
        context: ConnectionContext, client: OpenCodeApiClient, directory: String, events: Events,
        retryOf: Long?
    ) {
        val id = synchronized(this) {
            if (!valid(context) || credentialsRejected || listener != null) return
            if (retryOf != null && attempt != retryOf) return
            // Count real handshakes after the first, including manual retries and rediscovery.
            val retries = if (attempted) stats.retries + 1 else stats.retries
            stats = stats.copy(state = ConnectionState.CONNECTING, retries = retries)
            attempted = true
            ++attempt
        }
        fun publish(action: () -> Unit) = synchronized(this) {
            if (valid(context) && id == attempt) action()
        }
        fun failed(status: Int? = null) {
            val retryId = ++attempt
            val denied = status == 401 || status == 403
            val kind = when {
                denied -> FailureKind.AUTHENTICATION
                listener != null -> FailureKind.SSE
                else -> FailureKind.CONNECTION
            }
            stats = stats.copy(
                state = if (denied) ConnectionState.REJECTED else ConnectionState.RETRY_WAIT,
                stream = StreamState.CLOSED, failure = Failure(kind)
            )
            listener = null
            if (connected) {
                connected = false
                events.lost()
            }
            if (denied) {
                // Only a manual retry or a new connection may start another credential generation.
                credentialsRejected = true
                events.rejected()
                events.recover(ReconnectPolicy.Action.ASK_USER)
                return
            }
            if (!everConnected && !context.local && !initialFailureReported) {
                initialFailureReported = true
                events.initialFailure(status)
            }
            events.recover(policy.onFailure(context.local, System.currentTimeMillis()))
            worker(context, RETRY_INTERVAL_MS) {
                connectAttempt(context, client, directory, events, retryId)
            }
        }
        try {
            val version = client.readInfo()
            if (!valid(context)) return
            publish { stats = stats.copy(version = validatedVersion(version)) }
            val ids = client.getSessions(directory).map { it.id }
            publish {
                events.seeded(ids, version)
                val stream = client.createEventListener(
                    directory,
                    // History, Git and read actions must never block EDT invalidation.
                    onEvent = { event -> if (valid(context) && id == attempt) events.event(event) },
                    onError = { error ->
                        // Invalidate the attempt before the matching onDisconnected can queue a retry.
                        if (error is SseAuthException) publish { failed(error.statusCode) }
                    },
                    onConnected = {
                        publish {
                            successfulStreams++
                            connected = true
                            stats = stats.copy(state = ConnectionState.CONNECTED, stream = StreamState.OPEN)
                            policy.onConnected()
                            if (!everConnected) events.opened()
                            everConnected = true
                        }
                    },
                    onDisconnected = { publish { failed() } },
                    local = context.local
                )
                listener = stream
                stats = stats.copy(stream = StreamState.OPENING)
                stream.connect()
            }
        } catch (error: Exception) {
            publish { failed((error as? OpenCodeApiClient.HttpError)?.status) }
        }
    }

    companion object {
        private val logger = Logger.getInstance(ConnectionManager::class.java)
        private const val RETRY_INTERVAL_MS = 5_000L
    }
}
