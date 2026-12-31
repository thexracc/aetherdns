package app.aetherdns.native

/**
 * The only callback surface from Rust to Kotlin (3 methods, frozen in M0).
 */
interface NativeCallbacks {
    /** Called from Rust socket threads before connect; must return quickly. */
    fun protectSocket(fd: Int): Boolean

    /** Engine state 0..5: Created, Starting, Ready, Degraded, Stopped, Fatal. */
    fun onState(state: Int)

    /** Short event log; never contains qnames by default. */
    fun onLog(level: Int, eventCode: String, message: String)
}
