package com.zhucanle.opencodev2.ide.util

/** The host owns files, the shell owns cd, and the service owns HTTP and SSE paths. */
internal class WorkspacePaths(local: String, remote: String? = null) {
    val localRoot = PathUtil.toSystemIndependentPath(local)
    val serviceRoot = PathUtil.toOpenCodeServerPath(remote ?: local)
    private val mapped = remote != null

    fun terminalRoot(shell: OpenCodeCommand.Shell): String {
        require(!localRoot.startsWith("//") || shell == OpenCodeCommand.Shell.POWERSHELL) {
            "This terminal cannot use a UNC working directory. Map a drive or connect to a remote server."
        }
        return if (shell == OpenCodeCommand.Shell.WSL) wslPath(localRoot) else localRoot
    }

    fun reference(file: String): String = PathUtil.relativizeToProject(localRoot, file)

    /** Only translate absolute service paths under the configured root. Never rebase an escape. */
    fun serviceFile(file: String): String? {
        // Downstream VFS and review keys normalize backslashes. A POSIX literal would alias
        // another file, even when the IDE and service use the same local root.
        if ('\\' in file && !windows(serviceRoot)) return null
        val path = if (windows(serviceRoot)) PathUtil.toOpenCodeServerPath(file) else file
        if (!mapped) {
            val local = descendant(serviceRoot, path)?.trimStart('/') ?: path
            return PathUtil.reviewKey(localRoot, local)
        }
        val relative = when {
            path.startsWith('/') || drive.containsMatchIn(path) -> descendant(serviceRoot, path) ?: return null
            else -> path
        }
        val parts = relative.split('/')
        if (parts.any { it == ".." || it.isEmpty() } || parts.last() == ".") return null
        return parts.filterNot { it == "." }.joinToString("/").takeUnless { drivePrefix.containsMatchIn(it) }
    }

    fun localLink(file: String): String? {
        val path = PathUtil.toSystemIndependentPath(file)
        if (drive.containsMatchIn(localRoot)) {
            val drivePath = wslPath(localRoot).removePrefix("/mnt")
            val suffix = listOf("/mnt", "/cygdrive", "").firstNotNullOfOrNull { descendant(it + drivePath, path) }
            if (suffix != null && ".." !in suffix.split('/')) return "${localRoot.trimEnd('/')}/$suffix"
        }
        return PathUtil.resolveLiteralPath(localRoot, path)
    }

    companion object {
        private val drivePrefix = Regex("^[A-Za-z]:")
        private val drive = Regex("^[A-Za-z]:/")
        private fun windows(path: String) = drive.containsMatchIn(path) || path.startsWith("//")

        fun absolute(path: String): Boolean {
            val value = PathUtil.toOpenCodeServerPath(path)
            if ('\\' in path && !windows(value)) return false
            return (value.startsWith('/') || drive.containsMatchIn(value)) &&
                value.split('/').none { it == ".." || it == "." } &&
                (!value.startsWith("//") || Regex("^//[^/]+/[^/]+").containsMatchIn(value))
        }

        fun wslPath(path: String): String {
            require(drive.containsMatchIn(path)) {
                "WSL requires a Windows drive path. Install the Windows CLI and use a drive mounted under /mnt."
            }
            return "/mnt/${path.first().lowercaseChar()}${path.drop(2)}"
        }

        private fun descendant(root: String, path: String): String? {
            val prefix = "${root.trimEnd('/')}/"
            return path.takeIf { it.startsWith(prefix, ignoreCase = windows(root)) }?.drop(prefix.length)
        }

        fun sameServiceDirectory(a: String, b: String, local: Boolean = false): Boolean {
            val service = PathUtil.toOpenCodeServerPath(b)
            if (!windows(service) && ('\\' in a || '\\' in b)) return false
            if (local) return PathUtil.sameDirectory(a, b)
            val left = PathUtil.toOpenCodeServerPath(a).trimEnd('/')
            return left.equals(service.trimEnd('/'), ignoreCase = windows(service))
        }
    }
}
