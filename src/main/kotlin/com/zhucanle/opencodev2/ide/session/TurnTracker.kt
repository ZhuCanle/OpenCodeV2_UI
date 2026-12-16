package com.zhucanle.opencodev2.ide.session

import com.intellij.openapi.diagnostic.Logger
import com.intellij.util.concurrency.AppExecutorUtil

import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Arms and fires the diff pipeline of a turn.
 *
 * No step id proves that all file claims have arrived. Collect steps for one fixed window after
 * execution end, reserving late files immediately but publishing only one snapshot per execution.
 */
internal class TurnTracker(
    private val onDiffReady: (sessionId: String, snapshot: TurnSnapshot) -> Unit,
    private val onLateFiles: (TurnSnapshot) -> Unit = {},
    private val barrierTimeoutMs: Long = 2_000L,
    private val scheduler: (delayMs: Long, action: () -> Unit) -> Cancellable = AppScheduler
) {

    fun interface Cancellable {
        fun cancel()
    }

    private class State {
        val editedFiles = mutableSetOf<String>()
        val assistantIds = mutableSetOf<String>()
        var snapshot: TurnSnapshot? = null
        var barrierTask: Cancellable? = null
        var userMessageId: String? = null
        var finished = false
    }

    private val logger = Logger.getInstance(TurnTracker::class.java)
    private val states = mutableMapOf<String, State>()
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
        if (state.finished || state.snapshot != null) return
        state.snapshot = snapshot
        state.barrierTask = scheduler(barrierTimeoutMs) {
            synchronized(this) {
                if (states[sessionId] === state && !state.finished) fire(sessionId, state)
            }
        }
    }

    /** `session.step.ended` reported the assistant message id of the current turn. */
    @Synchronized
    fun onMessageId(sessionId: String, messageId: String?, files: Set<String> = emptySet()) {
        val state = stateOf(sessionId)
        if (state.finished) return
        if (messageId != null) state.assistantIds.add(messageId)
        val added = files.filterTo(linkedSetOf()) { state.editedFiles.add(it) }
        val snapshot = state.snapshot
        if (snapshot != null && added.isNotEmpty()) onLateFiles(snapshot.copy(serverEditedFiles = added))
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

    @Synchronized
    internal fun isWaiting(sessionId: String): Boolean = states[sessionId]?.snapshot != null

    private fun stateOf(sessionId: String): State = states.computeIfAbsent(sessionId) { State() }

    private fun fire(sessionId: String, state: State) {
        val snapshot = state.snapshot
        if (snapshot == null) {
            logger.warn("[Session $sessionId] Turn ended without a snapshot; nothing to show")
            return
        }
        state.barrierTask = null
        logger.info("[Turn #${snapshot.turnNumber}] Firing the diff pipeline (session $sessionId)")
        state.finished = true
        state.snapshot = null
        val ready = snapshot.copy(
            serverEditedFiles = snapshot.serverEditedFiles + state.editedFiles,
            userMessageId = state.userMessageId?.takeUnless { it in state.assistantIds }
        )
        state.editedFiles.clear()
        state.assistantIds.clear()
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
