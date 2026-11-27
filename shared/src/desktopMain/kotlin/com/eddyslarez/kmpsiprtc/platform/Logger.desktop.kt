package com.eddyslarez.kmpsiprtc.platform

actual fun getPlatformLogger(): Logger = DesktopLogger()

/**
 * Consola (stdout, como la versión original) filtrada por [SipLogConfig.minLevel];
 * [LibraryLogBridge] por [SipLogConfig.bridgeMinLevel]. Todo pasa por [LogRedactor] antes de salir.
 */
class DesktopLogger : Logger {
    override fun d(tag: String, message: () -> String) = emit(SipLogLevel.DEBUG, "DEBUG", tag, message)

    override fun i(tag: String, message: () -> String) = emit(SipLogLevel.INFO, "INFO", tag, message)

    override fun w(tag: String, message: () -> String) = emit(SipLogLevel.WARN, "WARN", tag, message)

    override fun e(tag: String, message: () -> String) = emit(SipLogLevel.ERROR, "ERROR", tag, message)

    private fun emit(level: SipLogLevel, label: String, tag: String, message: () -> String) {
        val toConsole = SipLogConfig.isEnabled(level)
        val toBridge = SipLogConfig.isBridgeEnabled(level) && LibraryLogBridge.hasSinks()
        if (!toConsole && !toBridge) return
        val raw = message()
        val consoleFull = SipLogConfig.logFullSipMessages
        val consoleMsg = if (toConsole) LogRedactor.redact(raw, consoleFull) else null
        if (consoleMsg != null) println("${label.padEnd(5)} [$tag]: $consoleMsg")
        if (toBridge) {
            val bridgeFull = SipLogConfig.bridgeFullSipMessages
            val bridgeMsg = consoleMsg?.takeIf { consoleFull == bridgeFull } ?: LogRedactor.redact(raw, bridgeFull)
            LibraryLogBridge.onLog(label, tag, bridgeMsg)
        }
    }
}
