package app.aetherdns.vpn

import android.app.ForegroundServiceStartNotAllowedException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import app.aetherdns.AetherApp
import app.aetherdns.core.DesiredVpnState
import app.aetherdns.data.log.DiagnosticsLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Pure gating rules for boot/package-replaced restore, kept JVM-testable. */
object BootRestorePolicy {
    private val allowedActions = setOf(
        "android.intent.action.BOOT_COMPLETED",
        "android.intent.action.MY_PACKAGE_REPLACED",
    )

    fun isAllowedAction(action: String?): Boolean = action in allowedActions

    fun shouldAttempt(
        action: String?,
        autoStartOnBoot: Boolean?,
        desired: DesiredVpnState,
    ): Boolean = isAllowedAction(action) && autoStartOnBoot == true && desired.desired
}

/**
 * Non-exported boot/replace receiver. Only starts the service after checking
 * the user's auto-start preference, persisted desired state, and a validated
 * config snapshot; it never invents a default resolver.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (!BootRestorePolicy.isAllowedAction(action)) return
        val appContext = context.applicationContext
        val container = (appContext as? AetherApp)?.container ?: return
        val pendingResult = goAsync()
        container.applicationScope.launch(Dispatchers.IO) {
            try {
                handleRestoreBroadcast(appContext, action, container)
            } catch (error: Throwable) {
                container.log.add(
                    DiagnosticsLog.LEVEL_ERROR,
                    "BOOT_RESTORE_FAILED",
                    error.javaClass.simpleName,
                )
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun handleRestoreBroadcast(
        context: Context,
        action: String?,
        container: app.aetherdns.AppContainer,
    ) {
        val log = container.log
        val desired = container.desiredState.read()
        val autoStart = container.vpnConfigRepository.autoStartOnBoot()
        if (!BootRestorePolicy.shouldAttempt(action, autoStart, desired)) {
            log.add(DiagnosticsLog.LEVEL_INFO, "BOOT_RESTORE_SKIPPED")
            return
        }

        when (val loaded = container.vpnConfigRepository.loadRestore()) {
            RestoreLoadResult.NotDesired -> {
                log.add(DiagnosticsLog.LEVEL_INFO, "BOOT_RESTORE_NOT_DESIRED")
            }

            is RestoreLoadResult.Invalid -> {
                log.add(DiagnosticsLog.LEVEL_ERROR, "BOOT_RESTORE_INVALID")
                container.vpnController.reportError(loaded.error)
            }

            is RestoreLoadResult.Ready -> startRestore(context, log)
        }
    }

    private fun startRestore(context: Context, log: DiagnosticsLog) {
        try {
            ContextCompat.startForegroundService(context, VpnServiceActions.restoreIntent(context))
            log.add(DiagnosticsLog.LEVEL_INFO, "BOOT_RESTORE_REQUESTED")
        } catch (error: ForegroundServiceStartNotAllowedException) {
            // Background FGS start is best-effort; keep desired state so the
            // in-app Restore action can still start it in the foreground.
            log.add(
                DiagnosticsLog.LEVEL_WARN,
                "BOOT_RESTORE_NOT_ALLOWED",
                error.javaClass.simpleName,
            )
        } catch (error: SecurityException) {
            log.add(
                DiagnosticsLog.LEVEL_WARN,
                "BOOT_RESTORE_DENIED",
                error.javaClass.simpleName,
            )
        } catch (error: RuntimeException) {
            log.add(
                DiagnosticsLog.LEVEL_WARN,
                "BOOT_RESTORE_FAILED",
                error.javaClass.simpleName,
            )
        }
    }
}
