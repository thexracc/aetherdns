package app.aetherdns

import android.content.Context
import app.aetherdns.core.ConfigSnapshotBuilder
import app.aetherdns.core.ConfigSnapshotResult
import app.aetherdns.core.ParseOutcome
import app.aetherdns.core.PresetsCodec
import app.aetherdns.core.Resolver
import app.aetherdns.core.VpnController
import app.aetherdns.core.VpnState
import app.aetherdns.data.DesiredStateStore
import app.aetherdns.data.backup.BackupManager
import app.aetherdns.data.log.DiagnosticsLog
import app.aetherdns.data.resolvers.ResolverRepository
import app.aetherdns.data.secrets.AndroidKeystoreCrypto
import app.aetherdns.data.secrets.FileSecretStore
import app.aetherdns.data.secrets.SecretStore
import app.aetherdns.data.settings.DataStoreSettingsRepository
import app.aetherdns.data.settings.settingsDataStore
import app.aetherdns.native.NativeEngineFactory
import app.aetherdns.native.NativeSmoke
import app.aetherdns.vpn.ActiveEngineRegistry
import app.aetherdns.vpn.AndroidVpnServiceGateway
import app.aetherdns.vpn.StoreBackedDesiredStatePersistence
import app.aetherdns.vpn.VpnConfigRepository
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class AppContainer(context: Context) {
    private val appContext = context.applicationContext
    val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val log = DiagnosticsLog()
    val settings = DataStoreSettingsRepository(appContext.settingsDataStore, applicationScope)
    val secretStore: SecretStore = FileSecretStore(
        file = File(appContext.filesDir, "secrets.bin"),
        crypto = AndroidKeystoreCrypto(),
    )
    val presets: List<Resolver> = loadPresets(appContext)
    val resolvers = ResolverRepository(
        presets = presets,
        file = File(appContext.filesDir, "resolvers.json"),
        secretStore = secretStore,
        log = log,
    )
    val backup = BackupManager(
        contentResolver = appContext.contentResolver,
        resolvers = resolvers,
        settings = settings,
        log = log,
    )
    val desiredState = DesiredStateStore(appContext)
    val vpnConfigRepository = VpnConfigRepository(
        settings = settings,
        resolvers = resolvers,
        desiredState = desiredState,
        scope = applicationScope,
    )
    val engineFactory = NativeEngineFactory
    val activeEngineRegistry = ActiveEngineRegistry()
    val vpnController = VpnController(
        gateway = AndroidVpnServiceGateway(appContext),
        persistence = StoreBackedDesiredStatePersistence(desiredState),
    )

    private val _nativeSmoke = MutableStateFlow<String?>(null)
    val nativeSmoke: StateFlow<String?> = _nativeSmoke.asStateFlow()

    init {
        log.add(DiagnosticsLog.LEVEL_INFO, "APP_STARTED")
        applicationScope.launch(Dispatchers.IO) { resolvers.load() }
        applicationScope.launch(Dispatchers.IO) { runNativeSmoke() }
        applicationScope.launch {
            combine(settings.state, resolvers.catalog) { settingsSnapshot, catalog ->
                if (settingsSnapshot.loaded && catalog.loaded) {
                    settingsSnapshot.settings to catalog.all
                } else {
                    null
                }
            }.collect { loaded ->
                if (loaded != null) reconcileActiveSession(loaded.first, loaded.second)
            }
        }
    }

    /**
     * Applies resolver/fallback/IPv6 changes to a running session through a
     * controlled restart. Invalid selections stop the session visibly instead
     * of silently keeping stale upstream configuration.
     */
    private fun reconcileActiveSession(
        settingsSnapshot: app.aetherdns.core.AppSettings,
        resolvers: List<Resolver>,
    ) {
        val state = vpnController.currentState
        if (state !is VpnState.Starting &&
            state !is VpnState.Connected &&
            state !is VpnState.Reconnecting
        ) {
            return
        }
        when (val result = ConfigSnapshotBuilder.build(settingsSnapshot, resolvers)) {
            is ConfigSnapshotResult.Invalid ->
                vpnController.reportError(result.error)
            is ConfigSnapshotResult.Ready ->
                vpnController.requestRestart(result.snapshot.toConnectSpec())
        }
    }

    private fun runNativeSmoke() {
        val summary = runCatching { NativeSmoke.run() }.fold(
            onSuccess = { result ->
                val badConfig = if (result.invalidConfigRejected) "INVALID_CONFIG" else "FAILED"
                "OK ${result.engineVersion}; bad-config=$badConfig"
            },
            onFailure = { error -> "FAILED ${error.javaClass.simpleName}" },
        )
        _nativeSmoke.value = summary
        log.add(DiagnosticsLog.LEVEL_INFO, "NATIVE_SMOKE", summary)
    }

    private fun loadPresets(context: Context): List<Resolver> {
        return try {
            val text = context.assets.open("presets.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
            when (val parsed = PresetsCodec.parse(text)) {
                is ParseOutcome.Success -> parsed.value
                is ParseOutcome.Invalid -> {
                    log.add(
                        DiagnosticsLog.LEVEL_ERROR,
                        "PRESETS_INVALID",
                        parsed.errors.firstOrNull()?.path.orEmpty(),
                    )
                    emptyList()
                }
            }
        } catch (_: Exception) {
            log.add(DiagnosticsLog.LEVEL_ERROR, "PRESETS_READ_FAILED")
            emptyList()
        }
    }
}
