package app.aetherdns

import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import app.aetherdns.core.AppLanguage
import app.aetherdns.core.AppSettings
import app.aetherdns.core.ThemeMode
import app.aetherdns.data.settings.SettingsCodec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SettingsCodecTest {
    @Test
    fun defaultsAreSafeAndOnboardingIsNotCompleted() {
        val defaults = SettingsCodec.read(emptyPreferences())
        assertEquals(ThemeMode.SYSTEM, defaults.theme)
        assertEquals(AppLanguage.ENGLISH, defaults.language)
        assertEquals(true, defaults.ipv6)
        assertNull(defaults.activeResolverId)
        assertEquals(emptyList(), defaults.fallbackResolverIds)
        assertEquals(false, defaults.autoStartOnBoot)
        assertEquals(false, defaults.verboseLogging)
        assertEquals(false, defaults.onboardingCompleted)
    }

    @Test
    fun writeAndReadRoundTripSanitizedSettings() {
        val prefs = mutablePreferencesOf()
        val settings = AppSettings(
            theme = ThemeMode.DARK,
            language = AppLanguage.PERSIAN,
            ipv6 = false,
            activeResolverId = "active",
            fallbackResolverIds = listOf("fb1", "fb2"),
            autoStartOnBoot = true,
            verboseLogging = true,
            onboardingCompleted = true,
        )
        SettingsCodec.write(prefs, settings)
        assertEquals(settings, SettingsCodec.read(prefs))

        SettingsCodec.write(prefs, settings.copy(
            activeResolverId = "Bad ID",
            fallbackResolverIds = listOf("active-x", "fb", "fb", "bad id", "f2", "f3", "f4", "f5"),
        ))
        val sanitized = SettingsCodec.read(prefs)
        assertNull(sanitized.activeResolverId)
        assertEquals(listOf("active-x", "fb", "f2", "f3"), sanitized.fallbackResolverIds)
    }

    @Test
    fun corruptedStoredValuesFallBackSafely() {
        val prefs = mutablePreferencesOf()
        prefs[SettingsCodec.KEY_THEME] = "NOT_A_THEME"
        prefs[SettingsCodec.KEY_LANGUAGE] = "ru"
        prefs[SettingsCodec.KEY_ACTIVE] = "bad id"
        prefs[SettingsCodec.KEY_FALLBACKS] = "fb,fb,bad id,f2,f3,f4,f5"
        prefs[SettingsCodec.KEY_ONBOARDING] = true
        val read = SettingsCodec.read(prefs)
        assertEquals(ThemeMode.SYSTEM, read.theme)
        assertEquals(AppLanguage.ENGLISH, read.language)
        assertNull(read.activeResolverId)
        assertEquals(listOf("fb", "f2", "f3", "f4"), read.fallbackResolverIds)
        assertEquals(true, read.onboardingCompleted)
    }
}
