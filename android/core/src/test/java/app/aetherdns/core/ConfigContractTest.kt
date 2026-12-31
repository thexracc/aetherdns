package app.aetherdns.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ConfigContractTest {
    private val validDoh = """
        {
          "schema": 1,
          "ipv6": true,
          "primary": {
            "id": "cloudflare-doh",
            "protocol": "DOH",
            "host": "cloudflare-dns.com",
            "port": 443,
            "dohPath": "/dns-query",
            "addresses": ["1.1.1.1", "1.0.0.1", "2606:4700:4700::1111"]
          },
          "fallbacks": []
        }
    """.trimIndent()

    private fun validJson(primary: String = "\"id\":\"udp\",\"protocol\":\"PLAIN_UDP\",\"addresses\":[\"9.9.9.9\"]"): String =
        """{"schema":1,"primary":{$primary}}"""

    @Test
    fun acceptsValidExampleAndDefaults() {
        val result = EngineConfigCodec.parse(validDoh)
        val valid = assertIs<ConfigValidationResult.Valid>(result)
        assertEquals(1, valid.config.schema)
        assertTrue(valid.config.ipv6)
        assertEquals(listOf("1.1.1.1", "1.0.0.1", "2606:4700:4700::1111"), valid.config.primary.addresses)
        assertEquals(DnsProtocol.DOH, valid.config.primary.protocol)

        val minimal = assertIs<ConfigValidationResult.Valid>(EngineConfigCodec.parse(validJson()))
        assertTrue(minimal.config.ipv6)
        assertTrue(minimal.config.fallbacks.isEmpty())
    }

    @Test
    fun rejectsUnknownFieldsAndWrongSchema() {
        val unknown = """{"schema":1,"primary":{"id":"udp","protocol":"PLAIN_UDP","addresses":["9.9.9.9"]},"routingMode":"STRICT"}"""
        assertIs<ConfigValidationResult.Invalid>(EngineConfigCodec.parse(unknown))

        val wrongSchema = """{"schema":2,"primary":{"id":"udp","protocol":"PLAIN_UDP","addresses":["9.9.9.9"]}}"""
        val invalid = assertIs<ConfigValidationResult.Invalid>(EngineConfigCodec.parse(wrongSchema))
        assertEquals("schema", invalid.path)
    }

    @Test
    fun ipv6DisabledRequiresIpv4PerResolver() {
        val ipv6Only = """{"schema":1,"ipv6":false,"primary":{"id":"v6","protocol":"PLAIN_UDP","addresses":["2606:4700:4700::1111"]}}"""
        val invalid = assertIs<ConfigValidationResult.Invalid>(EngineConfigCodec.parse(ipv6Only))
        assertTrue(invalid.message.contains("IPv4"))

        val mixed = """{"schema":1,"ipv6":false,"primary":{"id":"dual","protocol":"PLAIN_UDP","addresses":["1.1.1.1","2606:4700:4700::1111"]}}"""
        assertIs<ConfigValidationResult.Valid>(EngineConfigCodec.parse(mixed))
    }

    @Test
    fun enforcesLimitsAndAddressPolicy() {
        assertIs<ConfigValidationResult.Invalid>(EngineConfigCodec.parse(validJson("\"id\":\"p\",\"protocol\":\"PLAIN_UDP\"")))
        val tooManyAddresses = (1..9).joinToString(",") { "\"1.1.1.1\"" }
        assertIs<ConfigValidationResult.Invalid>(
            EngineConfigCodec.parse(validJson("\"id\":\"p\",\"protocol\":\"PLAIN_UDP\",\"addresses\":[$tooManyAddresses]")),
        )
        val fallback = """{"id":"f","protocol":"PLAIN_UDP","addresses":["1.1.1.1"]}"""
        val tooManyFallbacks = """{"schema":1,"primary":{"id":"p","protocol":"PLAIN_UDP","addresses":["1.1.1.1"]},"fallbacks":[$fallback,$fallback,$fallback,$fallback,$fallback]}"""
        val invalidFallbacks = assertIs<ConfigValidationResult.Invalid>(EngineConfigCodec.parse(tooManyFallbacks))
        assertEquals("fallbacks", invalidFallbacks.path)

        val duplicateId = """{"schema":1,"primary":{"id":"same","protocol":"PLAIN_UDP","addresses":["1.1.1.1"]},"fallbacks":[{"id":"same","protocol":"PLAIN_UDP","addresses":["1.1.1.1"]}]}"""
        assertIs<ConfigValidationResult.Invalid>(EngineConfigCodec.parse(duplicateId))

        val privateAddress = validJson("\"id\":\"p\",\"protocol\":\"PLAIN_UDP\",\"addresses\":[\"192.168.1.1\"]")
        assertIs<ConfigValidationResult.Invalid>(EngineConfigCodec.parse(privateAddress))
        val localAllowed = validJson("\"id\":\"p\",\"protocol\":\"PLAIN_UDP\",\"addresses\":[\"192.168.1.53\"],\"localResolver\":true")
        assertIs<ConfigValidationResult.Valid>(EngineConfigCodec.parse(localAllowed))

        for (bad in listOf(
            "127.0.0.1",
            "0.0.0.0",
            "169.254.1.1",
            "224.0.0.1",
            "255.255.255.255",
            "::1",
            "fe80::1",
            "fc00::1",
            "ff02::1",
            "::ffff:1.1.1.1",
            "::ffff:7f00:1",
        )) {
            assertIs<ConfigValidationResult.Invalid>(
                EngineConfigCodec.parse(validJson("\"id\":\"p\",\"protocol\":\"PLAIN_UDP\",\"addresses\":[\"$bad\"]")),
                "should reject $bad",
            )
        }
        val ulaAllowed = validJson("\"id\":\"p\",\"protocol\":\"PLAIN_UDP\",\"addresses\":[\"fd00::1\"],\"localResolver\":true")
        assertIs<ConfigValidationResult.Valid>(EngineConfigCodec.parse(ulaAllowed))
    }

    @Test
    fun enforcesProtocolSpecificFields() {
        assertIs<ConfigValidationResult.Invalid>(
            EngineConfigCodec.parse(validJson("\"id\":\"p\",\"protocol\":\"PLAIN_UDP\",\"host\":\"example.com\",\"addresses\":[\"1.1.1.1\"]")),
        )
        assertIs<ConfigValidationResult.Invalid>(
            EngineConfigCodec.parse(validJson("\"id\":\"p\",\"protocol\":\"DOT\",\"addresses\":[\"1.1.1.1\"]")),
        )
        assertIs<ConfigValidationResult.Valid>(
            EngineConfigCodec.parse(validJson("\"id\":\"p\",\"protocol\":\"DOT\",\"host\":\"one.one.one.one\",\"addresses\":[\"1.1.1.1\"]")),
        )
        assertIs<ConfigValidationResult.Valid>(
            EngineConfigCodec.parse(validJson("\"id\":\"p\",\"protocol\":\"DOT\",\"host\":\"1.1.1.1\"")),
        )
        assertIs<ConfigValidationResult.Invalid>(
            EngineConfigCodec.parse(validJson("\"id\":\"p\",\"protocol\":\"DOH\",\"host\":\"example.com\",\"dohPath\":\"dns-query\",\"addresses\":[\"1.1.1.1\"]")),
        )
        assertIs<ConfigValidationResult.Invalid>(
            EngineConfigCodec.parse(validJson("\"id\":\"p\",\"protocol\":\"DOH\",\"host\":\"example.com\",\"dohPath\":\"/dns-query#x\",\"addresses\":[\"1.1.1.1\"]")),
        )
    }

    @Test
    fun rejectsOversizedConfig() {
        assertIs<ConfigValidationResult.Invalid>(
            EngineConfigCodec.parse(" ".repeat(EngineConfigCodec.MAX_CONFIG_BYTES + 1)),
        )
    }
}
