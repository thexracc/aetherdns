package app.aetherdns.vpn

import android.content.Context
import androidx.core.content.ContextCompat
import app.aetherdns.core.VpnServiceGateway

/** Sends explicit commands to [AetherVpnService]; no packet work happens here. */
class AndroidVpnServiceGateway(context: Context) : VpnServiceGateway {
    private val appContext = context.applicationContext

    override fun start(configHash: String) {
        ContextCompat.startForegroundService(
            appContext,
            VpnServiceActions.startIntent(appContext, configHash),
        )
    }

    override fun stop() {
        appContext.startService(VpnServiceActions.stopIntent(appContext))
    }

    override fun restart(configHash: String) {
        ContextCompat.startForegroundService(
            appContext,
            VpnServiceActions.restartIntent(appContext, configHash),
        )
    }

    override fun restore() {
        ContextCompat.startForegroundService(
            appContext,
            VpnServiceActions.restoreIntent(appContext),
        )
    }
}

/** Adapts the persisted shared-preferences snapshot to the core seam. */
class StoreBackedDesiredStatePersistence(
    private val store: app.aetherdns.data.DesiredStateStore,
) : app.aetherdns.core.VpnDesiredStatePersistence {
    override fun read(): app.aetherdns.core.DesiredVpnState = store.read()

    override fun write(state: app.aetherdns.core.DesiredVpnState) = store.write(state)
}
