package app.aetherdns.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ImportExportTest {
    private val cloudflareUdp = Resolver(
        id = "cloudflare-udp",
        name = "Cloudflare",
        protocol = DnsProtocol.PLAIN_UDP,
        addresses = listOf("1.1.1.1", "1.0.0.1"),
        source = ResolverSource.PRESET,
    )
    private val customUdp = Resolver(
        id = "home-udp",
        name = "Home UDP",
        protocol = DnsProtocol.PLAIN_UDP,
        addresses = listOf("9.9.9.9"),
        source = ResolverSource.CUSTOM,
    )
    private val customDoh = Resolver(
        id = "home-doh",
        name = "Home DoH",
        protocol = DnsProtocol.DOH,
        host = "dns.example.com",
        dohPath = "/dns-query?token=SECRET123",
        addresses = listOf("1.1.1.1"),
        source = ResolverSource.CUSTOM,
    )
    private val settings = AppSettings(
        theme = ThemeMode.DARK,
        language = AppLanguage.PERSIAN,
        ipv6 = false,
        activeResolverId = "home-udp",
        fallbackResolverIds = listOf("home-doh"),
        autoStartOnBoot = true,
        verboseLogging = false,
    )

    @Test
    fun presetsAssetSchemaIsStrict() {
        val valid = """
            {
              "schema_version": 1,
              "presets": [
                {
                  "id": "cloudflare-udp",
                  "name": "Cloudflare",
                  "protocol": "PLAIN_UDP",
                  "addresses": ["1.1.1.1", "1.0.0.1"]
                }
              ]
            }
        """.trimIndent()
        val parsed = assertIs<ParseOutcome.Success<List<Resolver>>>(PresetsCodec.parse(valid))
        assertEquals(1, parsed.value.size)
        assertEquals(ResolverSource.PRESET, parsed.value.first().source)
        assertFalse(parsed.value.first().localResolver)

        val unknown = valid.replace("\"protocol\": \"PLAIN_UDP\",", "\"protocol\": \"PLAIN_UDP\", \"routing\": \"STRICT\",")
        val invalid = assertIs<ParseOutcome.Invalid>(PresetsCodec.parse(unknown))
        assertTrue(invalid.errors.any { it.kind == ImportErrorKind.UNKNOWN_FIELD })

        val future = valid.replace("\"schema_version\": 1", "\"schema_version\": 2")
        val futureInvalid = assertIs<ParseOutcome.Invalid>(PresetsCodec.parse(future))
        assertTrue(futureInvalid.errors.any { it.kind == ImportErrorKind.UNSUPPORTED_SCHEMA })

        val nested = valid.substringBefore("\"presets\"") + "\"presets\": [[[[[[[[[[[[[[[[[[[[[]]]]]]]]]]]]]]]]]]]]]" + "\n}"
        assertIs<ParseOutcome.Invalid>(PresetsCodec.parse(nested))
    }

    @Test
    fun customStoreNeverContainsDohSecrets() {
        val encoded = CustomResolversCodec.encode(listOf(customUdp, customDoh))
        assertFalse(encoded.contains("SECRET123"))
        assertFalse(encoded.contains("dohPath"))
        val parsed = assertIs<ParseOutcome.Success<List<Resolver>>>(CustomResolversCodec.parse(encoded))
        assertEquals(2, parsed.value.size)
        assertNull(parsed.value.first { it.id == "home-doh" }.dohPath)
        assertTrue(encoded.contains("\"schema_version\": 1"))
    }

    @Test
    fun customStoreRejectsUnknownFieldsFutureSchemaAndDuplicates() {
        val base = """{"schema_version":1,"resolvers":[{"id":"a","name":"A","protocol":"PLAIN_UDP","addresses":["9.9.9.9"]}]}"""
        val unknown = base.replace("\"addresses\"", "\"extra\":1,\"addresses\"")
        assertIs<ParseOutcome.Invalid>(CustomResolversCodec.parse(unknown))
        val plaintextDoh = """{"schema_version":1,"resolvers":[{"id":"d","name":"D","protocol":"DOH","host":"example.com","dohPath":"/x","addresses":["1.1.1.1"]}]}"""
        assertIs<ParseOutcome.Invalid>(CustomResolversCodec.parse(plaintextDoh))
        val dup = """{"schema_version":1,"resolvers":[{"id":"a","name":"A","protocol":"PLAIN_UDP","addresses":["9.9.9.9"]},{"id":"a","name":"B","protocol":"PLAIN_UDP","addresses":["1.1.1.1"]}]}"""
        val dupInvalid = assertIs<ParseOutcome.Invalid>(CustomResolversCodec.parse(dup))
        assertTrue(dupInvalid.errors.any { it.validation?.code == ValidationCode.ID_DUPLICATE })
        val future = base.replace("\"schema_version\":1", "\"schema_version\":2")
        assertIs<ParseOutcome.Invalid>(CustomResolversCodec.parse(future))
    }

    @Test
    fun exportRedactsDohPathByDefaultAndRoundTripsWhenIncluded() {
        val redacted = BackupCodec.encode(settings, listOf(customUdp, customDoh), includeSecrets = false)
        assertTrue(redacted.contains("\"secrets_redacted\": true"))
        assertFalse(redacted.contains("SECRET123"))
        assertFalse(redacted.contains("dohPath"))
        val redactedParse = assertIs<ParseOutcome.Success<ImportedBackup>>(
            BackupCodec.parse(redacted, reservedIds = setOf(cloudflareUdp.id)),
        )
        assertTrue(redactedParse.value.secretsRedacted)
        assertEquals(2, redactedParse.value.resolvers.size)
        assertNull(redactedParse.value.resolvers[1].dohPath)

        val full = BackupCodec.encode(settings, listOf(customUdp, customDoh), includeSecrets = true)
        assertTrue(full.contains("SECRET123"))
        assertTrue(full.contains("\"secrets_redacted\": false"))
        val parsed = assertIs<ParseOutcome.Success<ImportedBackup>>(
            BackupCodec.parse(full, reservedIds = setOf(cloudflareUdp.id)),
        )
        assertEquals(settings.theme, parsed.value.settings.theme)
        assertEquals(settings.language, parsed.value.settings.language)
        assertEquals(settings.ipv6, parsed.value.settings.ipv6)
        assertEquals(settings.activeResolverId, parsed.value.settings.activeResolverId)
        assertEquals(settings.fallbackResolverIds, parsed.value.settings.fallbackResolverIds)
        assertEquals(settings.autoStartOnBoot, parsed.value.settings.autoStartOnBoot)
        assertFalse(parsed.value.settings.onboardingCompleted)
        assertEquals(2, parsed.value.resolvers.size)
        assertEquals(customDoh.dohPath, parsed.value.resolvers[1].dohPath)
        assertFalse(parsed.value.secretsRedacted)
    }

    @Test
    fun importRejectsMalformedOversizedUnknownFieldsPrivateIpAndDuplicatePresetIds() {
        val valid = BackupCodec.encode(settings, listOf(customUdp), includeSecrets = false)

        assertIs<ParseOutcome.Invalid>(BackupCodec.parse("{not json", emptySet()))
        assertIs<ParseOutcome.Invalid>(BackupCodec.parse(" ".repeat(BackupCodec.MAX_IMPORT_BYTES + 1), emptySet()))

        val unknownRoot = valid.replace("\"schema_version\": 1,", "\"schema_version\": 1, \"extra\": true,")
        val unknownErrors = assertIs<ParseOutcome.Invalid>(BackupCodec.parse(unknownRoot, emptySet()))
        assertTrue(unknownErrors.errors.any { it.kind == ImportErrorKind.UNKNOWN_FIELD && it.arg == "extra" })

        val unknownResolver = valid.replace("\"protocol\": \"PLAIN_UDP\",", "\"protocol\": \"PLAIN_UDP\", \"route\": \"x\",")
        assertIs<ParseOutcome.Invalid>(BackupCodec.parse(unknownResolver, emptySet()))

        val privateIp = valid.replace("9.9.9.9", "192.168.1.53")
        val privateErrors = assertIs<ParseOutcome.Invalid>(BackupCodec.parse(privateIp, emptySet()))
        assertTrue(privateErrors.errors.any { it.validation?.code == ValidationCode.ADDRESS_PRIVATE_NEEDS_LOCAL })

        val duplicatePreset = valid.replace("home-udp", "cloudflare-udp")
        val dupErrors = assertIs<ParseOutcome.Invalid>(
            BackupCodec.parse(duplicatePreset, reservedIds = setOf("cloudflare-udp")),
        )
        assertTrue(dupErrors.errors.any { it.validation?.code == ValidationCode.ID_DUPLICATE })

        val future = valid.replace("\"schema_version\": 1", "\"schema_version\": 3")
        val futureErrors = assertIs<ParseOutcome.Invalid>(BackupCodec.parse(future, emptySet()))
        assertTrue(futureErrors.errors.any { it.kind == ImportErrorKind.UNSUPPORTED_SCHEMA })

        val badProtocol = valid.replace("\"PLAIN_UDP\"", "\"DOQ\"")
        val protoErrors = assertIs<ParseOutcome.Invalid>(BackupCodec.parse(badProtocol, emptySet()))
        assertTrue(protoErrors.errors.any { it.kind == ImportErrorKind.INVALID_VALUE })
    }

    @Test
    fun importEnforcesIpv6FalseIpv4RequirementAndLimits() {
        val v6Only = BackupCodec.encode(
            settings.copy(ipv6 = false, activeResolverId = null, fallbackResolverIds = emptyList()),
            listOf(
                Resolver(
                    id = "v6",
                    name = "V6",
                    protocol = DnsProtocol.PLAIN_UDP,
                    addresses = listOf("2606:4700:4700::1111"),
                ),
            ),
            includeSecrets = false,
        )
        val errors = assertIs<ParseOutcome.Invalid>(BackupCodec.parse(v6Only, emptySet()))
        assertTrue(errors.errors.any { it.validation?.code == ValidationCode.IPV6_NEEDS_IPV4 })

        val tooMany = (0..64).joinToString(",") {
            """{"id":"r$it","name":"R$it","protocol":"PLAIN_UDP","addresses":["9.9.9.9"]}"""
        }
        val doc = """{"schema_version":1,"secrets_redacted":true,"settings":{"theme":"SYSTEM","language":"ENGLISH","ipv6":true,"active_resolver_id":null,"fallback_resolver_ids":[],"auto_start_on_boot":false,"verbose_logging":false},"resolvers":[$tooMany]}"""
        val tooManyErrors = assertIs<ParseOutcome.Invalid>(BackupCodec.parse(doc, emptySet()))
        assertTrue(tooManyErrors.errors.any { it.kind == ImportErrorKind.TOO_MANY_RESOLVERS })
    }
}
