package com.zhucanle.opencodev2.ide

import com.zhucanle.opencodev2.ide.api.OpenCodeApiClient
import com.zhucanle.opencodev2.ide.api.SseAuthException
import com.zhucanle.opencodev2.ide.api.SseEventListener
import com.zhucanle.opencodev2.ide.api.models.*
import com.zhucanle.opencodev2.ide.diff.DiffViewerService
import com.zhucanle.opencodev2.ide.session.SessionManager
import com.zhucanle.opencodev2.ide.session.TurnSnapshot
import com.zhucanle.opencodev2.ide.session.TurnTracker
import com.zhucanle.opencodev2.ide.terminal.OpenCodeTerminalFileEditor
import com.zhucanle.opencodev2.ide.terminal.OpenCodeTerminalFileEditorProvider
import com.zhucanle.opencodev2.ide.terminal.OpenCodeTerminalLinkFilter
import com.zhucanle.opencodev2.ide.terminal.OpenCodeTerminalVirtualFile
import com.zhucanle.opencodev2.ide.terminal.TerminalTextWriter
import com.zhucanle.opencodev2.ide.ui.OpenCodeConnectDialog
import com.zhucanle.opencodev2.ide.util.OpenCodeCliResolver
import com.zhucanle.opencodev2.ide.util.OpenCodeCommand
import com.zhucanle.opencodev2.ide.util.OpenCodeServiceDiscovery
import com.zhucanle.opencodev2.ide.util.PathUtil
import com.zhucanle.opencodev2.ide.util.PortFinder
import com.zhucanle.opencodev2.ide.util.ReconnectPolicy
import com.zhucanle.opencodev2.ide.util.ServerAuth
import com.zhucanle.opencodev2.ide.util.ServiceEndpoint
import com.zhucanle.opencodev2.ide.web.OpenCodeWebVirtualFile
import com.zhucanle.opencodev2.ide.web.OpenCodeWebFileEditorProvider
import com.zhucanle.opencodev2.ide.web.WebModeSupport

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.notification.Notification
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.ui.SystemNotifications
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.concurrency.AppExecutorUtil

import org.jetbrains.plugins.terminal.ShellTerminalWidget
import org.jetbrains.plugins.terminal.TerminalProjectOptionsProvider
import org.jetbrains.plugins.terminal.TerminalToolWindowManager

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@Service(Service.Level.PROJECT)
class OpenCodeService(private val project: Project) : Disposable {

    private val logger = Logger.getInstance(OpenCodeService::class.java)

    private enum class ConnectionMode { NONE, TERMINAL, WEB, REMOTE }

    /** UI transition a launch request ([focusOrCreateTerminal]) must perform. */
    internal enum class LaunchAction {
        /** Connected and the tab is open: bring it to front. */
        FOCUS_UI,

        /** Nothing to do: the tab is already open and the request is not interactive. */
        NO_OP,

        /** Alive endpoint: offer to restore its UI or start over. */
        ASK_RESTORE,

        /** Dead endpoint: offer to restart the server or start over. */
        ASK_RESTART,

        /** Dead or alive, the remembered mode can be restored without asking. */
        RESTORE_UI,

        /** No usable endpoint: ask the user to connect. */
        SHOW_CONNECT_DIALOG
    }

    companion object {
        /**
         * Decides what a launch request does, given the state the liveness probe reported.
         *
         * Pure so it can be unit-tested: production evaluates it on the EDT after the blocking
         * probe has run on a worker thread. `hasMode` keeps a remembered endpoint without a
         * remembered mode (after [disconnectAndReset]) from being "restored" into nothing.
         */
        internal fun launchAction(
            interactive: Boolean,
            connected: Boolean,
            uiOpen: Boolean,
            hasEndpoint: Boolean,
            hasMode: Boolean,
            running: Boolean
        ): LaunchAction = when {
            connected && uiOpen -> if (interactive) LaunchAction.FOCUS_UI else LaunchAction.NO_OP
            !hasEndpoint || !hasMode -> LaunchAction.SHOW_CONNECT_DIALOG
            running -> if (interactive) LaunchAction.ASK_RESTORE else LaunchAction.RESTORE_UI
            else -> if (interactive) LaunchAction.ASK_RESTART else LaunchAction.SHOW_CONNECT_DIALOG
        }

        /**
         * True when a connection also has to open the terminal TUI.
         *
         * Web mode used to create the terminal TUI before the web tab, so every web connection left
         * a second, unused terminal tab behind (and the launch shortcut focused that terminal instead
         * of the web tab). The terminal is only a fallback for when the web tab cannot be opened at
         * all - JCEF unavailable, or the tab failed to open.
         *
         * @param web the connection asked for the web UI
         * @param webTabOpened whether the web tab was really created
         */
        internal fun opensTerminalTui(web: Boolean, webTabOpened: Boolean): Boolean = !web || !webTabOpened

        private const val OPEN_CODE_TAB_PREFIX = "OpenCode"
        private const val RETRY_INTERVAL_MS = 5000L
        private const val BARRIER_TIMEOUT_MS = 2000L
        /** Major opencode version this plugin targets (v2). */
        private const val SUPPORTED_MAJOR_VERSION = 2
        /** Readiness poll for the v2 background service: 10 short tries against `/api/info`. */
        private const val READINESS_ATTEMPTS = 10
        private const val READINESS_DELAY_MS = 300L


        /** Title/content of the notification shown when a turn ends. */
        internal data class TurnOutcomeNotification(val title: String, val content: String, val warning: Boolean)

        /**
         * Reads the terminal shell path, but only off the EDT.
         *
         * `TerminalProjectOptionsProvider.getShellPath()` blocks (`runBlockingMaybeCancellable`)
         * since IntelliJ 2026.2 and throws "This method is forbidden on EDT" when called there, so
         * the provider must never be touched on the dispatch thread (issue #3). A failed read is
         * not fatal: `detectShell(null)` falls back to the form every shell accepts.
         *
         * @param onEdt whether the caller runs on the Event Dispatch Thread
         * @param read the provider call; not invoked when [onEdt] is true
         * @return the shell path, or null when it cannot be read safely
         */
        internal fun readShellPathSafely(onEdt: Boolean, read: () -> String?): String? =
            if (onEdt) null else runCatching(read).getOrNull()

        /**
         * Derives the turn-end notification from the outcome (pure; unit-testable).
         * `succeeded` keeps the familiar informational "Task Completed" message; every other outcome
         * produces a warning that names the outcome and, when present, the provider error.
         */
        internal fun turnOutcomeNotification(outcome: String, errorMessage: String?): TurnOutcomeNotification =
            if (outcome == "succeeded") {
                TurnOutcomeNotification(
                    "OpenCode Task Completed",
                    "Session is now idle. Checking for changes...",
                    warning = false
                )
            } else {
                val detail = errorMessage?.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()
                TurnOutcomeNotification(
                    "OpenCode Turn $outcome",
                    "The turn ended with outcome '$outcome'$detail",
                    warning = true
                )
            }
    }

    private var hostname: String = "127.0.0.1"
    private var port: Int? = null
    private var username: String? = null
    private var password: String? = null
    private var apiClient: OpenCodeApiClient? = null
    private var sseListener: SseEventListener? = null
    private val sseGeneration = AtomicInteger(0)
    private var reviewEndpoint: Pair<String, Int>? = null
    private val isConnected = AtomicBoolean(false)
    private val isConnecting = AtomicBoolean(false)
    private var lastMode: ConnectionMode = ConnectionMode.NONE
    private var wasEverConnected = false
    /** Decides retry / rediscover / ask-user after repeated health-check failures. */
    private val reconnectPolicy = ReconnectPolicy()
    /** Guards against overlapping service rediscovery attempts. */
    private val rediscoveryInFlight = AtomicBoolean(false)
    /** Working directory chosen in the connect dialog, reused when the terminal is restarted. */
    private var activeBasePath: String? = null
    /** Guards the one-shot connect-time version-mismatch warning. */
    @Volatile private var versionWarningShown = false
    /** Guards the one-shot authentication-failure notification (connect probe + SSE handshake). */
    @Volatile private var authFailureNotified = false

    private var terminalVirtualFile: OpenCodeTerminalVirtualFile? = null
    private var terminalEditor: OpenCodeTerminalFileEditor? = null
    private var webVirtualFile: OpenCodeWebVirtualFile? = null

    private var connectionManagerTask: ScheduledFuture<*>? = null
    @Volatile private var lastIdleNotification: Notification? = null

    val sessionManager: SessionManager get() = _sessionManager ?: project.service()
    private val diffViewerService: DiffViewerService get() = _diffViewerService ?: project.service()

    // Test hooks
    private var _sessionManager: SessionManager? = null
    private var _diffViewerService: DiffViewerService? = null

    /**
     * Test seam: resolves the sink [pasteToTerminal] writes to. Production targets the live
     * terminal editor's TTY; tests substitute a fake [TerminalTextWriter].
     */
    internal var terminalTextWriterProvider: () -> TerminalTextWriter? = {
        terminalEditor?.let { editor -> TerminalTextWriter { editor.sendText(it) } }
    }

    internal fun setTestDeps(
        sm: SessionManager,
        dvs: DiffViewerService,
        client: OpenCodeApiClient,
        ownedSessionIds: Collection<String>? = null
    ) {
        _sessionManager = sm
        _diffViewerService = dvs
        apiClient = client
        // Without a session list the ownership check stays off, so existing tests keep the
        // unscoped behaviour; tests for the check pass the project's session ids explicitly.
        if (ownedSessionIds != null) {
            ownedSessions.addAll(ownedSessionIds)
            sessionOwnershipKnown = true
        }
    }
    
    internal var invokeLater: (Runnable) -> Unit = { 
        ApplicationManager.getApplication().invokeLater(it) 
    }

    // ==================== Public API ====================

    fun focusOrCreateTerminal(interactive: Boolean = false) {
        val uiOpen = hasTerminalUI()
        val endpoint = port ?: return showConnectionDialog()
        // The liveness probe is a blocking HTTP request (5s connect + 5s read), so it must never
        // run on the EDT; the decision table is evaluated back on the EDT once it returns.
        AppExecutorUtil.getAppExecutorService().submit {
            val running = PortFinder.isOpenCodeRunningOnPort(endpoint, hostname, username, password)
            ApplicationManager.getApplication().invokeLater {
                if (project.isDisposed) return@invokeLater
                if (isConnected.get() && !running) isConnected.set(false)
                when (launchAction(
                    interactive = interactive,
                    connected = isConnected.get(),
                    uiOpen = uiOpen,
                    hasEndpoint = true,
                    hasMode = lastMode != ConnectionMode.NONE,
                    running = running
                )) {
                    LaunchAction.FOCUS_UI -> focusTerminalUI()
                    LaunchAction.NO_OP -> Unit
                    LaunchAction.ASK_RESTORE -> showRestoreOrRestartDialog(running = true)
                    LaunchAction.ASK_RESTART -> showRestoreOrRestartDialog(running = false)
                    LaunchAction.RESTORE_UI -> restoreUiForMode()
                    LaunchAction.SHOW_CONNECT_DIALOG -> showConnectionDialog()
                }
            }
        }
    }

    fun hasTerminalUI(): Boolean {
        val tf = terminalVirtualFile
        if (tf != null && FileEditorManager.getInstance(project).openFiles.contains(tf)) return true
        val wf = webVirtualFile
        if (wf != null && FileEditorManager.getInstance(project).openFiles.contains(wf)) return true
        return false
    }
    
    /**
     * Asks whether to reuse the remembered endpoint ([running] = true) or restart the server
     * ([running] = false). "New" drops the connection state and opens the connect dialog.
     */
    private fun showRestoreOrRestartDialog(running: Boolean) {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            val res = Messages.showYesNoCancelDialog(
                project,
                if (running) "Session active. Restore UI?" else "Server dead. Restart?",
                "OpenCode",
                if (running) "Restore" else "Restart",
                "New",
                "Cancel",
                if (running) Messages.getQuestionIcon() else Messages.getWarningIcon()
            )
            when (res) {
                Messages.YES -> if (running) restoreUiForMode() else restartServer(lastMode)
                Messages.NO -> { disconnectAndReset(); showConnectionDialog() }
                else -> Unit
            }
        }
    }

    fun focusOrCreateTerminalAndPaste(text: String) {
        if (text.isBlank() || project.isDisposed) return
        if (apiClient == null && terminalEditor == null) { ApplicationManager.getApplication().invokeLater { Messages.showInfoMessage(project, "OpenCode not running.", "OpenCode") }; return }
        schedulePasteAttempt(text, 20, 100L)
        ApplicationManager.getApplication().invokeLater { focusTerminalUI() }
    }

    /**
     * Injects [text] (an `@path#Lx-y` reference) into the OpenCode terminal as typed input.
     *
     * opencode v2 removed `POST /tui/append-prompt`, so the reference is written to the terminal's
     * TTY instead. Returns false (so [schedulePasteAttempt] keeps retrying) while the terminal is
     * still starting up.
     *
     * Must not be called on the EDT: the TTY write blocks when the TUI is not reading its stdin.
     */
    fun pasteToTerminal(text: String): Boolean {
        if (text.isBlank()) return false
        val written = terminalTextWriterProvider()?.write(text) ?: false
        if (!written) logger.warn("[Paste] No terminal TTY accepted the reference: $text")
        return written
    }

    fun onTerminalDisposed() {
        if (isConnected.get() || port != null) {
            logger.info("[OpenCode] Terminal disposed (timeout or closed). Resetting connection state.")
            disconnectAndReset()
        }
    }

    // ==================== Event Handling & Barrier ====================

    /**
     * Turn bookkeeping: collects delayed step files for a finished turn, then triggers the
     * diff pipeline. Keyed by session id, so two sessions in one project never mix.
     */
    private val turnTracker = TurnTracker(
        onDiffReady = { sessionId, snapshot -> fetchAndShowDiffs(sessionId, snapshot) },
        onLateFiles = { sessionManager.reserveStepFiles(it) },
        barrierTimeoutMs = BARRIER_TIMEOUT_MS
    )

    /**
     * Sessions that belong to this project.
     *
     * `session.execution.started|succeeded|failed` are the only events the plugin consumes that
     * carry no `location.directory`, so the SSE scope filter cannot attribute them: every open
     * window receives them. They are attributed by session id instead — see [ownsSession].
     */
    private val ownedSessions: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * False until the project's session list has been read; turn events then stay unscoped rather
     * than dropping every resumed session's events (see [seedOwnedSessions]).
     */
    @Volatile private var sessionOwnershipKnown = false

    /**
     * Routes one SSE event. [session.execution.*] is attributed to this project first: a window used
     * to start a turn for another project's session and then display that session's diff in its own
     * frame, because the turn events carry no directory to filter on.
     */
    internal fun handleEvent(event: OpenCodeEvent) {
        if (event !is UnknownEvent) logger.info("[OpenCode] SSE: ${event.type}")
        when (event) {
            // `session.created` is location-scoped, so receiving it proves the session is ours.
            is SessionCreatedEvent -> ownedSessions.add(event.sessionID)
            is SessionInboxEvent -> {
                if (event.type == "session.inbox.enqueued") {
                    turnTracker.onUserQueued(event.sessionID, event.inboxID)
                } else {
                    turnTracker.onDelivered(event.sessionID, event.inboxID)
                }
            }
            // v2 turn start (`session.execution.started`): the real "busy" signal on the v2 wire.
            is SessionExecutionStartedEvent -> {
                val sessionId = event.sessionID
                if (!ownsSession(sessionId)) return
                if (sessionManager.onTurnStart(sessionId)) {
                    turnTracker.onExecutionStarted(sessionId)
                }
            }
            // v2 turn end (`session.execution.succeeded|failed|interrupted`): any outcome ends the turn.
            is SessionExecutionEndedEvent -> {
                if (!ownsSession(event.sessionID)) return
                handleTurnEnd(event.sessionID, event.outcome, event.errorMessage)
            }
            // v2 step end (`session.step.ended`): carries the changed files and the assistant message id.
            is SessionStepEndedEvent -> {
                val sessionId = event.sessionID
                // Location-scoped as well, so it also proves ownership (e.g. after a reconnect).
                ownedSessions.add(sessionId)
                event.files.forEach { sessionManager.onFileEdited(sessionId, it) }
                // The step can arrive after onTurnEnd froze the snapshot. Carry its scoped file
                // claims through the barrier before onMessageId can start the diff pipeline.
                val files = event.files.filter { sessionManager.isOwnedChange(it) }
                    .map { PathUtil.relativizeToProject(currentBasePath(), it) }.toSet()
                turnTracker.onMessageId(sessionId, event.assistantMessageID, files)
            }
            else -> {}
        }
    }

    /**
     * True when [sessionId] belongs to this project.
     *
     * Ownership is seeded from the server's directory-scoped session list when the SSE stream
     * connects, and extended by the location-scoped `session.created` / `session.step.ended`
     * frames. Sessions created before the plugin connected stay covered by the seed.
     */
    private fun ownsSession(sessionId: String): Boolean {
        if (!sessionOwnershipKnown || ownedSessions.contains(sessionId)) return true
        logger.info("[OpenCode] Ignoring session $sessionId: it belongs to another project")
        return false
    }

    /**
     * Loads the ids of this project's sessions so the location-less turn events can be attributed.
     *
     * The session list is filtered by `directory` on the server, so it is authoritative. A failure
     * postpones the subscription until the connection manager can retry, rather than treating
     * a failed request as an empty list or allowing unscoped events from other projects.
     *
     * Runs on the connection thread, before the stream opens, so no turn event can arrive first.
     */
    private fun seedOwnedSessions(basePath: String, generation: Int): Boolean {
        val client = apiClient ?: return false
        return try {
            val sessions = client.getSessions(basePath)
            if (generation != sseGeneration.get()) return false
            ownedSessions.clear()
            ownedSessions.addAll(sessions.map { it.id })
            sessionOwnershipKnown = true
            logger.info("[OpenCode] ${sessions.size} sessions belong to this project")
            true
        } catch (e: Exception) {
            logger.warn("[OpenCode] Could not list the project's sessions; retrying before subscribing", e)
            false
        }
    }

    /**
     * Ends the turn of [sessionId]: captures the snapshot, notifies the user with the outcome, and
     * arms the bounded collection window for late step files.
     *
     * @param outcome `succeeded`, `failed` or `interrupted`
     * @param errorMessage provider error carried by `session.execution.failed`, when present
     */
    private fun handleTurnEnd(sessionId: String, outcome: String = "succeeded", errorMessage: String? = null) {
        val snapshot = sessionManager.onTurnEnd(sessionId)
        if (snapshot != null) {
            logger.info("[OpenCode] Turn #${snapshot.turnNumber} snapshot captured (outcome=$outcome)")
            notifyTurnOutcome(outcome, errorMessage)
        }
        turnTracker.onExecutionEnded(sessionId, snapshot)
    }

    /** Reports the turn result: an info notification on success, a warning otherwise. */
    private fun notifyTurnOutcome(outcome: String, errorMessage: String?) {
        val (title, content, warning) = turnOutcomeNotification(outcome, errorMessage)
        sendNotification(
            title,
            content,
            if (warning) NotificationType.WARNING else NotificationType.INFORMATION,
            replacePrevious = true
        )
    }

    /** Refreshes the VFS for [files] so late external edits (and deletions) become visible. */
    private fun forceVfsRefresh(files: Set<String>, basePath: String) {
        if (files.isEmpty()) return
        try {
            val ioFiles = files.mapNotNull { relativePath ->
                PathUtil.resolveToSystemIndependentPath(basePath, relativePath)?.let { absolutePath ->
                    val ioFile = java.io.File(absolutePath)
                    // A deleted file is not refreshable; refresh its parent so the deletion is seen.
                    if (!ioFile.exists()) ioFile.parentFile else ioFile
                }
            }
            if (ioFiles.isNotEmpty()) {
                logger.info("[OpenCode] Forcing VFS refresh for ${ioFiles.size} paths: ${ioFiles.map { it.absolutePath }}")
                com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshIoFiles(ioFiles, false, false, null)
            }
        } catch (e: Exception) {
            logger.debug("[OpenCode] VFS refresh skipped: ${e.message}")
        }
    }

    /**
     * Fetches and shows only this turn's diffs, matching the V1 automatic popup behavior.
     *
     * The v2 diff route returns the per-file changes of the newest user turn. Entries are resolved
     * against the turn snapshot and the working tree. Historical pending entries are not included
     * in the automatic popup.
     */
    private fun fetchAndShowDiffs(sessionId: String, snapshot: TurnSnapshot) {
        val manager = sessionManager
        val client = apiClient ?: return manager.finishReview(snapshot)
        val path = currentBasePath() ?: return manager.finishReview(snapshot)
        manager.reserveStepFiles(snapshot)

        AppExecutorUtil.getAppExecutorService().submit {
            var awaitingDisplay = false
            try {
                if (!manager.isCurrentTurn(snapshot)) return@submit
                val diffs = client.getSessionDiff(sessionId, path, snapshot.userMessageId)
                if (!manager.isCurrentTurn(snapshot)) return@submit
                val candidates = manager.currentCandidates(snapshot)
                if (candidates.isEmpty()) return@submit
                forceVfsRefresh(candidates, path)

                // Capture any late VFS events triggered by the refresh.
                val lateVfsEvents = manager.getLiveVfsChangedFiles()
                val lateAiCreatedFiles = manager.getLiveAiCreatedFiles()

                // 2. Resolve this turn's entries (SessionManager owns the rescue/filter logic).
                val entries = manager.getProcessedDiffs(diffs, snapshot, lateVfsEvents, lateAiCreatedFiles)
                if (entries.isEmpty()) {
                    logger.info("[OpenCode] Turn #${snapshot.turnNumber} No diffs to show after processing.")
                    return@submit
                }

                manager.updateKnownState(entries.map { it.file }, snapshot = snapshot)
                invokeLater {
                    try {
                        if (project.isDisposed || !manager.isCurrentTurn(snapshot)) return@invokeLater
                        val current = entries.filter {
                            manager.isCurrentCandidate(snapshot, it.file) && manager.isPending(it)
                        }
                        if (current.isNotEmpty()) diffViewerService.showMultiFileDiff(current)
                    } finally {
                        manager.finishReview(snapshot)
                    }
                }
                awaitingDisplay = true
            } catch (e: Exception) {
                logger.error("[OpenCode] Turn #${snapshot.turnNumber} Diff fetch error", e)
            } finally {
                if (!awaitingDisplay) manager.finishReview(snapshot)
            }
        }
    }

    // createSyntheticDiff removed - logic moved to SessionManager


    // ==================== Lifecycle & Connection ====================

    private fun initializeApiClient(host: String, port: Int, pwd: String? = password) {
        val apiHost = if (host == "0.0.0.0") "127.0.0.1" else host
        password = pwd
        // opencode v2 always authenticates as the fixed Basic-auth user. Normalise here so a
        // password can never coexist with a null/blank username: the local path only resolves a
        // password (service discovery), and a null username used to make the SSE handshake
        // anonymous. Anonymous endpoints (no password) keep whatever username was set.
        if (pwd != null && username.isNullOrBlank()) username = ServerAuth.DEFAULT_USERNAME
        val endpoint = apiHost to port
        if (reviewEndpoint != null && reviewEndpoint != endpoint) sessionManager.clear()
        reviewEndpoint = endpoint
        apiClient = OpenCodeApiClient(apiHost, port, username, pwd)
    }

    private fun startConnectionManager() {
        if (connectionManagerTask?.isDone == false || port == null || apiClient == null) return
        // A new connect attempt re-arms the one-shot auth warning so a stale transient failure
        // cannot suppress a later genuine 401.
        authFailureNotified = false
        connectionManagerTask = AppExecutorUtil.getAppScheduledExecutorService().scheduleWithFixedDelay({ if (!project.isDisposed) tryConnect() }, 0, RETRY_INTERVAL_MS, TimeUnit.MILLISECONDS)
    }

    private fun tryConnect() {
        if (isConnected.get() || !isConnecting.compareAndSet(false, true)) return
        try {
            val client = apiClient
            val basePath = currentBasePath()
            if (client != null && basePath != null) {
                if (client.checkHealth(basePath)) {
                    // Version gate is non-blocking; the credential probe is not: a wrong/missing
                    // password must surface instead of silently pretending to be connected.
                    warnIfUnsupportedVersion(client)
                    when (client.probeAuth(basePath)) {
                        OpenCodeApiClient.AuthProbeResult.ACCEPTED -> {
                            reconnectPolicy.onConnected()
                            wasEverConnected = true
                            connectToSse()
                        }
                        OpenCodeApiClient.AuthProbeResult.REJECTED -> {
                            // Only 401/403 count as a rejected password; anything else (5xx, 404,
                            // network flake) takes the generic failure path.
                            logger.warn("[OpenCode] Credentials rejected for $hostname:$port; not connecting")
                            notifyAuthFailure()
                            handleConnectionFailure()
                        }
                        OpenCodeApiClient.AuthProbeResult.INDETERMINATE -> {
                            logger.warn("[OpenCode] Authenticated probe failed for $hostname:$port; not connecting")
                            handleConnectionFailure()
                        }
                    }
                } else {
                    handleConnectionFailure()
                }
            }
        } catch (_: Exception) {
            handleConnectionFailure()
        } finally {
            isConnecting.set(false)
        }
    }

    /**
     * Non-blocking version gate: read `GET /api/info`'s `version` and warn once when its major
     * component is not [SUPPORTED_MAJOR_VERSION]. The connection is never blocked — the plugin
     * still connects, since the v2 API surface may still be compatible.
     */
    private fun warnIfUnsupportedVersion(client: OpenCodeApiClient) {
        if (versionWarningShown) return
        val version = try { client.getServerVersion() } catch (_: Exception) { null } ?: return
        val major = OpenCodeApiClient.parseMajorVersion(version) ?: return
        if (major == SUPPORTED_MAJOR_VERSION) return
        versionWarningShown = true
        logger.warn("[OpenCode] opencode v$version detected; plugin targets v$SUPPORTED_MAJOR_VERSION")
        sendNotification(
            "OpenCode Version Mismatch",
            "opencode v$version detected; plugin targets v$SUPPORTED_MAJOR_VERSION.",
            NotificationType.WARNING
        )
    }

    /**
     * Failure sink for the connection manager. A local endpoint self-heals by rediscovering the
     * service (which restarts it when needed); the user is only prompted once rediscovery can no
     * longer make progress, and remote endpoints are never rediscovered.
     */
    private fun handleConnectionFailure() {
        if (lastMode == ConnectionMode.NONE || !wasEverConnected) return
        val local = lastMode != ConnectionMode.REMOTE
        when (reconnectPolicy.onFailure(local, System.currentTimeMillis())) {
            ReconnectPolicy.Action.RETRY -> Unit
            ReconnectPolicy.Action.REDISCOVER -> rediscoverLocalServiceAsync()
            ReconnectPolicy.Action.ASK_USER -> showRemoteReconnectDialog()
        }
    }

    /**
     * Asks the service CLI for the current endpoint on a worker thread and reconnects when it
     * changed (a restarted daemon usually listens on a new port).
     */
    private fun rediscoverLocalServiceAsync() {
        if (!rediscoveryInFlight.compareAndSet(false, true)) return
        AppExecutorUtil.getAppExecutorService().submit {
            try {
                val endpoint = discoverLocalService()?.endpoint
                if (endpoint == null) {
                    logger.info("[OpenCode] Service rediscovery found no endpoint")
                    return@submit
                }
                if (endpoint.host == hostname && endpoint.port == port) {
                    // Same endpoint: the daemon is probably busy or restarting; keep retrying.
                    return@submit
                }
                logger.info("[OpenCode] Service endpoint changed to ${endpoint.host}:${endpoint.port}, reconnecting")
                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed || isConnected.get()) return@invokeLater
                    reconnectPolicy.reset()
                    restartServer(lastMode)
                }
            } catch (e: Exception) {
                logger.warn("[OpenCode] Service rediscovery failed", e)
            } finally {
                rediscoveryInFlight.set(false)
            }
        }
    }

    private fun showRemoteReconnectDialog() {
        ApplicationManager.getApplication().invokeLater {
            if (isConnected.get()) return@invokeLater
            if (lastMode == ConnectionMode.NONE) { disconnectAndReset(); showConnectionDialog(); return@invokeLater }
            when (Messages.showYesNoCancelDialog(project, "Connection lost. Reconnect?", "OpenCode", "Reconnect", "New", "Cancel", Messages.getWarningIcon())) {
                Messages.YES -> restartServer(lastMode)
                Messages.NO -> { disconnectAndReset(); showConnectionDialog() }
                else -> Unit
            }
        }
    }

    private fun connectToSse() {
        val basePath = currentBasePath() ?: return
        val generation = sseGeneration.incrementAndGet()
        sseListener?.disconnect()
        sseListener = null
        updateConnectionState(false)
        // Attribution must be ready before the first frame arrives: turn events carry no location.
        if (!seedOwnedSessions(basePath, generation) || generation != sseGeneration.get()) return
        apiClient?.let {
            val listener = it.createEventListener(
                basePath,
                { if (generation == sseGeneration.get()) handleEvent(it) },
                { if (generation == sseGeneration.get()) onSseError(it) },
                { if (generation == sseGeneration.get()) updateConnectionState(true) },
                {
                    if (generation == sseGeneration.get()) {
                        updateConnectionState(false)
                        // The connection manager must re-seed ownership before opening a new stream.
                        sseListener?.disconnect()
                    }
                }
            )
            if (generation != sseGeneration.get()) {
                listener.disconnect()
                return
            }
            sseListener = listener
            listener.connect()
        }
    }

    /**
     * SSE error sink. Connection state always drops, and a rejected handshake (401/403) is surfaced
     * to the user instead of being swallowed into the disconnected state.
     */
    private fun onSseError(error: Throwable) {
        updateConnectionState(false)
        if (error is SseAuthException) notifyAuthFailure()
    }

    /** Shows the one-shot authentication-failure warning (connect probe or SSE handshake). */
    private fun notifyAuthFailure() {
        if (authFailureNotified) return
        authFailureNotified = true
        logger.warn("[OpenCode] Authentication failed; check the server password")
        sendNotification(
            "OpenCode Authentication Failed",
            "OpenCode rejected the credentials. Check the server password.",
            NotificationType.WARNING
        )
    }

    private fun updateConnectionState(connected: Boolean) {
        if (isConnected.getAndSet(connected) && !connected) {
            turnTracker.clearAll()
            sessionManager.abandonActiveTurns()
        }
    }
    private fun sendNotification(
        title: String,
        content: String,
        type: NotificationType = NotificationType.INFORMATION,
        replacePrevious: Boolean = false
    ) {
        val time = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
        val message = "[$time] $content"
        invokeLater {
            if (project.isDisposed) return@invokeLater
            if (replacePrevious) lastIdleNotification?.expire()
            val notification = NotificationGroupManager.getInstance()
                .getNotificationGroup("OpenCodeV2")
                .createNotification(title, message, type)
                .setImportant(true)
            if (replacePrevious) lastIdleNotification = notification
            notification.notify(project)
            try {
                SystemNotifications.getInstance().notify("OpenCode", title, message)
            } catch (e: Throwable) {
                logger.debug("[OpenCode] System notification failed: ${e.message}")
            }
        }
    }

    override fun dispose() {
        disconnectAndReset()
        // Drop the web tab's close callback too: it captures this service (and therefore the
        // project) and would otherwise stay in the provider's static map for the whole session.
        webVirtualFile?.let { OpenCodeWebFileEditorProvider.unregisterCallback(it) }
        OpenCodeTerminalFileEditorProvider.clearAll(project)
    }

    private fun disconnectAndReset() {
        sseGeneration.incrementAndGet()
        connectionManagerTask?.cancel(true); sseListener?.disconnect(); isConnected.set(false); isConnecting.set(false)
        reconnectPolicy.reset()
        OpenCodeServiceDiscovery.clearCache()
        versionWarningShown = false
        authFailureNotified = false
        turnTracker.clearAll()
        sessionManager.abandonActiveTurns()
        // The next connection may point at another service: drop the old ids and re-seed them from
        // the new endpoint's directory-scoped session list.
        ownedSessions.clear()
        sessionOwnershipKnown = false
        terminateProcess()
        terminalVirtualFile?.let { OpenCodeTerminalFileEditorProvider.disposeWidget(it, project, notifyService = false) }
        terminalVirtualFile = null; terminalEditor = null; webVirtualFile = null; apiClient = null
        // Reset every piece of connection state, not just the endpoint: leaving a stale password
        // (and mode) behind made the state inconsistent and kept credentials in memory.
        port = null; hostname = "127.0.0.1"; username = null; password = null; activeBasePath = null
        // Retain the review root until applyBasePath chooses the next one. Reconnecting to the
        // same custom directory must not invalidate already completed review snapshots.
    }

    /**
     * Kills the TUI child process of the terminal widget.
     *
     * `waitFor` blocks for up to two seconds, so it only runs off the EDT; on the EDT the forced
     * kill is handed to a background thread instead of freezing the UI.
     */
    private fun terminateProcess() {
        try {
            val process = terminalEditor?.terminalWidget?.processTtyConnector?.process
            if (process?.isAlive != true) return
            process.destroy()
            if (ApplicationManager.getApplication().isDispatchThread) {
                AppExecutorUtil.getAppExecutorService().execute {
                    if (process.isAlive) process.destroyForcibly()
                }
            } else if (!process.waitFor(2, TimeUnit.SECONDS)) {
                process.destroyForcibly()
            }
        } catch (e: Exception) {
            logger.debug("[OpenCode] Could not terminate the terminal process: ${e.message}")
        }
    }

    private fun showConnectionDialog() {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            OpenCodeConnectDialog.show(project)?.let { processConnectionChoice(it) }
        }
    }

    /**
     * Routes the dialog result to the matching session start.
     *
     * A local session never uses the dialog's address or password: [startLocalSession] resolves
     * the service-managed endpoint (and its password) through discovery, which is also why there is
     * no port probe or "port in use" prompt any more. A remote session connects to the typed
     * endpoint and, unless the web UI was requested, stays headless.
     */
    private fun processConnectionChoice(choice: OpenCodeConnectDialog.ConnectionInfo) {
        if (choice.local) {
            lastMode = if (choice.useWebInterface) ConnectionMode.WEB else ConnectionMode.TERMINAL
            startLocalSession(web = choice.useWebInterface, customBasePath = choice.customBasePath)
            return
        }

        val host = choice.hostname.trim().ifBlank { "127.0.0.1" }
        lastMode = ConnectionMode.REMOTE
        connectToExistingServer(
            host, choice.port, ServerAuth(password = choice.password),
            choice.useWebInterface, choice.useWebInterface, choice.customBasePath
        )
    }

    private fun connectToExistingServer(h: String, p: Int, a: ServerAuth, ui: Boolean, web: Boolean, customBasePath: String? = null) {
        hostname = h; port = p; username = a.username; password = a.password
        applyBasePath(customBasePath)
        if (ui) {
            val webOpened = web && createWebUI(h, p)
            if (opensTerminalTui(web, webOpened)) createTerminalUIInternal(p, false, null, customBasePath)
        } else { ApplicationManager.getApplication().invokeLater { Messages.showInfoMessage(project, "Connected to $h:$p", "OpenCode") } }
        initializeApiClient(h, p); startConnectionManager()
    }

    /**
     * Applies the session working directory to the service and to the session manager.
     *
     * Both have to agree: the session manager resolves the server's relative paths against it, so a
     * web-only session (which no longer creates the terminal TUI) still scopes its diffs correctly.
     */
    private fun applyBasePath(customBasePath: String?) {
        activeBasePath = customBasePath
        sessionManager.activeBasePath = customBasePath
    }

    private fun currentBasePath(): String? = activeBasePath ?: project.basePath

    /**
     * Opens the web tab and remembers it.
     *
     * @return false when JCEF is unavailable or the tab could not be opened, so the caller can fall
     * back to the terminal UI instead of claiming "connected" with no UI at all.
     */
    private fun createWebUI(h: String, p: Int): Boolean {
        webVirtualFile = WebModeSupport.openWebTab(project, h, p, password) { if (webVirtualFile == null) terminateProcess() }
        return webVirtualFile != null
    }

    /**
     * Starts a local session (terminal TUI, or the web UI when [web] is true) against the
     * discovered v2 background service.
     *
     * The endpoint is service-managed, so nothing typed in the connect dialog is used:
     * [OpenCodeServiceDiscovery.discover] resolves the host/port (starting the service when needed)
     * and its password, and the UI is built against that endpoint. Both UI variants therefore share
     * one code path; the web mode used to take the dialog's port, which pointed the web tab at a
     * port the daemon might not be listening on.
     */
    private fun startLocalSession(web: Boolean, customBasePath: String?) {
        AppExecutorUtil.getAppExecutorService().submit {
            val service = discoverLocalService()
            if (service == null) {
                showCliNotFoundError()
                return@submit
            }
            val endpoint = service.endpoint
            if (endpoint == null) {
                showServiceUnavailableError()
                return@submit
            }
            if (project.isDisposed) return@submit
            // Publish connection state before either the UI or the connection manager can use it.
            hostname = endpoint.host; port = endpoint.port; password = endpoint.password
            username = ServerAuth.DEFAULT_USERNAME
            applyBasePath(customBasePath)
            ApplicationManager.getApplication().invokeLater {
                if (project.isDisposed) return@invokeLater
                // Web mode opens the web tab alone: creating the terminal TUI as well used to leave
                // a second, unused terminal tab behind. The terminal only takes over when the tab
                // cannot be opened.
                val webOpened = web && createWebUI(endpoint.host, endpoint.port)
                lastMode = if (webOpened) ConnectionMode.WEB else ConnectionMode.TERMINAL
                if (opensTerminalTui(web, webOpened)) createTerminalUIInternal(endpoint.port, true, service.binary, customBasePath)
            }
            // Bounded readiness poll against `/api/info`; the ConnectionManager retries anyway.
            if (!awaitServiceReady(endpoint.host, endpoint.port, endpoint.password)) {
                logger.warn("[OpenCode] Readiness poll timed out for ${endpoint.host}:${endpoint.port}, starting ConnectionManager anyway")
            }

            initializeApiClient(endpoint.host, endpoint.port, endpoint.password)
            startConnectionManager()
        }
    }

    /**
     * The local OpenCode v2 service: the CLI binary that drives it plus its discovered endpoint.
     * [endpoint] is null when the service cannot be started or its URL cannot be read.
     */
    private data class LocalService(val binary: String, val endpoint: ServiceEndpoint?)

    /**
     * Resolves the local OpenCode v2 service (CLI binary + endpoint) through
     * [OpenCodeServiceDiscovery], starting the service when needed.
     *
     * This is the single source of truth for local credentials: for local hosts the endpoint and
     * its password come from the opencode `service.json` via discovery, never from the connect
     * dialog. Returns null when no CLI binary is available.
     */
    private fun discoverLocalService(): LocalService? {
        val bin = detectOpenCodeBinary() ?: return null
        return LocalService(bin, OpenCodeServiceDiscovery.discover(bin))
    }

    /**
     * Polls the v2 `/api/info` route a bounded number of times so the service has a moment to
     * accept connections right after discovery. Runs off the EDT (callers are on a worker thread).
     *
     * @return true as soon as the endpoint answers, false once the attempts are exhausted.
     */
    private fun awaitServiceReady(host: String, port: Int, pwd: String?, attempts: Int = READINESS_ATTEMPTS, delayMs: Long = READINESS_DELAY_MS): Boolean {
        repeat(attempts) { attempt ->
            if (PortFinder.isOpenCodeRunningOnPort(port, host, username, pwd)) return true
            if (attempt < attempts - 1) {
                try {
                    Thread.sleep(delayMs)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
        }
        return false
    }

    private fun createTerminalUIInternal(p: Int, cont: Boolean = true, command: String? = null, customBasePath: String? = null) {
        val t = "$OPEN_CODE_TAB_PREFIX($p)"
        applyBasePath(customBasePath)
        val wd = currentBasePath()
        // createLocalShellWidget() is deprecated; it only wraps createShellWidget(.., true, true) in
        // a ShellTerminalWidget cast, so call the supported API directly and convert explicitly.
        val w = ShellTerminalWidget.toShellJediTermWidgetOrThrow(
            TerminalToolWindowManager.getInstance(project).createShellWidget(wd, t, true, true)
        )
        // Relative `@path` links belong to the terminal's working directory, not always project.basePath.
        OpenCodeTerminalLinkFilter.install(project, w, wd)
        val f = OpenCodeTerminalVirtualFile(t)
        terminalVirtualFile = f; OpenCodeTerminalFileEditorProvider.registerWidget(f, w, project)
        ApplicationManager.getApplication().invokeLater {
            terminalEditor = FileEditorManager.getInstance(project).openFile(f, true).firstOrNull { it is OpenCodeTerminalFileEditor } as? OpenCodeTerminalFileEditor
            terminalEditor?.let {
                // v2: no --hostname/--port; the TUI attaches to the background service itself.
                // The command is typed into the user's shell, so the path form depends on that shell.
                // Both the CLI lookup and getShellPath() must stay off the EDT (issue #3).
                resolveTerminalLaunchAsync(command) { binary, shellPath ->
                    w.executeCommand(OpenCodeCommand.tui(binary, cont, OpenCodeCommand.detectShell(shellPath)))
                    pinTerminalTab(f)
                }
            }
        }
    }

    /**
     * Resolves what the terminal command needs — the CLI path and the shell family — on a worker
     * thread, then hands both back on the EDT.
     *
     * `TerminalProjectOptionsProvider.getShellPath()` runs `runBlockingMaybeCancellable`, which
     * throws when invoked on the EDT (issue #3), and the PATH lookup spawns `where`/`which`.
     *
     * @param command pre-resolved CLI path; when null the common install locations are scanned
     */
    private fun resolveTerminalLaunchAsync(command: String?, onResolved: (binary: String, shellPath: String?) -> Unit) {
        AppExecutorUtil.getAppExecutorService().submit {
            val binary = command ?: getOpenCodeBinary()
            val shell = readShellPathSafely(ApplicationManager.getApplication().isDispatchThread) {
                TerminalProjectOptionsProvider.getInstance(project).shellPath
            }
            ApplicationManager.getApplication().invokeLater {
                if (!project.isDisposed) onResolved(binary, shell)
            }
        }
    }

    @Volatile private var _cachedBinary: String? = null

    /** Common install locations of the CLI, in priority order. */
    private fun commonInstallCandidates(): List<java.io.File> {
        val home = System.getProperty("user.home")
        return if (PathUtil.isWindows()) {
            listOf(
                java.io.File(home, ".opencode/bin/opencode.exe"),
                java.io.File("C:\\Program Files\\opencode\\opencode.exe"),
                java.io.File("C:\\Program Files (x86)\\opencode\\opencode.exe"),
                java.io.File(System.getenv("LOCALAPPDATA") ?: "", "opencode\\opencode.exe"),
            )
        } else {
            listOf(
                java.io.File(home, ".opencode/bin/opencode"),           // npm global install
                java.io.File("/opt/homebrew/bin/opencode"),             // macOS ARM Homebrew
                java.io.File("/usr/local/bin/opencode"),                // macOS Intel Homebrew / Linux standard
                java.io.File("/home/linuxbrew/.linuxbrew/bin/opencode"),// Linux Homebrew
                java.io.File(home, ".linuxbrew/bin/opencode"),          // Linux Homebrew (user install)
                java.io.File("/usr/bin/opencode"),                      // System package manager
                java.io.File("/snap/bin/opencode"),                     // Snap install
            )
        }
    }

    /** Absolute path of the first installed CLI, or null when none of the known locations exists. */
    private fun findInstalledBinary(): String? =
        commonInstallCandidates().firstOrNull { it.exists() && it.canExecute() }?.absolutePath

    /**
     * CLI path for the terminal command. Only checks the known install locations (no process
     * execution), so it stays cheap and safe on the EDT; falls back to the bare name.
     */
    private fun getOpenCodeBinary(): String = _cachedBinary ?: findInstalledBinary() ?: "opencode"

    /**
     * Full CLI detection: known install locations first, then a PATH lookup.
     *
     * The PATH lookup spawns `where`/`which`, so this must run on a worker thread.
     */
    private fun detectOpenCodeBinary(): String? {
        _cachedBinary?.let { return it }
        findInstalledBinary()?.let { path ->
            logger.info("[OpenCode] Detected CLI at: $path")
            _cachedBinary = path
            return path
        }
        // Fallback: look the CLI up in PATH (may fail in sandboxed environments like Snap)
        resolveCliFromPath()?.let { path ->
            logger.info("[OpenCode] CLI detected in PATH: $path")
            _cachedBinary = path
            return path
        }
        return null
    }

    /**
     * Resolves the CLI from PATH.
     *
     * On Windows the result must be a file CreateProcess can start, so `where opencode` is parsed
     * down to its first `.exe`/`.com`/`.cmd`/`.bat` match: the bare name fails because Java only
     * appends `.exe` to it, while the first PATH match is usually the extensionless POSIX launcher
     * shipped by npm and Scoop (issue #2). POSIX shells resolve a bare name via `execvp`, so there
     * the name itself is a valid command.
     */
    private fun resolveCliFromPath(): String? {
        if (PathUtil.isWindows()) {
            val whereOutput = runQuietly(listOf("cmd", "/c", "where", "opencode")) ?: return null
            return OpenCodeCliResolver.selectWindowsExecutable(whereOutput)
        }
        val available = runQuietly(listOf("which", "opencode")) != null ||
            runQuietly(listOf("sh", "-lc", "command -v opencode")) != null
        return if (available) "opencode" else null
    }

    /** Runs [command] and returns its stdout, or null when it cannot be started or reports failure. */
    private fun runQuietly(command: List<String>): String? = try {
        val output = CapturingProcessHandler(GeneralCommandLine(command)).runProcess(5000)
        if (output.exitCode == 0) output.stdout else null
    } catch (_: Exception) {
        null
    }
    
    /** Show CLI not found error (must call on any thread, will dispatch to EDT) */
    private fun showCliNotFoundError() {
        ApplicationManager.getApplication().invokeLater {
            Messages.showErrorDialog(project, "OpenCode CLI not found.", "Error")
        }
    }

    /** Show the v2 "service unavailable" error (dispatches to the EDT). */
    private fun showServiceUnavailableError() {
        ApplicationManager.getApplication().invokeLater {
            Messages.showErrorDialog(
                project,
                "OpenCode service unavailable. Could not determine the background service endpoint.",
                "Error"
            )
        }
    }

    private fun pinTerminalTab(f: VirtualFile) { try { FileEditorManagerEx.getInstanceEx(project).currentWindow?.setFilePinned(f, true) } catch (_: Exception) {} }
    private fun restartServer(m: ConnectionMode) {
        val h = hostname; val p = port ?: return; val pwd = password; val basePath = activeBasePath
        disconnectAndReset(); hostname = h; port = p; password = pwd; lastMode = m; applyBasePath(basePath)
        when (m) {
            ConnectionMode.REMOTE -> connectToExistingServer(h, p, ServerAuth(password = pwd), false, false, basePath)
            // Local modes re-discover the endpoint instead of reusing the one captured above.
            ConnectionMode.WEB -> startLocalSession(web = true, customBasePath = basePath)
            else -> startLocalSession(web = false, customBasePath = basePath)
        }
    }
    private fun focusTerminalUI() { terminalVirtualFile?.let { FileEditorManager.getInstance(project).openFile(it, true) } ?: webVirtualFile?.let { FileEditorManager.getInstance(project).openFile(it, true) } }
    private fun restoreUiForMode() { 
        when (lastMode) { 
            ConnectionMode.TERMINAL -> ensureTerminalUi()
            ConnectionMode.WEB -> ensureWebUi()
            ConnectionMode.REMOTE -> restoreRemoteConnection()
            else -> showConnectionDialog() 
        } 
    }
    private fun ensureTerminalUi() { 
        val f = terminalVirtualFile
        if (f != null && OpenCodeTerminalFileEditorProvider.hasWidget(project, f)) {
            focusTerminalUI()
        } else {
            // Terminal UI doesn't exist, need to create new terminal and start opencode
            try {
                // Keep the session working directory: without it the recreated terminal falls back
                // to the project root and the session manager starts resolving paths against it.
                createTerminalUIInternal(port ?: return, false, null, activeBasePath)
            } catch (e: Exception) {
                logger.warn("[OpenCode] Failed to create terminal UI", e)
                ApplicationManager.getApplication().invokeLater {
                    Messages.showErrorDialog(project, "Failed to create terminal: ${e.message}", "OpenCode")
                }
            }
        }
    }
    private fun ensureWebUi() {
        if (webVirtualFile != null) {
            focusTerminalUI()
            return
        }
        val p = port ?: return
        if (!createWebUI(hostname, p)) {
            logger.warn("[OpenCode] Web UI unavailable; falling back to the terminal UI")
            lastMode = ConnectionMode.TERMINAL
            createTerminalUIInternal(p, false, null, activeBasePath)
        }
    }
    private fun restoreRemoteConnection() {
        // For remote connections, verify connection is alive and show status
        val p = port ?: return
        val h = hostname
        AppExecutorUtil.getAppExecutorService().submit {
            val running = PortFinder.isOpenCodeRunningOnPort(p, h, username, password)
            ApplicationManager.getApplication().invokeLater {
                if (project.isDisposed) return@invokeLater
                if (running) {
                    if (!isConnected.get()) {
                        // Reconnect SSE if not connected
                        initializeApiClient(h, p)
                        startConnectionManager()
                    }
                    Messages.showInfoMessage(project, "Connected to $h:$p", "OpenCode")
                } else {
                    Messages.showWarningDialog(project, "Remote server $h:$p is not reachable.", "OpenCode")
                }
            }
        }
    }
    /**
     * Retries [pasteToTerminal] until the terminal accepts the text.
     *
     * The write itself runs on the scheduled executor, never on the EDT: `TtyConnector.write` pushes
     * bytes into the child process stdin and blocks when the TUI is not reading.
     */
    private fun schedulePasteAttempt(t: String, attemptsLeft: Int, delayMs: Long) {
        if (attemptsLeft <= 0 || project.isDisposed) {
            if (attemptsLeft <= 0 && !project.isDisposed) {
                logger.warn("[Paste] All retries exhausted for: $t")
            }
            return
        }
        AppExecutorUtil.getAppScheduledExecutorService().schedule({
            if (project.isDisposed) return@schedule
            if (!pasteToTerminal(t)) {
                schedulePasteAttempt(t, attemptsLeft - 1, delayMs)
            }
        }, delayMs, TimeUnit.MILLISECONDS)
    }
}
