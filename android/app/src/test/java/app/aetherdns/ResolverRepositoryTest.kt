package app.aetherdns

import app.aetherdns.core.AppLanguage
import app.aetherdns.core.AppSettings
import app.aetherdns.core.BackupCodec
import app.aetherdns.core.CustomResolversCodec
import app.aetherdns.core.DnsProtocol
import app.aetherdns.core.ImportError
import app.aetherdns.core.ImportErrorKind
import app.aetherdns.core.ImportedBackup
import app.aetherdns.core.ParseOutcome
import app.aetherdns.core.Resolver
import app.aetherdns.core.ResolverSource
import app.aetherdns.core.ThemeMode
import app.aetherdns.core.ValidationCode
import app.aetherdns.core.ValidationRules
import app.aetherdns.data.log.DiagnosticsLog
import app.aetherdns.data.resolvers.DeleteResult
import app.aetherdns.data.resolvers.ImportApplyResult
import app.aetherdns.data.resolvers.RepositoryError
import app.aetherdns.data.resolvers.ResolverRepository
import app.aetherdns.data.resolvers.SaveResult
import app.aetherdns.data.secrets.SecretStore
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ResolverRepositoryTest {
    private class InMemorySecretStore : SecretStore {
        val values = mutableMapOf<String, String>()
        var failPuts = false
        override suspend fun put(key: String, value: String): Boolean {
            if (failPuts) return false
            values[key] = value
            return true
        }
        override suspend fun get(key: String): String? = values[key]
        override suspend fun remove(key: String) { values.remove(key) }
        override suspend fun clear() { values.clear() }
    }

    private val presets = listOf(
        Resolver(
            id = "cloudflare-udp",
            name = "Cloudflare",
            protocol = DnsProtocol.PLAIN_UDP,
            addresses = listOf("1.1.1.1", "1.0.0.1"),
            source = ResolverSource.PRESET,
        ),
        Resolver(
            id = "cloudflare-doh",
            name = "Cloudflare DoH",
            protocol = DnsProtocol.DOH,
            host = "cloudflare-dns.com",
            dohPath = "/dns-query",
            addresses = listOf("1.1.1.1"),
            source = ResolverSource.PRESET,
        ),
    )

    private fun customUdp(id: String = "home-udp", name: String = "Home UDP") = Resolver(
        id = id,
        name = name,
        protocol = DnsProtocol.PLAIN_UDP,
        addresses = listOf("9.9.9.9"),
        source = ResolverSource.CUSTOM,
    )

    private fun customDoh(
        id: String = "home-doh",
        token: String = "SECRET_TOKEN_123",
        name: String = "Home DoH",
    ) = Resolver(
        id = id,
        name = name,
        protocol = DnsProtocol.DOH,
        host = "dns.example.com",
        dohPath = "/dns-query?token=$token",
        addresses = listOf("1.1.1.1"),
        source = ResolverSource.CUSTOM,
    )

    private fun tempDir(): File = Files.createTempDirectory("aetherdns-repo").toFile()

    @Test
    fun customCrudPersistsAndDuplicatePresetCreatesUniqueId() = runBlocking {
        val dir = tempDir()
        try {
            val file = File(dir, "resolvers.json")
            val secrets = InMemorySecretStore()
            val repo = ResolverRepository(presets, file, secrets, DiagnosticsLog())
            repo.load()
            assertTrue(repo.catalog.value.loaded)
            assertEquals(2, repo.catalog.value.presets.size)
            assertTrue(repo.catalog.value.custom.isEmpty())
            assertFalse(file.exists())

            val presetDuplicate = assertIs<SaveResult.Success>(repo.duplicatePreset("cloudflare-doh"))
            assertEquals("cloudflare-doh-copy", presetDuplicate.resolver.id)
            assertEquals(ResolverSource.CUSTOM, presetDuplicate.resolver.source)
            assertEquals("/dns-query", presetDuplicate.resolver.dohPath)
            assertTrue(secrets.values.containsKey(ResolverRepository.secretKey("cloudflare-doh-copy")))

            val secondDuplicate = assertIs<SaveResult.Success>(repo.duplicatePreset("cloudflare-udp"))
            assertEquals("cloudflare-udp-copy", secondDuplicate.resolver.id)
            val thirdDuplicate = assertIs<SaveResult.Success>(repo.duplicatePreset("cloudflare-udp"))
            assertEquals("cloudflare-udp-copy-2", thirdDuplicate.resolver.id)

            val saved = assertIs<SaveResult.Success>(repo.saveCustom(customUdp()))
            assertEquals("home-udp", saved.resolver.id)
            val edited = assertIs<SaveResult.Success>(
                repo.saveCustom(customUdp(name = "Home Edited")),
            )
            assertEquals("Home Edited", edited.resolver.name)
            assertTrue(file.isFile)
            assertFalse(file.readText().contains("dohPath"))

            val reloaded = ResolverRepository(presets, file, secrets, DiagnosticsLog())
            reloaded.load()
            assertEquals(4, reloaded.catalog.value.custom.size)
            val loadedDoh = assertNotNull(reloaded.catalog.value.find("cloudflare-doh-copy"))
            assertEquals("/dns-query", loadedDoh.dohPath)
            assertEquals("Home Edited", reloaded.catalog.value.find("home-udp")?.name)

            val duplicateId = assertIs<SaveResult.Invalid>(
                repo.saveCustom(customUdp(id = "cloudflare-udp", name = "Conflict")),
            )
            assertEquals(ValidationCode.ID_DUPLICATE, duplicateId.errors.first().code)
            val invalid = assertIs<SaveResult.Invalid>(
                repo.saveCustom(customUdp(id = "Bad ID", name = "Bad")),
            )
            assertEquals(ValidationCode.ID_INVALID, invalid.errors.first().code)

            assertEquals(DeleteResult.Success, repo.deleteCustom("home-udp"))
            assertEquals(DeleteResult.NotFound, repo.deleteCustom("home-udp"))
            assertNull(repo.catalog.value.find("home-udp"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun dohSecretsStayOutOfJsonAndAreRemovedOnDeleteOrWriteFailure() = runBlocking {
        val dir = tempDir()
        try {
            val file = File(dir, "resolvers.json")
            val secrets = InMemorySecretStore()
            val repo = ResolverRepository(presets, file, secrets, DiagnosticsLog())
            repo.load()
            val saved = assertIs<SaveResult.Success>(repo.saveCustom(customDoh()))
            assertEquals("/dns-query?token=SECRET_TOKEN_123", saved.resolver.dohPath)
            val key = ResolverRepository.secretKey("home-doh")
            assertEquals("/dns-query?token=SECRET_TOKEN_123", secrets.values[key])
            assertFalse(file.readText().contains("SECRET_TOKEN_123"))
            assertFalse(file.readText().contains("dohPath"))

            val reloaded = ResolverRepository(presets, file, secrets, DiagnosticsLog())
            reloaded.load()
            assertEquals(
                "/dns-query?token=SECRET_TOKEN_123",
                reloaded.catalog.value.find("home-doh")?.dohPath,
            )
            val redacted = reloaded.exportJson(AppSettings(), includeSecrets = false)
            assertFalse(redacted.contains("SECRET_TOKEN_123"))
            val full = reloaded.exportJson(AppSettings(), includeSecrets = true)
            assertTrue(full.contains("SECRET_TOKEN_123"))

            val beforeFailure = file.readText()
            secrets.failPuts = true
            val failedEdit = reloaded.saveCustom(customDoh(name = "Changed"))
            assertIs<SaveResult.Failure>(failedEdit)
            assertEquals(RepositoryError.SECRET_STORAGE_FAILED, (failedEdit as SaveResult.Failure).error)
            assertEquals(beforeFailure, file.readText())
            assertEquals("Home DoH", reloaded.catalog.value.find("home-doh")?.name)
            secrets.failPuts = false

            assertEquals(DeleteResult.Success, reloaded.deleteCustom("home-doh"))
            assertNull(secrets.values[key])
            assertFalse(file.readText().contains("home-doh"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun corruptStoreIsPreservedOnLoadAndReported() = runBlocking {
        val dir = tempDir()
        try {
            val file = File(dir, "resolvers.json")
            val secrets = InMemorySecretStore()
            val corrupt = "{\"schema_version\":1,\"resolvers\":[{\"id\":\"a\",\"name\":\"A\",\"protocol\":\"PLAIN_UDP\",\"addresses\":[\"9.9.9.9\"],\"unknown\":true}]}"
            file.writeText(corrupt)
            val repo = ResolverRepository(presets, file, secrets, DiagnosticsLog())
            repo.load()
            assertTrue(repo.catalog.value.loaded)
            assertTrue(repo.catalog.value.custom.isEmpty())
            val error = assertNotNull(repo.catalog.value.loadError)
            assertEquals(ImportErrorKind.UNKNOWN_FIELD, error.kind)
            assertEquals(corrupt, file.readText())
            assertEquals(2, repo.catalog.value.presets.size)

            val future = "{\"schema_version\":2,\"resolvers\":[]}"
            file.writeText(future)
            val repo2 = ResolverRepository(presets, file, secrets, DiagnosticsLog())
            repo2.load()
            assertEquals(ImportErrorKind.UNSUPPORTED_SCHEMA, repo2.catalog.value.loadError?.kind)
            assertEquals(future, file.readText())

            val notJson = "{not json"
            file.writeText(notJson)
            val repo3 = ResolverRepository(presets, file, secrets, DiagnosticsLog())
            repo3.load()
            assertEquals(ImportErrorKind.INVALID_JSON, repo3.catalog.value.loadError?.kind)
            assertEquals(notJson, file.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun importIsValidatedAtomicallyAndRedactedBackupKeepsDohWithoutSecret() = runBlocking {
        val dir = tempDir()
        try {
            val file = File(dir, "resolvers.json")
            val secrets = InMemorySecretStore()
            val repo = ResolverRepository(presets, file, secrets, DiagnosticsLog())
            repo.load()
            assertIs<SaveResult.Success>(repo.saveCustom(customUdp(id = "existing")))

            val backupSettings = AppSettings(
                theme = ThemeMode.DARK,
                language = AppLanguage.PERSIAN,
                ipv6 = true,
                activeResolverId = "imported-doh",
            )
            val importedDoh = customDoh(id = "imported-doh", token = "IMPORT_SECRET")
            val redactedDoc = BackupCodec.encode(
                backupSettings,
                listOf(customUdp(id = "imported-udp"), importedDoh),
                includeSecrets = false,
            )
            assertFalse(redactedDoc.contains("IMPORT_SECRET"))
            val redactedBackup = assertIs<ParseOutcome.Success<ImportedBackup>>(
                BackupCodec.parse(redactedDoc, reservedIds = repo.presetIds()),
            )
            assertTrue(redactedBackup.value.secretsRedacted)
            val applied = repo.applyImport(redactedBackup.value)
            assertIs<ImportApplyResult.Success>(applied)
            assertEquals(2, repo.catalog.value.custom.size)
            assertNull(repo.catalog.value.find("imported-doh")?.dohPath)
            assertFalse(file.readText().contains("IMPORT_SECRET"))
            assertTrue(secrets.values.isEmpty())

            val fullDoc = BackupCodec.encode(
                backupSettings,
                listOf(customDoh(id = "imported-doh", token = "IMPORT_SECRET")),
                includeSecrets = true,
            )
            val fullBackup = assertIs<ParseOutcome.Success<ImportedBackup>>(
                BackupCodec.parse(fullDoc, reservedIds = repo.presetIds()),
            )
            assertIs<ImportApplyResult.Success>(repo.applyImport(fullBackup.value))
            assertEquals(
                "/dns-query?token=IMPORT_SECRET",
                repo.catalog.value.find("imported-doh")?.dohPath,
            )
            assertEquals(
                "/dns-query?token=IMPORT_SECRET",
                secrets.values[ResolverRepository.secretKey("imported-doh")],
            )
            assertFalse(file.readText().contains("IMPORT_SECRET"))

            // Invalid import: duplicate preset id must not partially replace existing data.
            val fileBefore = file.readText()
            val catalogBefore = repo.catalog.value.custom
            val invalidBackup = ImportedBackup(
                settings = AppSettings(),
                resolvers = listOf(
                    customUdp(id = "would-be-new"),
                    customUdp(id = "cloudflare-udp"),
                ),
                secretsRedacted = false,
            )
            val invalidResult = assertIs<ImportApplyResult.Invalid>(repo.applyImport(invalidBackup))
            assertTrue(invalidResult.errors.any { it.validation?.code == ValidationCode.ID_DUPLICATE })
            assertEquals(fileBefore, file.readText())
            assertEquals(catalogBefore, repo.catalog.value.custom)
            assertNull(repo.catalog.value.find("would-be-new"))

            // Secret storage failure during import rolls back and leaves the store untouched.
            val secretBefore = secrets.values.toMap()
            secrets.failPuts = true
            val failingImport = ImportedBackup(
                settings = AppSettings(),
                resolvers = listOf(customDoh(id = "failing-doh", token = "NEW_SECRET")),
                secretsRedacted = false,
            )
            val failure = assertIs<ImportApplyResult.Failure>(repo.applyImport(failingImport))
            assertEquals(RepositoryError.SECRET_STORAGE_FAILED, failure.error)
            assertEquals(fileBefore, file.readText())
            assertEquals(secretBefore, secrets.values)
            assertEquals(catalogBefore, repo.catalog.value.custom)
            secrets.failPuts = false
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun customResolverCapIsEnforcedOnSave() = runBlocking {
        val dir = tempDir()
        try {
            val file = File(dir, "resolvers.json")
            val secrets = InMemorySecretStore()
            val resolvers = (0 until ValidationRules.MAX_RESOLVERS).map { index ->
                customUdp(id = "r$index", name = "Resolver $index")
            }
            file.writeText(CustomResolversCodec.encode(resolvers))
            val repo = ResolverRepository(presets, file, secrets, DiagnosticsLog())
            repo.load()
            assertEquals(ValidationRules.MAX_RESOLVERS, repo.catalog.value.custom.size)
            val result = assertIs<SaveResult.Invalid>(
                repo.saveCustom(customUdp(id = "overflow", name = "Overflow")),
            )
            assertEquals(ValidationCode.TOO_MANY_RESOLVERS, result.errors.first().code)
            assertNull(repo.catalog.value.find("overflow"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun corruptImportErrorsAreFieldAddressed() = runBlocking {
        val dir = tempDir()
        try {
            val file = File(dir, "resolvers.json")
            val repo = ResolverRepository(presets, file, InMemorySecretStore(), DiagnosticsLog())
            repo.load()
            val doc = BackupCodec.encode(AppSettings(), listOf(customDoh()), includeSecrets = false)
                .replace("\"secrets_redacted\": true", "\"secrets_redacted\": true, \"extra\": 1")
            val invalid = assertIs<ParseOutcome.Invalid>(BackupCodec.parse(doc, repo.presetIds()))
            assertTrue(invalid.errors.any { it.path == "extra" && it.kind == ImportErrorKind.UNKNOWN_FIELD })
            val errors: List<ImportError> = invalid.errors
            assertEquals(ImportError("extra", ImportErrorKind.UNKNOWN_FIELD, "extra"), errors.first())
        } finally {
            dir.deleteRecursively()
        }
    }
}
