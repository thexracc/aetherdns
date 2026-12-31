package app.aetherdns.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsAndSelectionTest {
    @Test
    fun sanitizerDropsInvalidSelectionsAndDuplicates() {
        val raw = AppSettings(
            activeResolverId = "active",
            fallbackResolverIds = listOf("active", "fb1", "fb1", "Bad ID", "fb2", "fb3", "fb4", "fb5"),
        )
        val clean = AppSettingsSanitizer.sanitize(raw)
        assertEquals("active", clean.activeResolverId)
        assertEquals(listOf("fb1", "fb2", "fb3", "fb4"), clean.fallbackResolverIds)

        val invalidActive = AppSettingsSanitizer.sanitize(AppSettings(activeResolverId = "bad id"))
        assertNull(invalidActive.activeResolverId)
    }

    @Test
    fun selectionRulesKeepFallbackWithinLimitAndDistinctFromActive() {
        var settings = AppSettings()
        settings = SelectionRules.setActive(settings, "cloudflare-udp")
        assertEquals("cloudflare-udp", settings.activeResolverId)
        assertEquals(null, SelectionRules.toggleFallback(settings, "cloudflare-udp"))

        settings = SelectionRules.toggleFallback(settings, "quad9-udp")!!
        assertEquals(listOf("quad9-udp"), settings.fallbackResolverIds)
        settings = SelectionRules.toggleFallback(settings, "quad9-udp")!!
        assertEquals(emptyList(), settings.fallbackResolverIds)

        settings = AppSettings(activeResolverId = "active")
        for (id in listOf("f1", "f2", "f3", "f4")) {
            settings = SelectionRules.toggleFallback(settings, id)!!
        }
        assertEquals(4, settings.fallbackResolverIds.size)
        assertNull(SelectionRules.toggleFallback(settings, "f5"))
        assertNull(SelectionRules.toggleFallback(settings, "active"))

        settings = SelectionRules.setActive(settings, "f2")
        assertEquals("f2", settings.activeResolverId)
        assertEquals(listOf("f1", "f3", "f4"), settings.fallbackResolverIds)

        val removed = SelectionRules.removeResolverReferences(settings, "f2")
        assertNull(removed.activeResolverId)
        assertEquals(listOf("f1", "f3", "f4"), removed.fallbackResolverIds)
    }

    @Test
    fun parsesStoredEnumsSafely() {
        assertEquals(ThemeMode.DARK, AppSettingsSanitizer.parseTheme("DARK"))
        assertEquals(ThemeMode.SYSTEM, AppSettingsSanitizer.parseTheme("garbage"))
        assertEquals(AppLanguage.PERSIAN, AppSettingsSanitizer.parseLanguage("PERSIAN"))
        assertEquals(AppLanguage.ENGLISH, AppSettingsSanitizer.parseLanguage(null))
        assertEquals("fa", AppLanguage.PERSIAN.tag)
    }

    @Test
    fun desiredStateSanitizes() {
        val clean = DesiredVpnStateSanitizer.sanitize(
            DesiredVpnState(
                desired = true,
                activeResolverId = "active",
                fallbackResolverIds = listOf("active", "f", "f", "bad id"),
                configHash = "a".repeat(64),
                updatedAt = -5,
            ),
        )
        assertEquals("active", clean.activeResolverId)
        assertEquals(listOf("f"), clean.fallbackResolverIds)
        assertEquals("a".repeat(64), clean.configHash)
        assertEquals(0L, clean.updatedAt)
        assertNull(DesiredVpnStateSanitizer.sanitize(DesiredVpnState(configHash = "short")).configHash)
        assertTrue(clean.desired)
    }
}
