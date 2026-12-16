package com.zhucanle.opencodev2.ide.connection

import com.zhucanle.opencodev2.ide.api.OpenCodeApiClient
import com.zhucanle.opencodev2.ide.api.SseAuthException
import com.zhucanle.opencodev2.ide.api.SseEventListener
import com.zhucanle.opencodev2.ide.api.models.OpenCodeEvent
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
    @Volatile private var attempt = 0L
    @Volatile var successfulStreams = 0L
        private set

    fun valid(context: ConnectionContext) = !disposed && current === context && !expired()

    @Synchronized
    fun begin(
        local: Boolean, web: Boolean, directory: String?, endpoint: ServiceEndpoint? = null,
        remoteRoot: String? = null, binary: String? = null
    ): ConnectionContext {
        if (disposed) return current
        current = ConnectionContext(current.generation + 1, local, web, directory, endpoint, remoteRoot, binary)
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
        return begin(true, context.web, context.directory, endpoint, binary = binary)
    }

    @Synchronized
    fun restart(context: ConnectionContext): ConnectionContext {
        if (!valid(context)) return current
        return begin(context.local, context.web, context.directory, context.endpoint.takeUnless { context.local },
            context.remoteRoot)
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
    fun connect(context: ConnectionContext, client: OpenCodeApiClient, directory: String, events: Events) {
        val id = synchronized(this) {
            if (!valid(context) || credentialsRejected || listener != null) return
            ++attempt
        }
        fun publish(action: () -> Unit) = synchronized(this) {
            if (valid(context) && id == attempt) action()
        }
        fun failed(status: Int? = null) {
            val retryId = ++attempt
            listener = null
            if (connected) {
                connected = false
                events.lost()
            }
            if (status == 401 || status == 403) {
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
                if (attempt == retryId) connect(context, client, directory, events)
            }
        }
        try {
            val version = client.readInfo()
            if (!valid(context)) return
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
                            policy.onConnected()
                            if (!everConnected) events.opened()
                            everConnected = true
                        }
                    },
                    onDisconnected = { publish { failed() } },
                    local = context.local
                )
                listener = stream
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
