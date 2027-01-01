package app.aetherdns.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import app.aetherdns.data.log.DiagnosticsLog

/** Default-network callback wrapper; registration is only active while connected. */
class AndroidNetworkMonitor(
    context: Context,
    private val log: DiagnosticsLog,
) : NetworkMonitor {
    private val connectivity: ConnectivityManager =
        context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var registered = false

    override fun register(
        onLost: () -> Unit,
        onAvailable: () -> Unit,
        onCapabilitiesChanged: () -> Unit,
    ) {
        if (registered) return
        val newCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) {
                onLost.invoke()
            }

            override fun onAvailable(network: Network) {
                onAvailable.invoke()
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                onCapabilitiesChanged.invoke()
            }
        }
        callback = newCallback
        connectivity.registerDefaultNetworkCallback(newCallback)
        registered = true
    }

    override fun unregister() {
        val current = callback
        callback = null
        if (!registered || current == null) {
            registered = false
            return
        }
        registered = false
        try {
            connectivity.unregisterNetworkCallback(current)
        } catch (error: Exception) {
            log.add(
                DiagnosticsLog.LEVEL_WARN,
                "NETWORK_UNREGISTER_FAILED",
                error.javaClass.simpleName,
            )
        }
    }
}
