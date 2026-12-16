package com.zhucanle.opencodev2.ide.session

import com.intellij.openapi.diagnostic.Logger
import com.intellij.util.concurrency.AppExecutorUtil

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Arms and fires the diff pipeline of a turn.
 *
 * A turn ends with `session.execution.succeeded|failed|interrupted`, but a step with file claims
 * may arrive later. The assistant id is only a barrier signal. The tracker waits for both —
 * bounded by [barrierTimeoutMs] — and then hands the turn snapshot to [onDiffReady] at most once
 * per [debounceMs]. State is keyed by session id, so concurrent sessions never mix.
 *
 * The tracker is deliberately free of IDE services: the scheduler and the clock are injected, which
 * is what makes the barrier testable without a running IDE.
 *
 * @param onDiffReady invoked on the scheduler thread once the turn is ready
 * @param debounceMs minimum interval between two diff pipelines of the same session
 * @param barrierTimeoutMs how long to wait for the message id before firing anyway
 * @param clock wall-clock source, injected for tests
 * @param scheduler schedules a delayed action and returns its cancellation handle
 */
internal class TurnTracker(
    private val onDiffReady: (sessionId: String, snapshot: TurnSnapshot) -> Unit,
    private val debounceMs: () -> Long = { 1_500L },
    private val barrierTimeoutMs: Long = 2_000L,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val scheduler: (delayMs: Long, action: () -> Unit) -> Cancellable = AppScheduler
) {

    fun interface Cancellable {
        fun cancel()
    }

    private class State {
        val editedFiles = ConcurrentHashMap.newKeySet<String>()
        @Volatile var snapshot: TurnSnapshot? = null
        @Volatile var messageId: String? = null
        @Volatile var idleWaiting: Boolean = false
        @Volatile var barrierTask: Cancellable? = null
        @Volatile var lastTriggerAt: Long = 0
        var userMessageId: String? = null
        var finished = false
    }

    private val logger = Logger.getInstance(TurnTracker::class.java)
    private val states = ConcurrentHashMap<String, State>()
    private val queuedUsers = linkedSetOf<Pair<String, String>>()

    @Synchronized
    fun onUserQueued(sessionId: String, id: String) {
        queuedUsers.add(sessionId to id)
        if (queuedUsers.size > 1024) queuedUsers.remove(queuedUsers.first())
    }

    @Synchronized
    fun onDelivered(sessionId: String, id: String) {
        if (!queuedUsers.remove(sessionId to id)) return
        val state = states[sessionId] ?: return
        if (!state.finished && state.userMessageId == null) state.userMessageId = id
    }

    /** A new execution started: forget the previous turn of that session. */
    @Synchronized
    fun onExecutionStarted(sessionId: String) {
        states.put(sessionId, State())?.barrierTask?.cancel()
    }

    /** The execution ended: remember its snapshot and try to fire the diff pipeline. */
    @Synchronized
    fun onExecutionEnded(sessionId: String, snapshot: TurnSnapshot?) {
        if (snapshot == null) return
        val state = stateOf(sessionId)
        if (state.finished || state.idleWaiting) return
        state.snapshot = snapshot
        state.idleWaiting = true
        attempt(sessionId, state)
    }

    /** `session.step.ended` reported the assistant message id of the current turn. */
    @Synchronized
    fun onMessageId(sessionId: String, messageId: String, files: Set<String> = emptySet()) {
        val state = stateOf(sessionId)
        if (state.finished) return
        state.editedFiles.addAll(files)
        if (state.messageId != null) return
        state.messageId = messageId
        attempt(sessionId, state)
    }

    /** Forgets one session (its execution was restarted or the connection was dropped). */
    @Synchronized
    fun clear(sessionId: String) {
        queuedUsers.removeAll { it.first == sessionId }
        states.remove(sessionId)?.barrierTask?.cancel()
    }

    /** Forgets every session, cancelling pending timeouts. */
    @Synchronized
    fun clearAll() {
        queuedUsers.clear()
        states.values.forEach { it.barrierTask?.cancel() }
        states.clear()
    }

    /** True while [sessionId] waits for its turn to fire (message id or timeout). */
    internal fun isWaiting(sessionId: String): Boolean = states[sessionId]?.idleWaiting == true

    private fun stateOf(sessionId: String): State = states.computeIfAbsent(sessionId) { State() }

    private fun attempt(sessionId: String, state: State) {
        val ready = state.idleWaiting
        val hasMessageId = state.messageId != null
        if (ready && hasMessageId) {
            state.idleWaiting = false
            state.barrierTask?.cancel()
            state.barrierTask = null
            fire(sessionId, state)
        } else if (ready) {
            scheduleTimeout(sessionId, state)
        }
    }

    private fun scheduleTimeout(sessionId: String, state: State) {
        if (state.barrierTask != null) return
        state.barrierTask = scheduler(barrierTimeoutMs) {
            synchronized(this) {
                if (states[sessionId] !== state || !state.idleWaiting) return@synchronized
                state.barrierTask = null
                state.idleWaiting = false
                logger.warn("[Session $sessionId] No message id after ${barrierTimeoutMs}ms; firing the diff pipeline anyway")
                fire(sessionId, state)
            }
        }
    }

    private fun fire(sessionId: String, state: State) {
        val snapshot = state.snapshot
        if (snapshot == null) {
            logger.warn("[Session $sessionId] Turn ended without a snapshot; nothing to show")
            return
        }
        val now = clock()
        if (now - state.lastTriggerAt < debounceMs()) {
            logger.debug("[Turn #${snapshot.turnNumber}] Debounced (too soon)")
            return
        }
        state.lastTriggerAt = now
        logger.info("[Turn #${snapshot.turnNumber}] Firing the diff pipeline (session $sessionId)")
        state.finished = true
        state.snapshot = null
        val ready = snapshot.copy(
            serverEditedFiles = snapshot.serverEditedFiles + state.editedFiles,
            userMessageId = state.userMessageId?.takeUnless { it == state.messageId }
        )
        state.editedFiles.clear()
        onDiffReady(sessionId, ready)
    }

    private object AppScheduler : (Long, () -> Unit) -> Cancellable {
        override fun invoke(delayMs: Long, action: () -> Unit): Cancellable {
            val future: ScheduledFuture<*> = AppExecutorUtil.getAppScheduledExecutorService()
                .schedule(action, delayMs, TimeUnit.MILLISECONDS)
            return Cancellable { future.cancel(false) }
        }
    }
}
