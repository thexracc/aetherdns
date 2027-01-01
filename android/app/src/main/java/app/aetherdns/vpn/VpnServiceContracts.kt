package app.aetherdns.vpn

import app.aetherdns.core.AetherError
import app.aetherdns.core.ConfigSnapshotResult
import app.aetherdns.core.VpnConfigSnapshot

/** Creates the owned Android TUN descriptor for one session. */
fun interface TunFactory {
    fun establish(ipv6: Boolean): TunHandle
}

/** Narrow notification/foreground-service surface used by the orchestrator. */
interface VpnNotifier {
    fun startConnecting()
    fun updateConnected(resolverName: String)
    fun updateWaitingForNetwork()
    fun notifyError()
    fun stopForeground()
    fun stopSelf()
}

/** Injectable default-network monitor. */
interface NetworkMonitor {
    fun register(
        onLost: () -> Unit,
        onAvailable: () -> Unit,
        onCapabilitiesChanged: () -> Unit,
    )

    fun unregister()
}

/** Loads and validates the immutable snapshot for one session. */
interface VpnConfigLoader {
    fun loadStart(expectedHash: String?): ConfigSnapshotResult
    fun loadRestore(): RestoreLoadResult
}

sealed interface RestoreLoadResult {
    data object NotDesired : RestoreLoadResult
    data class Ready(val snapshot: VpnConfigSnapshot) : RestoreLoadResult
    data class Invalid(val error: AetherError) : RestoreLoadResult
}
