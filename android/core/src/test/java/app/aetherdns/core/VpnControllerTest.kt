package app.aetherdns.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VpnControllerTest {
    private class FakeGateway : VpnServiceGateway {
        val commands = mutableListOf<String>()
        var fail: Boolean = false
        override fun start(configHash: String) {
            if (fail) throw IllegalStateException("gateway failed")
            commands += "start:$configHash"
        }

        override fun stop() {
            if (fail) throw IllegalStateException("gateway failed")
            commands += "stop"
        }

        override fun restart(configHash: String) {
            if (fail) throw IllegalStateException("gateway failed")
            commands += "restart:$configHash"
        }

        override fun restore() {
            if (fail) throw IllegalStateException("gateway failed")
            commands += "restore"
        }
    }

    private class FakePersistence(initial: DesiredVpnState = DesiredVpnState()) : VpnDesiredStatePersistence {
        var state: DesiredVpnState = initial
        val writes = mutableListOf<DesiredVpnState>()
        override fun read(): DesiredVpnState = state
        override fun write(state: DesiredVpnState) {
            this.state = state
            writes += state
        }
    }

    private fun hash(seed: Char): String = seed.toString().repeat(64)

    private fun spec(
        active: String = "udp-a",
        fallbacks: List<String> = emptyList(),
        seed: Char = 'a',
    ) = VpnConnectSpec(active, fallbacks, hash(seed))

    @Test
    fun connectWithoutConsentPersistsStartsAndTracksSpec() {
        val gateway = FakeGateway()
        val persistence = FakePersistence()
        val controller = VpnController(gateway, persistence) { 100L }
        val spec = spec(fallbacks = listOf("udp-b"))

        val state = assertIs<VpnState.Starting>(controller.connect(spec, consentRequired = false))
        assertEquals(1L, state.generation)
        assertEquals(state, controller.currentState)
        assertEquals(listOf("start:${spec.configHash}"), gateway.commands)
        assertEquals(
            DesiredVpnState(
                desired = true,
                activeResolverId = "udp-a",
                fallbackResolverIds = listOf("udp-b"),
                configHash = spec.configHash,
                updatedAt = 100L,
            ),
            persistence.state,
        )
        assertEquals(spec.configHash, controller.activeConfigHash())
        assertTrue(controller.desiredConnected())
        assertEquals(state, controller.state.value)
    }

    @Test
    fun consentFlowGrantAndDeny() {
        val gateway = FakeGateway()
        val persistence = FakePersistence()
        val controller = VpnController(gateway, persistence)
        val first = spec(seed = '1')
        assertEquals(
            VpnState.PermissionRequired,
            controller.connect(first, consentRequired = true),
        )
        assertTrue(gateway.commands.isEmpty())
        assertFalse(persistence.state.desired)
        assertEquals(VpnState.PermissionRequired, controller.connect(spec(seed = '2'), consentRequired = true))
        val starting = assertIs<VpnState.Starting>(controller.onConsentGranted())
        assertEquals(1L, starting.generation)
        assertEquals(listOf("start:${first.configHash}"), gateway.commands)
        assertEquals(first.configHash, persistence.state.configHash)
        assertTrue(persistence.state.desired)

        val deniedGateway = FakeGateway()
        val deniedPersistence = FakePersistence()
        val denied = VpnController(deniedGateway, deniedPersistence)
        denied.connect(spec(), consentRequired = true)
        val error = assertIs<VpnState.Error>(denied.onConsentDenied())
        assertEquals(AetherErrorCode.PERMISSION_DENIED, error.error.code)
        assertTrue(deniedGateway.commands.isEmpty())
        assertFalse(deniedPersistence.state.desired)
        assertEquals(AetherErrorCode.PERMISSION_DENIED, error.error.code)
        assertEquals(VpnState.Idle, denied.dismissError())

        val cancelGateway = FakeGateway()
        val cancel = VpnController(cancelGateway, FakePersistence())
        cancel.connect(spec(), consentRequired = true)
        assertEquals(VpnState.Idle, cancel.disconnect())
        assertTrue(cancelGateway.commands.isEmpty())
    }

    @Test
    fun restoreFlowWithAndWithoutConsent() {
        val persisted = DesiredVpnState(
            desired = true,
            activeResolverId = "udp-a",
            fallbackResolverIds = listOf("udp-b"),
            configHash = hash('a'),
            updatedAt = 7L,
        )
        val gateway = FakeGateway()
        val persistence = FakePersistence(persisted)
        val controller = VpnController(gateway, persistence)
        assertEquals(VpnState.NeedsRestore, controller.currentState)

        val spec = spec(fallbacks = listOf("udp-b"), seed = 'a')
        val starting = assertIs<VpnState.Starting>(controller.restore(spec, consentRequired = false))
        assertEquals(1L, starting.generation)
        assertEquals(listOf("restore"), gateway.commands)
        assertEquals(persisted, persistence.state)
        assertEquals(spec.configHash, controller.activeConfigHash())
        assertIs<VpnState.Starting>(controller.restore(spec, consentRequired = false))
        assertEquals(listOf("restore"), gateway.commands)

        val consentGateway = FakeGateway()
        val consentPersistence = FakePersistence(persisted)
        val consent = VpnController(consentGateway, consentPersistence)
        assertEquals(
            VpnState.PermissionRequired,
            consent.restore(spec, consentRequired = true),
        )
        assertEquals(VpnState.PermissionRequired, consent.restore(spec, consentRequired = true))
        assertTrue(consentGateway.commands.isEmpty())
        assertIs<VpnState.Starting>(consent.onConsentGranted())
        assertEquals(listOf("restore"), consentGateway.commands)
        assertEquals(persisted, consentPersistence.state)
        assertEquals(spec.configHash, consent.activeConfigHash())
        assertEquals(VpnState.Idle, VpnController(FakeGateway(), FakePersistence()).restore(spec, false))
    }

    @Test
    fun disconnectWhileStartingIgnoresStaleServiceEvents() {
        val gateway = FakeGateway()
        val persistence = FakePersistence()
        val controller = VpnController(gateway, persistence)
        val spec = spec()
        val starting = assertIs<VpnState.Starting>(controller.connect(spec, false))
        assertEquals(starting.copy(tunReady = true), controller.onTunEstablished(1L))
        assertEquals(VpnState.Stopping(1L), controller.disconnect())
        assertEquals(listOf("start:${spec.configHash}", "stop"), gateway.commands)
        assertFalse(persistence.state.desired)
        assertNull(controller.activeConfigHash())
        assertEquals(VpnState.Stopping(1L), controller.onTunEstablished(1L))
        assertEquals(VpnState.Stopping(1L), controller.onEngineReady(1L))
        assertEquals(VpnState.Stopping(1L), controller.onStartFailed(1L, AetherError(AetherErrorCode.INTERNAL)))
        assertEquals(VpnState.Idle, controller.onStopped(1L))
        assertEquals(VpnState.Idle, controller.onStopped(1L))
        assertEquals(VpnState.Idle, controller.disconnect())
        assertEquals(2, gateway.commands.size)
    }

    @Test
    fun connectedRequiresBothReadyEventsAndHandlesNetworkLifecycle() {
        val gateway = FakeGateway()
        val persistence = FakePersistence()
        val controller = VpnController(gateway, persistence)
        controller.connect(spec(), false)
        val afterEngine = assertIs<VpnState.Starting>(controller.onEngineReady(1L))
        assertTrue(afterEngine.engineReady)
        assertFalse(afterEngine.tunReady)
        assertEquals(VpnState.Connected(1L), controller.onTunEstablished(1L))
        assertEquals(VpnState.Connected(1L), controller.onTunEstablished(1L))
        assertEquals(VpnState.Reconnecting(1L), controller.onNetworkLost(1L))
        assertEquals(VpnState.Reconnecting(1L), controller.onNetworkLost(2L))
        assertEquals(VpnState.Connected(1L), controller.onNetworkRecovered(1L))
        assertEquals(VpnState.Connected(1L), controller.onNetworkRecovered(2L))
        val error = AetherError(AetherErrorCode.UPSTREAM_UNAVAILABLE, "timed out")
        val failed = assertIs<VpnState.Error>(controller.onEngineFatal(1L, error))
        assertEquals(error, failed.error)
        assertEquals(1L, failed.generation)
        assertFalse(persistence.state.desired)
        assertNull(controller.activeConfigHash())
        assertEquals(VpnState.Idle, controller.dismissError())
    }

    @Test
    fun staleStartFailuresAndTunEventsAreIgnored() {
        val gateway = FakeGateway()
        val controller = VpnController(gateway, FakePersistence())
        controller.connect(spec(), false)
        assertEquals(VpnState.Starting(1L, engineReady = true), controller.onEngineReady(1L))
        assertEquals(VpnState.Starting(1L, engineReady = true), controller.onTunEstablished(2L))
        assertEquals(VpnState.Starting(1L, engineReady = true), controller.onEngineReady(2L))
        assertEquals(
            VpnState.Starting(1L, engineReady = true),
            controller.onStartFailed(2L, AetherError(AetherErrorCode.INTERNAL)),
        )
        assertEquals(VpnState.Connected(1L), controller.onTunEstablished(1L))
        val failed = assertIs<VpnState.Error>(
            controller.onStartFailed(1L, AetherError(AetherErrorCode.UPSTREAM_UNAVAILABLE)),
        )
        assertEquals(1L, failed.generation)
        assertTrue(gateway.commands.size == 1)
    }

    @Test
    fun prepareServiceStartKeepsGenerationAndRequestRestartDebounces() {
        val gateway = FakeGateway()
        val persistence = FakePersistence()
        val controller = VpnController(gateway, persistence)
        val first = spec(seed = '1')
        val second = spec(seed = '2')
        val third = spec(seed = '3')
        val starting = assertIs<VpnState.Starting>(controller.connect(first, false))
        val preparedBeforeRestart = assertIs<VpnState.Starting>(
            controller.prepareServiceStart(second, restart = false),
        )
        assertEquals(starting.generation, preparedBeforeRestart.generation)
        assertEquals(second.configHash, persistence.state.configHash)
        assertEquals(second.configHash, controller.activeConfigHash())
        assertTrue(controller.requestRestart(third))
        assertEquals(listOf("start:${first.configHash}", "restart:${third.configHash}"), gateway.commands)
        val restarted = assertIs<VpnState.Starting>(controller.currentState)
        assertEquals(2L, restarted.generation)
        assertFalse(controller.requestRestart(third))
        assertEquals(2, gateway.commands.size)
        val prepared = assertIs<VpnState.Starting>(controller.prepareServiceStart(third, restart = true))
        assertEquals(2L, prepared.generation)
        assertEquals(third.configHash, persistence.state.configHash)
        assertEquals(4, persistence.writes.size)
    }

    @Test
    fun requestRestartOnlyFromActiveStates() {
        val gateway = FakeGateway()
        val controller = VpnController(gateway, FakePersistence())
        assertFalse(controller.requestRestart(spec()))
        controller.connect(spec(seed = '1'), false)
        assertEquals(VpnState.Starting(1L, tunReady = true), controller.onTunEstablished(1L))
        assertEquals(VpnState.Starting(1L, tunReady = true), controller.currentState)
        assertTrue(controller.requestRestart(spec(seed = '2')))
        assertEquals(VpnState.Starting(2L), controller.currentState)
        controller.disconnect()
        assertFalse(controller.requestRestart(spec(seed = '3')))
    }

    @Test
    fun serviceErrorAndReportErrorUpdateStateAndStopOnlyWhenNeeded() {
        val gateway = FakeGateway()
        val persistence = FakePersistence()
        val controller = VpnController(gateway, persistence)
        controller.connect(spec(), false)
        val serviceError = AetherError(AetherErrorCode.ENGINE_START_FAILED, "engine rejected")
        val failed = assertIs<VpnState.Error>(controller.onServiceError(serviceError))
        assertEquals(serviceError, failed.error)
        assertEquals(1L, failed.generation)
        assertEquals(listOf("start:${spec().configHash}"), gateway.commands)
        assertFalse(persistence.state.desired)

        controller.connect(spec(seed = '2'), false)
        val reportError = AetherError(AetherErrorCode.CONFIG_INVALID, "no resolver")
        val reported = assertIs<VpnState.Error>(controller.reportError(reportError))
        assertEquals(reportError, reported.error)
        assertEquals(
            listOf("start:${spec().configHash}", "start:${spec(seed = '2').configHash}", "stop"),
            gateway.commands,
        )
        assertFalse(persistence.state.desired)

        controller.reportError(reportError)
        assertEquals(VpnState.Error(reportError, 2L), controller.currentState)
        assertEquals(3, gateway.commands.size)
    }

    @Test
    fun revokedStateIsAcknowledgedAndDisconnectedStatePersists() {
        val gateway = FakeGateway()
        val persistence = FakePersistence()
        val controller = VpnController(gateway, persistence)
        controller.connect(spec(), false)
        assertEquals(VpnState.Revoked(1L), controller.onRevoked(1L))
        assertFalse(persistence.state.desired)
        assertNull(controller.activeConfigHash())
        assertEquals(VpnState.Idle, controller.acknowledgeRevoked())
        assertEquals(VpnState.Idle, controller.acknowledgeRevoked())

        controller.connect(spec(seed = '2'), false)
        assertEquals(VpnState.Revoked(2L), controller.onRevoked(generation = null))
        assertEquals(VpnState.Idle, controller.acknowledgeRevoked())

        val active = assertIs<VpnState.Starting>(controller.connect(spec(seed = '3'), false))
        controller.disconnect()
        assertEquals(VpnState.Stopping(active.generation), controller.currentState)
        assertEquals(VpnState.Revoked(active.generation), controller.onRevoked(active.generation))
    }

    @Test
    fun gatewayFailureMapsToErrorAndPersistsDisconnected() {
        val gateway = FakeGateway().apply { fail = true }
        val persistence = FakePersistence()
        val controller = VpnController(gateway, persistence)
        val error = assertIs<VpnState.Error>(controller.connect(spec(), false))
        assertEquals(AetherErrorCode.ENGINE_START_FAILED, error.error.code)
        assertFalse(persistence.state.desired)
        assertNull(controller.activeConfigHash())
    }

    @Test
    fun serviceInitiatedStopReturnsMatchingGeneration() {
        val gateway = FakeGateway()
        val persistence = FakePersistence()
        val controller = VpnController(gateway, persistence)
        controller.connect(spec(), false)
        assertEquals(1L, controller.requestStopFromService())
        assertEquals(VpnState.Stopping(1L), controller.currentState)
        assertFalse(persistence.state.desired)
        assertEquals(VpnState.Idle, controller.onStopped(1L))
        assertNull(controller.requestStopFromService())
        assertEquals(VpnState.Idle, controller.currentState)

        controller.connect(spec(seed = '2'), false)
        val fatal = AetherError(AetherErrorCode.INTERNAL)
        controller.onEngineFatal(2L, fatal)
        assertNull(controller.requestStopFromService())
        assertEquals(VpnState.Error(fatal, 2L), controller.currentState)
    }

    @Test
    fun repeatedConnectCallsWhileActiveAreIgnored() {
        val gateway = FakeGateway()
        val persistence = FakePersistence()
        val controller = VpnController(gateway, persistence)
        val first = assertIs<VpnState.Starting>(controller.connect(spec(seed = '1'), false))
        assertEquals(first, controller.connect(spec(seed = '2'), false))
        assertEquals(1, gateway.commands.size)
        assertEquals(spec(seed = '1').configHash, persistence.state.configHash)
        controller.disconnect()
        assertEquals(VpnState.Stopping(1L), controller.connect(spec(seed = '3'), false))
        assertEquals(2, gateway.commands.size)
    }
}
