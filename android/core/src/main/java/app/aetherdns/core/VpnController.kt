package app.aetherdns.core

import java.security.MessageDigest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Configuration identity passed from the UI/service into the VPN state machine. */
data class VpnConnectSpec(
    val activeResolverId: String,
    val fallbackResolverIds: List<String>,
    val configHash: String,
)

/** Service command seam used by [VpnController]. Android implements this with intents. */
interface VpnServiceGateway {
    fun start(configHash: String)
    fun stop()
    fun restart(configHash: String)
    fun restore()
}

/** Persisted desired VPN state seam; Android implements this with SharedPreferences. */
interface VpnDesiredStatePersistence {
    fun read(): DesiredVpnState
    fun write(state: DesiredVpnState)
}

/**
 * Process-wide VPN state owner. All transitions are synchronized and flow
 * through [VpnStateMachine]; the Android service reports engine/TUN events here
 * and never mutates the state directly. The service gateway only receives
 * commands; no packet or engine work happens on the caller thread.
 */
class VpnController(
    private val gateway: VpnServiceGateway,
    private val persistence: VpnDesiredStatePersistence,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private val stored = persistence.read()
    private val machine = VpnStateMachine(
        initialState = if (stored.desired) VpnState.NeedsRestore else VpnState.Idle,
    )
    private val _state = MutableStateFlow(machine.state)
    val state: StateFlow<VpnState> = _state.asStateFlow()

    private var pendingSpec: VpnConnectSpec? = null
    private var pendingRestore = false
    private var lastSpec: VpnConnectSpec? = null

    val currentState: VpnState get() = state.value

    /** Active/pending config hash, used to debounce duplicate restarts. */
    fun activeConfigHash(): String? = synchronized(lock) { lastSpec?.configHash }

    fun desiredConnected(): Boolean = persistence.read().desired

    fun connect(spec: VpnConnectSpec, consentRequired: Boolean): VpnState = synchronized(lock) {
        val before = machine.state
        if (before is VpnState.Starting ||
            before is VpnState.Connected ||
            before is VpnState.Reconnecting ||
            before is VpnState.Stopping ||
            before is VpnState.PermissionRequired
        ) {
            return before
        }
        val next = machine.transition(VpnEvent.Connect(consentRequired))
        if (next is VpnState.PermissionRequired) {
            pendingSpec = spec
            pendingRestore = false
            publish()
            return next
        }
        if (next is VpnState.Starting) {
            pendingSpec = null
            pendingRestore = false
            lastSpec = spec
            persistDesired(true, spec)
            publish()
            safeGateway { gateway.start(spec.configHash) }
            return machine.state
        }
        publish()
        next
    }

    /** Restores the persisted desired session after process death. */
    fun restore(spec: VpnConnectSpec, consentRequired: Boolean): VpnState = synchronized(lock) {
        if (machine.state != VpnState.NeedsRestore) return machine.state
        val next = machine.transition(VpnEvent.Connect(consentRequired))
        if (next is VpnState.PermissionRequired) {
            pendingSpec = spec
            pendingRestore = true
            publish()
            return next
        }
        if (next is VpnState.Starting) {
            pendingSpec = null
            pendingRestore = false
            lastSpec = spec
            publish()
            safeGateway { gateway.restore() }
            return machine.state
        }
        publish()
        next
    }

    fun onConsentGranted(): VpnState = synchronized(lock) {
        if (machine.state != VpnState.PermissionRequired) return machine.state
        val spec = pendingSpec
        if (spec == null) {
            pendingRestore = false
            val next = machine.transition(VpnEvent.ConsentDenied)
            persistDisconnected()
            publish()
            return next
        }
        val restoreCommand = pendingRestore
        val next = machine.transition(VpnEvent.ConsentGranted)
        if (next is VpnState.Starting) {
            pendingSpec = null
            pendingRestore = false
            lastSpec = spec
            if (!restoreCommand) persistDesired(true, spec)
            publish()
            safeGateway {
                if (restoreCommand) gateway.restore() else gateway.start(spec.configHash)
            }
            return machine.state
        }
        publish()
        return next
    }

    fun onConsentDenied(): VpnState = synchronized(lock) {
        if (machine.state != VpnState.PermissionRequired) return machine.state
        pendingSpec = null
        pendingRestore = false
        val next = machine.transition(VpnEvent.ConsentDenied)
        persistDisconnected()
        publish()
        next
    }

    fun disconnect(): VpnState = synchronized(lock) {
        val before = machine.state
        machine.transition(VpnEvent.StopRequested)
        pendingSpec = null
        pendingRestore = false
        persistDisconnected()
        publish()
        if (before is VpnState.Starting ||
            before is VpnState.Connected ||
            before is VpnState.Reconnecting
        ) {
            safeGateway { gateway.stop() }
        }
        machine.state
    }

    /** Service-initiated stop (notification action or BOOT/restore stop). */
    fun requestStopFromService(): Long? = synchronized(lock) {
        val before = machine.state
        pendingSpec = null
        pendingRestore = false
        if (before is VpnState.Error || before is VpnState.Revoked) {
            persistDisconnected()
            publish()
            return null
        }
        val next = machine.transition(VpnEvent.StopRequested)
        persistDisconnected()
        publish()
        when (next) {
            is VpnState.Stopping -> next.generation
            else -> null
        }
    }

    /**
     * Called by the service when ACTION_START/RESTART/RESTORE begins. Ensures
     * Starting has a generation and persisted desired state. If already
     * Starting (normal UI-initiated start), keeps the existing generation.
     */
    fun prepareServiceStart(spec: VpnConnectSpec, restart: Boolean): VpnState = synchronized(lock) {
        val before = machine.state
        if (before is VpnState.Stopping || before is VpnState.PermissionRequired) {
            return before
        }
        if (before is VpnState.Starting) {
            lastSpec = spec
            persistDesired(true, spec)
            publish()
            return before
        }
        val next = if (restart || before is VpnState.Connected || before is VpnState.Reconnecting) {
            machine.transition(VpnEvent.Restart)
        } else {
            machine.transition(VpnEvent.Connect(consentRequired = false))
        }
        if (next is VpnState.Starting) {
            pendingSpec = null
            pendingRestore = false
            lastSpec = spec
            persistDesired(true, spec)
        }
        publish()
        next
    }

    /** Request a controlled restart after resolver/fallback/IPv6 changes. */
    fun requestRestart(spec: VpnConnectSpec): Boolean = synchronized(lock) {
        val before = machine.state
        if (before !is VpnState.Starting &&
            before !is VpnState.Connected &&
            before !is VpnState.Reconnecting
        ) {
            return false
        }
        if (lastSpec?.configHash == spec.configHash) return false
        val next = machine.transition(VpnEvent.Restart)
        if (next !is VpnState.Starting) return false
        pendingSpec = null
        pendingRestore = false
        lastSpec = spec
        persistDesired(true, spec)
        publish()
        safeGateway { gateway.restart(spec.configHash) }
        machine.state is VpnState.Starting
    }

    /** Service-reported error; transitions to Error without sending a command. */
    fun onServiceError(error: AetherError): VpnState = synchronized(lock) {
        val next = machine.transition(VpnEvent.ServiceError(error))
        pendingSpec = null
        pendingRestore = false
        if (next is VpnState.Error) {
            persistDisconnected()
        }
        publish()
        next
    }

    /** UI-level configuration error; stops an active session after reporting. */
    fun reportError(error: AetherError): VpnState = synchronized(lock) {
        val before = machine.state
        val next = machine.transition(VpnEvent.ServiceError(error))
        pendingSpec = null
        pendingRestore = false
        if (next is VpnState.Error) {
            persistDisconnected()
        }
        publish()
        if (before is VpnState.Starting ||
            before is VpnState.Connected ||
            before is VpnState.Reconnecting
        ) {
            safeGateway { gateway.stop() }
        }
        machine.state
    }

    fun onTunEstablished(generation: Long): VpnState = synchronized(lock) {
        val next = machine.transition(VpnEvent.TunEstablished(generation))
        publish()
        next
    }

    fun onEngineReady(generation: Long): VpnState = synchronized(lock) {
        val next = machine.transition(VpnEvent.EngineReady(generation))
        publish()
        next
    }

    fun onStartFailed(generation: Long, error: AetherError): VpnState = synchronized(lock) {
        val next = machine.transition(VpnEvent.StartFailed(generation, error))
        pendingSpec = null
        pendingRestore = false
        if (next is VpnState.Error) persistDisconnected()
        publish()
        next
    }

    fun onEngineFatal(generation: Long, error: AetherError): VpnState = synchronized(lock) {
        val next = machine.transition(VpnEvent.StartFailed(generation, error))
        pendingSpec = null
        pendingRestore = false
        if (next is VpnState.Error) persistDisconnected()
        publish()
        next
    }

    fun onStopped(generation: Long): VpnState = synchronized(lock) {
        val next = machine.transition(VpnEvent.Stopped(generation))
        if (next is VpnState.Idle) {
            lastSpec = null
            persistDisconnected()
        }
        publish()
        next
    }

    fun onNetworkLost(generation: Long): VpnState = synchronized(lock) {
        val next = machine.transition(VpnEvent.NetworkLost(generation))
        publish()
        next
    }

    fun onNetworkRecovered(generation: Long): VpnState = synchronized(lock) {
        val next = machine.transition(VpnEvent.NetworkRecovered(generation))
        publish()
        next
    }

    fun onRevoked(generation: Long?): VpnState = synchronized(lock) {
        pendingSpec = null
        pendingRestore = false
        val candidate = generation ?: activeGeneration(machine.state)
        val next = if (candidate == null) {
            machine.state
        } else {
            machine.transition(VpnEvent.RevokedEvent(candidate))
        }
        persistDisconnected()
        publish()
        next
    }

    fun acknowledgeRevoked(): VpnState = synchronized(lock) {
        val next = machine.transition(VpnEvent.AcknowledgeRevoked)
        publish()
        next
    }

    fun dismissError(): VpnState = synchronized(lock) {
        val next = machine.transition(VpnEvent.DismissError)
        publish()
        next
    }

    private fun activeGeneration(state: VpnState): Long? = when (state) {
        is VpnState.Starting -> state.generation
        is VpnState.Connected -> state.generation
        is VpnState.Reconnecting -> state.generation
        is VpnState.Stopping -> state.generation
        else -> null
    }

    private fun safeGateway(block: () -> Unit) {
        try {
            block()
        } catch (_: Exception) {
            if (machine.state is VpnState.Error) return
            val next = machine.transition(VpnEvent.ServiceError(AetherError(AetherErrorCode.ENGINE_START_FAILED)))
            if (next is VpnState.Error) {
                persistDisconnected()
            }
            publish()
        }
    }

    private fun publish() {
        _state.value = machine.state
    }

    private fun persistDesired(desired: Boolean, spec: VpnConnectSpec? = null) {
        persistence.write(
            DesiredVpnState(
                desired = desired,
                activeResolverId = spec?.activeResolverId,
                fallbackResolverIds = spec?.fallbackResolverIds ?: emptyList(),
                configHash = spec?.configHash,
                updatedAt = clock(),
            ),
        )
    }

    private fun persistDisconnected() {
        lastSpec = null
        persistence.write(DesiredVpnState(desired = false, updatedAt = clock()))
    }
}

/** Deterministic config fingerprint used for desired-state comparison. */
object ConfigFingerprint {
    fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
