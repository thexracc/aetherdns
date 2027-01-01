package app.aetherdns.native

import app.aetherdns.core.AetherErrorCode
import app.aetherdns.core.ErrorMapper
import app.aetherdns.core.NativeResult

class NativeEngineException(
    val code: AetherErrorCode,
    message: String,
) : RuntimeException(message)

/**
 * Ownership wrapper for one native engine handle. Call from `Dispatchers.IO`
 * in Android code; [close] is safe to call more than once.
 */
class NativeEngine private constructor(
    initialHandle: Long,
) : DnsEngine {
    private val lock = Any()
    private var handle: Long = initialHandle

    var lastStartResult: Int = NativeResult.OK
        private set

    override fun start(tunFd: Int): Int = synchronized(lock) {
        val current = handle
        check(current != 0L) { "engine is destroyed" }
        NativeBridge.nativeStart(current, tunFd).also { lastStartResult = it }
    }

    override fun stop() = synchronized(lock) {
        val current = handle
        if (current != 0L) {
            NativeBridge.nativeStop(current)
        }
    }

    /** Returns schema-1 stats JSON, or null when the handle is invalid. */
    override fun statsJson(): String? = synchronized(lock) {
        val current = handle
        if (current == 0L) null else NativeBridge.nativeGetStats(current).takeIf { it.isNotEmpty() }
    }

    override fun lastError(): String = synchronized(lock) {
        NativeBridge.nativeGetLastError(handle)
    }

    override fun onNetworkChanged() = synchronized(lock) {
        val current = handle
        if (current != 0L) {
            NativeBridge.nativeOnNetworkChanged(current)
        }
    }

    override fun close() {
        val current = synchronized(lock) {
            val existing = handle
            handle = 0L
            existing
        }
        if (current != 0L) {
            NativeBridge.nativeStop(current)
            NativeBridge.nativeDestroy(current)
        }
    }

    companion object {
        fun create(configJson: String, callbacks: NativeCallbacks): NativeEngine {
            val handle = NativeBridge.nativeCreate(configJson, callbacks)
            if (handle == 0L) {
                val message = NativeBridge.nativeGetLastError(0L)
                    .ifBlank { "nativeCreate failed without a diagnostic" }
                throw NativeEngineException(ErrorMapper.fromCreateError(message), message)
            }
            // The native handle holds a JVM GlobalRef to `callbacks` until destroy.
            return NativeEngine(handle)
        }
    }
}
