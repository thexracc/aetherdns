package app.aetherdns.core

sealed interface VpnState {
    data object Idle : VpnState
    data object NeedsRestore : VpnState
    data object PermissionRequired : VpnState
    data class Starting(
        val generation: Long,
        val tunReady: Boolean = false,
        val engineReady: Boolean = false,
    ) : VpnState
    data class Connected(val generation: Long) : VpnState
    data class Reconnecting(val generation: Long) : VpnState
    data class Stopping(val generation: Long) : VpnState
    data class Revoked(val generation: Long) : VpnState
    data class Error(
        val error: AetherError,
        val generation: Long? = null,
    ) : VpnState
}

sealed interface VpnEvent {
    data class Connect(val consentRequired: Boolean) : VpnEvent
    data object ConsentGranted : VpnEvent
    data object ConsentDenied : VpnEvent
    data class TunEstablished(val generation: Long) : VpnEvent
    data class EngineReady(val generation: Long) : VpnEvent
    data class StartFailed(val generation: Long, val error: AetherError) : VpnEvent
    data object StopRequested : VpnEvent
    data class Stopped(val generation: Long) : VpnEvent
    data class NetworkLost(val generation: Long) : VpnEvent
    data class NetworkRecovered(val generation: Long) : VpnEvent
    data class RevokedEvent(val generation: Long) : VpnEvent
    /** Service-initiated config validation failure without a start generation. */
    data class ServiceError(val error: AetherError) : VpnEvent
    /** Rebuild the active session with a new configuration (new generation). */
    data object Restart : VpnEvent
    data object AcknowledgeRevoked : VpnEvent
    data object DismissError : VpnEvent
}

class VpnStateMachine(initialState: VpnState = VpnState.Idle) {
    var state: VpnState = initialState
        private set

    var generation: Long = 0L
        private set

    val currentGeneration: Long get() = generation

    fun transition(event: VpnEvent): VpnState {
        state = reduce(state, event)
        return state
    }

    private fun reduce(current: VpnState, event: VpnEvent): VpnState = when (event) {
        is VpnEvent.Connect -> when (current) {
            VpnState.Idle, VpnState.NeedsRestore, is VpnState.Error, is VpnState.Revoked -> {
                if (event.consentRequired) {
                    VpnState.PermissionRequired
                } else {
                    generation += 1
                    VpnState.Starting(generation)
                }
            }
            else -> current
        }
        is VpnEvent.Restart -> when (current) {
            VpnState.Idle,
            VpnState.NeedsRestore,
            is VpnState.Starting,
            is VpnState.Connected,
            is VpnState.Reconnecting,
            is VpnState.Error,
            is VpnState.Revoked -> {
                generation += 1
                VpnState.Starting(generation)
            }
            VpnState.PermissionRequired, is VpnState.Stopping -> current
        }
        is VpnEvent.ServiceError -> when (current) {
            VpnState.Idle,
            VpnState.PermissionRequired,
            VpnState.NeedsRestore,
            is VpnState.Revoked -> VpnState.Error(event.error)
            is VpnState.Error -> VpnState.Error(event.error, current.generation)
            is VpnState.Starting -> VpnState.Error(event.error, current.generation)
            is VpnState.Connected -> VpnState.Error(event.error, current.generation)
            is VpnState.Reconnecting -> VpnState.Error(event.error, current.generation)
            is VpnState.Stopping -> current
        }
        VpnEvent.ConsentGranted -> if (current == VpnState.PermissionRequired) {
            generation += 1
            VpnState.Starting(generation)
        } else {
            current
        }
        VpnEvent.ConsentDenied -> if (current == VpnState.PermissionRequired) {
            VpnState.Error(AetherError(AetherErrorCode.PERMISSION_DENIED))
        } else {
            current
        }
        is VpnEvent.TunEstablished -> if (current is VpnState.Starting && current.generation == event.generation) {
            val updated = current.copy(tunReady = true)
            if (updated.tunReady && updated.engineReady) VpnState.Connected(event.generation) else updated
        } else {
            current
        }
        is VpnEvent.EngineReady -> if (current is VpnState.Starting && current.generation == event.generation) {
            val updated = current.copy(engineReady = true)
            if (updated.tunReady && updated.engineReady) VpnState.Connected(event.generation) else updated
        } else {
            current
        }
        is VpnEvent.StartFailed -> when (current) {
            is VpnState.Starting -> if (current.generation == event.generation) {
                VpnState.Error(event.error, event.generation)
            } else {
                current
            }
            is VpnState.Connected -> if (current.generation == event.generation) {
                VpnState.Error(event.error, event.generation)
            } else {
                current
            }
            is VpnState.Reconnecting -> if (current.generation == event.generation) {
                VpnState.Error(event.error, event.generation)
            } else {
                current
            }
            else -> current
        }
        VpnEvent.StopRequested -> when (current) {
            VpnState.NeedsRestore -> VpnState.Idle
            is VpnState.PermissionRequired -> VpnState.Idle
            is VpnState.Error -> VpnState.Idle
            is VpnState.Revoked -> VpnState.Idle
            is VpnState.Starting -> VpnState.Stopping(current.generation)
            is VpnState.Connected -> VpnState.Stopping(current.generation)
            is VpnState.Reconnecting -> VpnState.Stopping(current.generation)
            is VpnState.Stopping, VpnState.Idle -> current
        }
        is VpnEvent.Stopped -> if (current is VpnState.Stopping && current.generation == event.generation) {
            VpnState.Idle
        } else {
            current
        }
        is VpnEvent.NetworkLost -> if (current is VpnState.Connected && current.generation == event.generation) {
            VpnState.Reconnecting(event.generation)
        } else {
            current
        }
        is VpnEvent.NetworkRecovered -> if (current is VpnState.Reconnecting && current.generation == event.generation) {
            VpnState.Connected(event.generation)
        } else {
            current
        }
        is VpnEvent.RevokedEvent -> when (current) {
            is VpnState.Starting -> if (current.generation == event.generation) VpnState.Revoked(event.generation) else current
            is VpnState.Connected -> if (current.generation == event.generation) VpnState.Revoked(event.generation) else current
            is VpnState.Reconnecting -> if (current.generation == event.generation) VpnState.Revoked(event.generation) else current
            is VpnState.Stopping -> if (current.generation == event.generation) VpnState.Revoked(event.generation) else current
            else -> current
        }
        VpnEvent.AcknowledgeRevoked -> if (current is VpnState.Revoked) VpnState.Idle else current
        VpnEvent.DismissError -> if (current is VpnState.Error) VpnState.Idle else current
    }
}
