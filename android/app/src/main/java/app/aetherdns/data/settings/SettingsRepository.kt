package app.aetherdns.data.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import app.aetherdns.core.AppLanguage
import app.aetherdns.core.AppSettings
import app.aetherdns.core.AppSettingsSanitizer
import app.aetherdns.core.ThemeMode
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch

val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

data class SettingsSnapshot(
    val settings: AppSettings = AppSettings(),
    val loaded: Boolean = false,
)

object SettingsCodec {
    val KEY_THEME = stringPreferencesKey("theme")
    val KEY_LANGUAGE = stringPreferencesKey("language")
    val KEY_IPV6 = booleanPreferencesKey("ipv6")
    val KEY_ACTIVE = stringPreferencesKey("active_resolver_id")
    val KEY_FALLBACKS = stringPreferencesKey("fallback_resolver_ids")
    val KEY_AUTO_START = booleanPreferencesKey("auto_start_on_boot")
    val KEY_VERBOSE = booleanPreferencesKey("verbose_logging")
    val KEY_ONBOARDING = booleanPreferencesKey("onboarding_completed")

    fun read(preferences: Preferences): AppSettings {
        val fallbackRaw = preferences[KEY_FALLBACKS].orEmpty()
        val fallbacks = if (fallbackRaw.isBlank()) {
            emptyList()
        } else {
            fallbackRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        }
        return AppSettingsSanitizer.sanitize(
            AppSettings(
                theme = AppSettingsSanitizer.parseTheme(preferences[KEY_THEME]),
                language = AppSettingsSanitizer.parseLanguage(preferences[KEY_LANGUAGE]),
                ipv6 = preferences[KEY_IPV6] ?: true,
                activeResolverId = preferences[KEY_ACTIVE],
                fallbackResolverIds = fallbacks,
                autoStartOnBoot = preferences[KEY_AUTO_START] ?: false,
                verboseLogging = preferences[KEY_VERBOSE] ?: false,
                onboardingCompleted = preferences[KEY_ONBOARDING] ?: false,
            ),
        )
    }

    fun write(preferences: MutablePreferences, settings: AppSettings) {
        val clean = AppSettingsSanitizer.sanitize(settings)
        preferences[KEY_THEME] = clean.theme.name
        preferences[KEY_LANGUAGE] = clean.language.name
        preferences[KEY_IPV6] = clean.ipv6
        val active = clean.activeResolverId
        if (active == null) {
            preferences.remove(KEY_ACTIVE)
        } else {
            preferences[KEY_ACTIVE] = active
        }
        if (clean.fallbackResolverIds.isEmpty()) {
            preferences.remove(KEY_FALLBACKS)
        } else {
            preferences[KEY_FALLBACKS] = clean.fallbackResolverIds.joinToString(",")
        }
        preferences[KEY_AUTO_START] = clean.autoStartOnBoot
        preferences[KEY_VERBOSE] = clean.verboseLogging
        preferences[KEY_ONBOARDING] = clean.onboardingCompleted
    }
}

class DataStoreSettingsRepository(
    private val dataStore: DataStore<Preferences>,
    scope: CoroutineScope,
) {
    private val _state = MutableStateFlow(SettingsSnapshot())
    val state: StateFlow<SettingsSnapshot> = _state.asStateFlow()

    init {
        scope.launch {
            dataStore.data
                .catch { error ->
                    if (error is IOException) emit(emptyPreferences()) else throw error
                }
                .collect { preferences ->
                    _state.value = SettingsSnapshot(SettingsCodec.read(preferences), loaded = true)
                }
        }
    }

    fun current(): AppSettings = _state.value.settings

    suspend fun update(transform: (AppSettings) -> AppSettings) {
        dataStore.edit { preferences ->
            val updated = AppSettingsSanitizer.sanitize(transform(SettingsCodec.read(preferences)))
            SettingsCodec.write(preferences, updated)
            _state.value = SettingsSnapshot(updated, loaded = true)
        }
    }

    suspend fun setTheme(theme: ThemeMode) = update { it.copy(theme = theme) }
    suspend fun setLanguage(language: AppLanguage) = update { it.copy(language = language) }
    suspend fun setOnboardingCompleted(completed: Boolean) = update { it.copy(onboardingCompleted = completed) }
    suspend fun setIpv6(enabled: Boolean) = update { it.copy(ipv6 = enabled) }
    suspend fun setAutoStartOnBoot(enabled: Boolean) = update { it.copy(autoStartOnBoot = enabled) }
    suspend fun setVerboseLogging(enabled: Boolean) = update { it.copy(verboseLogging = enabled) }
}
