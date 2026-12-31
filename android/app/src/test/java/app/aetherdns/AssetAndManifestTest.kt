package app.aetherdns

import app.aetherdns.core.DnsProtocol
import app.aetherdns.core.ParseOutcome
import app.aetherdns.core.PresetsCodec
import app.aetherdns.core.Resolver
import app.aetherdns.core.ResolverSource
import app.aetherdns.core.ResolverValidator
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AssetAndManifestTest {
    @Test
    fun presetsAssetIsValidatedAndOnlyResolverAsset() {
        val assetsDir = File("src/main/assets")
        assertTrue(assetsDir.isDirectory)
        val assetNames = assetsDir.listFiles()?.map { it.name }?.sorted().orEmpty()
        assertEquals(listOf("presets.json"), assetNames)
        assertFalse(File(assetsDir, "curated-routes.json").exists())

        val text = File(assetsDir, "presets.json").readText()
        assertTrue(text.contains("\"schema_version\": 1"))
        val parsed = assertIs<ParseOutcome.Success<List<Resolver>>>(PresetsCodec.parse(text))
        val presets = parsed.value
        assertTrue(presets.size >= 9)
        assertEquals(presets.size, presets.map { it.id }.toSet().size)
        assertTrue(presets.all { it.source == ResolverSource.PRESET })
        assertTrue(presets.any { it.protocol == DnsProtocol.PLAIN_UDP })
        assertTrue(presets.any { it.protocol == DnsProtocol.DOT })
        assertTrue(presets.any { it.protocol == DnsProtocol.DOH })
        presets.forEach { resolver ->
            val validation = ResolverValidator.validate(resolver, ipv6Enabled = true)
            assertTrue(validation.isValid, "preset ${resolver.id} invalid: ${validation.errors}")
        }
        val jsonRouteMarkers = listOf("\"route\"", "\"routes\"", "routingMode", "curated")
        jsonRouteMarkers.forEach { marker ->
            assertFalse(text.contains(marker, ignoreCase = true), "unexpected $marker in presets asset")
        }
        includeSecretsAbsent(text)
    }

    private fun includeSecretsAbsent(text: String) {
        assertFalse(text.contains("?"))
        assertFalse(text.contains("@"))
    }

    @Test
    fun manifestDisablesBackupAndCleartextAndHasNoWebViewOrUnexpectedPermissions() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android:name=\".AetherApp\""))
        assertTrue(manifest.contains("android:allowBackup=\"false\""))
        assertTrue(manifest.contains("android:usesCleartextTraffic=\"false\""))
        assertTrue(manifest.contains("android:supportsRtl=\"true\""))
        val activePermissionTags = Regex("""<(?:uses-permission|permission)\b[^>]*>""")
            .findAll(manifest)
            .map { it.value }
            .filterNot { it.contains("tools:node=\"remove\"") }
            .toList()
        assertEquals(emptyList(), activePermissionTags)
        assertTrue(manifest.contains("DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"))
        assertFalse(manifest.contains("WebView"))
        assertFalse(manifest.contains("capacitor", ignoreCase = true))
        assertFalse(manifest.contains("VpnService"))
    }

    @Test
    fun backupRulesExcludeAllAppData() {
        val backup = File("src/main/res/xml/backup_rules.xml").readText()
        val extraction = File("src/main/res/xml/data_extraction_rules.xml").readText()
        for (domain in listOf("root", "file", "database", "sharedpref", "external")) {
            assertTrue(backup.contains("<exclude domain=\"$domain\" path=\".\" />"))
            assertTrue(extraction.contains("<exclude domain=\"$domain\" path=\".\" />"))
        }
        assertTrue(extraction.contains("<cloud-backup>"))
        assertTrue(extraction.contains("<device-transfer>"))
    }

    @Test
    fun buildFilesPinSdk36AndHaveNoThirdPartyMavenMirror() {
        val appBuild = File("build.gradle.kts").readText()
        assertTrue(appBuild.contains("compileSdk = 36"))
        assertTrue(appBuild.contains("minSdk = 33"))
        assertTrue(appBuild.contains("targetSdk = 36"))
        assertFalse(appBuild.contains("compileSdk = 35"))
        assertFalse(appBuild.contains("org.jetbrains.kotlin.android"))

        val settings = File("../settings.gradle.kts").readText()
        assertTrue(settings.contains("RepositoriesMode.FAIL_ON_PROJECT_REPOS"))
        assertTrue(settings.contains("google()"))
        assertTrue(settings.contains("mavenCentral()"))
        assertFalse(settings.contains("mirrors.", ignoreCase = true))
        assertFalse(settings.contains("jcenter()"))
        assertFalse(settings.contains("jitpack", ignoreCase = true))
    }
}
