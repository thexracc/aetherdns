package app.aetherdns

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class AssetAndManifestTest {
    @Test
    fun presetsAssetIsPlaceholderSchemaOneAndOnlyResolverAsset() {
        val assetsDir = File("src/main/assets")
        assertTrue(assetsDir.isDirectory)
        val assetNames = assetsDir.listFiles()?.map { it.name }?.sorted().orEmpty()
        assertEquals(listOf("presets.json"), assetNames)
        assertFalse(File(assetsDir, "curated-routes.json").exists())

        val root = Json.parseToJsonElement(File(assetsDir, "presets.json").readText()).jsonObject
        assertEquals(1, root.getValue("schema_version").jsonPrimitive.int)
        assertTrue(root.getValue("presets").jsonArray.isEmpty())
    }

    @Test
    fun manifestDisablesBackupAndCleartextAndHasNoWebViewOrUnexpectedPermissions() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android:allowBackup=\"false\""))
        assertTrue(manifest.contains("android:usesCleartextTraffic=\"false\""))
        val activePermissionTags = Regex("""<(?:uses-permission|permission)\b[^>]*>""")
            .findAll(manifest)
            .map { it.value }
            .filterNot { it.contains("tools:node=\"remove\"") }
            .toList()
        assertEquals(emptyList(), activePermissionTags)
        assertTrue(manifest.contains("${applicationId}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"))
        assertFalse(manifest.contains("WebView"))
        assertFalse(manifest.contains("capacitor", ignoreCase = true))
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
