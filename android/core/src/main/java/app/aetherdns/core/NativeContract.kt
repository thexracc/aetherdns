package app.aetherdns.core

/** Frozen native status/result codes (0..=9). */
object NativeResult {
    const val OK: Int = 0
    const val INVALID_CONFIG: Int = 1
    const val ALREADY_RUNNING: Int = 2
    const val NOT_RUNNING: Int = 3
    const val TUN_IO: Int = 4
    const val RUNTIME: Int = 5
    const val PANIC: Int = 6
    const val PROTECT_FAILED: Int = 7
    const val RESOURCE_EXHAUSTED: Int = 8
    const val UNSUPPORTED: Int = 9
}

/** Frozen engine state codes (0..=5) and canonical names. */
enum class EngineState(val code: Int, val wireName: String) {
    CREATED(0, "CREATED"),
    STARTING(1, "STARTING"),
    READY(2, "READY"),
    DEGRADED(3, "DEGRADED"),
    STOPPED(4, "STOPPED"),
    FATAL(5, "FATAL");

    companion object {
        fun fromCode(code: Int): EngineState? = entries.firstOrNull { it.code == code }

        fun fromWireName(name: String): EngineState? = entries.firstOrNull { it.wireName == name }
    }
}

/** User-facing error categories from architecture §4. */
enum class AetherErrorCode {
    PERMISSION_DENIED,
    CONFIG_INVALID,
    ENGINE_START_FAILED,
    TUN_ESTABLISH_FAILED,
    PROTECT_FAILED,
    UPSTREAM_UNAVAILABLE,
    UPSTREAM_TLS,
    RESOURCE_EXHAUSTED,
    INTERNAL,
}

data class AetherError(
    val code: AetherErrorCode,
    val detail: String? = null,
)

/** Maps native result codes and error prefixes into stable UI error codes. */
object ErrorMapper {
    fun fromNativeResult(code: Int): AetherErrorCode? = when (code) {
        NativeResult.OK,
        NativeResult.ALREADY_RUNNING,
        NativeResult.NOT_RUNNING -> null

        NativeResult.INVALID_CONFIG,
        NativeResult.UNSUPPORTED -> AetherErrorCode.CONFIG_INVALID
        NativeResult.TUN_IO -> AetherErrorCode.TUN_ESTABLISH_FAILED
        NativeResult.RUNTIME -> AetherErrorCode.ENGINE_START_FAILED
        NativeResult.PANIC -> AetherErrorCode.INTERNAL
        NativeResult.PROTECT_FAILED -> AetherErrorCode.PROTECT_FAILED
        NativeResult.RESOURCE_EXHAUSTED -> AetherErrorCode.RESOURCE_EXHAUSTED
        else -> AetherErrorCode.INTERNAL
    }

    fun fromCreateError(message: String): AetherErrorCode = when {
        message.startsWith("INVALID_CONFIG:") -> AetherErrorCode.CONFIG_INVALID
        message.startsWith("PANIC:") -> AetherErrorCode.INTERNAL
        else -> AetherErrorCode.INTERNAL
    }

    fun fromException(error: Throwable): AetherErrorCode = when (error) {
        is SecurityException -> AetherErrorCode.PERMISSION_DENIED
        is IllegalArgumentException -> AetherErrorCode.CONFIG_INVALID
        else -> AetherErrorCode.INTERNAL
    }

    /** Maps a native last_error string (prefix + redacted detail) to a UI error. */
    fun fromNativeMessage(message: String?): AetherError {
        val clean = sanitizeDetail(message)
        val code = when {
            clean == null -> AetherErrorCode.INTERNAL
            clean.startsWith("INVALID_CONFIG:") -> AetherErrorCode.CONFIG_INVALID
            clean.startsWith("UNSUPPORTED:") -> AetherErrorCode.CONFIG_INVALID
            clean.startsWith("TUN_IO:") -> AetherErrorCode.TUN_ESTABLISH_FAILED
            clean.startsWith("PROTECT_FAILED:") -> AetherErrorCode.PROTECT_FAILED
            clean.startsWith("RESOURCE_EXHAUSTED:") -> AetherErrorCode.RESOURCE_EXHAUSTED
            clean.startsWith("RUNTIME:") -> AetherErrorCode.ENGINE_START_FAILED
            else -> AetherErrorCode.INTERNAL
        }
        return AetherError(code, clean)
    }

    /**
     * Redacts userinfo and query values from technical details and bounds the
     * length. Never pass raw stack traces or user-entered qnames here.
     */
    fun sanitizeDetail(detail: String?): String? {
        if (detail == null) return null
        var redacted = detail.replace(Regex("(?i)([a-z][a-z0-9+.-]*://)([^/@\\s]+)@"), "$1***@")
        redacted = redacted.replace(Regex("([?&][^=&\\s]+)=([^&\\s]*)"), "$1=***")
        redacted = redacted.replace(Regex("[\\r\\n\\t]+"), " ").trim()
        if (redacted.length > 256) redacted = redacted.take(256)
        return redacted.takeIf { it.isNotEmpty() }
    }
}
