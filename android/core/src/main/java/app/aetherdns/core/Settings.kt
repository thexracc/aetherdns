package app.aetherdns.core

enum class ThemeMode { SYSTEM, LIGHT, DARK }

enum class AppLanguage(val tag: String) {
    ENGLISH("en"),
    PERSIAN("fa"),
}

data class AppSettings(
    val theme: ThemeMode = ThemeMode.SYSTEM,
    val language: AppLanguage = AppLanguage.ENGLISH,
    val ipv6: Boolean = true,
    val activeResolverId: String? = null,
    val fallbackResolverIds: List<String> = emptyList(),
    val autoStartOnBoot: Boolean = false,
    val verboseLogging: Boolean = false,
    val onboardingCompleted: Boolean = false,
)

data class DesiredVpnState(
    val desired: Boolean = false,
    val activeResolverId: String? = null,
    val fallbackResolverIds: List<String> = emptyList(),
    val configHash: String? = null,
    val updatedAt: Long = 0L,
)

object AppSettingsSanitizer {
    fun sanitize(settings: AppSettings): AppSettings {
        val active = settings.activeResolverId?.takeIf { ValidationRules.ID_REGEX.matches(it) }
        val fallbacks = settings.fallbackResolverIds
            .map { it.trim() }
            .filter { ValidationRules.ID_REGEX.matches(it) }
            .distinct()
            .filter { it != active }
            .take(ValidationRules.MAX_FALLBACKS)
        return settings.copy(
            activeResolverId = active,
            fallbackResolverIds = fallbacks,
        )
    }

    fun parseTheme(raw: String?): ThemeMode = ThemeMode.entries.firstOrNull { it.name == raw } ?: ThemeMode.SYSTEM
    fun parseLanguage(raw: String?): AppLanguage = AppLanguage.entries.firstOrNull { it.name == raw } ?: AppLanguage.ENGLISH
}

object DesiredVpnStateSanitizer {
    private val HASH_REGEX = Regex("^[0-9a-f]{64}$")

    fun sanitize(state: DesiredVpnState): DesiredVpnState {
        val active = state.activeResolverId?.takeIf { ValidationRules.ID_REGEX.matches(it) }
        val fallbacks = state.fallbackResolverIds
            .filter { ValidationRules.ID_REGEX.matches(it) }
            .distinct()
            .filter { it != active }
            .take(ValidationRules.MAX_FALLBACKS)
        return DesiredVpnState(
            desired = state.desired,
            activeResolverId = active,
            fallbackResolverIds = fallbacks,
            configHash = state.configHash?.takeIf { HASH_REGEX.matches(it) },
            updatedAt = state.updatedAt.coerceAtLeast(0L),
        )
    }
}

object SelectionRules {
    fun setActive(settings: AppSettings, resolverId: String): AppSettings = AppSettingsSanitizer.sanitize(
        settings.copy(
            activeResolverId = resolverId,
            fallbackResolverIds = settings.fallbackResolverIds.filter { it != resolverId },
        ),
    )

    fun clearActive(settings: AppSettings): AppSettings = settings.copy(activeResolverId = null)

    fun toggleFallback(settings: AppSettings, resolverId: String): AppSettings? {
        if (resolverId == settings.activeResolverId) return null
        val current = settings.fallbackResolverIds
        return if (resolverId in current) {
            settings.copy(fallbackResolverIds = current.filter { it != resolverId })
        } else {
            if (current.size >= ValidationRules.MAX_FALLBACKS) return null
            AppSettingsSanitizer.sanitize(settings.copy(fallbackResolverIds = current + resolverId))
        }
    }

    fun removeResolverReferences(settings: AppSettings, resolverId: String): AppSettings = AppSettingsSanitizer.sanitize(
        settings.copy(
            activeResolverId = settings.activeResolverId?.takeIf { it != resolverId },
            fallbackResolverIds = settings.fallbackResolverIds.filter { it != resolverId },
        ),
    )
}
