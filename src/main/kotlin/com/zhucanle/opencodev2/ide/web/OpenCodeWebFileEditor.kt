package com.zhucanle.opencodev2.ide.web

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.jcef.JBCefBrowser

import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.*
import org.cef.misc.BoolRef
import org.cef.network.CefRequest

import java.awt.BorderLayout
import java.beans.PropertyChangeListener
import java.util.Base64
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingUtilities

class OpenCodeWebFileEditor(
    private val project: Project,
    private val file: OpenCodeWebVirtualFile
) : UserDataHolderBase(), FileEditor {

    private val logger = Logger.getInstance(OpenCodeWebFileEditor::class.java)
    private val browser: JBCefBrowser?
    internal val initialized get() = browser != null
    private val mainPanel = JPanel(BorderLayout())
    private val isDisposed = java.util.concurrent.atomic.AtomicBoolean(false)

    init {
        mainPanel.isFocusable = true
        
        var b: JBCefBrowser? = null
        try {
            logger.info("Initializing JBCefBrowser for ${file.targetUrl}")
            b = JBCefBrowser()
            
            // Install authentication before the first navigation.
            val password = file.getUserData(OpenCodeWebVirtualFile.PASSWORD_KEY)
            if (!password.isNullOrBlank()) {
                val authString = "opencode:$password"
                val encodedAuth = Base64.getEncoder().encodeToString(authString.toByteArray())
                val authHeader = "Basic $encodedAuth"
                // The web app is served from the server root, but the SPA issues `http://host:port/api/*`
                // XHRs, so injection must be scoped to the origin rather than the page URL itself.
                val targetOrigin = WebModeSupport.originOf(file.targetUrl)
                if (targetOrigin == null) {
                    logger.warn("Cannot derive an origin from ${file.targetUrl}; skipping auth injection")
                }
                
                b.jbCefClient.addRequestHandler(object : CefRequestHandlerAdapter() {
                    // One handler instance for every request: a page load issues thousands of
                    // requests and each used to allocate a fresh adapter.
                    private val resourceHandler = object : CefResourceRequestHandlerAdapter() {
                        override fun onBeforeResourceLoad(
                            browser: CefBrowser?,
                            frame: CefFrame?,
                            request: CefRequest?
                        ): Boolean {
                            if (request != null && targetOrigin != null &&
                                WebModeSupport.isSameOrigin(request.url, targetOrigin)
                            ) {
                                val headers = HashMap<String, String>()
                                request.getHeaderMap(headers)
                                headers["Authorization"] = authHeader
                                request.setHeaderMap(headers)
                            }
                            return false
                        }
                    }

                    override fun getResourceRequestHandler(
                        browser: CefBrowser?,
                        frame: CefFrame?,
                        request: CefRequest?,
                        isNavigation: Boolean,
                        isDownload: Boolean,
                        requestInitiator: String?,
                        disableDefaultHandling: BoolRef?
                    ): CefResourceRequestHandler = resourceHandler
                }, b.cefBrowser)
            }
            
            // Keep native clipboard methods when available.
            b.jbCefClient.addLoadHandler(object : CefLoadHandlerAdapter() {
                override fun onLoadEnd(browser: CefBrowser?, frame: CefFrame?, httpStatusCode: Int) {
                    if (frame?.isMain == true) {
                        browser?.executeJavaScript(WebModeSupport.CLIPBOARD_FALLBACK, "polyfill://clipboard", 0)
                    }
                }
                
                override fun onLoadError(
                    browser: CefBrowser?,
                    frame: CefFrame?,
                    errorCode: CefLoadHandler.ErrorCode?,
                    errorText: String?,
                    failedUrl: String?
                ) {
                    if (frame?.isMain == true && errorCode != CefLoadHandler.ErrorCode.ERR_ABORTED) {
                        logger.warn("Web page load error: $errorCode")
                        SwingUtilities.invokeLater {
                            if (!isValid || file.lifecycle == null) return@invokeLater
                            com.intellij.openapi.ui.Messages.showErrorDialog(
                                project,
                                "Failed to load OpenCode Web Interface.\n\nURL: $failedUrl\nError: $errorText ($errorCode)",
                                "Connection Error"
                            )
                        }
                    }
                }
            }, b.cefBrowser)

            mainPanel.add(b.component, BorderLayout.CENTER)
            b.loadURL(file.targetUrl)
            Disposer.register(this, b)
            
        } catch (e: Throwable) {
            b?.let { Disposer.dispose(it) }
            if (e !is Exception && e !is LinkageError) throw e
            b = null
            mainPanel.removeAll()
            mainPanel.add(JLabel("Web initialization failed in this pane. Close it and use the working pane."))
            logger.warn("Failed to initialize JBCefBrowser: ${e.javaClass.simpleName}")
        }
        browser = b
    }

    override fun getComponent(): JComponent = mainPanel

    override fun getPreferredFocusedComponent(): JComponent? = browser?.component ?: mainPanel

    override fun getName(): String = "OpenCode Web"

    override fun setState(state: FileEditorState) {}

    override fun isModified(): Boolean = false

    override fun isValid(): Boolean = !isDisposed.get() && !project.isDisposed

    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}

    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}

    override fun getCurrentLocation(): com.intellij.openapi.fileEditor.FileEditorLocation? = null

    override fun getFile(): VirtualFile = file

    override fun dispose() {
        isDisposed.set(true)
        OpenCodeWebFileEditorProvider.scheduleDisposalCheck(file, project)
    }
}
