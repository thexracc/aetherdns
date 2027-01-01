package app.aetherdns.vpn

import app.aetherdns.core.AetherError
import app.aetherdns.core.AetherErrorCode
import app.aetherdns.core.ConfigSnapshotResult
import app.aetherdns.core.EngineState
import app.aetherdns.core.ErrorMapper
import app.aetherdns.core.NativeResult
import app.aetherdns.core.VpnConfigSnapshot
import app.aetherdns.core.VpnController
import app.aetherdns.core.VpnState
import app.aetherdns.data.log.DiagnosticsLog
import app.aetherdns.native.DnsEngine
import app.aetherdns.native.EngineFactory
import app.aetherdns.native.NativeCallbacks
import app.aetherdns.native.NativeEngineException

/**
 * Serialized owner of the Android VPN session: TUN descriptor, native engine,
 * foreground notification state, and network-callback registration. Every
 * public method and every engine callback is expected to run through the same
 * single-threaded service actor; callbacks are only enqueued and drained there.
 */
class ServiceOrchestrator(
    private val controller: VpnController,
    private val configLoader: VpnConfigLoader,
    private val engineFactory: EngineFactory,
    private val tunFactory: TunFactory,
    private val protector: (Int) -> Boolean,
    private val notifier: VpnNotifier,
    private val networkMonitor: NetworkMonitor,
    private val registry: ActiveEngineRegistry,
    private val log: DiagnosticsLog,
    private val scheduler: TimeoutScheduler,
    private val post: (() -> Unit) -> Unit,
    private val readyTimeoutMs: Long = 5_000L,
    private val networkRecoveryTimeoutMs: Long = 30_000L,
) {
    private class Session(
        val token: Long,
        val generation: Long,
        val snapshot: VpnConfigSnapshot,
    ) {
        var tun: TunHandle? = null
        var engine: DnsEngine? = null
        var readyTimeout: ScheduledTask? = null
        var recoveryTimeout: ScheduledTask? = null
        var networkRegistered: Boolean = false
        var active: Boolean = true
    }

    private sealed interface EngineEvent {
        val token: Long

        data class State(override val token: Long, val state: Int) : EngineEvent
        data class Log(
            override val token: Long,
            val level: Int,
            val eventCode: String,
            val message: String,
        ) : EngineEvent
    }

    private val eventLock = Any()
    private val pendingEvents = ArrayDeque<EngineEvent>()
    private var draining = false

    private var session: Session? = null
    private var nextToken = 0L
    private var stopSelfIssued = false
    private var foregroundStarted = false
    @Volatile
    private var destroyed = false

    fun handleStart(configHash: String?) {
        destroyed = false
        stopSelfIssued = false
        if (configHash == null) {
            ensureForegroundStarted()
            failBeforeStart(AetherError(AetherErrorCode.CONFIG_INVALID))
            return
        }
        if (controller.activeConfigHash() != configHash) {
            log.add(DiagnosticsLog.LEVEL_WARN, "VPN_STALE_COMMAND")
            handleStaleCommand()
            return
        }
        if (canNoOp(configHash)) {
            updateConnectedNotification()
            return
        }
        if (!beginForeground()) {
            failBeforeStart(AetherError(AetherErrorCode.ENGINE_START_FAILED))
            return
        }
        when (val result = configLoader.loadStart(configHash)) {
            is ConfigSnapshotResult.Invalid -> failBeforeStart(result.error)
            is ConfigSnapshotResult.Ready -> startSnapshot(result.snapshot, restart = false)
        }
    }

    fun handleRestart(configHash: String?) {
        destroyed = false
        stopSelfIssued = false
        if (configHash == null) {
            ensureForegroundStarted()
            failBeforeStart(AetherError(AetherErrorCode.CONFIG_INVALID))
            return
        }
        if (controller.activeConfigHash() != configHash) {
            log.add(DiagnosticsLog.LEVEL_WARN, "VPN_STALE_COMMAND")
            handleStaleCommand()
            return
        }
        if (canNoOp(configHash)) {
            updateConnectedNotification()
            return
        }
        if (!beginForeground()) {
            failBeforeStart(AetherError(AetherErrorCode.ENGINE_START_FAILED))
            return
        }
        when (val result = configLoader.loadStart(configHash)) {
            is ConfigSnapshotResult.Invalid -> failBeforeStart(result.error)
            is ConfigSnapshotResult.Ready -> startSnapshot(result.snapshot, restart = true)
        }
    }

    fun handleRestore() {
        destroyed = false
        stopSelfIssued = false
        val foregroundOk = ensureForegroundStarted()
        when (val loaded = configLoader.loadRestore()) {
            RestoreLoadResult.NotDesired -> {
                stopSelfIssued = false
                val generation = controller.requestStopFromService()
                teardownActiveSession()
                if (generation != null) {
                    controller.onStopped(generation)
                }
                stopForegroundSafely()
                requestStopSelfOnce()
            }

            is RestoreLoadResult.Invalid -> {
                stopSelfIssued = false
                val error = if (foregroundOk) {
                    loaded.error
                } else {
                    AetherError(AetherErrorCode.ENGINE_START_FAILED)
                }
                failBeforeStart(error)
            }

            is RestoreLoadResult.Ready -> {
                if (canNoOp(loaded.snapshot.configHash)) {
                    updateConnectedNotification()
                    return
                }
                stopSelfIssued = false
                if (!foregroundOk) {
                    failBeforeStart(AetherError(AetherErrorCode.ENGINE_START_FAILED))
                    return
                }
                startSnapshot(loaded.snapshot, restart = false)
            }
        }
    }

    fun handleStop() {
        val generation = controller.requestStopFromService()
        teardownActiveSession()
        if (generation != null) {
            controller.onStopped(generation)
        }
        log.add(DiagnosticsLog.LEVEL_INFO, "VPN_STOPPED")
        stopForegroundSafely()
        requestStopSelfOnce()
    }

    fun handleRevoke() {
        val state = controller.currentState
        val generation = when (state) {
            is VpnState.Starting -> state.generation
            is VpnState.Connected -> state.generation
            is VpnState.Reconnecting -> state.generation
            is VpnState.Stopping -> state.generation
            else -> null
        }
        teardownActiveSession()
        controller.onRevoked(generation)
        log.add(DiagnosticsLog.LEVEL_WARN, "VPN_REVOKED")
        stopForegroundSafely()
        requestStopSelfOnce()
    }

    fun handleDestroy() {
        destroyed = true
        synchronized(eventLock) {
            pendingEvents.clear()
        }
        val previous = session
        val state = controller.currentState
        teardownActiveSession()
        when (state) {
            is VpnState.Stopping -> controller.onStopped(state.generation)
            is VpnState.Starting,
            is VpnState.Connected,
            is VpnState.Reconnecting -> controller.onServiceError(
                AetherError(AetherErrorCode.INTERNAL, "service destroyed"),
            )

            else -> Unit
        }
        stopForegroundSafely()
        if (previous != null) {
            log.add(DiagnosticsLog.LEVEL_INFO, "VPN_SERVICE_DESTROYED")
        }
    }

    private fun canNoOp(configHash: String?): Boolean {
        val active = session ?: return false
        if (!active.active || configHash == null) return false
        if (configHash != active.snapshot.configHash) return false
        val state = controller.currentState
        return state is VpnState.Starting ||
            state is VpnState.Connected ||
            state is VpnState.Reconnecting
    }

    private fun beginForeground(): Boolean {
        return try {
            notifier.startConnecting()
            foregroundStarted = true
            log.add(DiagnosticsLog.LEVEL_INFO, "VPN_FOREGROUND_STARTED")
            true
        } catch (error: Throwable) {
            log.add(
                DiagnosticsLog.LEVEL_ERROR,
                "VPN_FOREGROUND_FAILED",
                error.javaClass.simpleName,
            )
            false
        }
    }

    private fun ensureForegroundStarted(): Boolean =
        if (foregroundStarted) true else beginForeground()

    private fun stopForegroundSafely() {
        foregroundStarted = false
        try {
            notifier.stopForeground()
        } catch (_: Throwable) {
            // Foreground cleanup is best-effort during teardown.
        }
    }

    /**
     * A stale start/restart intent may still carry the platform's
     * startForegroundService obligation. Do not stop self while another
     * session or queued start is active; otherwise satisfy the obligation and
     * stop cleanly.
     */
    private fun handleStaleCommand() {
        if (foregroundStarted) return
        val state = controller.currentState
        if (session != null ||
            state is VpnState.Starting ||
            state is VpnState.Connected ||
            state is VpnState.Reconnecting
        ) {
            return
        }
        if (beginForeground()) {
            stopForegroundSafely()
        }
        requestStopSelfOnce()
    }

    private fun failBeforeStart(error: AetherError) {
        teardownActiveSession()
        controller.onServiceError(error)
        log.add(DiagnosticsLog.LEVEL_ERROR, "VPN_START_REJECTED", error.code.name)
        try {
            notifier.notifyError()
        } catch (_: Throwable) {
            // Best-effort visible failure.
        }
        stopForegroundSafely()
        requestStopSelfOnce()
    }

    private fun startSnapshot(snapshot: VpnConfigSnapshot, restart: Boolean) {
        val state = controller.prepareServiceStart(snapshot.toConnectSpec(), restart)
        val starting = state as? VpnState.Starting
        if (starting == null) {
            teardownActiveSession()
            if (state is VpnState.Stopping) {
                controller.onStopped(state.generation)
            }
            stopForegroundSafely()
            requestStopSelfOnce()
            return
        }
        val generation = starting.generation
        teardownActiveSession()
        val token = ++nextToken
        val active = Session(token, generation, snapshot)
        session = active
        log.add(DiagnosticsLog.LEVEL_INFO, "VPN_STARTING", snapshot.activeResolverId)

        val tun = try {
            tunFactory.establish(snapshot.ipv6)
        } catch (error: Throwable) {
            failSession(
                active,
                AetherError(
                    AetherErrorCode.TUN_ESTABLISH_FAILED,
                    ErrorMapper.sanitizeDetail(error.message ?: error.javaClass.simpleName),
                ),
            )
            return
        }
        active.tun = tun
        controller.onTunEstablished(generation)

        val callbacks = callbacksFor(token)
        val engine = try {
            engineFactory.create(snapshot.configJson, callbacks)
        } catch (error: NativeEngineException) {
            failSession(
                active,
                AetherError(error.code, ErrorMapper.sanitizeDetail(error.message)),
            )
            return
        } catch (error: Throwable) {
            failSession(
                active,
                AetherError(
                    ErrorMapper.fromException(error),
                    ErrorMapper.sanitizeDetail(error.message ?: error.javaClass.simpleName),
                ),
            )
            return
        }
        active.engine = engine
        registry.set(engine)
        active.readyTimeout = scheduler.schedule(readyTimeoutMs) {
            postSafely { handleReadyTimeout(token) }
        }

        val startCode = try {
            engine.start(tun.fd)
        } catch (error: NativeEngineException) {
            failSession(
                active,
                AetherError(error.code, ErrorMapper.sanitizeDetail(error.message)),
            )
            return
        } catch (error: Throwable) {
            failSession(
                active,
                AetherError(
                    ErrorMapper.fromException(error),
                    ErrorMapper.sanitizeDetail(error.message ?: error.javaClass.simpleName),
                ),
            )
            return
        }
        if (startCode != NativeResult.OK && startCode != NativeResult.ALREADY_RUNNING) {
            val code = ErrorMapper.fromNativeResult(startCode) ?: AetherErrorCode.INTERNAL
            val detail = try {
                engine.lastError()
            } catch (_: Throwable) {
                null
            }
            val message = ErrorMapper.sanitizeDetail(detail)
            failSession(active, AetherError(code, message))
        }
    }

    private fun failSession(active: Session, error: AetherError) {
        if (!active.active || session !== active) return
        active.active = false
        session = null
        controller.onStartFailed(active.generation, error)
        cancelTimeouts(active)
        unregisterNetwork(active)
        closeEngine(active)
        closeTun(active)
        log.add(DiagnosticsLog.LEVEL_ERROR, "VPN_START_FAILED", error.code.name)
        try {
            notifier.notifyError()
        } catch (_: Throwable) {
            // Best-effort visible failure.
        }
        stopForegroundSafely()
        requestStopSelfOnce()
    }

    private fun teardownActiveSession() {
        val active = session ?: return
        session = null
        active.active = false
        cancelTimeouts(active)
        unregisterNetwork(active)
        closeEngine(active)
        closeTun(active)
    }

    private fun cancelTimeouts(active: Session) {
        active.readyTimeout?.cancel()
        active.readyTimeout = null
        active.recoveryTimeout?.cancel()
        active.recoveryTimeout = null
    }

    private fun closeEngine(active: Session) {
        val engine = active.engine
        active.engine = null
        registry.set(null)
        if (engine == null) return
        try {
            engine.close()
        } catch (error: Throwable) {
            log.add(
                DiagnosticsLog.LEVEL_WARN,
                "ENGINE_CLOSE_FAILED",
                error.javaClass.simpleName,
            )
        }
    }

    private fun closeTun(active: Session) {
        val tun = active.tun ?: return
        active.tun = null
        try {
            tun.close()
        } catch (error: Throwable) {
            log.add(
                DiagnosticsLog.LEVEL_WARN,
                "TUN_CLOSE_FAILED",
                error.javaClass.simpleName,
            )
        }
    }

    private fun unregisterNetwork(active: Session) {
        if (!active.networkRegistered) return
        active.networkRegistered = false
        try {
            networkMonitor.unregister()
        } catch (error: Throwable) {
            log.add(
                DiagnosticsLog.LEVEL_WARN,
                "NETWORK_UNREGISTER_FAILED",
                error.javaClass.simpleName,
            )
        }
    }

    private fun callbacksFor(token: Long): NativeCallbacks = object : NativeCallbacks {
        override fun protectSocket(fd: Int): Boolean = try {
            protector(fd)
        } catch (_: Throwable) {
            false
        }

        override fun onState(state: Int) {
            enqueue(EngineEvent.State(token, state))
        }

        override fun onLog(level: Int, eventCode: String, message: String) {
            enqueue(EngineEvent.Log(token, level, eventCode, message))
        }
    }

    private fun enqueue(event: EngineEvent) {
        val shouldSchedule = synchronized(eventLock) {
            if (destroyed) return
            pendingEvents.addLast(event)
            if (draining) {
                false
            } else {
                draining = true
                true
            }
        }
        if (!shouldSchedule) return
        try {
            post { drainEvents() }
        } catch (_: Throwable) {
            synchronized(eventLock) {
                draining = false
                pendingEvents.clear()
            }
        }
    }

    private fun drainEvents() {
        while (true) {
            val event = synchronized(eventLock) {
                val next = pendingEvents.removeFirstOrNull()
                if (next == null) {
                    draining = false
                    null
                } else {
                    next
                }
            } ?: return
            handleEngineEvent(event)
        }
    }

    private fun handleEngineEvent(event: EngineEvent) {
        when (event) {
            is EngineEvent.State -> handleEngineState(event)
            is EngineEvent.Log -> {
                val active = session
                if (active != null && active.active && active.token == event.token) {
                    log.add(mapLogLevel(event.level), event.eventCode, event.message)
                }
            }
        }
    }

    private fun handleEngineState(event: EngineEvent.State) {
        val active = session ?: return
        if (!active.active || active.token != event.token) return
        when (EngineState.fromCode(event.state)) {
            EngineState.READY -> handleEngineReady(active)
            EngineState.FATAL -> {
                val detail = try {
                    active.engine?.lastError()
                } catch (_: Throwable) {
                    null
                }
                failSession(active, ErrorMapper.fromNativeMessage(detail))
            }

            EngineState.DEGRADED -> log.add(DiagnosticsLog.LEVEL_WARN, "ENGINE_DEGRADED")
            else -> Unit
        }
    }

    private fun handleEngineReady(active: Session) {
        val state = controller.currentState
        if (state !is VpnState.Starting || state.generation != active.generation) return
        active.readyTimeout?.cancel()
        active.readyTimeout = null
        controller.onEngineReady(active.generation)
        if (controller.currentState is VpnState.Connected) {
            onConnected(active)
        }
    }

    private fun onConnected(active: Session) {
        log.add(DiagnosticsLog.LEVEL_INFO, "VPN_CONNECTED", active.snapshot.activeResolverId)
        try {
            notifier.updateConnected(active.snapshot.activeResolverName)
        } catch (error: Throwable) {
            log.add(
                DiagnosticsLog.LEVEL_WARN,
                "VPN_NOTIFY_FAILED",
                error.javaClass.simpleName,
            )
        }
        if (!active.networkRegistered) {
            active.networkRegistered = true
            try {
                networkMonitor.register(
                    onLost = { postSafely { handleNetworkLost(active.token) } },
                    onAvailable = { postSafely { handleNetworkAvailable(active.token) } },
                    onCapabilitiesChanged = { postSafely { handleCapabilitiesChanged(active.token) } },
                )
            } catch (error: Throwable) {
                active.networkRegistered = false
                log.add(
                    DiagnosticsLog.LEVEL_WARN,
                    "NETWORK_MONITOR_FAILED",
                    error.javaClass.simpleName,
                )
            }
        }
    }

    private fun updateConnectedNotification() {
        val active = session ?: return
        if (controller.currentState !is VpnState.Connected) return
        try {
            notifier.updateConnected(active.snapshot.activeResolverName)
        } catch (_: Throwable) {
            // No-op duplicate command must not fail.
        }
    }

    private fun handleReadyTimeout(token: Long) {
        val active = activeSession(token) ?: return
        val state = controller.currentState
        if (state !is VpnState.Starting || state.generation != active.generation) return
        failSession(
            active,
            AetherError(AetherErrorCode.ENGINE_START_FAILED, "engine did not become ready"),
        )
    }

    private fun handleNetworkLost(token: Long) {
        val active = activeSession(token) ?: return
        val state = controller.currentState
        when {
            state is VpnState.Connected && state.generation == active.generation -> {
                notifyEngineNetworkChanged(active)
                controller.onNetworkLost(active.generation)
                if (controller.currentState is VpnState.Reconnecting) {
                    log.add(DiagnosticsLog.LEVEL_WARN, "NETWORK_LOST")
                    try {
                        notifier.updateWaitingForNetwork()
                    } catch (error: Throwable) {
                        log.add(
                            DiagnosticsLog.LEVEL_WARN,
                            "VPN_NOTIFY_FAILED",
                            error.javaClass.simpleName,
                        )
                    }
                    scheduleRecoveryTimeout(active)
                }
            }

            state is VpnState.Reconnecting && state.generation == active.generation -> {
                notifyEngineNetworkChanged(active)
                scheduleRecoveryTimeout(active)
            }

            else -> Unit
        }
    }

    private fun handleNetworkAvailable(token: Long) {
        val active = activeSession(token) ?: return
        val state = controller.currentState
        if (state is VpnState.Connected && state.generation == active.generation) {
            notifyEngineNetworkChanged(active)
            return
        }
        if (state is VpnState.Reconnecting && state.generation == active.generation) {
            notifyEngineNetworkChanged(active)
            active.recoveryTimeout?.cancel()
            active.recoveryTimeout = null
            controller.onNetworkRecovered(active.generation)
            if (controller.currentState is VpnState.Connected) {
                log.add(DiagnosticsLog.LEVEL_INFO, "NETWORK_RECOVERED")
                try {
                    notifier.updateConnected(active.snapshot.activeResolverName)
                } catch (error: Throwable) {
                    log.add(
                        DiagnosticsLog.LEVEL_WARN,
                        "VPN_NOTIFY_FAILED",
                        error.javaClass.simpleName,
                    )
                }
            }
        }
    }

    private fun handleCapabilitiesChanged(token: Long) {
        val active = activeSession(token) ?: return
        val state = controller.currentState
        if ((state is VpnState.Connected && state.generation == active.generation) ||
            (state is VpnState.Reconnecting && state.generation == active.generation)
        ) {
            notifyEngineNetworkChanged(active)
        }
    }

    private fun handleRecoveryTimeout(token: Long) {
        val active = activeSession(token) ?: return
        val state = controller.currentState
        if (state is VpnState.Reconnecting && state.generation == active.generation) {
            failSession(
                active,
                AetherError(
                    AetherErrorCode.UPSTREAM_UNAVAILABLE,
                    "network did not recover within ${networkRecoveryTimeoutMs / 1000} s",
                ),
            )
        }
    }

    private fun scheduleRecoveryTimeout(active: Session) {
        active.recoveryTimeout?.cancel()
        active.recoveryTimeout = scheduler.schedule(networkRecoveryTimeoutMs) {
            postSafely { handleRecoveryTimeout(active.token) }
        }
    }

    private fun notifyEngineNetworkChanged(active: Session) {
        val engine = active.engine ?: return
        try {
            engine.onNetworkChanged()
        } catch (error: Throwable) {
            log.add(
                DiagnosticsLog.LEVEL_WARN,
                "NETWORK_CHANGE_FAILED",
                error.javaClass.simpleName,
            )
        }
    }

    private fun activeSession(token: Long): Session? {
        val active = session ?: return null
        return if (active.active && active.token == token) active else null
    }

    private fun postSafely(block: () -> Unit) {
        try {
            post(block)
        } catch (_: Throwable) {
            // Actor is shutting down.
        }
    }

    private fun requestStopSelfOnce() {
        if (stopSelfIssued) return
        stopSelfIssued = true
        try {
            notifier.stopSelf()
        } catch (_: Throwable) {
            // Nothing else to do during teardown.
        }
    }

    private fun mapLogLevel(level: Int): Int = when (level) {
        0 -> DiagnosticsLog.LEVEL_ERROR
        1 -> DiagnosticsLog.LEVEL_WARN
        2 -> DiagnosticsLog.LEVEL_INFO
        else -> DiagnosticsLog.LEVEL_DEBUG
    }
}
