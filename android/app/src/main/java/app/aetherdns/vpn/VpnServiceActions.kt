package app.aetherdns.vpn

import android.content.Context
import android.content.Intent

/** Explicit service-internal intent actions and extras. */
object VpnServiceActions {
    const val ACTION_START = "app.aetherdns.vpn.action.START"
    const val ACTION_STOP = "app.aetherdns.vpn.action.STOP"
    const val ACTION_RESTART = "app.aetherdns.vpn.action.RESTART"
    const val ACTION_RESTORE = "app.aetherdns.vpn.action.RESTORE"
    const val EXTRA_CONFIG_HASH = "config_hash"

    fun startIntent(context: Context, configHash: String): Intent =
        Intent(context, AetherVpnService::class.java)
            .setAction(ACTION_START)
            .putExtra(EXTRA_CONFIG_HASH, configHash)

    fun stopIntent(context: Context): Intent =
        Intent(context, AetherVpnService::class.java)
            .setAction(ACTION_STOP)

    fun restartIntent(context: Context, configHash: String): Intent =
        Intent(context, AetherVpnService::class.java)
            .setAction(ACTION_RESTART)
            .putExtra(EXTRA_CONFIG_HASH, configHash)

    fun restoreIntent(context: Context): Intent =
        Intent(context, AetherVpnService::class.java)
            .setAction(ACTION_RESTORE)
}
