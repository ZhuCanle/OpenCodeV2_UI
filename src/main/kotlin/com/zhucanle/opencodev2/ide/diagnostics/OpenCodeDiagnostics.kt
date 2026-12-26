package com.zhucanle.opencodev2.ide.diagnostics

import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.project.Project

import com.zhucanle.opencodev2.ide.OpenCodeService
import com.zhucanle.opencodev2.ide.session.CacheStats
import com.zhucanle.opencodev2.ide.session.SessionManager
import com.zhucanle.opencodev2.ide.session.StageResult
import com.zhucanle.opencodev2.ide.session.VfsStats
import com.zhucanle.opencodev2.ide.terminal.TerminalEngineChoice
import com.zhucanle.opencodev2.ide.terminal.TerminalPreference
import com.zhucanle.opencodev2.ide.terminal.TerminalStatus

import java.time.Instant

internal class OpenCodeDiagnostics(private val project: Project) {
    fun snapshot(): DiagnosticsSnapshot {
        val service = project.getServiceIfCreated(OpenCodeService::class.java)
        val sessions = project.getServiceIfCreated(SessionManager::class.java)
        val terminal = service?.terminalStatus
        return DiagnosticsSnapshot(
            PluginManagerCore.getPlugin(PluginId.getId("com.zhucanle.opencodev2.ide"))?.version,
            ApplicationInfo.getInstance().fullVersion,
            service?.connectionStats() ?: ConnectionStats(),
            terminal, TerminalPreference.current(),
            sessions?.vfsStats(), sessions?.cacheStats(), sessions?.pendingCount,
            sessions?.reviewStats ?: ReviewStats()
        )
    }
}

internal enum class ConnectionState { IDLE, DISCOVERING, CONNECTING, CONNECTED, RETRY_WAIT, REJECTED, FAILED }
internal enum class StreamState { CLOSED, OPENING, OPEN }
internal enum class FailureKind { DISCOVERY, CONNECTION, AUTHENTICATION, SSE, ACCEPT, REJECT }
internal data class Failure(val kind: FailureKind, val stage: StageResult? = null, val time: Instant = Instant.now())

internal data class ConnectionStats(
    val state: ConnectionState = ConnectionState.IDLE,
    val stream: StreamState = StreamState.CLOSED,
    val retries: Long = 0,
    val version: String? = null,
    val failure: Failure? = null
)

internal data class ReviewStats(
    val accepted: Long = 0,
    val acceptFailed: Long = 0,
    val rejected: Long = 0,
    val rejectFailed: Long = 0,
    val failure: Failure? = null
) {
    fun accept(result: StageResult) = if (result == StageResult.SUCCESS) copy(accepted = accepted + 1)
        else copy(acceptFailed = acceptFailed + 1, failure = Failure(FailureKind.ACCEPT, result))

    fun reject(success: Boolean) = if (success) copy(rejected = rejected + 1)
        else copy(rejectFailed = rejectFailed + 1, failure = Failure(FailureKind.REJECT))
}

private const val UNAVAILABLE = "unavailable"
private val VERSION = Regex("""v?[0-9]{1,5}(\.[0-9]{1,5}){1,2}(-SNAPSHOT)?""")
internal fun validatedVersion(value: String?) = value?.takeIf { VERSION.matches(it) }

internal class DiagnosticsSnapshot(
    private val plugin: String?,
    private val ide: String?,
    private val connection: ConnectionStats,
    private val terminal: TerminalStatus? = null,
    private val configured: TerminalEngineChoice = terminal?.configured ?: TerminalEngineChoice.UNAVAILABLE,
    private val vfs: VfsStats? = null,
    private val cache: CacheStats? = null,
    private val pending: Int? = null,
    private val reviews: ReviewStats = ReviewStats()
) {
    fun render(): String = buildString {
        val failure = listOfNotNull(connection.failure, reviews.failure).maxByOrNull { it.time }
        appendLine("Plugin version: ${validatedVersion(plugin) ?: UNAVAILABLE}")
        appendLine("IDE version: ${validatedVersion(ide) ?: UNAVAILABLE}")
        appendLine("CLI version: ${validatedVersion(connection.version) ?: UNAVAILABLE}")
        appendLine("Configured engine: ${configured.name}")
        appendLine("Actual engine: ${terminal?.actual?.name ?: UNAVAILABLE}")
        if (terminal?.actual == TerminalEngineChoice.REWORKED) {
            appendLine("OpenCode file links: unavailable")
        }
        appendLine("Fallback: ${terminal?.let { it.fallback?.name ?: "none" } ?: UNAVAILABLE}")
        appendLine("Connection: ${connection.state.name}")
        appendLine("SSE: ${connection.stream.name}")
        appendLine("Retries: ${connection.retries}")
        appendLine("VFS received: ${vfs?.received ?: UNAVAILABLE}")
        appendLine("VFS filtered: ${vfs?.filtered ?: UNAVAILABLE}")
        appendLine("VFS effective: ${vfs?.effective ?: UNAVAILABLE}")
        appendLine("Snapshot count: ${cache?.count ?: UNAVAILABLE}")
        appendLine("Estimated bytes: ${cache?.estimatedBytes ?: UNAVAILABLE}")
        appendLine("Limit bytes: ${cache?.limitBytes ?: UNAVAILABLE}")
        appendLine("Pending reviews: ${pending ?: UNAVAILABLE}")
        appendLine("Accept success/failure: ${reviews.accepted}/${reviews.acceptFailed}")
        appendLine("Reject success/failure: ${reviews.rejected}/${reviews.rejectFailed}")
        val detail = failure?.stage?.let { "_${it.name}" }.orEmpty()
        appendLine("Last failure: ${failure?.kind?.name ?: UNAVAILABLE}$detail")
        append("Failure time (UTC): ${failure?.time ?: UNAVAILABLE}")
    }
}
