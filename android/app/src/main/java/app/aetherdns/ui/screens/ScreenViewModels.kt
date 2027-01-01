package app.aetherdns.ui.screens

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.aetherdns.AppContainer
import app.aetherdns.core.AetherError
import app.aetherdns.core.AetherErrorCode
import app.aetherdns.core.AppLanguage
import app.aetherdns.core.AppSettings
import app.aetherdns.core.ConfigSnapshotBuilder
import app.aetherdns.core.ConfigSnapshotResult
import app.aetherdns.core.DnsProtocol
import app.aetherdns.core.EngineStats
import app.aetherdns.core.FieldError
import app.aetherdns.core.Resolver
import app.aetherdns.core.ResolverSource
import app.aetherdns.core.ResolverValidator
import app.aetherdns.core.SelectionRules
import app.aetherdns.core.ThemeMode
import app.aetherdns.core.ValidationCode
import app.aetherdns.core.ValidationRules
import app.aetherdns.core.VpnConnectSpec
import app.aetherdns.core.VpnState
import app.aetherdns.data.backup.BackupImportOutcome
import app.aetherdns.data.log.LogEntry
import app.aetherdns.data.resolvers.DeleteResult
import app.aetherdns.data.resolvers.RepositoryError
import app.aetherdns.data.resolvers.SaveResult
import app.aetherdns.data.settings.SettingsSnapshot
import app.aetherdns.vpn.RestoreLoadResult
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class DashboardUiState(
    val loaded: Boolean = false,
    val activeResolver: Resolver? = null,
    val fallbacks: List<Resolver> = emptyList(),
    val presetCount: Int = 0,
    val customCount: Int = 0,
    val ipv6: Boolean = true,
    val vpnState: VpnState = VpnState.Idle,
)

sealed interface ConnectPreparation {
    data class Ready(val spec: VpnConnectSpec) : ConnectPreparation
    data class Invalid(val error: AetherError) : ConnectPreparation
}

sealed interface RestorePreparation {
    data object NotDesired : RestorePreparation
    data class Ready(val spec: VpnConnectSpec) : RestorePreparation
    data class Invalid(val error: AetherError) : RestorePreparation
}

class DashboardViewModel(private val container: AppContainer) : ViewModel() {
    val state: StateFlow<DashboardUiState> = combine(
        container.settings.state,
        container.resolvers.catalog,
        container.vpnController.state,
    ) { settings, catalog, vpnState ->
        val active = settings.settings.activeResolverId?.let(catalog::find)
        DashboardUiState(
            loaded = settings.loaded && catalog.loaded,
            activeResolver = active,
            fallbacks = settings.settings.fallbackResolverIds.mapNotNull(catalog::find),
            presetCount = catalog.presets.size,
            customCount = catalog.custom.size,
            ipv6 = settings.settings.ipv6,
            vpnState = vpnState,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DashboardUiState())

    fun prepareConnect(): ConnectPreparation {
        val settings = container.settings.state.value
        val catalog = container.resolvers.catalog.value
        if (!settings.loaded || !catalog.loaded) {
            return ConnectPreparation.Invalid(AetherError(AetherErrorCode.CONFIG_INVALID))
        }
        return when (val result = ConfigSnapshotBuilder.build(settings.settings, catalog.all)) {
            is ConfigSnapshotResult.Ready -> ConnectPreparation.Ready(result.snapshot.toConnectSpec())
            is ConfigSnapshotResult.Invalid -> ConnectPreparation.Invalid(result.error)
        }
    }

    fun connect(spec: VpnConnectSpec, consentRequired: Boolean) {
        container.vpnController.connect(spec, consentRequired)
    }

    fun reportError(error: AetherError) {
        container.vpnController.reportError(error)
    }

    fun onConsentGranted() {
        container.vpnController.onConsentGranted()
    }

    fun onConsentDenied() {
        container.vpnController.onConsentDenied()
    }

    fun disconnect() {
        container.vpnController.disconnect()
    }

    fun dismissError() {
        container.vpnController.dismissError()
    }

    fun acknowledgeRevoked() {
        container.vpnController.acknowledgeRevoked()
    }

    suspend fun prepareRestore(): RestorePreparation = withContext(Dispatchers.IO) {
        when (val loaded = container.vpnConfigRepository.loadRestore()) {
            RestoreLoadResult.NotDesired -> RestorePreparation.NotDesired
            is RestoreLoadResult.Ready -> RestorePreparation.Ready(loaded.snapshot.toConnectSpec())
            is RestoreLoadResult.Invalid -> RestorePreparation.Invalid(loaded.error)
        }
    }

    fun restore(spec: VpnConnectSpec, consentRequired: Boolean) {
        container.vpnController.restore(spec, consentRequired)
    }
}

data class ResolversUiState(
    val loaded: Boolean = false,
    val all: List<Resolver> = emptyList(),
    val custom: List<Resolver> = emptyList(),
    val activeId: String? = null,
    val fallbackIds: List<String> = emptyList(),
    val query: String = "",
)

class ResolversViewModel(private val container: AppContainer) : ViewModel() {
    private val query = MutableStateFlow("")

    val state: StateFlow<ResolversUiState> = combine(
        container.resolvers.catalog,
        container.settings.state,
        query,
    ) { catalog, settings, rawQuery ->
        val needle = rawQuery.trim().lowercase(Locale.ROOT)
        fun matches(resolver: Resolver): Boolean {
            if (needle.isEmpty()) return true
            return resolver.name.lowercase(Locale.ROOT).contains(needle) ||
                resolver.id.contains(needle) ||
                resolver.host.orEmpty().lowercase(Locale.ROOT).contains(needle) ||
                resolver.addresses.any { it.contains(needle) }
        }
        ResolversUiState(
            loaded = catalog.loaded && settings.loaded,
            all = catalog.all.filter(::matches),
            custom = catalog.custom.filter(::matches),
            activeId = settings.settings.activeResolverId,
            fallbackIds = settings.settings.fallbackResolverIds,
            query = rawQuery,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ResolversUiState())

    fun setQuery(value: String) {
        query.value = value
    }

    suspend fun deleteCustom(resolverId: String): DeleteResult {
        val result = container.resolvers.deleteCustom(resolverId)
        if (result is DeleteResult.Success) {
            container.settings.update { SelectionRules.removeResolverReferences(it, resolverId) }
        }
        return result
    }
}

data class ResolverDetailUiState(
    val loaded: Boolean = false,
    val resolver: Resolver? = null,
    val isActive: Boolean = false,
    val isFallback: Boolean = false,
    val fallbackLimitReached: Boolean = false,
    val secretMissing: Boolean = false,
)

class ResolverDetailViewModel(
    private val container: AppContainer,
    private val resolverId: String,
) : ViewModel() {
    val state: StateFlow<ResolverDetailUiState> = combine(
        container.resolvers.catalog,
        container.settings.state,
    ) { catalog, settings ->
        val resolver = catalog.find(resolverId)
        ResolverDetailUiState(
            loaded = catalog.loaded && settings.loaded,
            resolver = resolver,
            isActive = settings.settings.activeResolverId == resolverId,
            isFallback = resolverId in settings.settings.fallbackResolverIds,
            fallbackLimitReached = settings.settings.fallbackResolverIds.size >= ValidationRules.MAX_FALLBACKS,
            secretMissing = resolver?.protocol == DnsProtocol.DOH && resolver.dohPath == null,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ResolverDetailUiState())

    suspend fun setActive() {
        container.settings.update { SelectionRules.setActive(it, resolverId) }
    }

    suspend fun clearActive() {
        container.settings.update { SelectionRules.clearActive(it) }
    }

    suspend fun toggleFallback(): Boolean {
        val current = container.settings.current()
        val updated = SelectionRules.toggleFallback(current, resolverId) ?: return false
        container.settings.update { updated }
        return true
    }

    suspend fun duplicatePreset(): SaveResult {
        val ipv6 = container.settings.current().ipv6
        return container.resolvers.duplicatePreset(resolverId, ipv6)
    }

    suspend fun deleteCustom(): DeleteResult {
        val result = container.resolvers.deleteCustom(resolverId)
        if (result is DeleteResult.Success) {
            container.settings.update { SelectionRules.removeResolverReferences(it, resolverId) }
        }
        return result
    }
}

data class ResolverEditorState(
    val loading: Boolean = true,
    val notFound: Boolean = false,
    val editingPreset: Boolean = false,
    val isNew: Boolean = true,
    val name: String = "",
    val id: String = "",
    val protocol: DnsProtocol = DnsProtocol.PLAIN_UDP,
    val host: String = "",
    val port: String = "",
    val dohPath: String = "",
    val addressesText: String = "",
    val localResolver: Boolean = false,
    val errors: List<FieldError> = emptyList(),
    val saving: Boolean = false,
    val saved: Boolean = false,
    val deleted: Boolean = false,
    val failure: RepositoryError? = null,
    val secretMissing: Boolean = false,
    val idManuallyEdited: Boolean = false,
)

class ResolverEditorViewModel(
    private val container: AppContainer,
    private val resolverId: String?,
) : ViewModel() {
    private val _state = MutableStateFlow(ResolverEditorState(isNew = resolverId == null))
    val state: StateFlow<ResolverEditorState> = _state.asStateFlow()

    init {
        if (resolverId == null) {
            _state.value = validate(_state.value.copy(loading = false, errors = emptyList()))
        } else {
            viewModelScope.launch {
                val catalog = container.resolvers.catalog.first { it.loaded }
                val found = catalog.find(resolverId)
                _state.value = when {
                    found == null -> ResolverEditorState(loading = false, notFound = true)
                    found.source == ResolverSource.PRESET ->
                        ResolverEditorState(loading = false, editingPreset = true)
                    else -> validate(
                        ResolverEditorState(
                            loading = false,
                            isNew = false,
                            name = found.name,
                            id = found.id,
                            protocol = found.protocol,
                            host = found.host.orEmpty(),
                            port = found.port?.toString().orEmpty(),
                            dohPath = found.dohPath.orEmpty(),
                            addressesText = found.addresses.joinToString("\n"),
                            localResolver = found.localResolver,
                            secretMissing = found.protocol == DnsProtocol.DOH && found.dohPath == null,
                            idManuallyEdited = true,
                        ),
                    )
                }
            }
        }
    }

    fun setName(value: String) = update { current ->
        val generatedId = if (current.isNew && !current.idManuallyEdited) {
            generateId(value, container.resolvers.catalog.value.ids())
        } else {
            current.id
        }
        current.copy(name = value, id = generatedId)
    }

    fun setId(value: String) = update { current ->
        if (current.isNew) current.copy(id = value, idManuallyEdited = true) else current
    }

    fun setProtocol(value: DnsProtocol) = update { current ->
        when (value) {
            DnsProtocol.PLAIN_UDP -> current.copy(protocol = value, host = "", dohPath = "")
            DnsProtocol.DOT -> current.copy(protocol = value, dohPath = "")
            DnsProtocol.DOH -> current.copy(protocol = value)
        }
    }

    fun setHost(value: String) = update { it.copy(host = value) }
    fun setPort(value: String) = update { it.copy(port = value) }
    fun setDohPath(value: String) = update { it.copy(dohPath = value, secretMissing = false) }
    fun setAddressesText(value: String) = update { it.copy(addressesText = value) }
    fun setLocalResolver(value: Boolean) = update { it.copy(localResolver = value) }

    fun save() {
        val current = validate(_state.value)
        if (current.errors.isNotEmpty()) {
            _state.value = current
            return
        }
        _state.value = current.copy(saving = true, failure = null)
        viewModelScope.launch {
            val ipv6 = container.settings.current().ipv6
            when (val result = container.resolvers.saveCustom(buildResolver(current), ipv6)) {
                is SaveResult.Success -> {
                    _state.value = _state.value.copy(
                        saving = false,
                        saved = true,
                        isNew = false,
                        name = result.resolver.name,
                        id = result.resolver.id,
                        protocol = result.resolver.protocol,
                        host = result.resolver.host.orEmpty(),
                        port = result.resolver.port?.toString().orEmpty(),
                        dohPath = result.resolver.dohPath.orEmpty(),
                        addressesText = result.resolver.addresses.joinToString("\n"),
                        localResolver = result.resolver.localResolver,
                        errors = emptyList(),
                        secretMissing = false,
                        idManuallyEdited = true,
                    )
                }
                is SaveResult.Invalid -> _state.value =
                    _state.value.copy(saving = false, errors = result.errors)
                is SaveResult.Failure -> _state.value =
                    _state.value.copy(saving = false, failure = result.error)
            }
        }
    }

    fun delete() {
        val id = resolverId ?: return
        _state.value = _state.value.copy(saving = true, failure = null)
        viewModelScope.launch {
            when (container.resolvers.deleteCustom(id)) {
                DeleteResult.Success -> {
                    container.settings.update { SelectionRules.removeResolverReferences(it, id) }
                    _state.value = _state.value.copy(saving = false, deleted = true)
                }
                DeleteResult.NotFound -> _state.value =
                    _state.value.copy(saving = false, notFound = true)
                DeleteResult.Failure -> _state.value =
                    _state.value.copy(saving = false, failure = RepositoryError.STORAGE_FAILED)
            }
        }
    }

    private fun update(transform: (ResolverEditorState) -> ResolverEditorState) {
        _state.value = validate(transform(_state.value))
    }

    private fun validate(current: ResolverEditorState): ResolverEditorState {
        if (current.loading || current.notFound || current.editingPreset) {
            return current.copy(errors = emptyList())
        }
        val errors = mutableListOf<FieldError>()
        val portText = current.port.trim()
        val port = if (portText.isEmpty()) {
            null
        } else {
            portText.toIntOrNull() ?: run {
                errors += FieldError("port", ValidationCode.PORT_NOT_NUMBER)
                null
            }
        }
        val addresses = current.addressesText
            .split(Regex("[,\\s]+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val candidate = Resolver(
            id = current.id.trim(),
            name = current.name.trim(),
            protocol = current.protocol,
            host = if (current.protocol == DnsProtocol.PLAIN_UDP) null else current.host.trim().takeIf { it.isNotEmpty() },
            port = port,
            dohPath = if (current.protocol == DnsProtocol.DOH) {
                current.dohPath.trim().takeIf { it.isNotEmpty() }
            } else {
                null
            },
            addresses = addresses,
            localResolver = current.localResolver,
            source = ResolverSource.CUSTOM,
        )
        val existingIds = container.resolvers.catalog.value.ids() - (resolverId ?: "")
        val validation = ResolverValidator.validate(
            resolver = candidate,
            ipv6Enabled = container.settings.current().ipv6,
            existingIds = existingIds,
        )
        errors += validation.errors
        return current.copy(errors = errors)
    }

    private fun buildResolver(current: ResolverEditorState): Resolver {
        val port = current.port.trim().toIntOrNull()
        val addresses = current.addressesText
            .split(Regex("[,\\s]+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        return Resolver(
            id = current.id.trim(),
            name = current.name.trim(),
            protocol = current.protocol,
            host = if (current.protocol == DnsProtocol.PLAIN_UDP) null else current.host.trim().takeIf { it.isNotEmpty() },
            port = port,
            dohPath = if (current.protocol == DnsProtocol.DOH) {
                current.dohPath.trim().takeIf { it.isNotEmpty() }
            } else {
                null
            },
            addresses = addresses,
            localResolver = current.localResolver,
            source = ResolverSource.CUSTOM,
        )
    }

    private fun generateId(name: String, usedIds: Set<String>): String {
        val base = name.trim().lowercase(Locale.ROOT)
            .map { ch -> if (ch in 'a'..'z' || ch in '0'..'9' || ch == '.' || ch == '_' || ch == '-') ch else '-' }
            .joinToString("")
            .trim('-', '.', '_')
            .ifEmpty { "resolver" }
            .take(48)
        if (base !in usedIds) return base
        var counter = 2
        while (true) {
            val suffix = "-$counter"
            val candidate = base.take(64 - suffix.length) + suffix
            if (candidate !in usedIds) return candidate
            counter += 1
        }
    }
}

data class SettingsUiState(
    val loaded: Boolean = false,
    val settings: AppSettings = AppSettings(),
    val resolvers: List<Resolver> = emptyList(),
)

class SettingsViewModel(private val container: AppContainer) : ViewModel() {
    val state: StateFlow<SettingsUiState> = combine(
        container.settings.state,
        container.resolvers.catalog,
    ) { snapshot, catalog ->
        SettingsUiState(
            loaded = snapshot.loaded && catalog.loaded,
            settings = snapshot.settings,
            resolvers = catalog.all,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsUiState())

    fun setTheme(theme: ThemeMode) {
        viewModelScope.launch { container.settings.setTheme(theme) }
    }

    fun setLanguage(language: AppLanguage) {
        viewModelScope.launch { container.settings.setLanguage(language) }
    }

    fun setIpv6(enabled: Boolean) {
        viewModelScope.launch { container.settings.setIpv6(enabled) }
    }

    fun setAutoStartOnBoot(enabled: Boolean) {
        viewModelScope.launch { container.settings.setAutoStartOnBoot(enabled) }
    }

    fun toggleFallback(resolverId: String) {
        viewModelScope.launch {
            container.settings.update { settings ->
                SelectionRules.toggleFallback(settings, resolverId) ?: settings
            }
        }
    }

    suspend fun exportBackup(uri: Uri, includeSecrets: Boolean): Boolean =
        container.backup.exportTo(uri, includeSecrets)

    suspend fun importBackup(uri: Uri): BackupImportOutcome = container.backup.importFrom(uri)

    fun currentSettings(): SettingsSnapshot = container.settings.state.value
}

class LogsViewModel(private val container: AppContainer) : ViewModel() {
    val entries: StateFlow<List<LogEntry>> = container.log.entries

    fun clear() {
        container.log.clear()
    }
}

data class DiagnosticsUiState(
    val loaded: Boolean = false,
    val versionName: String = "",
    val packageName: String = "",
    val abi: String = "",
    val nativeSmoke: String? = null,
    val presetCount: Int = 0,
    val customCount: Int = 0,
    val logCount: Int = 0,
    val activeResolverName: String? = null,
    val ipv6: Boolean = true,
    val vpnState: VpnState = VpnState.Idle,
    val stats: EngineStats? = null,
)

class DiagnosticsViewModel(
    container: AppContainer,
    versionName: String,
    packageName: String,
    abi: String,
) : ViewModel() {
    private val statsFlow: Flow<EngineStats?> = flow {
        while (true) {
            emit(container.activeEngineRegistry.poll())
            delay(1_000L)
        }
    }.flowOn(Dispatchers.IO)

    private val base = combine(
        container.settings.state,
        container.resolvers.catalog,
        container.log.entries,
        container.nativeSmoke,
        container.vpnController.state,
    ) { settings, catalog, entries, nativeSmoke, vpnState ->
        DiagnosticsUiState(
            loaded = settings.loaded && catalog.loaded,
            versionName = versionName,
            packageName = packageName,
            abi = abi,
            nativeSmoke = nativeSmoke,
            presetCount = catalog.presets.size,
            customCount = catalog.custom.size,
            logCount = entries.size,
            activeResolverName = settings.settings.activeResolverId?.let { id ->
                catalog.find(id)?.name
            },
            ipv6 = settings.settings.ipv6,
            vpnState = vpnState,
        )
    }

    val state: StateFlow<DiagnosticsUiState> = combine(base, statsFlow) { state, stats ->
        state.copy(stats = stats)
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(),
        DiagnosticsUiState(
            versionName = versionName,
            packageName = packageName,
            abi = abi,
        ),
    )
}
