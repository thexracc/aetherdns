package app.aetherdns.native

/**
 * Frozen 7-function JNI bridge to `libaetherdns_core.so` (`aetherdns-ffi`).
 *
 * `nativeCreate` returns a positive generational handle on success, or 0 on
 * failure. After a 0 result, call `nativeGetLastError(0L)` to read the
 * path-qualified error (for example `INVALID_CONFIG: ...`).
 */
object NativeBridge {
    init {
        System.loadLibrary("aetherdns_core")
    }

    external fun nativeCreate(configJson: String, callbacks: NativeCallbacks): Long
    external fun nativeStart(handle: Long, tunFd: Int): Int
    external fun nativeStop(handle: Long)
    external fun nativeDestroy(handle: Long)
    external fun nativeGetStats(handle: Long): String
    external fun nativeGetLastError(handle: Long): String
    external fun nativeOnNetworkChanged(handle: Long)
}
