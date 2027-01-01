package app.aetherdns.vpn

import app.aetherdns.core.AetherErrorCode
import app.aetherdns.core.DesiredVpnState
import app.aetherdns.core.ErrorMapper
import app.aetherdns.core.NativeResult
import app.aetherdns.native.DnsEngine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ActiveEngineRegistryAndBootPolicyTest {
    private class StubEngine : DnsEngine {
        var json: String? = null
        var throwOnStats = false
        var startResult: Int = NativeResult.OK
        override fun start(tunFd: Int): Int = startResult
        override fun stop() = Unit
        override fun statsJson(): String? {
            if (throwOnStats) throw IllegalStateException("stats failed")
            return json
        }

        override fun lastError(): String = ""
        override fun onNetworkChanged() = Unit
        override fun close() = Unit
    }

    @Test
    fun registryReturnsParsedStatsAndNeverFabricatesValues() {
        val registry = ActiveEngineRegistry()
        assertNull(registry.poll())
        val engine = StubEngine()
        registry.set(engine)
        assertNull(registry.poll())
        engine.json = """{"schema":1,"engineVersion":"0.1.0","state":"READY","queries":9}"""
        val stats = registry.poll()
        assertEquals("0.1.0", stats?.engineVersion)
        assertEquals(9L, stats?.queries)
        engine.json = """{"schema":2,"engineVersion":"0.1.0","state":"READY"}"""
        assertNull(registry.poll())
        engine.json = """{"schema":1,"engineVersion":"0.1.0","state":"BROKEN"}"""
        assertNull(registry.poll())
        engine.json = "not json"
        assertNull(registry.poll())
        engine.throwOnStats = true
        assertNull(registry.poll())
        registry.set(null)
        assertNull(registry.poll())
    }

    @Test
    fun bootRestorePolicyRequiresAllowedActionAutoStartAndDesiredState() {
        val connected = DesiredVpnState(
            desired = true,
            activeResolverId = "udp-a",
            configHash = "a".repeat(64),
            updatedAt = 1L,
        )
        val disconnected = connected.copy(desired = false)

        assertTrue(BootRestorePolicy.isAllowedAction("android.intent.action.BOOT_COMPLETED"))
        assertTrue(BootRestorePolicy.isAllowedAction("android.intent.action.MY_PACKAGE_REPLACED"))
        assertFalse(BootRestorePolicy.isAllowedAction("android.intent.action.QUICKBOOT_POWERON"))
        assertFalse(BootRestorePolicy.isAllowedAction("app.aetherdns.CUSTOM"))
        assertFalse(BootRestorePolicy.isAllowedAction(null))

        assertTrue(
            BootRestorePolicy.shouldAttempt(
                "android.intent.action.BOOT_COMPLETED",
                autoStartOnBoot = true,
                desired = connected,
            ),
        )
        assertTrue(
            BootRestorePolicy.shouldAttempt(
                "android.intent.action.MY_PACKAGE_REPLACED",
                autoStartOnBoot = true,
                desired = connected,
            ),
        )
        assertFalse(
            BootRestorePolicy.shouldAttempt(
                "android.intent.action.BOOT_COMPLETED",
                autoStartOnBoot = false,
                desired = connected,
            ),
        )
        assertFalse(
            BootRestorePolicy.shouldAttempt(
                "android.intent.action.BOOT_COMPLETED",
                autoStartOnBoot = null,
                desired = connected,
            ),
        )
        assertFalse(
            BootRestorePolicy.shouldAttempt(
                "android.intent.action.BOOT_COMPLETED",
                autoStartOnBoot = true,
                desired = disconnected,
            ),
        )
        assertFalse(
            BootRestorePolicy.shouldAttempt(
                "android.intent.action.QUICKBOOT_POWERON",
                autoStartOnBoot = true,
                desired = connected,
            ),
        )
    }

    @Test
    fun errorMapperMapsUnsupportedPrefixToConfigInvalid() {
        assertEquals(
            AetherErrorCode.CONFIG_INVALID,
            ErrorMapper.fromNativeMessage("UNSUPPORTED: protocol DOT").code,
        )
    }
}
