package app.aetherdns.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ResolverValidationTest {
    private fun udp(
        id: String = "example",
        name: String = "Example",
        addresses: List<String> = listOf("9.9.9.9"),
        localResolver: Boolean = false,
    ) = Resolver(
        id = id,
        name = name,
        protocol = DnsProtocol.PLAIN_UDP,
        addresses = addresses,
        localResolver = localResolver,
    )

    private fun doh(
        id: String = "example-doh",
        name: String = "Example DoH",
        host: String? = "dns.example.com",
        dohPath: String? = "/dns-query",
        addresses: List<String> = listOf("1.1.1.1"),
    ) = Resolver(
        id = id,
        name = name,
        protocol = DnsProtocol.DOH,
        host = host,
        dohPath = dohPath,
        addresses = addresses,
    )

    @Test
    fun acceptsValidResolversAndDefaultsPorts() {
        assertTrue(ResolverValidator.validate(udp()).isValid)
        assertEquals(53, udp().effectivePort())
        val dot = Resolver(
            id = "dot",
            name = "DoT",
            protocol = DnsProtocol.DOT,
            host = "one.one.one.one",
            addresses = listOf("1.1.1.1"),
        )
        assertTrue(ResolverValidator.validate(dot).isValid)
        assertEquals(853, dot.effectivePort())
        val dohResolver = doh()
        assertTrue(ResolverValidator.validate(dohResolver).isValid)
        assertEquals(443, dohResolver.effectivePort())
        assertNotNull(ResolverValidator.validate(dohResolver).resolver.dohPath)
    }

    @Test
    fun validationMatchesEngineConfigContract() {
        val cases = listOf(
            udp(),
            udp(id = "Bad ID"),
            udp(addresses = emptyList()),
            udp(addresses = listOf("192.168.1.1")),
            udp(addresses = listOf("192.168.1.1"), localResolver = true),
            udp(addresses = listOf("127.0.0.1")),
            udp(addresses = listOf("::ffff:1.1.1.1")),
            doh(host = null),
            doh(dohPath = null),
            doh(dohPath = "dns-query"),
            doh(dohPath = "/dns-query#fragment"),
            doh(addresses = listOf("2606:4700:4700::1111")),
        )
        for (resolver in cases) {
            val validation = ResolverValidator.validate(resolver)
            val engine = EngineConfigCodec.validate(
                EngineConfig(schema = 1, ipv6 = true, primary = resolver.toConfig()),
            )
            assertEquals(
                engine is ConfigValidationResult.Valid,
                validation.isValid,
                "mismatch for $resolver: ${validation.errors} vs $engine",
            )
        }
    }

    @Test
    fun mapsFieldLevelValidationCodes() {
        assertEquals(
            ValidationCode.NAME_REQUIRED,
            ResolverValidator.validate(udp(name = "  ")).errorFor("name")?.code,
        )
        assertEquals(
            ValidationCode.NAME_TOO_LONG,
            ResolverValidator.validate(udp(name = "x".repeat(65))).errorFor("name")?.code,
        )
        assertEquals(
            ValidationCode.ID_INVALID,
            ResolverValidator.validate(udp(id = "Bad ID")).errorFor("id")?.code,
        )
        assertEquals(
            ValidationCode.ID_DUPLICATE,
            ResolverValidator.validate(udp(id = "taken"), existingIds = setOf("taken")).errorFor("id")?.code,
        )
        assertEquals(
            ValidationCode.ADDRESS_PRIVATE_NEEDS_LOCAL,
            ResolverValidator.validate(udp(addresses = listOf("10.0.0.1"))).errorFor("addresses")?.code,
        )
        assertEquals(
            ValidationCode.ADDRESS_DISALLOWED,
            ResolverValidator.validate(udp(addresses = listOf("127.0.0.1"))).errorFor("addresses")?.code,
        )
        assertEquals(
            ValidationCode.ADDRESS_INVALID,
            ResolverValidator.validate(udp(addresses = listOf("not-an-ip"))).errorFor("addresses")?.code,
        )
        assertEquals(
            ValidationCode.ADDRESS_REQUIRED,
            ResolverValidator.validate(udp(addresses = emptyList())).errorFor("addresses")?.code,
        )
        assertEquals(
            ValidationCode.HOST_REQUIRED,
            ResolverValidator.validate(doh(host = null)).errorFor("host")?.code,
        )
        assertEquals(
            ValidationCode.DOH_PATH_REQUIRED,
            ResolverValidator.validate(doh(dohPath = null)).errorFor("dohPath")?.code,
        )
        assertEquals(
            ValidationCode.DOH_PATH_INVALID,
            ResolverValidator.validate(doh(dohPath = "/bad path")).errorFor("dohPath")?.code,
        )
        assertEquals(
            ValidationCode.PORT_RANGE,
            ResolverValidator.validate(udp().copy(port = 70000)).errorFor("port")?.code,
        )
    }

    @Test
    fun ipv6DisabledRequiresIpv4Address() {
        val v6Only = doh(addresses = listOf("2606:4700:4700::1111"))
        assertTrue(ResolverValidator.validate(v6Only, ipv6Enabled = true).isValid)
        assertFalse(ResolverValidator.validate(v6Only, ipv6Enabled = false).isValid)
        assertEquals(
            ValidationCode.IPV6_NEEDS_IPV4,
            ResolverValidator.validate(v6Only, ipv6Enabled = false).errorFor("addresses")?.code,
        )
        val dual = doh(addresses = listOf("1.1.1.1", "2606:4700:4700::1111"))
        assertTrue(ResolverValidator.validate(dual, ipv6Enabled = false).isValid)
    }

    @Test
    fun normalizesHostnamesWithIdna() {
        val normalized = ResolverValidator.normalize(doh(host = "  Dns.Example.COM  ", name = "  My Resolver  "))
        assertEquals("dns.example.com", normalized.host)
        assertEquals("My Resolver", normalized.name)

        val idn = ResolverValidator.normalize(doh(host = "مثال.ایران"))
        val idnHost = requireNotNull(idn.host)
        assertTrue(idnHost.startsWith("xn--"))
        assertFalse(idnHost.any { it.code > 127 })
        assertTrue(ResolverValidator.validate(idn).isValid)
    }

    @Test
    fun missingDohPathCanBeDeferredForEncryptedStorage() {
        val missing = doh(dohPath = null)
        assertFalse(ResolverValidator.validate(missing).isValid)
        val deferred = ResolverValidator.validate(missing, allowMissingDohPath = true)
        assertTrue(deferred.isValid)
        val invalid = doh(dohPath = "bad")
        assertFalse(ResolverValidator.validate(invalid, allowMissingDohPath = true).isValid)
    }
}
