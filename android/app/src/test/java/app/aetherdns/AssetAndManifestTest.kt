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
    fun manifestDisablesBackupAndCleartextAndDeclaresApprovedM2Components() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android:name=\".AetherApp\""))
        assertTrue(manifest.contains("android:allowBackup=\"false\""))
        assertTrue(manifest.contains("android:usesCleartextTraffic=\"false\""))
        assertTrue(manifest.contains("android:supportsRtl=\"true\""))
        assertFalse(manifest.contains("android:debuggable"))

        val activePermissions = Regex("""<uses-permission\b[^>]*>""")
            .findAll(manifest)
            .map { it.value }
            .filterNot { it.contains("tools:node=\"remove\"") }
            .map { Regex("""android:name="([^"]+)"""").find(it)?.groupValues?.get(1).orEmpty() }
            .toSet()
        assertEquals(
            setOf(
                "android.permission.INTERNET",
                "android.permission.ACCESS_NETWORK_STATE",
                "android.permission.FOREGROUND_SERVICE",
                "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
                "android.permission.POST_NOTIFICATIONS",
                "android.permission.RECEIVE_BOOT_COMPLETED",
            ),
            activePermissions,
        )
        assertFalse(manifest.contains("CHANGE_NETWORK_STATE"))
        assertFalse(manifest.contains("CHANGE_WIFI_STATE"))
        assertFalse(manifest.contains("READ_EXTERNAL_STORAGE"))
        assertFalse(manifest.contains("WRITE_EXTERNAL_STORAGE"))
        assertFalse(manifest.contains("ACCESS_FINE_LOCATION"))
        assertFalse(manifest.contains("ACCESS_COARSE_LOCATION"))

        val activePermissionDeclarations = Regex("""<permission\b[^>]*>""")
            .findAll(manifest)
            .map { it.value }
            .filterNot { it.contains("tools:node=\"remove\"") }
            .toList()
        assertEquals(emptyList(), activePermissionDeclarations)
        assertTrue(manifest.contains("DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"))

        val serviceBlock = Regex("""<service\b[^>]*android:name="\.vpn\.AetherVpnService"[\s\S]*?</service>""")
            .find(manifest)?.value
        assertTrue(serviceBlock != null, "missing AetherVpnService")
        assertTrue(serviceBlock!!.contains("android:exported=\"false\""))
        assertTrue(serviceBlock.contains("android:permission=\"android.permission.BIND_VPN_SERVICE\""))
        assertTrue(serviceBlock.contains("android:foregroundServiceType=\"specialUse\""))
        assertTrue(serviceBlock.contains("android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"))
        assertTrue(serviceBlock.contains("android:value=\"vpn\""))
        assertTrue(serviceBlock.contains("android.net.VpnService"))
        assertFalse(serviceBlock.contains("android:process"))

        val receiverBlock = Regex("""<receiver\b[^>]*android:name="\.vpn\.BootReceiver"[\s\S]*?</receiver>""")
            .find(manifest)?.value
        assertTrue(receiverBlock != null, "missing BootReceiver")
        assertTrue(receiverBlock!!.contains("android:exported=\"false\""))
        assertTrue(receiverBlock.contains("android:enabled=\"true\""))
        assertTrue(receiverBlock.contains("android.intent.action.BOOT_COMPLETED"))
        assertTrue(receiverBlock.contains("android.intent.action.MY_PACKAGE_REPLACED"))
        assertFalse(receiverBlock.contains("QUICKBOOT_POWERON"))
        assertFalse(receiverBlock.contains("android.intent.action.USER_PRESENT"))

        assertTrue(manifest.contains("WebView").not())
        assertFalse(manifest.contains("capacitor", ignoreCase = true))
    }

    @Test
    fun sourceNeverCallsAllowBypassOrBlockingTunConfiguration() {
        val sourceRoot = File("src/main/java")
        val files = sourceRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue(files.isNotEmpty())
        val forbidden = listOf(
            Regex("""\.allowBypass\s*\("""),
            Regex("""\.setBlocking\s*\(\s*true\s*\)"""),
            Regex("""\bcompanion\s+object\b.*\bVpnService\b"""),
        )
        files.forEach { file ->
            val text = file.readText()
            forbidden.forEach { pattern ->
                assertFalse(
                    pattern.containsMatchIn(text),
                    "forbidden pattern ${pattern.pattern} in ${file.path}",
                )
            }
        }
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertFalse(manifest.contains("allowBypass"))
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
