package app.aetherdns.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NativeAndStatsContractTest {
    @Test
    fun resultCodesAndStatesAreFrozen() {
        val codes = listOf(
            NativeResult.OK,
            NativeResult.INVALID_CONFIG,
            NativeResult.ALREADY_RUNNING,
            NativeResult.NOT_RUNNING,
            NativeResult.TUN_IO,
            NativeResult.RUNTIME,
            NativeResult.PANIC,
            NativeResult.PROTECT_FAILED,
            NativeResult.RESOURCE_EXHAUSTED,
            NativeResult.UNSUPPORTED,
        )
        assertEquals((0..9).toList(), codes)

        assertEquals(0, EngineState.CREATED.code)
        assertEquals("CREATED", EngineState.CREATED.wireName)
        assertEquals(EngineState.STOPPED, EngineState.fromCode(4))
        assertEquals(EngineState.FATAL, EngineState.fromWireName("FATAL"))
        assertNull(EngineState.fromCode(6))
        assertNull(EngineState.fromWireName("BROKEN"))
    }

    @Test
    fun errorMapperCoversNativeCodes() {
        assertNull(ErrorMapper.fromNativeResult(NativeResult.OK))
        assertNull(ErrorMapper.fromNativeResult(NativeResult.ALREADY_RUNNING))
        assertNull(ErrorMapper.fromNativeResult(NativeResult.NOT_RUNNING))
        assertEquals(AetherErrorCode.CONFIG_INVALID, ErrorMapper.fromNativeResult(NativeResult.INVALID_CONFIG))
        assertEquals(AetherErrorCode.TUN_ESTABLISH_FAILED, ErrorMapper.fromNativeResult(NativeResult.TUN_IO))
        assertEquals(AetherErrorCode.ENGINE_START_FAILED, ErrorMapper.fromNativeResult(NativeResult.RUNTIME))
        assertEquals(AetherErrorCode.INTERNAL, ErrorMapper.fromNativeResult(NativeResult.PANIC))
        assertEquals(AetherErrorCode.PROTECT_FAILED, ErrorMapper.fromNativeResult(NativeResult.PROTECT_FAILED))
        assertEquals(AetherErrorCode.RESOURCE_EXHAUSTED, ErrorMapper.fromNativeResult(NativeResult.RESOURCE_EXHAUSTED))
        assertEquals(AetherErrorCode.CONFIG_INVALID, ErrorMapper.fromNativeResult(NativeResult.UNSUPPORTED))
        assertEquals(AetherErrorCode.INTERNAL, ErrorMapper.fromNativeResult(99))
        assertEquals(AetherErrorCode.CONFIG_INVALID, ErrorMapper.fromCreateError("INVALID_CONFIG: primary.id: bad"))
        assertEquals(AetherErrorCode.INTERNAL, ErrorMapper.fromCreateError("PANIC: boom"))
        assertEquals(AetherErrorCode.INTERNAL, ErrorMapper.fromCreateError("other"))
    }

    @Test
    fun parsesStatsSchemaOneWithForwardCompatibleFields() {
        val json = """
            {
              "schema": 1,
              "engineVersion": "0.1.0",
              "state": "READY",
              "uptimeMs": 123456,
              "queries": 4201,
              "unknownFutureField": {"ignored": true},
              "drops": {
                "ipMalformed": 1,
                "unexpectedDestination": 2,
                "ipFamilyDisabled": 3,
                "oversizeUdp": 4,
                "clientTcpUnsupported": 5
              },
              "resolvers": [
                {"id": "cloudflare-doh", "protocol": "DOH", "latencyMsP50": 21, "failures": 0, "lastError": null}
              ],
              "rcode": {"NOERROR": 3900, "NXDOMAIN": 180}
            }
        """.trimIndent()
        val stats = EngineStatsCodec.parse(json).getOrThrow()
        assertEquals(1, stats.schema)
        assertEquals("0.1.0", stats.engineVersion)
        assertEquals(EngineState.READY, stats.engineStateOrNull())
        assertEquals(4201L, stats.queries)
        assertEquals(0L, stats.cacheHits)
        assertEquals(2L, stats.drops.unexpectedDestination)
        assertEquals(3L, stats.drops.ipFamilyDisabled)
        assertEquals(4L, stats.drops.oversizeUdp)
        assertEquals(5L, stats.drops.clientTcpUnsupported)
        assertEquals(3900L, stats.rcode["NOERROR"])
        assertEquals(1, stats.resolvers.size)
        assertNotNull(stats.resolvers.first().latencyMsP50)
    }

    @Test
    fun rejectsInvalidOrOversizedStats() {
        assertTrue(EngineStatsCodec.parse("""{"schema":2,"engineVersion":"0.1.0","state":"READY"}""").isFailure)
        assertTrue(EngineStatsCodec.parse("""{"schema":1,"engineVersion":"0.1.0","state":"BROKEN"}""").isFailure)
        assertTrue(EngineStatsCodec.parse("""{"schema":1,"engineVersion":"","state":"READY"}""").isFailure)
        assertTrue(EngineStatsCodec.parse(" ".repeat(EngineStatsCodec.MAX_STATS_BYTES + 1)).isFailure)
    }

    @Test
    fun configCodecRoundTripsJson() {
        val config = EngineConfig(
            schema = 1,
            primary = ResolverConfig(
                id = "example-udp",
                protocol = DnsProtocol.PLAIN_UDP,
                addresses = listOf("9.9.9.9"),
            ),
        )
        val encoded = EngineConfigCodec.encode(config)
        val decoded = EngineConfigCodec.parse(encoded)
        val valid = decoded as ConfigValidationResult.Valid
        assertEquals(config, valid.config)
    }
}
