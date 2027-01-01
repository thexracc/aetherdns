package app.aetherdns.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ConfigSnapshotTest {
    private fun udp(
        id: String,
        name: String = id,
        addresses: List<String> = listOf("9.9.9.9"),
    ) = Resolver(
        id = id,
        name = name,
        protocol = DnsProtocol.PLAIN_UDP,
        addresses = addresses,
        source = ResolverSource.PRESET,
    )

    private val udpA = udp("udp-a", "UDP A", listOf("9.9.9.9", "149.112.112.112"))
    private val udpB = udp("udp-b", "UDP B", listOf("1.1.1.1"))
    private val udpC = udp("udp-c", "UDP C", listOf("8.8.8.8"))
    private val v6Only = udp("v6-only", "V6 Only", listOf("2606:4700:4700::1111"))
    private val dot = Resolver(
        id = "dot-a",
        name = "DoT A",
        protocol = DnsProtocol.DOT,
        host = "dns.example.com",
        addresses = listOf("1.1.1.1"),
        source = ResolverSource.PRESET,
    )

    @Test
    fun buildsStableSnapshotFromExactSelection() {
        val settings = AppSettings(
            ipv6 = true,
            activeResolverId = "udp-a",
            fallbackResolverIds = listOf("udp-b", "udp-c"),
        )
        val result = assertIs<ConfigSnapshotResult.Ready>(
            ConfigSnapshotBuilder.build(settings, listOf(udpA, udpB, udpC, dot)),
        )
        val snapshot = result.snapshot
        assertEquals("udp-a", snapshot.activeResolverId)
        assertEquals(listOf("udp-b", "udp-c"), snapshot.fallbackResolverIds)
        assertEquals("UDP A", snapshot.activeResolverName)
        assertEquals(true, snapshot.ipv6)
        assertEquals(1, snapshot.config.schema)
        assertEquals(listOf("9.9.9.9", "149.112.112.112"), snapshot.config.primary.addresses)
        assertEquals(listOf("udp-b", "udp-c"), snapshot.config.fallbacks.map { it.id })
        assertTrue(Regex("^[0-9a-f]{64}$").matches(snapshot.configHash))
        assertEquals(ConfigFingerprint.sha256Hex(snapshot.configJson), snapshot.configHash)
        assertEquals(ConfigValidationResult.Valid(snapshot.config), EngineConfigCodec.parse(snapshot.configJson))

        val again = assertIs<ConfigSnapshotResult.Ready>(
            ConfigSnapshotBuilder.build(settings, listOf(udpA, udpB, udpC, dot)),
        )
        assertEquals(snapshot.configHash, again.snapshot.configHash)
        assertEquals(snapshot.configJson, again.snapshot.configJson)
    }

    @Test
    fun selectionChangesFingerprintAndNormalizesResolver() {
        val first = assertIs<ConfigSnapshotResult.Ready>(
            ConfigSnapshotBuilder.build(
                AppSettings(activeResolverId = "udp-a"),
                listOf(udpA),
            ),
        )
        val second = assertIs<ConfigSnapshotResult.Ready>(
            ConfigSnapshotBuilder.build(
                AppSettings(activeResolverId = "udp-b"),
                listOf(udpA, udpB),
            ),
        )
        assertNotEquals(first.snapshot.configHash, second.snapshot.configHash)

        val padded = udpA.copy(name = "  UDP A  ", addresses = listOf(" 9.9.9.9 "))
        val normalized = assertIs<ConfigSnapshotResult.Ready>(
            ConfigSnapshotBuilder.build(
                AppSettings(activeResolverId = "udp-a"),
                listOf(padded),
            ),
        )
        assertEquals("UDP A", normalized.snapshot.activeResolverName)
        assertEquals(listOf("9.9.9.9"), normalized.snapshot.config.primary.addresses)
    }

    @Test
    fun invalidSelectionIsRejectedWithoutInventingResolvers() {
        fun invalid(settings: AppSettings, resolvers: List<Resolver> = listOf(udpA, udpB, udpC)) {
            val result = assertIs<ConfigSnapshotResult.Invalid>(
                ConfigSnapshotBuilder.build(settings, resolvers),
            )
            assertEquals(AetherErrorCode.CONFIG_INVALID, result.error.code)
        }

        invalid(AppSettings(activeResolverId = null))
        invalid(AppSettings(activeResolverId = "missing"))
        invalid(AppSettings(activeResolverId = "udp-a", fallbackResolverIds = listOf("udp-a")))
        invalid(AppSettings(activeResolverId = "udp-a", fallbackResolverIds = listOf("udp-b", "udp-b")))
        invalid(AppSettings(activeResolverId = "udp-a", fallbackResolverIds = listOf("missing")))
        invalid(
            AppSettings(
                activeResolverId = "udp-a",
                fallbackResolverIds = listOf("b", "c", "d", "e", "f"),
            ),
            listOf(udpA, udp("b"), udp("c"), udp("d"), udp("e"), udp("f")),
        )
    }

    @Test
    fun ipv6DisabledRequiresIpv4AndEncodesSetting() {
        val enabled = assertIs<ConfigSnapshotResult.Ready>(
            ConfigSnapshotBuilder.build(
                AppSettings(ipv6 = true, activeResolverId = "v6-only"),
                listOf(v6Only),
            ),
        )
        assertEquals(true, enabled.snapshot.config.ipv6)

        val rejected = assertIs<ConfigSnapshotResult.Invalid>(
            ConfigSnapshotBuilder.build(
                AppSettings(ipv6 = false, activeResolverId = "v6-only"),
                listOf(v6Only),
            ),
        )
        assertEquals(AetherErrorCode.CONFIG_INVALID, rejected.error.code)

        val disabled = assertIs<ConfigSnapshotResult.Ready>(
            ConfigSnapshotBuilder.build(
                AppSettings(ipv6 = false, activeResolverId = "udp-a"),
                listOf(udpA),
            ),
        )
        assertEquals(false, disabled.snapshot.ipv6)
        assertEquals(false, disabled.snapshot.config.ipv6)
        assertNotEquals(enabled.snapshot.configHash, disabled.snapshot.configHash)
    }

    @Test
    fun restoreRequiresExactPersistedHashAndSelection() {
        val snapshot = assertIs<ConfigSnapshotResult.Ready>(
            ConfigSnapshotBuilder.build(
                AppSettings(activeResolverId = "udp-a", fallbackResolverIds = listOf("udp-b")),
                listOf(udpA, udpB, udpC),
            ),
        ).snapshot
        val desired = DesiredVpnState(
            desired = true,
            activeResolverId = snapshot.activeResolverId,
            fallbackResolverIds = snapshot.fallbackResolverIds,
            configHash = snapshot.configHash,
            updatedAt = 123L,
        )
        val restored = assertIs<ConfigSnapshotResult.Ready>(
            ConfigSnapshotBuilder.buildForDesired(
                AppSettings(activeResolverId = "udp-c"),
                listOf(udpA, udpB, udpC),
                desired,
            ),
        )
        assertEquals(snapshot.configHash, restored.snapshot.configHash)
        assertEquals("udp-a", restored.snapshot.activeResolverId)
        assertEquals(listOf("udp-b"), restored.snapshot.fallbackResolverIds)

        fun invalid(desiredState: DesiredVpnState, settings: AppSettings = AppSettings()) {
            val result = assertIs<ConfigSnapshotResult.Invalid>(
                ConfigSnapshotBuilder.buildForDesired(settings, listOf(udpA, udpB, udpC), desiredState),
            )
            assertEquals(AetherErrorCode.CONFIG_INVALID, result.error.code)
        }

        invalid(desired.copy(desired = false))
        invalid(desired.copy(activeResolverId = null))
        invalid(desired.copy(configHash = null))
        invalid(desired.copy(configHash = "0".repeat(64)))
        invalid(desired.copy(activeResolverId = "udp-b"))
        invalid(desired, settings = AppSettings(ipv6 = false, activeResolverId = "udp-a"))
    }

    @Test
    fun fingerprintIsDeterministicLowercaseSha256() {
        val hash = ConfigFingerprint.sha256Hex("aetherdns")
        assertEquals(64, hash.length)
        assertEquals(hash, ConfigFingerprint.sha256Hex("aetherdns"))
        assertNotEquals(hash, ConfigFingerprint.sha256Hex("aetherdns2"))
        assertTrue(hash.all { it in '0'..'9' || it in 'a'..'f' })
    }
}
