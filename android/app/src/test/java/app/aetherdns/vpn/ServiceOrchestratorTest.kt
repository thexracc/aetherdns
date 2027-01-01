package app.aetherdns.vpn

import app.aetherdns.core.AetherError
import app.aetherdns.core.AetherErrorCode
import app.aetherdns.core.AppSettings
import app.aetherdns.core.ConfigSnapshotBuilder
import app.aetherdns.core.ConfigSnapshotResult
import app.aetherdns.core.DesiredVpnState
import app.aetherdns.core.DnsProtocol
import app.aetherdns.core.EngineState
import app.aetherdns.core.NativeResult
import app.aetherdns.core.Resolver
import app.aetherdns.core.ResolverSource
import app.aetherdns.core.VpnConfigSnapshot
import app.aetherdns.core.VpnController
import app.aetherdns.core.VpnDesiredStatePersistence
import app.aetherdns.core.VpnServiceGateway
import app.aetherdns.core.VpnState
import app.aetherdns.data.log.DiagnosticsLog
import app.aetherdns.native.DnsEngine
import app.aetherdns.native.EngineFactory
import app.aetherdns.native.NativeCallbacks
import app.aetherdns.native.NativeEngineException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ServiceOrchestratorTest {
    private class FakeGateway : VpnServiceGateway {
        val commands = mutableListOf<String>()
        override fun start(configHash: String) { commands += "start:$configHash" }
        override fun stop() { commands += "stop" }
        override fun restart(configHash: String) { commands += "restart:$configHash" }
        override fun restore() { commands += "restore" }
    }

    private class FakePersistence(initial: DesiredVpnState = DesiredVpnState()) : VpnDesiredStatePersistence {
        var state: DesiredVpnState = initial
        override fun read(): DesiredVpnState = state
        override fun write(state: DesiredVpnState) { this.state = state }
    }

    private class FakeLoader : VpnConfigLoader {
        val startResults = mutableMapOf<String, ConfigSnapshotResult>()
        var fallbackStart: ConfigSnapshotResult? = null
        var restoreResult: RestoreLoadResult = RestoreLoadResult.NotDesired
        val startRequests = mutableListOf<String?>()
        override fun loadStart(expectedHash: String?): ConfigSnapshotResult {
            startRequests += expectedHash
            return expectedHash?.let { startResults[it] }
                ?: fallbackStart
                ?: ConfigSnapshotResult.Invalid(AetherError(AetherErrorCode.CONFIG_INVALID))
        }

        override fun loadRestore(): RestoreLoadResult = restoreResult
    }

    private class FakeTun(override val fd: Int = 42) : TunHandle {
        var closed = false
        override fun close() { closed = true }
    }

    private class FakeTunFactory : TunFactory {
        val handles = mutableListOf<FakeTun>()
        val ipv6Values = mutableListOf<Boolean>()
        var error: Throwable? = null
        override fun establish(ipv6: Boolean): TunHandle {
            ipv6Values += ipv6
            error?.let { throw it }
            val handle = FakeTun()
            handles += handle
            return handle
        }
    }

    private class FakeEngine : DnsEngine {
        var callbacks: NativeCallbacks? = null
        var configJson: String = ""
        var startFd: Int? = null
        var startResult: Int = NativeResult.OK
        var startError: Throwable? = null
        var lastErrorValue: String = ""
        var statsJsonValue: String? = null
        var closeCalls = 0
        var networkChangeCalls = 0
        override fun start(tunFd: Int): Int {
            startFd = tunFd
            startError?.let { throw it }
            return startResult
        }

        override fun stop() = Unit
        override fun statsJson(): String? = statsJsonValue
        override fun lastError(): String = lastErrorValue
        override fun onNetworkChanged() { networkChangeCalls += 1 }
        override fun close() { closeCalls += 1 }
        fun emitState(code: Int) { callbacks?.onState(code) }
        fun emitLog(level: Int, code: String, message: String = "") {
            callbacks?.onLog(level, code, message)
        }
    }

    private class FakeEngineFactory : EngineFactory {
        val engines = mutableListOf<FakeEngine>()
        var createError: Throwable? = null
        override fun create(configJson: String, callbacks: NativeCallbacks): DnsEngine {
            createError?.let { throw it }
            return FakeEngine().apply {
                this.configJson = configJson
                this.callbacks = callbacks
            }.also { engines += it }
        }
    }

    private class FakeNotifier : VpnNotifier {
        val calls = mutableListOf<String>()
        var startError: Throwable? = null
        var notifyErrorCalls = 0
        override fun startConnecting() {
            calls += "startConnecting"
            startError?.let { throw it }
        }

        override fun updateConnected(resolverName: String) {
            calls += "updateConnected:$resolverName"
        }

        override fun updateWaitingForNetwork() {
            calls += "updateWaitingForNetwork"
        }

        override fun notifyError() {
            notifyErrorCalls += 1
            calls += "notifyError"
        }

        override fun stopForeground() {
            calls += "stopForeground"
        }

        override fun stopSelf() {
            calls += "stopSelf"
        }

        fun count(call: String): Int = calls.count { it == call }
    }

    private class FakeNetworkMonitor : NetworkMonitor {
        var onLost: (() -> Unit)? = null
        var onAvailable: (() -> Unit)? = null
        var onCapabilitiesChanged: (() -> Unit)? = null
        var registerCalls = 0
        var unregisterCalls = 0
        var registerError: Throwable? = null
        override fun register(
            onLost: () -> Unit,
            onAvailable: () -> Unit,
            onCapabilitiesChanged: () -> Unit,
        ) {
            registerCalls += 1
            registerError?.let { throw it }
            this.onLost = onLost
            this.onAvailable = onAvailable
            this.onCapabilitiesChanged = onCapabilitiesChanged
        }

        override fun unregister() {
            unregisterCalls += 1
            onLost = null
            onAvailable = null
            onCapabilitiesChanged = null
        }

        fun loseNetwork() {
            assertNotNull(onLost).invoke()
        }

        fun networkAvailable() {
            assertNotNull(onAvailable).invoke()
        }

        fun capabilitiesChanged() {
            assertNotNull(onCapabilitiesChanged).invoke()
        }
    }

    private class FakeScheduler : TimeoutScheduler {
        class Pending(val delayMs: Long, val task: () -> Unit) {
            var cancelled = false
        }

        val scheduled = mutableListOf<Pending>()
        override fun schedule(delayMs: Long, task: () -> Unit): ScheduledTask {
            val pending = Pending(delayMs, task)
            scheduled += pending
            return ScheduledTask { pending.cancelled = true }
        }

        fun active(delayMs: Long? = null): List<Pending> =
            scheduled.filter { !it.cancelled && (delayMs == null || it.delayMs == delayMs) }

        fun runFirst(delayMs: Long): Boolean {
            val pending = scheduled.firstOrNull { !it.cancelled && it.delayMs == delayMs } ?: return false
            pending.cancelled = true
            pending.task()
            return true
        }
    }

    private class Harness(
        initialDesired: DesiredVpnState = DesiredVpnState(),
    ) {
        val gateway = FakeGateway()
        val persistence = FakePersistence(initialDesired)
        val controller = VpnController(gateway, persistence)
        val loader = FakeLoader()
        val engineFactory = FakeEngineFactory()
        val tunFactory = FakeTunFactory()
        val notifier = FakeNotifier()
        val monitor = FakeNetworkMonitor()
        val registry = ActiveEngineRegistry()
        val log = DiagnosticsLog(clock = { 1_000L })
        val scheduler = FakeScheduler()
        val protectedFds = mutableListOf<Int>()
        var protectResult = true
        var protectThrows = false
        val orchestrator = ServiceOrchestrator(
            controller = controller,
            configLoader = loader,
            engineFactory = engineFactory,
            tunFactory = tunFactory,
            protector = { fd ->
                protectedFds += fd
                if (protectThrows) throw IllegalStateException("protect threw")
                protectResult
            },
            notifier = notifier,
            networkMonitor = monitor,
            registry = registry,
            log = log,
            scheduler = scheduler,
            post = { it() },
        )

        fun connectAndStart(
            snapshot: VpnConfigSnapshot,
            restart: Boolean = false,
        ): FakeEngine {
            loader.startResults[snapshot.configHash] = ConfigSnapshotResult.Ready(snapshot)
            if (restart) {
                assertTrue(controller.requestRestart(snapshot.toConnectSpec()))
                orchestrator.handleRestart(snapshot.configHash)
            } else {
                assertIs<VpnState.Starting>(
                    controller.connect(snapshot.toConnectSpec(), consentRequired = false),
                )
                orchestrator.handleStart(snapshot.configHash)
            }
            assertTrue(engineFactory.engines.isNotEmpty())
            return engineFactory.engines.last()
        }

        fun connectStartAndReady(snapshot: VpnConfigSnapshot): FakeEngine {
            val engine = connectAndStart(snapshot)
            engine.emitState(EngineState.READY.code)
            assertIs<VpnState.Connected>(controller.currentState)
            return engine
        }
    }

    private fun resolver(id: String, name: String = id): Resolver = Resolver(
        id = id,
        name = name,
        protocol = DnsProtocol.PLAIN_UDP,
        addresses = listOf("9.9.9.9"),
        source = ResolverSource.PRESET,
    )

    private fun snapshot(
        activeId: String = "udp-a",
        ipv6: Boolean = true,
    ): VpnConfigSnapshot {
        val resolvers = listOf(resolver("udp-a", "UDP A"), resolver("udp-b", "UDP B"))
        val result = ConfigSnapshotBuilder.build(
            AppSettings(activeResolverId = activeId, ipv6 = ipv6),
            resolvers,
        )
        return assertIs<ConfigSnapshotResult.Ready>(result).snapshot
    }

    @Test
    fun startConnectsOnlyAfterEngineReadyAndStopCleansEverything() {
        val harness = Harness()
        val config = snapshot()
        harness.loader.startResults[config.configHash] = ConfigSnapshotResult.Ready(config)
        assertIs<VpnState.Starting>(harness.controller.connect(config.toConnectSpec(), false))
        harness.orchestrator.handleStart(config.configHash)

        assertEquals(1, harness.tunFactory.handles.size)
        assertEquals(listOf(true), harness.tunFactory.ipv6Values)
        assertEquals(1, harness.engineFactory.engines.size)
        val engine = harness.engineFactory.engines.single()
        assertEquals(42, engine.startFd)
        assertEquals(config.configJson, engine.configJson)
        assertIs<VpnState.Starting>(harness.controller.currentState)
        assertNull(harness.registry.poll())
        assertEquals(1, harness.scheduler.active(5_000L).size)
        assertEquals(0, harness.monitor.registerCalls)
        assertEquals(1, harness.notifier.count("startConnecting"))

        engine.emitState(EngineState.READY.code)
        val connected = assertIs<VpnState.Connected>(harness.controller.currentState)
        assertEquals(1L, connected.generation)
        assertEquals(0, harness.scheduler.active(5_000L).size)
        assertEquals(1, harness.monitor.registerCalls)
        assertEquals(listOf("updateConnected:UDP A"), harness.notifier.calls.filter { it.startsWith("updateConnected") })
        engine.emitLog(2, "ENGINE_READY", "ready")
        assertTrue(harness.log.entries.value.any { it.eventCode == "ENGINE_READY" })

        harness.orchestrator.handleStop()
        assertEquals(VpnState.Idle, harness.controller.currentState)
        assertFalse(harness.persistence.state.desired)
        assertTrue(harness.tunFactory.handles.single().closed)
        assertEquals(1, engine.closeCalls)
        assertNull(harness.registry.poll())
        assertEquals(1, harness.monitor.unregisterCalls)
        assertEquals(1, harness.notifier.count("stopForeground"))
        assertEquals(1, harness.notifier.count("stopSelf"))
    }

    @Test
    fun readyTimeoutFailsClosesResourcesAndIgnoresLateCallbacks() {
        val harness = Harness()
        val config = snapshot()
        val engine = harness.connectAndStart(config)
        assertTrue(harness.scheduler.active(5_000L).isNotEmpty())

        assertTrue(harness.scheduler.runFirst(5_000L))
        val error = assertIs<VpnState.Error>(harness.controller.currentState)
        assertEquals(AetherErrorCode.ENGINE_START_FAILED, error.error.code)
        assertEquals(1L, error.generation)
        assertFalse(harness.persistence.state.desired)
        assertTrue(harness.tunFactory.handles.single().closed)
        assertEquals(1, engine.closeCalls)
        assertNull(harness.registry.poll())
        assertEquals(1, harness.notifier.notifyErrorCalls)
        assertEquals(1, harness.notifier.count("stopSelf"))

        engine.emitState(EngineState.READY.code)
        assertEquals(error, harness.controller.currentState)
        assertEquals(1, harness.notifier.count("stopSelf"))
    }

    @Test
    fun tunEstablishAndEngineFailuresFailClosed() {
        val config = snapshot()

        val tunFailure = Harness()
        tunFailure.tunFactory.error = TunEstablishException("null pfd")
        tunFailure.loader.startResults[config.configHash] = ConfigSnapshotResult.Ready(config)
        tunFailure.controller.connect(config.toConnectSpec(), false)
        tunFailure.orchestrator.handleStart(config.configHash)
        val tunError = assertIs<VpnState.Error>(tunFailure.controller.currentState)
        assertEquals(AetherErrorCode.TUN_ESTABLISH_FAILED, tunError.error.code)
        assertTrue(tunFailure.engineFactory.engines.isEmpty())
        assertFalse(tunFailure.persistence.state.desired)
        assertEquals(1, tunFailure.notifier.count("stopSelf"))

        val createFailure = Harness()
        createFailure.engineFactory.createError = NativeEngineException(
            AetherErrorCode.CONFIG_INVALID,
            "INVALID_CONFIG: unsupported",
        )
        createFailure.loader.startResults[config.configHash] = ConfigSnapshotResult.Ready(config)
        createFailure.controller.connect(config.toConnectSpec(), false)
        createFailure.orchestrator.handleStart(config.configHash)
        val createError = assertIs<VpnState.Error>(createFailure.controller.currentState)
        assertEquals(AetherErrorCode.CONFIG_INVALID, createError.error.code)
        assertEquals("INVALID_CONFIG: unsupported", createError.error.detail)
        assertTrue(createFailure.tunFactory.handles.single().closed)
        assertEquals(1, createFailure.notifier.count("stopSelf"))

        val startFailure = Harness()
        startFailure.loader.startResults[config.configHash] = ConfigSnapshotResult.Ready(config)
        startFailure.controller.connect(config.toConnectSpec(), false)
        val customFactory = object : EngineFactory {
            override fun create(configJson: String, callbacks: NativeCallbacks): DnsEngine =
                FakeEngine().apply {
                    this.configJson = configJson
                    this.callbacks = callbacks
                    startResult = NativeResult.UNSUPPORTED
                    lastErrorValue = "UNSUPPORTED: DOH"
                }
        }
        val failingOrchestrator = ServiceOrchestrator(
            controller = startFailure.controller,
            configLoader = startFailure.loader,
            engineFactory = customFactory,
            tunFactory = startFailure.tunFactory,
            protector = { true },
            notifier = startFailure.notifier,
            networkMonitor = startFailure.monitor,
            registry = startFailure.registry,
            log = startFailure.log,
            scheduler = startFailure.scheduler,
            post = { it() },
        )
        failingOrchestrator.handleStart(config.configHash)
        val startError = assertIs<VpnState.Error>(startFailure.controller.currentState)
        assertEquals(AetherErrorCode.CONFIG_INVALID, startError.error.code)
        assertEquals("UNSUPPORTED: DOH", startError.error.detail)
        assertTrue(startFailure.tunFactory.handles.single().closed)
        assertEquals(1, startFailure.notifier.count("stopSelf"))
    }

    @Test
    fun notifierFailureAndInvalidSnapshotStopBeforeCreatingTun() {
        val notifierFailure = Harness()
        notifierFailure.notifier.startError = SecurityException("denied")
        val config = snapshot()
        notifierFailure.loader.startResults[config.configHash] = ConfigSnapshotResult.Ready(config)
        notifierFailure.controller.connect(config.toConnectSpec(), false)
        notifierFailure.orchestrator.handleStart(config.configHash)
        val error = assertIs<VpnState.Error>(notifierFailure.controller.currentState)
        assertEquals(AetherErrorCode.ENGINE_START_FAILED, error.error.code)
        assertTrue(notifierFailure.loader.startRequests.isEmpty())
        assertTrue(notifierFailure.tunFactory.handles.isEmpty())
        assertTrue(notifierFailure.engineFactory.engines.isEmpty())
        assertEquals(1, notifierFailure.notifier.count("stopSelf"))

        val invalid = Harness()
        invalid.loader.startResults[config.configHash] =
            ConfigSnapshotResult.Invalid(AetherError(AetherErrorCode.CONFIG_INVALID, "bad"))
        invalid.controller.connect(config.toConnectSpec(), false)
        invalid.orchestrator.handleStart(config.configHash)
        val invalidError = assertIs<VpnState.Error>(invalid.controller.currentState)
        assertEquals(AetherErrorCode.CONFIG_INVALID, invalidError.error.code)
        assertTrue(invalid.tunFactory.handles.isEmpty())
        assertEquals(1, invalid.loader.startRequests.size)
        assertEquals(1, invalid.notifier.count("stopForeground"))
        assertEquals(1, invalid.notifier.count("stopSelf"))
    }

    @Test
    fun duplicateStartIsNoOpAndStaleCommandsAreIgnored() {
        val harness = Harness()
        val config = snapshot()
        val engine = harness.connectStartAndReady(config)
        val sendsBefore = harness.engineFactory.engines.size

        harness.orchestrator.handleStart(config.configHash)
        assertEquals(sendsBefore, harness.engineFactory.engines.size)
        assertEquals(1, harness.tunFactory.handles.size)
        assertEquals(2, harness.notifier.calls.count { it == "updateConnected:UDP A" })
        assertEquals(1, harness.notifier.count("startConnecting"))
        assertEquals(0, harness.notifier.count("stopSelf"))
        assertIs<VpnState.Connected>(harness.controller.currentState)

        harness.orchestrator.handleRestart("f".repeat(64))
        harness.orchestrator.handleStart("e".repeat(64))
        assertIs<VpnState.Connected>(harness.controller.currentState)
        assertEquals(1, harness.engineFactory.engines.size)
        assertFalse(harness.tunFactory.handles.single().closed)
        assertEquals(0, engine.closeCalls)
        assertTrue(harness.log.entries.value.any { it.eventCode == "VPN_STALE_COMMAND" })
    }

    @Test
    fun restartRebuildsSessionWithNewResolverAndClosesOld() {
        val harness = Harness()
        val first = snapshot("udp-a")
        val firstEngine = harness.connectStartAndReady(first)
        val firstTun = harness.tunFactory.handles.single()
        assertEquals(first.configJson, firstEngine.configJson)

        val second = snapshot("udp-b")
        assertTrue(first.configHash != second.configHash)
        harness.loader.startResults[second.configHash] = ConfigSnapshotResult.Ready(second)
        assertTrue(harness.controller.requestRestart(second.toConnectSpec()))
        val restarted = assertIs<VpnState.Starting>(harness.controller.currentState)
        assertEquals(2L, restarted.generation)
        harness.orchestrator.handleRestart(second.configHash)

        assertEquals(2, harness.tunFactory.handles.size)
        assertTrue(firstTun.closed)
        assertEquals(1, firstEngine.closeCalls)
        assertEquals(2, harness.engineFactory.engines.size)
        val secondEngine = harness.engineFactory.engines[1]
        assertEquals(second.configJson, secondEngine.configJson)
        assertEquals(second.configHash, harness.loader.startRequests.last())
        assertIs<VpnState.Starting>(harness.controller.currentState)
        // Old session's late callbacks are ignored by token and generation.
        firstEngine.emitState(EngineState.READY.code)
        assertIs<VpnState.Starting>(harness.controller.currentState)

        secondEngine.emitState(EngineState.READY.code)
        val connected = assertIs<VpnState.Connected>(harness.controller.currentState)
        assertEquals(2L, connected.generation)
        assertEquals(42, firstEngine.startFd)
        assertEquals(42, secondEngine.startFd)
        assertTrue(harness.notifier.calls.contains("updateConnected:UDP B"))
        assertEquals(1, harness.monitor.unregisterCalls)
        assertEquals(2, harness.monitor.registerCalls)
        assertEquals(0, harness.notifier.count("stopSelf"))

        harness.orchestrator.handleRestart(first.configHash)
        assertIs<VpnState.Connected>(harness.controller.currentState)
        assertEquals(2, harness.engineFactory.engines.size)
    }

    @Test
    fun stopWhileStartingCancelsTimeoutAndIgnoresLateReady() {
        val harness = Harness()
        val config = snapshot()
        val engine = harness.connectAndStart(config)
        assertEquals(1, harness.scheduler.active(5_000L).size)
        harness.orchestrator.handleStop()

        assertEquals(VpnState.Idle, harness.controller.currentState)
        assertTrue(harness.scheduler.active(5_000L).isEmpty())
        assertTrue(harness.tunFactory.handles.single().closed)
        assertEquals(1, engine.closeCalls)
        assertEquals(1, harness.notifier.count("stopSelf"))
        engine.emitState(EngineState.READY.code)
        assertEquals(VpnState.Idle, harness.controller.currentState)
        assertEquals(1, harness.notifier.count("stopSelf"))
    }

    @Test
    fun networkLossReconnectsRecoversAndTimesOutAfterThirtySeconds() {
        val harness = Harness()
        val config = snapshot()
        val engine = harness.connectStartAndReady(config)
        assertEquals(1, harness.monitor.registerCalls)

        harness.monitor.loseNetwork()
        assertIs<VpnState.Reconnecting>(harness.controller.currentState)
        assertEquals(1, engine.networkChangeCalls)
        assertEquals(1, harness.notifier.count("updateWaitingForNetwork"))
        assertEquals(1, harness.scheduler.active(30_000L).size)

        harness.monitor.networkAvailable()
        assertIs<VpnState.Connected>(harness.controller.currentState)
        assertEquals(2, engine.networkChangeCalls)
        assertTrue(harness.scheduler.active(30_000L).isEmpty())
        assertEquals(2, harness.notifier.calls.count { it == "updateConnected:UDP A" })

        harness.monitor.capabilitiesChanged()
        assertEquals(3, engine.networkChangeCalls)

        harness.monitor.loseNetwork()
        assertIs<VpnState.Reconnecting>(harness.controller.currentState)
        assertTrue(harness.scheduler.runFirst(30_000L))
        val error = assertIs<VpnState.Error>(harness.controller.currentState)
        assertEquals(AetherErrorCode.UPSTREAM_UNAVAILABLE, error.error.code)
        assertFalse(harness.persistence.state.desired)
        assertTrue(harness.tunFactory.handles.single().closed)
        assertEquals(1, engine.closeCalls)
        assertEquals(1, harness.monitor.unregisterCalls)
        assertEquals(1, harness.notifier.notifyErrorCalls)
        assertEquals(1, harness.notifier.count("stopSelf"))
    }

    @Test
    fun engineFatalStopsSessionAndIgnoresFollowingCallbacks() {
        val harness = Harness()
        val config = snapshot()
        val engine = harness.connectStartAndReady(config)
        engine.lastErrorValue = "RUNTIME: worker stopped"
        engine.emitState(EngineState.FATAL.code)

        val error = assertIs<VpnState.Error>(harness.controller.currentState)
        assertEquals(AetherErrorCode.ENGINE_START_FAILED, error.error.code)
        assertEquals("RUNTIME: worker stopped", error.error.detail)
        assertFalse(harness.persistence.state.desired)
        assertTrue(harness.tunFactory.handles.single().closed)
        assertEquals(1, engine.closeCalls)
        assertNull(harness.registry.poll())
        assertEquals(1, harness.notifier.notifyErrorCalls)
        assertEquals(1, harness.notifier.count("stopSelf"))

        engine.emitState(EngineState.READY.code)
        assertIs<VpnState.Error>(harness.controller.currentState)
    }

    @Test
    fun restoreNotDesiredInvalidAndReadyPaths() {
        val notDesired = Harness()
        notDesired.orchestrator.handleRestore()
        assertEquals(VpnState.Idle, notDesired.controller.currentState)
        assertEquals(1, notDesired.notifier.count("stopForeground"))
        assertEquals(1, notDesired.notifier.count("stopSelf"))
        assertTrue(notDesired.loader.startRequests.isEmpty())

        val invalidConfig = snapshot()
        val desired = DesiredVpnState(
            desired = true,
            activeResolverId = invalidConfig.activeResolverId,
            fallbackResolverIds = invalidConfig.fallbackResolverIds,
            configHash = invalidConfig.configHash,
            updatedAt = 5L,
        )
        val invalid = Harness(initialDesired = desired)
        assertEquals(VpnState.NeedsRestore, invalid.controller.currentState)
        invalid.loader.restoreResult =
            RestoreLoadResult.Invalid(AetherError(AetherErrorCode.CONFIG_INVALID, "bad"))
        invalid.orchestrator.handleRestore()
        val invalidError = assertIs<VpnState.Error>(invalid.controller.currentState)
        assertEquals(AetherErrorCode.CONFIG_INVALID, invalidError.error.code)
        assertFalse(invalid.persistence.state.desired)
        assertTrue(invalid.tunFactory.handles.isEmpty())
        assertEquals(1, invalid.notifier.count("stopSelf"))

        val ready = Harness(initialDesired = desired)
        ready.loader.restoreResult = RestoreLoadResult.Ready(invalidConfig)
        ready.orchestrator.handleRestore()
        assertIs<VpnState.Starting>(ready.controller.currentState)
        assertEquals(1, ready.tunFactory.handles.size)
        assertEquals(1, ready.engineFactory.engines.size)
        assertEquals(1, ready.notifier.count("startConnecting"))
        val engine = ready.engineFactory.engines.single()
        engine.emitState(EngineState.READY.code)
        assertIs<VpnState.Connected>(ready.controller.currentState)

        ready.orchestrator.handleRestore()
        assertEquals(1, ready.tunFactory.handles.size)
        assertEquals(2, ready.notifier.calls.count { it == "updateConnected:UDP A" })
    }

    @Test
    fun revokeAndDestroyTearDownAndClearPendingEvents() {
        val revoked = Harness()
        val config = snapshot()
        val revokedEngine = revoked.connectStartAndReady(config)
        revoked.orchestrator.handleRevoke()
        assertEquals(VpnState.Revoked(1L), revoked.controller.currentState)
        assertFalse(revoked.persistence.state.desired)
        assertTrue(revoked.tunFactory.handles.single().closed)
        assertEquals(1, revokedEngine.closeCalls)
        assertEquals(1, revoked.monitor.unregisterCalls)
        assertEquals(1, revoked.notifier.count("stopSelf"))
        revokedEngine.emitState(EngineState.READY.code)
        assertEquals(VpnState.Revoked(1L), revoked.controller.currentState)
        revoked.orchestrator.handleDestroy()
        assertEquals(VpnState.Revoked(1L), revoked.controller.currentState)
        assertEquals(1, revokedEngine.closeCalls)

        val destroyed = Harness()
        val destroyedEngine = destroyed.connectStartAndReady(config)
        destroyed.orchestrator.handleDestroy()
        val error = assertIs<VpnState.Error>(destroyed.controller.currentState)
        assertEquals(AetherErrorCode.INTERNAL, error.error.code)
        assertFalse(destroyed.persistence.state.desired)
        assertTrue(destroyed.tunFactory.handles.single().closed)
        assertEquals(1, destroyedEngine.closeCalls)
        assertNull(destroyed.registry.poll())
        assertEquals(0, destroyed.notifier.count("stopSelf"))
        val logCount = destroyed.log.entries.value.size
        destroyedEngine.emitLog(2, "AFTER_DESTROY", "ignored")
        destroyedEngine.emitState(EngineState.READY.code)
        assertEquals(logCount, destroyed.log.entries.value.size)
        assertFalse(destroyed.log.entries.value.any { it.eventCode == "AFTER_DESTROY" })
    }

    @Test
    fun protectCallbackDelegatesToServiceProtectorAndFailsClosed() {
        val harness = Harness()
        val config = snapshot()
        harness.loader.startResults[config.configHash] = ConfigSnapshotResult.Ready(config)
        harness.controller.connect(config.toConnectSpec(), false)
        harness.orchestrator.handleStart(config.configHash)
        val callbacks = assertNotNull(harness.engineFactory.engines.single().callbacks)

        assertTrue(callbacks.protectSocket(77))
        assertEquals(listOf(77), harness.protectedFds)
        harness.protectResult = false
        assertFalse(callbacks.protectSocket(78))
        harness.protectThrows = true
        assertFalse(callbacks.protectSocket(79))
        assertEquals(listOf(77, 78, 79), harness.protectedFds)
    }

    @Test
    fun invalidIpv6SettingIsPassedToTunBuilder() {
        val harness = Harness()
        val config = snapshot(ipv6 = false)
        harness.loader.startResults[config.configHash] = ConfigSnapshotResult.Ready(config)
        harness.controller.connect(config.toConnectSpec(), false)
        harness.orchestrator.handleStart(config.configHash)
        assertEquals(listOf(false), harness.tunFactory.ipv6Values)
    }

    @Test
    fun engineCallbacksAreQueuedUntilActorDrainsThem() {
        val controllerGateway = FakeGateway()
        val persistence = FakePersistence()
        val controller = VpnController(controllerGateway, persistence)
        val loader = FakeLoader()
        val engineFactory = FakeEngineFactory()
        val tunFactory = FakeTunFactory()
        val notifier = FakeNotifier()
        val monitor = FakeNetworkMonitor()
        val registry = ActiveEngineRegistry()
        val log = DiagnosticsLog()
        val queue = CopyOnWriteArrayList<() -> Unit>()
        val orchestrator = ServiceOrchestrator(
            controller = controller,
            configLoader = loader,
            engineFactory = engineFactory,
            tunFactory = tunFactory,
            protector = { true },
            notifier = notifier,
            networkMonitor = monitor,
            registry = registry,
            log = log,
            scheduler = FakeScheduler(),
            post = { queue += it },
        )
        val config = snapshot()
        loader.startResults[config.configHash] = ConfigSnapshotResult.Ready(config)
        controller.connect(config.toConnectSpec(), false)
        orchestrator.handleStart(config.configHash)
        val engine = engineFactory.engines.single()
        engine.emitState(EngineState.READY.code)
        assertTrue(queue.isNotEmpty())
        assertIs<VpnState.Starting>(controller.currentState)
        while (queue.isNotEmpty()) {
            queue.removeAt(0).invoke()
        }
        assertIs<VpnState.Connected>(controller.currentState)
        assertEquals(1, monitor.registerCalls)
    }

    @Test
    fun restoredConfigurationIsPassedToEngine() {
        val harness = Harness()
        val config = snapshot(activeId = "udp-b", ipv6 = false)
        val engine = harness.connectStartAndReady(config)
        assertTrue(engine.configJson.contains("\"ipv6\":false"))
        assertTrue(engine.configJson.contains("\"id\":\"udp-b\""))
        assertEquals(false, harness.tunFactory.ipv6Values.single())
        assertNotNull(engine.callbacks)
        assertTrue(harness.notifier.calls.contains("updateConnected:UDP B"))
    }

    @Test
    fun nullStartHashSatisfiesForegroundObligationAndFailsClosed() {
        val harness = Harness()
        harness.orchestrator.handleStart(null)

        val error = assertIs<VpnState.Error>(harness.controller.currentState)
        assertEquals(AetherErrorCode.CONFIG_INVALID, error.error.code)
        assertEquals(1, harness.notifier.count("startConnecting"))
        assertEquals(1, harness.notifier.count("stopForeground"))
        assertEquals(1, harness.notifier.count("stopSelf"))
        assertEquals(1, harness.notifier.notifyErrorCalls)
        assertTrue(harness.loader.startRequests.isEmpty())
        assertTrue(harness.tunFactory.handles.isEmpty())
        assertTrue(harness.engineFactory.engines.isEmpty())
        assertFalse(harness.persistence.state.desired)
    }

    @Test
    fun staleStartWithoutSessionSatisfiesForegroundObligationThenStops() {
        val harness = Harness()
        harness.orchestrator.handleStart("a".repeat(64))

        assertEquals(VpnState.Idle, harness.controller.currentState)
        assertTrue(harness.loader.startRequests.isEmpty())
        assertTrue(harness.tunFactory.handles.isEmpty())
        assertTrue(harness.engineFactory.engines.isEmpty())
        assertEquals(0, harness.notifier.notifyErrorCalls)
        assertEquals(1, harness.notifier.count("startConnecting"))
        assertEquals(1, harness.notifier.count("stopForeground"))
        assertEquals(1, harness.notifier.count("stopSelf"))
        assertTrue(harness.log.entries.value.any { it.eventCode == "VPN_STALE_COMMAND" })
    }

    @Test
    fun duplicateRestartIsNoOpAndDoesNotRebuild() {
        val harness = Harness()
        val config = snapshot()
        val engine = harness.connectStartAndReady(config)
        val starts = harness.notifier.count("startConnecting")
        val updates = harness.notifier.calls.count { it == "updateConnected:UDP A" }

        harness.orchestrator.handleRestart(config.configHash)

        assertIs<VpnState.Connected>(harness.controller.currentState)
        assertEquals(starts, harness.notifier.count("startConnecting"))
        assertEquals(updates + 1, harness.notifier.calls.count { it == "updateConnected:UDP A" })
        assertEquals(1, harness.tunFactory.handles.size)
        assertEquals(1, harness.engineFactory.engines.size)
        assertEquals(0, engine.closeCalls)
        assertEquals(0, harness.notifier.count("stopSelf"))
    }
}
