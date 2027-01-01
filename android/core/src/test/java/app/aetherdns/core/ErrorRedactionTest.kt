package app.aetherdns.core

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ErrorRedactionTest {
    @Test
    fun mapsExceptionsToStableCodes() {
        assertEquals(AetherErrorCode.PERMISSION_DENIED, ErrorMapper.fromException(SecurityException("no")))
        assertEquals(AetherErrorCode.CONFIG_INVALID, ErrorMapper.fromException(IllegalArgumentException("bad")))
        assertEquals(AetherErrorCode.INTERNAL, ErrorMapper.fromException(IllegalStateException("boom")))
        assertEquals(AetherErrorCode.INTERNAL, ErrorMapper.fromException(IOException("io")))
    }

    @Test
    fun mapsNativeErrorPrefixesWhileSanitizingDetails() {
        assertEquals(
            AetherError(AetherErrorCode.CONFIG_INVALID, "INVALID_CONFIG: bad"),
            ErrorMapper.fromNativeMessage("INVALID_CONFIG: bad"),
        )
        assertEquals(
            AetherError(AetherErrorCode.CONFIG_INVALID, "UNSUPPORTED: DOH"),
            ErrorMapper.fromNativeMessage("UNSUPPORTED: DOH"),
        )
        assertEquals(
            AetherError(AetherErrorCode.TUN_ESTABLISH_FAILED, "TUN_IO: eof"),
            ErrorMapper.fromNativeMessage("TUN_IO: eof"),
        )
        assertEquals(
            AetherError(AetherErrorCode.PROTECT_FAILED, "PROTECT_FAILED: fd"),
            ErrorMapper.fromNativeMessage("PROTECT_FAILED: fd"),
        )
        assertEquals(
            AetherError(AetherErrorCode.RESOURCE_EXHAUSTED, "RESOURCE_EXHAUSTED: full"),
            ErrorMapper.fromNativeMessage("RESOURCE_EXHAUSTED: full"),
        )
        assertEquals(
            AetherError(AetherErrorCode.ENGINE_START_FAILED, "RUNTIME: stopped"),
            ErrorMapper.fromNativeMessage("RUNTIME: stopped"),
        )
        assertEquals(
            AetherError(AetherErrorCode.INTERNAL, "PANIC: boom"),
            ErrorMapper.fromNativeMessage("PANIC: boom"),
        )
        assertEquals(
            AetherError(AetherErrorCode.INTERNAL, "mystery"),
            ErrorMapper.fromNativeMessage("mystery"),
        )
        assertEquals(AetherError(AetherErrorCode.INTERNAL, null), ErrorMapper.fromNativeMessage(null))
        assertEquals(AetherError(AetherErrorCode.INTERNAL, null), ErrorMapper.fromNativeMessage("  "))
        assertEquals(
            AetherError(
                AetherErrorCode.CONFIG_INVALID,
                "INVALID_CONFIG: https://***@dns.example/dns-query?token=***",
            ),
            ErrorMapper.fromNativeMessage("INVALID_CONFIG: https://user:pass@dns.example/dns-query?token=secret"),
        )
    }

    @Test
    fun redactsUrlUserinfoAndQueryValuesAndBoundsLength() {
        assertEquals(
            "https://***@dns.example/dns-query?token=***",
            ErrorMapper.sanitizeDetail("https://user:secret@dns.example/dns-query?token=abc123"),
        )
        assertEquals(
            "/dns-query?key=***&x=***",
            ErrorMapper.sanitizeDetail(" /dns-query?key=topsecret&x=1\n"),
        )
        assertNull(ErrorMapper.sanitizeDetail("   "))
        assertNull(ErrorMapper.sanitizeDetail(null))
        val bounded = ErrorMapper.sanitizeDetail("x".repeat(500))
        assertEquals(256, bounded?.length)
    }
}
