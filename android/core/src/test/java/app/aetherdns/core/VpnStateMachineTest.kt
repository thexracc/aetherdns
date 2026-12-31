package app.aetherdns.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class VpnStateMachineTest {
    private val error = AetherError(AetherErrorCode.ENGINE_START_FAILED)

    @Test
    fun connectedRequiresTunAndEngineReadyInEitherOrder() {
        val machine = VpnStateMachine()
        val starting = assertIs<VpnState.Starting>(
            machine.transition(VpnEvent.Connect(consentRequired = false)),
        )
        assertEquals(starting, machine.state)
        assertEquals(
            starting.copy(engineReady = true),
            machine.transition(VpnEvent.EngineReady(starting.generation)),
        )
        assertEquals(starting.copy(engineReady = true), machine.state)
        assertEquals(
            VpnState.Connected(starting.generation),
            machine.transition(VpnEvent.TunEstablished(starting.generation)),
        )
        assertEquals(starting.generation, machine.currentGeneration)

        val second = VpnStateMachine()
        second.transition(VpnEvent.Connect(consentRequired = false))
        val gen = assertIs<VpnState.Starting>(second.state).generation
        second.transition(VpnEvent.TunEstablished(gen))
        assertIs<VpnState.Starting>(second.state)
        assertEquals(VpnState.Connected(gen), second.transition(VpnEvent.EngineReady(gen)))
    }

    @Test
    fun consentFlowAndDenial() {
        val machine = VpnStateMachine()
        assertEquals(VpnState.PermissionRequired, machine.transition(VpnEvent.Connect(consentRequired = true)))
        assertEquals(VpnState.PermissionRequired, machine.transition(VpnEvent.Connect(consentRequired = true)))
        val granted = machine.transition(VpnEvent.ConsentGranted)
        assertIs<VpnState.Starting>(granted)
        assertEquals(VpnState.Idle, VpnStateMachine().transition(VpnEvent.ConsentGranted))

        val denied = VpnStateMachine().apply { transition(VpnEvent.Connect(true)) }
            .transition(VpnEvent.ConsentDenied)
        val errorState = assertIs<VpnState.Error>(denied)
        assertEquals(AetherErrorCode.PERMISSION_DENIED, errorState.error.code)
    }

    @Test
    fun stopCancelAndStaleGenerationEvents() {
        val machine = VpnStateMachine()
        machine.transition(VpnEvent.Connect(false))
        val gen = assertIs<VpnState.Starting>(machine.state).generation
        assertEquals(VpnState.Stopping(gen), machine.transition(VpnEvent.StopRequested))
        assertEquals(VpnState.Stopping(gen), machine.transition(VpnEvent.StopRequested))
        assertEquals(VpnState.Stopping(gen), machine.transition(VpnEvent.Stopped(gen - 1)))
        assertEquals(VpnState.Idle, machine.transition(VpnEvent.Stopped(gen)))
        assertEquals(VpnState.Idle, machine.transition(VpnEvent.Stopped(gen)))

        // stale start events after stop are ignored
        machine.transition(VpnEvent.Connect(false))
        val gen2 = assertIs<VpnState.Starting>(machine.state).generation
        machine.transition(VpnEvent.StopRequested)
        assertEquals(VpnState.Stopping(gen2), machine.transition(VpnEvent.EngineReady(gen2)))
        assertEquals(VpnState.Stopping(gen2), machine.transition(VpnEvent.TunEstablished(gen2)))
        assertEquals(VpnState.Stopping(gen2), machine.transition(VpnEvent.StartFailed(gen2, error)))
    }

    @Test
    fun errorRetryAndDismiss() {
        val machine = VpnStateMachine()
        machine.transition(VpnEvent.Connect(false))
        val gen = assertIs<VpnState.Starting>(machine.state).generation
        assertEquals(VpnState.Error(error, gen), machine.transition(VpnEvent.StartFailed(gen, error)))
        assertEquals(VpnState.Error(error, gen), machine.transition(VpnEvent.Stopped(gen)))
        assertEquals(VpnState.Idle, machine.transition(VpnEvent.DismissError))

        machine.transition(VpnEvent.Connect(false))
        val gen2 = assertIs<VpnState.Starting>(machine.state).generation
        machine.transition(VpnEvent.StartFailed(gen2, error))
        val retried = machine.transition(VpnEvent.Connect(false))
        assertIs<VpnState.Starting>(retried)
        assertEquals(gen2 + 1, assertIs<VpnState.Starting>(retried).generation)
    }

    @Test
    fun revokeFromActiveStatesAndAcknowledge() {
        val connected = VpnStateMachine()
        connected.transition(VpnEvent.Connect(false))
        val gen = assertIs<VpnState.Starting>(connected.state).generation
        connected.transition(VpnEvent.TunEstablished(gen))
        connected.transition(VpnEvent.EngineReady(gen))
        assertEquals(VpnState.Revoked(gen), connected.transition(VpnEvent.RevokedEvent(gen)))
        assertEquals(VpnState.Idle, connected.transition(VpnEvent.AcknowledgeRevoked))
        assertEquals(VpnState.Idle, connected.transition(VpnEvent.RevokedEvent(gen)))

        val idle = VpnStateMachine()
        assertEquals(VpnState.Idle, idle.transition(VpnEvent.RevokedEvent(99)))
    }

    @Test
    fun networkLossAndRecovery() {
        val machine = VpnStateMachine()
        machine.transition(VpnEvent.Connect(false))
        val gen = assertIs<VpnState.Starting>(machine.state).generation
        machine.transition(VpnEvent.TunEstablished(gen))
        machine.transition(VpnEvent.EngineReady(gen))
        assertEquals(VpnState.Reconnecting(gen), machine.transition(VpnEvent.NetworkLost(gen)))
        assertEquals(VpnState.Reconnecting(gen), machine.transition(VpnEvent.NetworkLost(gen)))
        assertEquals(VpnState.Connected(gen), machine.transition(VpnEvent.NetworkRecovered(gen)))
        assertEquals(VpnState.Stopping(gen), machine.transition(VpnEvent.StopRequested))
        assertEquals(VpnState.Idle, machine.transition(VpnEvent.Stopped(gen)))
    }
}
