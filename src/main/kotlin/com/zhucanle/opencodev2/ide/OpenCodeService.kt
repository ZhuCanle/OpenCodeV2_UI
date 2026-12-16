package com.zhucanle.opencodev2.ide

import com.zhucanle.opencodev2.ide.api.OpenCodeApiClient
import com.zhucanle.opencodev2.ide.connection.ConnectionAdapters
import com.zhucanle.opencodev2.ide.connection.ConnectionContext
import com.zhucanle.opencodev2.ide.connection.ConnectionManager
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
import com.zhucanle.opencodev2.ide.util.ReconnectPolicy
import com.zhucanle.opencodev2.ide.util.ServiceEndpoint
import com.zhucanle.opencodev2.ide.util.WorkspacePaths
import com.zhucanle.opencodev2.ide.web.OpenCodeWebVirtualFile
import com.zhucanle.opencodev2.ide.web.OpenCodeWebFileEditorProvider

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
import java.util.concurrent.TimeUnit

@Service(Service.Level.PROJECT)
class OpenCodeService internal constructor(
    private val project: Project,
    private val adapters: ConnectionAdapters,
    private val sessions: SessionManager? = null,
    private val viewer: DiffViewerService? = null,
    initialClient: OpenCodeApiClient? = null,
    ownedSessionIds: Collection<String>? = null
) : Disposable {
    constructor(project: Project) : this(project, ConnectionAdapters())

    private val logger = Logger.getInstance(OpenCodeService::class.java)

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
        private const val BARRIER_TIMEOUT_MS = 2000L
        /** Major opencode version this plugin targets (v2). */
        private const val SUPPORTED_MAJOR_VERSION = 2


        /** Title/content of the notification shown when a turn ends. */
        internal data class TurnOutcomeNotification(val title: String, val content: String, val warning: Boolean)

        /**
         * Reads the terminal shell path, but only off the EDT.
         *
         * `TerminalProjectOptionsProvider.getShellPath()` blocks (`runBlockingMaybeCancellable`)
         * since IntelliJ 2026.2 and throws "This method is forbidden on EDT" when called there, so
         * the provider must never be touched on the dispatch thread (issue #3). Windows needs a
         * known shell to safely quote the command.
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

    private val connections = ConnectionManager(adapters) { project.isDisposed }
    internal val connected get() = connections.connected
    @Volatile private var apiClient = initialClient
    private var reviewEndpoint: Triple<String, Int, String?>? = null
    private var versionWarningShown = false
    val sessionManager: SessionManager get() = sessions ?: project.service()
    private val diffViewerService: DiffViewerService get() = viewer ?: project.service()

    @Volatile private var terminalVirtualFile: OpenCodeTerminalVirtualFile? = null
    @Volatile private var terminalEditor: OpenCodeTerminalFileEditor? = null
    private var webVirtualFile: OpenCodeWebVirtualFile? = null

    @Volatile private var lastIdleNotification: Notification? = null

    // ==================== Public API ====================

    fun focusOrCreateTerminal(interactive: Boolean = false) {
        val context = connections.current
        val client = apiClient ?: return showConnectionDialog()
        connections.worker(context) {
            val running = client.checkHealth(workspace(context)?.serviceRoot.orEmpty())
            connections.ui(context) {
                when (launchAction(
                    interactive = interactive,
                    connected = connected && running,
                    uiOpen = hasTerminalUI(),
                    hasEndpoint = true,
                    hasMode = context.endpoint != null,
                    running = running
                )) {
                    LaunchAction.FOCUS_UI -> focusTerminalUI()
                    LaunchAction.NO_OP -> Unit
                    LaunchAction.ASK_RESTORE -> showRestoreOrRestartDialog(running = true)
                    LaunchAction.ASK_RESTART -> showRestoreOrRestartDialog(running = false)
                    LaunchAction.RESTORE_UI -> restoreUi(context)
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
        val context = connections.current
        connections.ui(context) {
            val res = Messages.showYesNoCancelDialog(
                project,
                if (running) "Session active. Restore UI?" else "Server dead. Restart?",
                "OpenCode",
                if (running) "Restore" else "Restart",
                "New",
                "Cancel",
                if (running) Messages.getQuestionIcon() else Messages.getWarningIcon()
            )
            if (!connections.valid(context)) return@ui
            when (res) {
                Messages.YES -> if (running) restoreUi(context) else restart(context)
                Messages.NO -> newConnection()
            }
        }
    }

    internal fun canPaste() = terminalVirtualFile != null || adapters.writer != null

    fun focusOrCreateTerminalAndPaste(text: String) {
        val context = connections.current
        if (text.isBlank() || !connections.valid(context)) return
        if (!canPaste()) {
            connections.ui(context) { Messages.showInfoMessage(project, "No OpenCode terminal is open.", "OpenCode") }
            return
        }
        schedulePaste(context, terminalVirtualFile, text, 20)
        connections.ui(context) { focusTerminalUI() }
    }

    private fun schedulePaste(context: ConnectionContext, file: VirtualFile?, text: String, remaining: Int) {
        connections.worker(context, 100) {
            if (terminalVirtualFile !== file) return@worker
            if (!writeReference(context, file, text)) {
                if (remaining > 1) schedulePaste(context, file, text, remaining - 1)
                else connections.ui(context) {
                    Messages.showInfoMessage(project, "The OpenCode terminal could not receive the reference.", "OpenCode")
                }
            }
        }
    }

    fun pasteToTerminal(text: String) = writeReference(connections.current, terminalVirtualFile, text)

    private fun writeReference(context: ConnectionContext, file: VirtualFile?, text: String): Boolean {
        val writer = adapters.writer?.invoke() ?: terminalEditor?.let { TerminalTextWriter(it::sendText) }
        return text.isNotBlank() && connections.valid(context) && terminalVirtualFile === file && writer?.write(text) == true
    }

    fun onTerminalDisposed(file: OpenCodeTerminalVirtualFile) {
        if (file === terminalVirtualFile) disconnectAndReset()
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
    private val ownedSessions: MutableSet<String> = ConcurrentHashMap.newKeySet<String>()
        .apply { ownedSessionIds?.let { addAll(it) } }
    @Volatile private var sessionOwnershipKnown = ownedSessionIds != null

    /**
     * Routes one SSE event. [session.execution.*] is attributed to this project first: a window used
     * to start a turn for another project's session and then display that session's diff in its own
     * frame, because the turn events carry no directory to filter on.
     */
    internal fun handleEvent(event: OpenCodeEvent, context: ConnectionContext = connections.current) {
        val current = { connections.valid(context) }
        fun publish(action: () -> Unit) = synchronized(connections) {
            if (current()) action()
        }
        if (!current()) return
        when (event) {
            // `session.created` is location-scoped, so receiving it proves the session is ours.
            is SessionCreatedEvent -> publish { ownedSessions.add(event.sessionID) }
            is SessionInboxEvent -> publish {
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
                if (sessionManager.onTurnStart(sessionId, current)) {
                    publish { turnTracker.onExecutionStarted(sessionId) }
                }
            }
            // v2 turn end (`session.execution.succeeded|failed|interrupted`): any outcome ends the turn.
            is SessionExecutionEndedEvent -> {
                if (!ownsSession(event.sessionID)) return
                val snapshot = sessionManager.onTurnEnd(event.sessionID, current) ?: return
                publish {
                    notifyTurnOutcome(event.outcome, event.errorMessage)
                    turnTracker.onExecutionEnded(event.sessionID, snapshot)
                }
            }
            // v2 step end (`session.step.ended`): carries the changed files and the assistant message id.
            is SessionStepEndedEvent -> {
                val sessionId = event.sessionID
                // Location-scoped as well, so it also proves ownership (e.g. after a reconnect).
                publish { ownedSessions.add(sessionId) }
                val mapping = workspace(context)?.takeIf { context.remoteRoot != null }
                val edits = if (mapping == null) event.files else event.files.mapNotNull(mapping::serviceFile)
                edits.forEach { sessionManager.onFileEdited(sessionId, it, current) }
                // The step can arrive after onTurnEnd froze the snapshot. Carry its scoped file
                // claims through the barrier before onMessageId can start the diff pipeline.
                val files = edits.filter { sessionManager.isOwnedChange(it) }
                    .map { sessionManager.referencePath(it) }.toSet()
                publish { turnTracker.onMessageId(sessionId, event.assistantMessageID, files) }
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
        logger.info("[OpenCode] Ignoring session: it belongs to another project")
        return false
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
                logger.info("[OpenCode] Forcing VFS refresh for ${ioFiles.size} paths")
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
        val context = connections.current
        val manager = sessionManager
        val client = apiClient ?: return manager.finishReview(snapshot)
        val paths = workspace(context) ?: return manager.finishReview(snapshot)
        manager.reserveStepFiles(snapshot)

        connections.worker(context) submit@{
            var awaitingDisplay = false
            try {
                if (!manager.isCurrentTurn(snapshot)) return@submit
                val wire = client.getSessionDiff(sessionId, paths.serviceRoot, snapshot.userMessageId)
                val diffs = if (context.remoteRoot == null) wire else wire.mapNotNull { diff ->
                    paths.serviceFile(diff.file)?.let { diff.copy(file = it) }
                }
                if (!manager.isCurrentTurn(snapshot)) return@submit
                val candidates = manager.currentCandidates(snapshot)
                if (candidates.isEmpty()) return@submit
                forceVfsRefresh(candidates, paths.localRoot)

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
                adapters.ui(Runnable {
                    try {
                        if (!connections.valid(context) || !manager.isCurrentTurn(snapshot)) return@Runnable
                        val current = entries.filter {
                            manager.isCurrentCandidate(snapshot, it.file) && manager.isPending(it)
                        }
                        if (current.isNotEmpty()) diffViewerService.showMultiFileDiff(current)
                    } finally {
                        manager.finishReview(snapshot)
                    }
                })
                awaitingDisplay = true
            } catch (e: Exception) {
                logger.error("[OpenCode] Turn #${snapshot.turnNumber} Diff fetch error", e)
            } finally {
                if (!awaitingDisplay) manager.finishReview(snapshot)
            }
        }
    }
    private fun workspace(context: ConnectionContext) =
        (context.directory ?: project.basePath)?.let { WorkspacePaths(it, context.remoteRoot) }

    internal fun connectToSse(
        context: ConnectionContext = connections.current,
        client: OpenCodeApiClient? = apiClient,
        directory: String? = workspace(context)?.serviceRoot
    ) {
        if (client == null || directory == null) return
        connections.connect(context, client, directory, object : ConnectionManager.Events {
            override fun seeded(ids: List<String>, version: String?) {
                ownedSessions.clear()
                ownedSessions.addAll(ids)
                sessionOwnershipKnown = true
                val major = OpenCodeApiClient.parseMajorVersion(version) ?: return
                if (major != SUPPORTED_MAJOR_VERSION && !versionWarningShown) {
                    versionWarningShown = true
                    sendNotification(
                        "OpenCode Version Mismatch",
                        "Detected major version $major. This plugin targets v$SUPPORTED_MAJOR_VERSION.",
                        NotificationType.WARNING
                    )
                }
            }

            override fun event(event: OpenCodeEvent) = handleEvent(event, context)

            override fun opened() {
                if (!context.local && !context.web) showRemoteStatus(context)
            }

            override fun lost() = abandonTurns()

            override fun rejected() {
                sendNotification(
                    "OpenCode Authentication Failed",
                    "OpenCode rejected the credentials. Check the server password.",
                    NotificationType.WARNING
                )
            }

            override fun initialFailure(status: Int?) {
                val detail = status?.let { " (HTTP $it)" }.orEmpty()
                sendNotification(
                    "OpenCode Connection Failed",
                    "Could not connect to the remote server$detail. Check the address and network. Retrying automatically.",
                    NotificationType.WARNING,
                    whileDisconnected = true
                )
            }

            override fun recover(action: ReconnectPolicy.Action) {
                val lastStream = connections.successfulStreams
                when (action) {
                    ReconnectPolicy.Action.RETRY -> Unit
                    ReconnectPolicy.Action.REDISCOVER -> discover(context, recovering = true)
                    ReconnectPolicy.Action.ASK_USER -> connections.ui(context) {
                        if (connected || lastStream != connections.successfulStreams) return@ui
                        val choice = Messages.showYesNoCancelDialog(
                            project, "Unable to connect. Retry now?", "OpenCode", "Retry", "New", "Cancel",
                            Messages.getWarningIcon()
                        )
                        if (connected || !connections.valid(context) || lastStream != connections.successfulStreams) return@ui
                        when (choice) {
                            Messages.YES -> restart(context)
                            Messages.NO -> newConnection()
                        }
                    }
                }
            }
        })
    }

    private fun showRemoteStatus(context: ConnectionContext) {
        val endpoint = context.endpoint ?: return
        val stream = connections.successfulStreams
        connections.ui(context) {
            if (connected && stream == connections.successfulStreams) {
                Messages.showInfoMessage(project, "Connected to ${endpoint.host}:${endpoint.port}", "OpenCode")
            }
        }
    }

    private fun sendNotification(
        title: String,
        content: String,
        type: NotificationType = NotificationType.INFORMATION,
        replacePrevious: Boolean = false,
        whileDisconnected: Boolean = false
    ) {
        val time = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
        val message = "[$time] $content"
        val context = connections.current
        val stream = connections.successfulStreams
        connections.ui(context) {
            if (whileDisconnected && (connected || stream != connections.successfulStreams)) return@ui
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
        connections.dispose()
        releaseResources()
        OpenCodeTerminalFileEditorProvider.clearAll(project)
    }

    internal fun disconnectAndReset() {
        connections.begin(false, false, null)
        releaseResources()
    }

    internal fun abandonTurns() {
        turnTracker.clearAll()
        sessionManager.abandonActiveTurns()
    }

    private fun releaseResources() {
        apiClient?.cancelRequests()
        apiClient = null
        versionWarningShown = false
        abandonTurns()
        ownedSessions.clear()
        sessionOwnershipKnown = false
        terminateProcess()
        terminalVirtualFile?.let { OpenCodeTerminalFileEditorProvider.disposeWidget(it, project, notifyService = false) }
        terminalVirtualFile = null
        terminalEditor = null
        webVirtualFile?.let {
            OpenCodeWebFileEditorProvider.unregisterCallback(it)
            it.putUserData(OpenCodeWebVirtualFile.PASSWORD_KEY, null)
        }
        webVirtualFile = null
        // Retain the review root until the next endpoint and working directory are known.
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
    private fun newConnection() {
        disconnectAndReset()
        showConnectionDialog()
    }

    private fun showConnectionDialog() {
        val context = connections.current
        connections.ui(context) {
            val choice = OpenCodeConnectDialog.show(project) ?: return@ui
            if (connections.valid(context)) processConnectionChoice(choice)
        }
    }

    internal fun processConnectionChoice(choice: OpenCodeConnectDialog.ConnectionInfo) {
        if (!connections.valid(connections.current)) return
        val endpoint = if (choice.local) null else ServiceEndpoint(choice.hostname, choice.port, choice.password)
        val context = connections.begin(choice.local, choice.useWebInterface, choice.customBasePath, endpoint,
            choice.remoteRoot.takeUnless { choice.local })
        releaseResources()
        if (choice.local) discover(context) else activate(context)
    }

    private fun restart(previous: ConnectionContext) {
        if (!connections.valid(previous)) return
        val context = connections.restart(previous)
        releaseResources()
        if (context.local) discover(context) else activate(context)
    }

    private fun discover(context: ConnectionContext, recovering: Boolean = false) {
        val lastStream = connections.successfulStreams
        connections.worker(context) {
            val binary = (adapters.binary ?: ::detectOpenCodeBinary)()
            if (!connections.valid(context)) return@worker
            val endpoint = binary?.let { adapters.discover(it) }
            connections.ui(context) {
                if (recovering && (connected || lastStream != connections.successfulStreams ||
                    endpoint == null || endpoint == context.endpoint)) return@ui
                if (endpoint == null) {
                    val message = if (binary == null) "OpenCode CLI not found." else "OpenCode service unavailable."
                    Messages.showErrorDialog(project, message, "OpenCode")
                    return@ui
                }
                val resolved = connections.begin(true, context.web, context.directory, endpoint, binary = binary)
                if (recovering) releaseResources()
                activate(resolved)
            }
        }
    }

    private fun activate(context: ConnectionContext) {
        val endpoint = context.endpoint ?: return
        val host = if (endpoint.host == "0.0.0.0") "127.0.0.1" else endpoint.host
        val key = Triple(host, endpoint.port, context.remoteRoot)
        if (reviewEndpoint != null && reviewEndpoint != key) sessionManager.clear()
        reviewEndpoint = key
        sessionManager.activeBasePath = context.directory
        val client = adapters.client(endpoint.copy(host = host))
        apiClient = client
        val directory = workspace(context)?.serviceRoot ?: return
        connections.worker(context) { connectToSse(context, client, directory) }
        if (context.local || context.web) restoreUi(context, resume = context.local)
    }

    private fun focusTerminalUI() {
        val file = terminalVirtualFile ?: webVirtualFile ?: return
        FileEditorManager.getInstance(project).openFile(file, true)
    }

    private fun restoreUi(context: ConnectionContext, resume: Boolean = false) {
        val endpoint = context.endpoint ?: return
        if (!context.local && !context.web) return showRemoteStatus(context)
        if (terminalVirtualFile != null || webVirtualFile != null) return focusTerminalUI()
        if (context.web) {
            var opened: OpenCodeWebVirtualFile? = null
            opened = adapters.openWeb(project, endpoint, { connections.valid(context) }) {
                if (connections.valid(context) && webVirtualFile === opened) {
                    opened?.putUserData(OpenCodeWebVirtualFile.PASSWORD_KEY, null)
                    webVirtualFile = null
                }
            }
            if (!connections.valid(context)) return
            webVirtualFile = opened
        }
        // A local TUI always attaches to the local daemon. Never substitute it for a remote server.
        if (context.local && opensTerminalTui(context.web, webVirtualFile != null)) {
            createTerminal(context, endpoint.port, resume)
        }
    }

    private fun createTerminal(context: ConnectionContext, port: Int, resume: Boolean) {
        val wd = workspace(context)?.localRoot ?: return
        connections.worker(context) {
            val shell = readShellPathSafely(ApplicationManager.getApplication().isDispatchThread) {
                TerminalProjectOptionsProvider.getInstance(project).shellPath
            }
            val line = try {
                val family = OpenCodeCommand.detectShell(shell)
                require(!PathUtil.isWindows() || family != OpenCodeCommand.Shell.UNKNOWN) {
                    "Set the IDE terminal shell to CMD, PowerShell, Git Bash, Cygwin Bash or WSL."
                }
                val binary = requireNotNull(context.binary) { "Reconnect to discover the OpenCode CLI." }
                OpenCodeCommand.tui(binary, resume, family, wd)
            } catch (e: IllegalArgumentException) {
                connections.ui(context) { Messages.showErrorDialog(project, e.message.orEmpty(), "OpenCode") }
                return@worker
            }
            connections.ui(context) {
                if (terminalVirtualFile == null) openTerminal(context, port, wd, line)
            }
        }
    }

    private fun openTerminal(context: ConnectionContext, port: Int, wd: String, line: String) {
        val title = "$OPEN_CODE_TAB_PREFIX($port)"
        // createLocalShellWidget() is deprecated; it only wraps createShellWidget(.., true, true) in
        // a ShellTerminalWidget cast, so call the supported API directly and convert explicitly.
        val w = ShellTerminalWidget.toShellJediTermWidgetOrThrow(
            TerminalToolWindowManager.getInstance(project).createShellWidget(wd, title, true, true)
        )
        // Relative `@path` links belong to the terminal's working directory, not always project.basePath.
        OpenCodeTerminalLinkFilter.install(project, w, wd)
        val f = OpenCodeTerminalVirtualFile(title)
        terminalVirtualFile = f
        OpenCodeTerminalFileEditorProvider.registerWidget(f, w, project)
        connections.ui(context) {
            if (terminalVirtualFile !== f) return@ui
            val editor = FileEditorManager.getInstance(project).openFile(f, true)
                .filterIsInstance<OpenCodeTerminalFileEditor>().firstOrNull() ?: return@ui
            if (!connections.valid(context) || terminalVirtualFile !== f) return@ui
            terminalEditor = editor
            if (!FileEditorManager.getInstance(project).isFileOpen(f)) return@ui
            w.executeCommand(line)
            runCatching { FileEditorManagerEx.getInstanceEx(project).currentWindow?.setFilePinned(f, true) }
        }
    }

    /** Common install locations of the CLI, in priority order. */
    private fun commonInstallCandidates(): List<java.io.File> {
        val home = System.getProperty("user.home")
        return if (PathUtil.isWindows()) {
            listOf(
                java.io.File(home, ".opencode/bin/opencode.exe"),
                java.io.File("C:\\Program Files\\opencode\\opencode.exe"),
                java.io.File("C:\\Program Files (x86)\\opencode\\opencode.exe"),
                System.getenv("LOCALAPPDATA")?.let { java.io.File(it, "opencode\\opencode.exe") },
            ).filterNotNull()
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
        commonInstallCandidates().firstOrNull { it.isAbsolute && it.isFile && it.canExecute() }?.absolutePath

    /**
     * Full CLI detection: known install locations first, then a PATH lookup.
     *
     * The PATH lookup spawns `where`/`which`, so this must run on a worker thread.
     */
    private fun detectOpenCodeBinary(): String? {
        findInstalledBinary()?.let { path ->
            logger.info("[OpenCode] Detected CLI at: $path")
            return path
        }
        // Fallback: look the CLI up in PATH (may fail in sandboxed environments like Snap)
        resolveCliFromPath()?.let { path ->
            logger.info("[OpenCode] CLI detected in PATH: $path")
            return path
        }
        return null
    }

    /** Pin the same absolute entry point for discovery, initial launch and UI restoration. */
    private fun resolveCliFromPath(): String? {
        if (PathUtil.isWindows()) return OpenCodeCliResolver.fromWindowsPath(System.getenv("PATH"))
        val output = runQuietly(listOf("which", "opencode"))
            ?: runQuietly(listOf("sh", "-lc", "command -v opencode"))
        return output?.lineSequence()?.firstOrNull { it.startsWith('/') && java.io.File(it).canExecute() }
    }

    /** Runs [command] and returns its stdout, or null when it cannot be started or reports failure. */
    private fun runQuietly(command: List<String>): String? = try {
        val output = CapturingProcessHandler(GeneralCommandLine(command)).runProcess(5000)
        if (output.exitCode == 0) output.stdout else null
    } catch (_: Exception) {
        null
    }

}
