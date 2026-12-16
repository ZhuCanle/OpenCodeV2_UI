package com.zhucanle.opencodev2.ide.ui

import com.zhucanle.opencodev2.ide.util.WorkspacePaths

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessModuleDir
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBTextField
import com.intellij.ui.DocumentAdapter
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.FormBuilder
import javax.swing.event.DocumentEvent
import java.util.Base64
import javax.swing.ButtonGroup
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JRadioButton

/**
 * Dialog for starting an OpenCode session.
 *
 * A local session needs no input: opencode v2 runs as a service-managed background daemon whose
 * endpoint and password are discovered from `opencode service status` and `service.json`. Only a
 * remote server needs a typed address and password, so those fields stay hidden until "Remote
 * server" is selected. The working directory and the web UI apply to both modes and stay visible.
 */
class OpenCodeConnectDialog(
    private val project: Project
) : DialogWrapper(project, true) {

    data class ConnectionInfo(
        /** True when the endpoint and credentials come from service discovery, not from the dialog. */
        val local: Boolean,
        val hostname: String,
        val port: Int,
        val password: String?,
        val useWebInterface: Boolean,
        val customBasePath: String? = null,
        val remoteRoot: String? = null
    ) {
        override fun toString() = "ConnectionInfo(local=$local, web=$useWebInterface)"
    }

    private val props = PropertiesComponent.getInstance()
    private val projectProps = PropertiesComponent.getInstance(project)
    private var revision = 0L
    private var closed = false

    private val localRadio = JRadioButton("Local service")
    private val remoteRadio = JRadioButton("Remote server")

    private val addressField = JBTextField()
    private val remoteRootField = JBTextField().apply {
        emptyText.text = "Absolute server path (defaults to the local path)"
    }
    private val passwordField = JBPasswordField()
    private val basePathField = ComboBox<String>().apply {
        isEditable = true
    }
    private val webInterfaceCheckBox = JCheckBox("Use web interface")

    private lateinit var remotePanel: JPanel

    var local: Boolean = true
        private set
    var hostname: String = DEFAULT_HOSTNAME
        private set
    var port: Int = DEFAULT_PORT
        private set
    var password: String? = null
        private set
    var customBasePath: String? = null
        private set
    var useWebInterface: Boolean = false
        private set

    init {
        title = "Connect to OpenCode"
        setOKButtonText("Connect")
        setCancelButtonText("Cancel")
        init()
        Disposer.register(disposable) { closed = true }
    }

    override fun createCenterPanel(): JComponent {
        ButtonGroup().apply {
            add(localRadio)
            add(remoteRadio)
        }
        val savedRemote = props.getValue(PROP_CONNECTION_MODE, MODE_LOCAL) == MODE_REMOTE
        remoteRadio.isSelected = savedRemote
        localRadio.isSelected = !savedRemote

        // The address is restored so a remote host does not have to be typed again. The password
        // lives in the IDE credential store, never in options/*.xml, and the field masks it.
        addressField.text = props.getValue(PROP_LAST_ADDRESS, props.getValue(LEGACY_ADDRESS, ""))
            .ifBlank { "$DEFAULT_HOSTNAME:$DEFAULT_PORT" }
        addressField.emptyText.text = "hostname:port (e.g. 10.0.0.5:49374)"
        addressField.toolTipText = "Format: hostname:port (e.g., 127.0.0.1:4096)"

        addressField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = refreshPassword()
        })
        passwordField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                revision++
            }
        })
        refreshPassword()
        passwordField.emptyText.text = "Password printed by `opencode serve`"
        passwordField.toolTipText = "Password printed by `opencode serve`. Ignored for local sessions, " +
            "which discover their credentials automatically."

        ModuleManager.getInstance(project).modules
            .mapNotNull { it.guessModuleDir()?.path }
            .sorted()
            .forEach { basePathField.addItem(it) }
        val savedPath = projectProps.getValue(PROP_CUSTOM_BASE_PATH, "")
        if (savedPath.isNotBlank()) {
            basePathField.item = savedPath
        } else {
            basePathField.selectedIndex = -1
        }
        basePathField.toolTipText = "Working directory for the opencode CLI (defaults to the project root)"

        webInterfaceCheckBox.isSelected = props.getBoolean(PROP_USE_WEB, false)
        webInterfaceCheckBox.toolTipText = "Open the opencode web UI instead of the terminal"

        remotePanel = FormBuilder.createFormBuilder()
            .addLabeledComponent("Server address:", addressField)
            .addLabeledComponent("Server password:", passwordField)
            .addLabeledComponent("Remote workspace root:", remoteRootField)
            .panel

        remotePanel.isVisible = savedRemote

        localRadio.addActionListener { onModeChanged() }
        remoteRadio.addActionListener { onModeChanged() }

        // Everything but the remote address/password is always visible: the working directory and
        // the web UI apply to a local session too, so folding them away only hid the settings.
        return FormBuilder.createFormBuilder()
            .addComponent(localRadio)
            .addComponent(remoteRadio)
            .addComponent(remotePanel, 1)
            .addSeparator(10)
            .addLabeledComponent("Local working directory:", basePathField)
            .addComponent(webInterfaceCheckBox)
            .addComponentFillVertically(JPanel(), 0)
            .panel
    }

    private fun onModeChanged() {
        refreshPassword()
        val remote = remoteRadio.isSelected
        remotePanel.isVisible = remote
        resizeToContent()
        if (remote) {
            addressField.requestFocusInWindow()
        } else {
            localRadio.requestFocusInWindow()
        }
    }

    /**
     * Resizes the dialog to the rows that are visible now.
     *
     * `pack()` on its own only ever grows the window: the platform derives a window minimum size
     * from the content, and a window cannot be resized below that minimum, so the height of the
     * taller remote layout stayed in place after switching back to a local session. Dropping the
     * minimum and re-applying the recomputed size lets the dialog shrink again.
     */
    private fun resizeToContent() {
        pack()
        window?.minimumSize = null
        preferredSize?.let { setSize(it.width, it.height) }
    }

    override fun getPreferredFocusedComponent(): JComponent =
        if (remoteRadio.isSelected) addressField else localRadio

    override fun doValidate(): ValidationInfo? {
        if (!remoteRadio.isSelected) return null
        if (remoteRootField.text.isNotBlank() && !WorkspacePaths.absolute(remoteRootField.text.trim())) {
            return ValidationInfo("Enter an absolute server directory without . or .. segments.", remoteRootField)
        }
        val problem = validateRemoteConnection(addressField.text, passwordField.password.concatToString())
            ?: return null
        // The address is checked first, so an address-only re-check identifies the offending field.
        val component = if (validateAddress(addressField.text) == null) passwordField else addressField
        return ValidationInfo(problem.message, component)
    }

    private fun refreshPassword() {
        passwordField.text = ""
        val request = ++revision
        if (!remoteRadio.isSelected) return
        val key = endpointKey(addressField.text) ?: return
        val legacyKey = props.getValue(LEGACY_ADDRESS)?.let(::endpointKey)
        credentialQueue.execute {
            val value = try {
                passwords.load(key, legacyKey, props.getValue(PROP_LEGACY_PASSWORD)) {
                    props.unsetValue(PROP_LEGACY_PASSWORD)
                }
            } catch (_: Exception) {
                logger.warn("Could not read the saved OpenCode password")
                null
            } ?: return@execute
            // The initial lookup starts before showAndGet enters its modal loop. This
            // callback only updates Swing state, so it may run inside that loop.
            ApplicationManager.getApplication().invokeLater({
                if (!closed && !project.isDisposed && revision == request &&
                    remoteRadio.isSelected && endpointKey(addressField.text) == key) {
                    passwordField.text = value
                }
            }, ModalityState.any())
        }
    }

    private fun selectedPath() = (basePathField.editor.item as? String)?.trim()?.ifBlank { null }

    override fun doOKAction() {
        val path = selectedPath()
        if (path == null) return acceptChoice(path)
        isOKActionEnabled = false
        val modality = ModalityState.stateForComponent(basePathField)
        AppExecutorUtil.getAppExecutorService().execute {
            val valid = isLocalDirectory(path)
            ApplicationManager.getApplication().invokeLater({
                if (closed || project.isDisposed) return@invokeLater
                isOKActionEnabled = true
                if (selectedPath() != path || doValidate() != null) return@invokeLater
                if (valid) acceptChoice(path)
                else setErrorText("Choose an existing absolute working directory.", basePathField)
            }, modality)
        }
    }

    private fun acceptChoice(newBasePath: String?) {
        revision++
        val remote = remoteRadio.isSelected
        local = !remote
        useWebInterface = webInterfaceCheckBox.isSelected

        customBasePath = newBasePath
        if (newBasePath.isNullOrBlank()) {
            projectProps.unsetValue(PROP_CUSTOM_BASE_PATH)
        } else {
            projectProps.setValue(PROP_CUSTOM_BASE_PATH, newBasePath)
        }
        props.setValue(PROP_USE_WEB, useWebInterface)
        props.setValue(PROP_CONNECTION_MODE, if (remote) MODE_REMOTE else MODE_LOCAL)

        if (remote) {
            val input = addressField.text.trim()
            val parts = input.split(":")
            hostname = parts[0].trim()
            port = parts[1].trim().toInt()
            password = passwordField.password.concatToString().ifBlank { null }
            val key = checkNotNull(endpointKey(input))
            props.setValue(PROP_LAST_ADDRESS, key)
            password?.let { value ->
                credentialQueue.execute {
                    try {
                        passwords.save(key, value)
                    } catch (_: Exception) {
                        logger.warn("Could not store the OpenCode password")
                    }
                }
            }
        }
        // A local session keeps the disabled defaults: discovery supplies endpoint and password.

        super.doOKAction()
    }

    companion object {
        private val logger = Logger.getInstance(OpenCodeConnectDialog::class.java)

        private const val DEFAULT_HOSTNAME = "127.0.0.1"
        private const val DEFAULT_PORT = 4096

        /** Legacy location of the password: Base64 in the IDE options file. Migrated on first read. */
        private const val PROP_LEGACY_PASSWORD = "opencode.lastPassword"

        private const val LEGACY_ADDRESS = "opencode.lastAddress"
        private const val PROP_LAST_ADDRESS = "opencode.remoteAddress"
        private const val PROP_CUSTOM_BASE_PATH = "opencode.customBasePath"
        private const val PROP_USE_WEB = "opencode.useWebInterface"
        private const val PROP_CONNECTION_MODE = "opencode.connectionMode"

        private const val MODE_LOCAL = "local"
        private const val MODE_REMOTE = "remote"

        private val credentialQueue = AppExecutorUtil.createBoundedApplicationPoolExecutor("OpenCode credentials", 1)
        private val passwords = EndpointPasswords(
            { PasswordSafe.instance.getPassword(CredentialAttributes(it)) },
            { key, value -> PasswordSafe.instance.setPassword(CredentialAttributes(key), value) }
        )

        internal fun isLocalDirectory(path: String): Boolean =
            java.io.File(path).let { it.isAbsolute && it.isDirectory }

        private fun endpointKey(address: String): String? {
            if (validateAddress(address) != null) return null
            val (host, port) = address.split(':')
            return "${host.trim().lowercase()}:${port.trim().toInt()}"
        }

        /**
         * Pure validation shared by [doValidate]; kept free of Swing/EDT state so it is unit-testable.
         *
         * A local session needs neither address nor password: discovery resolves both, so nothing
         * typed here could be authoritative. A remote session authenticates with the password
         * printed by `opencode serve` and therefore requires a valid address and a non-blank value.
         *
         * @param local whether the dialog's "Local service" mode is selected
         * @param host the "hostname:port" text from the address field
         * @param password the raw server password
         * @return a [ValidationInfo] describing the first problem, or null when the input is usable
         */
        fun validateConnection(local: Boolean, host: String, password: String): ValidationInfo? =
            if (local) null else validateRemoteConnection(host, password)

        /** Validates a remote connection: address first, then the password. */
        private fun validateRemoteConnection(host: String, password: String): ValidationInfo? {
            validateAddress(host)?.let { return it }
            return validatePassword(password)
        }

        /** Validates the "hostname:port" address text. */
        private fun validateAddress(host: String): ValidationInfo? {
            val input = host.trim()

            if (input.isBlank()) {
                return ValidationInfo("Server address cannot be empty")
            }

            val parts = input.split(":")
            if (parts.size != 2) {
                return ValidationInfo("Invalid format. Expected: hostname:port")
            }

            val hostname = parts[0].trim()
            val portStr = parts[1].trim()

            if (hostname.isBlank()) {
                return ValidationInfo("Hostname cannot be empty")
            }
            if (!hostname.matches(Regex("[A-Za-z0-9._-]+"))) return ValidationInfo("Invalid hostname")

            val portNum = portStr.toIntOrNull()
            if (portNum == null || portNum < 1 || portNum > 65535) {
                return ValidationInfo("Port must be a number between 1 and 65535")
            }

            return null
        }

        /** Validates the server password, required only for remote hosts. */
        private fun validatePassword(password: String): ValidationInfo? =
            if (password.isBlank()) {
                ValidationInfo("Server password is required for remote hosts. It is printed by `opencode serve`.")
            } else {
                null
            }

        /**
         * Shows the dialog and returns the result.
         * @return ConnectionInfo if the user clicked Connect, null if cancelled
         */
        fun show(project: Project): ConnectionInfo? {
            val dialog = OpenCodeConnectDialog(project)
            return if (dialog.showAndGet()) {
                ConnectionInfo(
                    dialog.local, dialog.hostname, dialog.port, dialog.password,
                    dialog.useWebInterface, dialog.customBasePath,
                    dialog.remoteRootField.text.trim().takeIf { !dialog.local && it.isNotEmpty() }
                )
            } else {
                null
            }
        }
    }
}

/** The legacy address is never overwritten by a new connection, even when the keychain is locked. */
internal class EndpointPasswords(
    private val read: (String) -> String?,
    private val write: (String, String?) -> Unit
) {
    private val legacy = "OpenCodeV2/serverPassword"

    fun save(endpoint: String, value: String) = write("$legacy/$endpoint", value)

    fun load(endpoint: String, knownAddress: String?, encoded: String?, migrated: () -> Unit = {}): String? {
        read("$legacy/$endpoint")?.let { return it }
        if (knownAddress != endpoint) return null
        val password = read(legacy) ?: encoded?.let { String(Base64.getDecoder().decode(it), Charsets.UTF_8) }
            ?: return null
        save(endpoint, password)
        write(legacy, null)
        migrated()
        return password
    }
}
