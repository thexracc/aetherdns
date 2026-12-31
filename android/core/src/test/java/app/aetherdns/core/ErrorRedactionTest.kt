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
