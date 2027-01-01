package app.aetherdns.data

import android.content.Context
import androidx.core.content.edit
import app.aetherdns.core.DesiredVpnState
import app.aetherdns.core.DesiredVpnStateSanitizer
import app.aetherdns.core.VpnDesiredStatePersistence

/** Persisted desired VPN snapshot; consumed by the service in M2. */
class DesiredStateStore(context: Context) : VpnDesiredStatePersistence {
    private val prefs = context.getSharedPreferences("service_state", Context.MODE_PRIVATE)

    override fun read(): DesiredVpnState {
        val fallbacksRaw = prefs.getString(KEY_FALLBACKS, "").orEmpty()
        val fallbacks = if (fallbacksRaw.isBlank()) emptyList() else fallbacksRaw.split(',').filter { it.isNotBlank() }
        return DesiredVpnStateSanitizer.sanitize(
            DesiredVpnState(
                desired = prefs.getBoolean(KEY_DESIRED, false),
                activeResolverId = prefs.getString(KEY_ACTIVE, null),
                fallbackResolverIds = fallbacks,
                configHash = prefs.getString(KEY_HASH, null),
                updatedAt = prefs.getLong(KEY_UPDATED_AT, 0L),
            ),
        )
    }

    override fun write(state: DesiredVpnState) {
        val clean = DesiredVpnStateSanitizer.sanitize(state)
        prefs.edit {
            putBoolean(KEY_DESIRED, clean.desired)
            putString(KEY_ACTIVE, clean.activeResolverId)
            putString(KEY_FALLBACKS, clean.fallbackResolverIds.joinToString(","))
            putString(KEY_HASH, clean.configHash)
            putLong(KEY_UPDATED_AT, clean.updatedAt)
        }
    }

    fun clear() {
        prefs.edit { clear() }
    }

    companion object {
        private const val KEY_DESIRED = "desired"
        private const val KEY_ACTIVE = "activeResolverId"
        private const val KEY_FALLBACKS = "fallbackIds"
        private const val KEY_HASH = "configHash"
        private const val KEY_UPDATED_AT = "updatedAt"
    }
}
