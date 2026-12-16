package com.zhucanle.opencodev2.ide.web

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.project.Project
import com.intellij.ui.jcef.JBCefApp

object WebModeSupport {

    /** Host used when the server binds all interfaces; `0.0.0.0` is not navigable from a browser. */
    private const val BIND_ALL_HOST = "0.0.0.0"
    private const val LOOPBACK_HOST = "127.0.0.1"

    fun isJcefSupported(): Boolean {
        return try {
            JBCefApp.isSupported()
        } catch (e: Throwable) {
            false
        }
    }

    /**
     * Builds the v2 web UI URL: `http://<host>:<port>`.
     *
     * The web app is a single-page application served from the root. Its client-side router only
     * accepts `/`, `/settings`, `/connect`, `/new-session` and `/server/<id>/session/<id>`; any
     * other path (such as the old `/doc`) throws "Unrecognised route!" while booting.
     *
     * A bind-all host is normalized to loopback because browsers reject `0.0.0.0` as a target.
     */
    fun buildUrl(host: String, port: Int): String {
        val browserHost = if (host == BIND_ALL_HOST) LOOPBACK_HOST else host
        return "http://$browserHost:$port"
    }

    /**
     * The `scheme://host:port` origin of [url], or null when it cannot be parsed.
     *
     * The web app issues `http://host:port/api/...` XHRs, so the embedded browser must scope its
     * auth-header injection to the whole origin, not the page URL.
     */
    fun originOf(url: String): String? = try {
        val uri = java.net.URI(url)
        val scheme = uri.scheme
        val host = uri.host
        if (scheme == null || host == null) {
            null
        } else {
            val portPart = if (uri.port != -1) ":${uri.port}" else ""
            "$scheme://$host$portPart"
        }
    } catch (e: Exception) {
        null
    }

    /**
     * True when [requestUrl] targets [targetOrigin].
     *
     * Compares normalized origins instead of raw string prefixes: a prefix check accepted
     * `http://127.0.0.1:40960/...` for the origin `http://127.0.0.1:4096` and ignored host casing
     * and default ports.
     */
    fun isSameOrigin(requestUrl: String, targetOrigin: String): Boolean {
        val requestOrigin = originOf(requestUrl) ?: return false
        val target = originOf(targetOrigin) ?: targetOrigin
        return requestOrigin.equals(target, ignoreCase = true)
    }

    internal const val CLIPBOARD_FALLBACK = """
        (() => {
            const unavailable = () => Promise.reject(new Error("Clipboard unavailable in the embedded browser"));
            const clipboard = navigator.clipboard ??= {};
            clipboard.writeText ??= unavailable;
            clipboard.readText ??= unavailable;
        })();
    """

    fun openWebTab(
        project: Project,
        file: OpenCodeWebVirtualFile,
        isCurrent: () -> Boolean,
        complete: (Boolean) -> Unit
    ) {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed || !isCurrent()) {
                file.unregister()
                return@invokeLater
            }
            val opened = try {
                isJcefSupported() && FileEditorManager.getInstance(project).openFile(file, true)
                    .any { it is OpenCodeWebFileEditor && it.initialized && it.isValid }
            } catch (error: Throwable) {
                if (error !is Exception && error !is LinkageError) throw error
                logger.warn("Web editor unavailable: ${error.javaClass.simpleName}")
                false
            }
            if (project.isDisposed || !isCurrent()) {
                close(project, file)
                return@invokeLater
            }
            if (opened) pinTab(project, file) else close(project, file)
            complete(opened)
        }
    }

    private val logger = com.intellij.openapi.diagnostic.Logger.getInstance(WebModeSupport::class.java)
    
    internal fun close(project: Project, file: OpenCodeWebVirtualFile) {
        file.unregister()
        if (!project.isDisposed) {
            runCatching { FileEditorManager.getInstance(project).closeFile(file) }
                .onFailure { logger.warn("Could not close the web editor: ${it.javaClass.simpleName}") }
        }
    }

    private fun pinTab(project: Project, file: com.intellij.openapi.vfs.VirtualFile) {
        try {
            val managerEx = FileEditorManagerEx.getInstanceEx(project)
            managerEx.currentWindow?.let { window ->
                if (!window.isFilePinned(file)) {
                    window.setFilePinned(file, true)
                }
            }
        } catch (e: Exception) {
            // ignore
        }
    }
}
