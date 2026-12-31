package app.aetherdns.data.resolvers

import app.aetherdns.core.BackupCodec
import app.aetherdns.core.CustomResolversCodec
import app.aetherdns.core.DnsProtocol
import app.aetherdns.core.FieldError
import app.aetherdns.core.ImportError
import app.aetherdns.core.ImportErrorKind
import app.aetherdns.core.ImportedBackup
import app.aetherdns.core.ParseOutcome
import app.aetherdns.core.Resolver
import app.aetherdns.core.ResolverSource
import app.aetherdns.core.ResolverValidator
import app.aetherdns.core.ValidationCode
import app.aetherdns.core.ValidationRules
import app.aetherdns.data.AtomicFile
import app.aetherdns.data.log.DiagnosticsLog
import app.aetherdns.data.secrets.SecretStore
import java.io.File
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class ResolverCatalog(
    val presets: List<Resolver> = emptyList(),
    val custom: List<Resolver> = emptyList(),
    val loaded: Boolean = false,
    val loadError: ImportError? = null,
) {
    val all: List<Resolver> get() = presets + custom
    fun find(id: String): Resolver? = all.firstOrNull { it.id == id }
    fun ids(): Set<String> = all.map { it.id }.toSet()
}

enum class RepositoryError {
    STORAGE_FAILED,
    SECRET_STORAGE_FAILED,
    NOT_FOUND,
}

sealed interface SaveResult {
    data class Success(val resolver: Resolver) : SaveResult
    data class Invalid(val errors: List<FieldError>) : SaveResult
    data class Failure(val error: RepositoryError) : SaveResult
}

sealed interface DeleteResult {
    data object Success : DeleteResult
    data object NotFound : DeleteResult
    data object Failure : DeleteResult
}

sealed interface ImportApplyResult {
    data class Success(val importedCount: Int) : ImportApplyResult
    data class Invalid(val errors: List<ImportError>) : ImportApplyResult
    data class Failure(val error: RepositoryError) : ImportApplyResult
}

class ResolverRepository(
    private val presets: List<Resolver>,
    private val file: File,
    private val secretStore: SecretStore,
    private val log: DiagnosticsLog,
) {
    private val mutex = Mutex()
    private val _catalog = MutableStateFlow(ResolverCatalog(presets = presets, loaded = false))
    val catalog: StateFlow<ResolverCatalog> = _catalog.asStateFlow()

    suspend fun load() = mutex.withLock {
        if (!file.isFile) {
            _catalog.value = ResolverCatalog(presets = presets, custom = emptyList(), loaded = true)
            log.add(DiagnosticsLog.LEVEL_INFO, "RESOLVERS_LOAD_EMPTY")
            return@withLock
        }
        val text = try {
            file.readText(StandardCharsets.UTF_8)
        } catch (_: Exception) {
            log.add(DiagnosticsLog.LEVEL_ERROR, "RESOLVERS_READ_FAILED")
            _catalog.value = ResolverCatalog(
                presets = presets,
                custom = emptyList(),
                loaded = true,
                loadError = ImportError("resolvers", ImportErrorKind.STORAGE_FAILED),
            )
            return@withLock
        }
        when (val parsed = CustomResolversCodec.parse(text)) {
            is ParseOutcome.Invalid -> {
                log.add(
                    DiagnosticsLog.LEVEL_ERROR,
                    "RESOLVERS_STORE_INVALID",
                    parsed.errors.firstOrNull()?.let { "${it.path}: ${it.kind}" }.orEmpty(),
                )
                _catalog.value = ResolverCatalog(
                    presets = presets,
                    custom = emptyList(),
                    loaded = true,
                    loadError = parsed.errors.firstOrNull(),
                )
            }
            is ParseOutcome.Success -> {
                val merged = parsed.value.map { stored ->
                    val resolver = if (stored.protocol == DnsProtocol.DOH) {
                        val secret = secretStore.get(secretKey(stored.id))
                        if (secret == null) {
                            log.add(DiagnosticsLog.LEVEL_WARN, "SECRET_MISSING", stored.id)
                        }
                        stored.copy(dohPath = secret)
                    } else {
                        stored
                    }
                    resolver.copy(source = ResolverSource.CUSTOM)
                }
                _catalog.value = ResolverCatalog(presets = presets, custom = merged, loaded = true)
                log.add(DiagnosticsLog.LEVEL_INFO, "RESOLVERS_LOADED", merged.size.toString())
            }
        }
    }

    suspend fun saveCustom(input: Resolver, ipv6Enabled: Boolean = true): SaveResult = mutex.withLock {
        saveCustomLocked(input, ipv6Enabled)
    }

    private suspend fun saveCustomLocked(input: Resolver, ipv6Enabled: Boolean): SaveResult {
        val normalized = ResolverValidator.normalize(input.copy(source = ResolverSource.CUSTOM))
        val catalog = _catalog.value
        val existing = catalog.custom
        val previous = existing.firstOrNull { it.id == normalized.id }
        val reserved = catalog.presets.map { it.id }.toSet() + existing.filter { it.id != normalized.id }.map { it.id }
        val validation = ResolverValidator.validate(normalized, ipv6Enabled, reserved)
        if (!validation.isValid) return SaveResult.Invalid(validation.errors)
        if (previous == null && existing.size >= ValidationRules.MAX_RESOLVERS) {
            return SaveResult.Invalid(listOf(FieldError("id", ValidationCode.TOO_MANY_RESOLVERS)))
        }
        val resolver = validation.resolver
        val oldSecret = if (previous?.protocol == DnsProtocol.DOH) secretStore.get(secretKey(resolver.id)) else null
        if (resolver.protocol == DnsProtocol.DOH) {
            val path = resolver.dohPath ?: return SaveResult.Invalid(
                listOf(FieldError("dohPath", ValidationCode.DOH_PATH_REQUIRED)),
            )
            if (!secretStore.put(secretKey(resolver.id), path)) {
                log.add(DiagnosticsLog.LEVEL_ERROR, "SECRET_STORE_FAILED", resolver.id)
                return SaveResult.Failure(RepositoryError.SECRET_STORAGE_FAILED)
            }
        }
        val updated = if (previous == null) existing + resolver else existing.map { if (it.id == resolver.id) resolver else it }
        val encoded = CustomResolversCodec.encode(updated)
        try {
            AtomicFile.write(file, encoded.toByteArray(StandardCharsets.UTF_8))
        } catch (_: Exception) {
            rollbackSecret(resolver.id, if (previous?.protocol == DnsProtocol.DOH) oldSecret else null)
            log.add(DiagnosticsLog.LEVEL_ERROR, "RESOLVERS_WRITE_FAILED")
            return SaveResult.Failure(RepositoryError.STORAGE_FAILED)
        }
        if (previous?.protocol == DnsProtocol.DOH && resolver.protocol != DnsProtocol.DOH) {
            secretStore.remove(secretKey(resolver.id))
        }
        _catalog.value = catalog.copy(custom = updated, loaded = true, loadError = null)
        log.add(DiagnosticsLog.LEVEL_INFO, "RESOLVER_SAVED", resolver.id)
        return SaveResult.Success(resolver)
    }

    private suspend fun rollbackSecret(id: String, oldValue: String?) {
        if (oldValue == null) {
            secretStore.remove(secretKey(id))
        } else {
            secretStore.put(secretKey(id), oldValue)
        }
    }

    suspend fun deleteCustom(id: String): DeleteResult = mutex.withLock {
        val catalog = _catalog.value
        val existing = catalog.custom.firstOrNull { it.id == id } ?: return@withLock DeleteResult.NotFound
        val updated = catalog.custom.filter { it.id != id }
        try {
            AtomicFile.write(file, CustomResolversCodec.encode(updated).toByteArray(StandardCharsets.UTF_8))
        } catch (_: Exception) {
            log.add(DiagnosticsLog.LEVEL_ERROR, "RESOLVERS_WRITE_FAILED", id)
            return@withLock DeleteResult.Failure
        }
        if (existing.protocol == DnsProtocol.DOH) {
            secretStore.remove(secretKey(id))
        }
        _catalog.value = catalog.copy(custom = updated, loaded = true, loadError = null)
        log.add(DiagnosticsLog.LEVEL_INFO, "RESOLVER_DELETED", id)
        DeleteResult.Success
    }

    suspend fun duplicatePreset(presetId: String, ipv6Enabled: Boolean = true): SaveResult = mutex.withLock {
        val catalog = _catalog.value
        val preset = catalog.presets.firstOrNull { it.id == presetId }
            ?: return@withLock SaveResult.Failure(RepositoryError.NOT_FOUND)
        val usedIds = catalog.ids()
        val id = uniqueCopyId(preset.id, usedIds)
        val result = saveCustomLocked(preset.copy(id = id, source = ResolverSource.CUSTOM), ipv6Enabled)
        if (result is SaveResult.Success) {
            log.add(DiagnosticsLog.LEVEL_INFO, "PRESET_DUPLICATED", id)
        }
        result
    }

    private fun uniqueCopyId(baseId: String, usedIds: Set<String>): String {
        val suffix = "-copy"
        val root = if (baseId.length + suffix.length <= 64) baseId else baseId.take(64 - suffix.length)
        var candidate = root + suffix
        var counter = 2
        while (candidate in usedIds) {
            val tail = "-$counter"
            val candidateRoot = if (root.length + tail.length <= 64) root else root.take(64 - tail.length)
            candidate = candidateRoot + tail
            counter += 1
        }
        return candidate
    }

    suspend fun applyImport(imported: ImportedBackup): ImportApplyResult = mutex.withLock {
        val catalog = _catalog.value
        val errors = mutableListOf<ImportError>()
        val seen = catalog.presets.map { it.id }.toMutableSet()
        val normalized = mutableListOf<Resolver>()
        imported.resolvers.forEachIndexed { index, resolver ->
            val validation = ResolverValidator.validate(
                resolver = resolver.copy(source = ResolverSource.CUSTOM),
                ipv6Enabled = imported.settings.ipv6,
                existingIds = seen,
                allowMissingDohPath = imported.secretsRedacted && resolver.protocol == DnsProtocol.DOH,
            )
            validation.errors.forEach { issue ->
                errors += ImportError(
                    path = "resolvers[$index].${issue.field}",
                    kind = ImportErrorKind.VALIDATION,
                    arg = issue.detail,
                    validation = issue,
                )
            }
            seen += validation.resolver.id
            normalized += validation.resolver
        }
        if (errors.isNotEmpty()) return@withLock ImportApplyResult.Invalid(errors)

        val oldCustom = catalog.custom
        val oldSecrets = mutableMapOf<String, String?>()
        normalized.forEach { resolver ->
            val key = secretKey(resolver.id)
            oldSecrets[key] = secretStore.get(key)
            val dohPath = resolver.dohPath
            if (resolver.protocol == DnsProtocol.DOH && dohPath != null) {
                if (!secretStore.put(key, dohPath)) {
                    rollbackSecrets(oldSecrets)
                    return@withLock ImportApplyResult.Failure(RepositoryError.SECRET_STORAGE_FAILED)
                }
            }
        }
        try {
            AtomicFile.write(file, CustomResolversCodec.encode(normalized).toByteArray(StandardCharsets.UTF_8))
        } catch (_: Exception) {
            rollbackSecrets(oldSecrets)
            log.add(DiagnosticsLog.LEVEL_ERROR, "RESOLVERS_WRITE_FAILED")
            return@withLock ImportApplyResult.Failure(RepositoryError.STORAGE_FAILED)
        }
        val replacementById = normalized.associateBy { it.id }
        oldCustom.forEach { old ->
            val replacement = replacementById[old.id]
            val keepSecret = replacement != null &&
                replacement.protocol == DnsProtocol.DOH &&
                replacement.dohPath != null
            if (!keepSecret) secretStore.remove(secretKey(old.id))
        }
        normalized.filter { it.protocol != DnsProtocol.DOH }.forEach { secretStore.remove(secretKey(it.id)) }
        _catalog.value = catalog.copy(custom = normalized, loaded = true, loadError = null)
        log.add(DiagnosticsLog.LEVEL_INFO, "BACKUP_IMPORT_APPLIED", normalized.size.toString())
        ImportApplyResult.Success(normalized.size)
    }

    private suspend fun rollbackSecrets(oldSecrets: Map<String, String?>) {
        oldSecrets.forEach { (key, oldValue) ->
            if (oldValue == null) {
                secretStore.remove(key)
            } else {
                secretStore.put(key, oldValue)
            }
        }
    }

    fun exportJson(settings: app.aetherdns.core.AppSettings, includeSecrets: Boolean): String =
        BackupCodec.encode(settings, _catalog.value.custom, includeSecrets)

    fun presetIds(): Set<String> = presets.map { it.id }.toSet()

    companion object {
        fun secretKey(resolverId: String): String = "dohPath:$resolverId"
    }
}
