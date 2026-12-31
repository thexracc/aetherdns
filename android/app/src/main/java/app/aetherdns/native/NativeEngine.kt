package app.aetherdns.native

import app.aetherdns.core.AetherErrorCode
import app.aetherdns.core.ErrorMapper
import app.aetherdns.core.NativeResult
import java.io.Closeable

class NativeEngineException(
    val code: AetherErrorCode,
    message: String,
) : RuntimeException(message)

/**
 * Ownership wrapper for one native engine handle. Call from `Dispatchers.IO`
 * in Android code; [close] is safe to call more than once.
 */
class NativeEngine private constructor(
    private var handle: Long,
) : Closeable {
    var lastStartResult: Int = NativeResult.OK
        private set

    fun start(tunFd: Int): Int {
        check(handle != 0L) { "engine is destroyed" }
        val result = NativeBridge.nativeStart(handle, tunFd)
        lastStartResult = result
        return result
    }

    fun stop() {
        if (handle != 0L) {
            NativeBridge.nativeStop(handle)
        }
    }

    /** Returns schema-1 stats JSON, or null when the handle is invalid. */
    fun statsJson(): String? {
        if (handle == 0L) return null
        return NativeBridge.nativeGetStats(handle).takeIf { it.isNotEmpty() }
    }

    fun lastError(): String {
        if (handle == 0L) return NativeBridge.nativeGetLastError(0L)
        return NativeBridge.nativeGetLastError(handle)
    }

    fun onNetworkChanged() {
        if (handle != 0L) {
            NativeBridge.nativeOnNetworkChanged(handle)
        }
    }

    override fun close() {
        val current = handle
        if (current != 0L) {
            handle = 0L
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
