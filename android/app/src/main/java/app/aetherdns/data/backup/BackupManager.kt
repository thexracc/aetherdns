package app.aetherdns.data.backup

import android.content.ContentResolver
import android.net.Uri
import app.aetherdns.core.BackupCodec
import app.aetherdns.core.BackupSelectionValidator
import app.aetherdns.core.ImportError
import app.aetherdns.core.ImportErrorKind
import app.aetherdns.core.ParseOutcome
import app.aetherdns.data.log.DiagnosticsLog
import app.aetherdns.data.resolvers.ImportApplyResult
import app.aetherdns.data.resolvers.RepositoryError
import app.aetherdns.data.resolvers.ResolverRepository
import app.aetherdns.data.settings.DataStoreSettingsRepository
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

sealed interface BackupImportOutcome {
    data class Success(val resolversImported: Int) : BackupImportOutcome
    data class Invalid(val errors: List<ImportError>) : BackupImportOutcome
}

class BackupManager(
    private val contentResolver: ContentResolver,
    private val resolvers: ResolverRepository,
    private val settings: DataStoreSettingsRepository,
    private val log: DiagnosticsLog,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    suspend fun exportTo(uri: Uri, includeSecrets: Boolean): Boolean = withContext(ioDispatcher) {
        return@withContext try {
            val json = resolvers.exportJson(settings.current(), includeSecrets)
            val stream = contentResolver.openOutputStream(uri, "wt")
                ?: return@withContext false
            stream.use { out ->
                out.write(json.toByteArray(Charsets.UTF_8))
                out.flush()
            }
            log.add(DiagnosticsLog.LEVEL_INFO, "BACKUP_EXPORTED", "includeSecrets=$includeSecrets")
            true
        } catch (_: Exception) {
            log.add(DiagnosticsLog.LEVEL_ERROR, "BACKUP_EXPORT_FAILED")
            false
        }
    }

    suspend fun importFrom(uri: Uri): BackupImportOutcome = withContext(ioDispatcher) {
        val input = try {
            readLimited(contentResolver.openInputStream(uri))
        } catch (_: Exception) {
            log.add(DiagnosticsLog.LEVEL_ERROR, "BACKUP_IMPORT_READ_FAILED")
            return@withContext BackupImportOutcome.Invalid(
                listOf(ImportError("backup", ImportErrorKind.STORAGE_FAILED)),
            )
        }
        if (input == null) {
            return@withContext BackupImportOutcome.Invalid(
                listOf(ImportError("backup", ImportErrorKind.STORAGE_FAILED)),
            )
        }
        val parsed = BackupCodec.parse(input, reservedIds = resolvers.presetIds())
        val backup = when (parsed) {
            is ParseOutcome.Invalid -> {
                log.add(DiagnosticsLog.LEVEL_WARN, "BACKUP_IMPORT_REJECTED", parsed.errors.size.toString())
                return@withContext BackupImportOutcome.Invalid(parsed.errors)
            }
            is ParseOutcome.Success -> parsed.value
        }
        val availableIds = resolvers.presetIds() + backup.resolvers.map { it.id }
        val selectionErrors = BackupSelectionValidator.validate(backup.settings, availableIds)
        if (selectionErrors.isNotEmpty()) {
            return@withContext BackupImportOutcome.Invalid(selectionErrors)
        }
        when (val applied = resolvers.applyImport(backup)) {
            is ImportApplyResult.Invalid -> return@withContext BackupImportOutcome.Invalid(applied.errors)
            is ImportApplyResult.Failure -> return@withContext BackupImportOutcome.Invalid(
                listOf(
                    ImportError(
                        path = "backup",
                        kind = when (applied.error) {
                            RepositoryError.SECRET_STORAGE_FAILED -> ImportErrorKind.SECRET_STORAGE_FAILED
                            else -> ImportErrorKind.STORAGE_FAILED
                        },
                    ),
                ),
            )
            is ImportApplyResult.Success -> {
                try {
                    settings.update { current ->
                        backup.settings.copy(onboardingCompleted = current.onboardingCompleted)
                    }
                } catch (_: Exception) {
                    log.add(DiagnosticsLog.LEVEL_ERROR, "BACKUP_IMPORT_SETTINGS_FAILED")
                    return@withContext BackupImportOutcome.Invalid(
                        listOf(ImportError("settings", ImportErrorKind.STORAGE_FAILED)),
                    )
                }
                log.add(DiagnosticsLog.LEVEL_INFO, "BACKUP_IMPORTED", applied.importedCount.toString())
                BackupImportOutcome.Success(applied.importedCount)
            }
        }
    }

    private fun readLimited(stream: InputStream?): String? {
        if (stream == null) return null
        stream.use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > BackupCodec.MAX_IMPORT_BYTES) return null
                out.write(buffer, 0, read)
            }
            return String(out.toByteArray(), Charsets.UTF_8)
        }
    }
}
