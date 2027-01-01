package app.aetherdns.vpn

import app.aetherdns.core.AetherError
import app.aetherdns.core.AetherErrorCode
import app.aetherdns.core.AppSettings
import app.aetherdns.core.ConfigSnapshotBuilder
import app.aetherdns.core.ConfigSnapshotResult
import app.aetherdns.core.Resolver
import app.aetherdns.core.VpnDesiredStatePersistence
import app.aetherdns.data.resolvers.ResolverCatalog
import app.aetherdns.data.resolvers.ResolverRepository
import app.aetherdns.data.settings.DataStoreSettingsRepository
import app.aetherdns.data.settings.SettingsSnapshot
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Keeps the latest loaded settings/resolver catalog so the service can build
 * and validate immutable snapshots from the persisted desired state without
 * inventing a fallback resolver.
 */
class VpnConfigRepository(
    settings: DataStoreSettingsRepository,
    resolvers: ResolverRepository,
    private val desiredState: VpnDesiredStatePersistence,
    scope: CoroutineScope,
    private val loadTimeoutMs: Long = 2_000L,
) : VpnConfigLoader {
    private data class Loaded(val settings: AppSettings, val resolvers: List<Resolver>)

    private val settingsFlow: StateFlow<SettingsSnapshot> = settings.state
    private val catalogFlow: StateFlow<ResolverCatalog> = resolvers.catalog
    private val ready = CountDownLatch(1)

    init {
        scope.launch {
            combine(settingsFlow, catalogFlow) { settingsSnapshot, catalog ->
                settingsSnapshot.loaded && catalog.loaded
            }.collect { loaded ->
                if (loaded) ready.countDown()
            }
        }
    }

    private fun currentLoaded(): Loaded? {
        val settingsSnapshot = settingsFlow.value
        val catalog = catalogFlow.value
        if (!settingsSnapshot.loaded || !catalog.loaded) return null
        return Loaded(settingsSnapshot.settings, catalog.all)
    }

    private fun awaitLoaded(): Loaded? {
        currentLoaded()?.let { return it }
        try {
            ready.await(loadTimeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        // Read the live StateFlow values rather than a cached emission so a
        // service start/restart never validates against a stale settings or
        // resolver snapshot.
        return currentLoaded()
    }

    override fun loadStart(expectedHash: String?): ConfigSnapshotResult {
        val current = awaitLoaded()
            ?: return ConfigSnapshotResult.Invalid(AetherError(AetherErrorCode.CONFIG_INVALID))
        if (expectedHash == null) {
            return ConfigSnapshotBuilder.build(current.settings, current.resolvers)
        }
        val desired = desiredState.read()
        if (!desired.desired || desired.configHash != expectedHash) {
            return ConfigSnapshotResult.Invalid(AetherError(AetherErrorCode.CONFIG_INVALID))
        }
        return ConfigSnapshotBuilder.buildForDesired(current.settings, current.resolvers, desired)
    }

    override fun loadRestore(): RestoreLoadResult {
        val desired = desiredState.read()
        if (!desired.desired) return RestoreLoadResult.NotDesired
        val current = awaitLoaded()
            ?: return RestoreLoadResult.Invalid(AetherError(AetherErrorCode.CONFIG_INVALID))
        return when (val result = ConfigSnapshotBuilder.buildForDesired(current.settings, current.resolvers, desired)) {
            is ConfigSnapshotResult.Ready -> RestoreLoadResult.Ready(result.snapshot)
            is ConfigSnapshotResult.Invalid -> RestoreLoadResult.Invalid(result.error)
        }
    }

    /** Returns null when settings could not be loaded before the timeout. */
    fun autoStartOnBoot(): Boolean? = awaitLoaded()?.settings?.autoStartOnBoot
}
