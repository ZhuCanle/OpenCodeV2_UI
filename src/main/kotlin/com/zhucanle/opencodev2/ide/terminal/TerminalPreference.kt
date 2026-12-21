package com.zhucanle.opencodev2.ide.terminal

internal enum class TerminalEngineChoice { CLASSIC, REWORKED, UNAVAILABLE }

internal enum class TerminalFallback { PREFERENCE_UNAVAILABLE, API_UNAVAILABLE, CREATION_FAILED }

internal data class TerminalStatus(
    val configured: TerminalEngineChoice,
    val actual: TerminalEngineChoice,
    val fallback: TerminalFallback? = null
)

internal object TerminalPreference {
    // Read the live provider on each open: IDEA omits its default engine from persisted settings.
    fun current(loader: ClassLoader = javaClass.classLoader): TerminalEngineChoice = try {
        val provider = loader.loadClass("org.jetbrains.plugins.terminal.TerminalOptionsProvider")
        val options = provider.getMethod("getInstance").invoke(null)
        when ((provider.getMethod("getTerminalEngine").invoke(options) as? Enum<*>)?.name) {
            "CLASSIC" -> TerminalEngineChoice.CLASSIC
            "REWORKED" -> TerminalEngineChoice.REWORKED
            else -> TerminalEngineChoice.UNAVAILABLE
        }
    } catch (_: ReflectiveOperationException) {
        TerminalEngineChoice.UNAVAILABLE
    } catch (_: LinkageError) {
        TerminalEngineChoice.UNAVAILABLE
    }
}
