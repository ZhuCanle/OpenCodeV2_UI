package com.zhucanle.opencodev2.ide.web

import com.intellij.openapi.fileTypes.ex.FakeFileType
import com.intellij.openapi.util.Key
import com.zhucanle.opencodev2.ide.util.OpenCodeVirtualFile

import java.util.concurrent.Future
import javax.swing.Icon

/**
 * Virtual file backing the embedded OpenCode web UI tab.
 *
 * @param tabName tab title, e.g. `OpenCode Web(4096)`
 * @param targetUrl URL the embedded browser loads (`http://host:port`)
 */
class OpenCodeWebVirtualFile(
    tabName: String,
    val targetUrl: String
) : OpenCodeVirtualFile(tabName, "opencode-web", OpenCodeWebFileType) {
    internal var lifecycle: WebTabLifecycle? = null
        private set

    internal fun register(password: String?, onFailure: () -> Unit, onClose: () -> Unit) {
        unregister()
        putUserData(PASSWORD_KEY, password)
        lifecycle = WebTabLifecycle(onFailure) {
            unregister()
            onClose()
        }
    }

    internal fun unregister() {
        lifecycle?.unregister()
        lifecycle = null
        putUserData(PASSWORD_KEY, null)
    }

    companion object {
        val PASSWORD_KEY: Key<String> = Key.create("OPENCODE_PASSWORD")
    }
}

internal enum class WebEditorState { LIVE, FAILED, CLOSED }

/** File-owned, EDT confined. Cancelling the timer cannot retract an already queued EDT action. */
internal class WebTabLifecycle(onFailure: () -> Unit, onClose: () -> Unit) {
    private var failure: (() -> Unit)? = onFailure
    private var callback: (() -> Unit)? = onClose
    private var generation = 0L
    var pending: Future<*>? = null

    fun editorCreated() {
        generation++
        pending?.cancel(false)
        pending = null
    }

    fun unregister() {
        editorCreated()
        callback = null
        failure = null
    }

    fun initializationFailed() {
        val action = failure
        unregister()
        action?.invoke()
    }

    fun checkAfterClose(): (WebEditorState) -> Unit {
        editorCreated()
        val expected = generation
        return { state ->
            if (expected == generation) {
                when (state) {
                    WebEditorState.LIVE -> editorCreated()
                    WebEditorState.FAILED -> initializationFailed()
                    WebEditorState.CLOSED -> {
                        val close = callback
                        unregister()
                        close?.invoke()
                    }
                }
            }
        }
    }
}

/** Fake file type that routes [OpenCodeWebVirtualFile] tabs to the JCEF editor provider. */
object OpenCodeWebFileType : FakeFileType() {
    override fun getName(): String = "OpenCode Web"
    override fun getDescription(): String = "OpenCode Web Interface"
    override fun isMyFileType(file: com.intellij.openapi.vfs.VirtualFile): Boolean =
        file is OpenCodeWebVirtualFile
    override fun getIcon(): Icon? = null
}
