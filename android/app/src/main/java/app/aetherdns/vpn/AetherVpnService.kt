package app.aetherdns.vpn

import android.content.Intent
import android.net.VpnService
import app.aetherdns.AetherApp
import app.aetherdns.data.log.DiagnosticsLog
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Android VpnService host; all session work is serialized on one actor thread. */
class AetherVpnService : VpnService() {
    private lateinit var container: app.aetherdns.AppContainer
    private lateinit var executor: ExecutorService
    private lateinit var schedulerExecutor: ScheduledExecutorService
    private lateinit var orchestrator: ServiceOrchestrator
    private lateinit var notifier: AndroidVpnNotifier

    override fun onCreate() {
        super.onCreate()
        container = (application as AetherApp).container
        executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "aetherdns-vpn-service").apply { isDaemon = true }
        }
        schedulerExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "aetherdns-vpn-timer").apply { isDaemon = true }
        }
        notifier = AndroidVpnNotifier(this)
        notifier.createChannels()
        orchestrator = ServiceOrchestrator(
            controller = container.vpnController,
            configLoader = container.vpnConfigRepository,
            engineFactory = container.engineFactory,
            tunFactory = AndroidTunFactory(this),
            protector = { fd -> protect(fd) },
            notifier = notifier,
            networkMonitor = AndroidNetworkMonitor(this, container.log),
            registry = container.activeEngineRegistry,
            log = container.log,
            scheduler = ExecutorTimeoutScheduler(schedulerExecutor),
            post = { command -> executor.execute(command) },
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val configHash = intent?.getStringExtra(VpnServiceActions.EXTRA_CONFIG_HASH)
        val isStop = action == VpnServiceActions.ACTION_STOP
        when (action) {
            null, VpnServiceActions.ACTION_RESTORE -> submit { orchestrator.handleRestore() }
            VpnServiceActions.ACTION_START -> submit { orchestrator.handleStart(configHash) }
            VpnServiceActions.ACTION_STOP -> submit { orchestrator.handleStop() }
            VpnServiceActions.ACTION_RESTART -> submit { orchestrator.handleRestart(configHash) }
            else -> {
                log(DiagnosticsLog.LEVEL_WARN, "VPN_UNKNOWN_ACTION")
                return START_NOT_STICKY
            }
        }
        return if (isStop) START_NOT_STICKY else START_STICKY
    }

    override fun onRevoke() {
        submit { orchestrator.handleRevoke() }
        super.onRevoke()
    }

    override fun onDestroy() {
        if (::orchestrator.isInitialized) {
            submit { orchestrator.handleDestroy() }
        }
        if (::schedulerExecutor.isInitialized) {
            schedulerExecutor.shutdownNow()
        }
        if (::executor.isInitialized) {
            executor.shutdown()
            try {
                if (!executor.awaitTermination(CLEANUP_WAIT_MS, TimeUnit.MILLISECONDS)) {
                    log(DiagnosticsLog.LEVEL_WARN, "VPN_ACTOR_DRAIN_TIMEOUT")
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        super.onDestroy()
    }

    private fun submit(command: () -> Unit) {
        if (!::executor.isInitialized) return
        try {
            executor.execute {
                try {
                    command()
                } catch (error: Throwable) {
                    log(
                        DiagnosticsLog.LEVEL_ERROR,
                        "VPN_ACTOR_FAILED",
                        error.javaClass.simpleName,
                    )
                }
            }
        } catch (_: RejectedExecutionException) {
            log(DiagnosticsLog.LEVEL_WARN, "VPN_ACTOR_REJECTED")
        }
    }

    private fun log(level: Int, eventCode: String, message: String = "") {
        if (::container.isInitialized) {
            container.log.add(level, eventCode, message)
        }
    }

    private companion object {
        const val CLEANUP_WAIT_MS = 2_500L
    }
}
