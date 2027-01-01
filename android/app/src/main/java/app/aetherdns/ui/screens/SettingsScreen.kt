package app.aetherdns.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.aetherdns.AppContainer
import app.aetherdns.R
import app.aetherdns.core.AppLanguage
import app.aetherdns.core.ImportError
import app.aetherdns.core.ThemeMode
import app.aetherdns.core.ValidationRules
import app.aetherdns.data.backup.BackupImportOutcome
import app.aetherdns.ui.common.aetherViewModel
import app.aetherdns.ui.common.importErrorMessage
import app.aetherdns.ui.common.protocolLabel
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    container: AppContainer,
    onOpenDiagnostics: () -> Unit,
    onOpenLogs: () -> Unit,
    onOpenAbout: () -> Unit,
) {
    val viewModel = aetherViewModel<SettingsViewModel> { SettingsViewModel(container) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var showExportDialog by remember { mutableStateOf(false) }
    var includeSecrets by remember { mutableStateOf(false) }
    var pendingIncludeSecrets by remember { mutableStateOf(false) }
    var importErrors by remember { mutableStateOf<List<ImportError>?>(null) }
    var importSuccessCount by remember { mutableStateOf<Int?>(null) }

    val exportSuccess = stringResource(R.string.backup_export_success)
    val exportFailed = stringResource(R.string.backup_export_failed)

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri != null) {
            val secretsIncluded = pendingIncludeSecrets
            scope.launch {
                val ok = viewModel.exportBackup(uri, secretsIncluded)
                snackbarHostState.showSnackbar(if (ok) exportSuccess else exportFailed)
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                when (val outcome = viewModel.importBackup(uri)) {
                    is BackupImportOutcome.Success -> importSuccessCount = outcome.resolversImported
                    is BackupImportOutcome.Invalid -> importErrors = outcome.errors
                }
            }
        }
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text(stringResource(R.string.settings_title)) }) },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            SettingsCard(title = stringResource(R.string.settings_appearance_title)) {
                Text(
                    text = stringResource(R.string.settings_theme_label),
                    style = MaterialTheme.typography.labelLarge,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ThemeMode.entries.forEach { mode ->
                        FilterChip(
                            selected = state.settings.theme == mode,
                            onClick = { viewModel.setTheme(mode) },
                            label = {
                                Text(
                                    when (mode) {
                                        ThemeMode.SYSTEM -> stringResource(R.string.theme_system)
                                        ThemeMode.LIGHT -> stringResource(R.string.theme_light)
                                        ThemeMode.DARK -> stringResource(R.string.theme_dark)
                                    },
                                )
                            },
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.settings_language_label),
                    style = MaterialTheme.typography.labelLarge,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppLanguage.entries.forEach { language ->
                        FilterChip(
                            selected = state.settings.language == language,
                            onClick = { viewModel.setLanguage(language) },
                            label = {
                                Text(
                                    when (language) {
                                        AppLanguage.ENGLISH -> stringResource(R.string.language_english)
                                        AppLanguage.PERSIAN -> stringResource(R.string.language_persian)
                                    },
                                )
                            },
                        )
                    }
                }
            }

            SettingsCard(title = stringResource(R.string.settings_connection_title)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.settings_ipv6_title),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Text(
                            text = stringResource(R.string.settings_ipv6_supporting),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = state.settings.ipv6,
                        onCheckedChange = viewModel::setIpv6,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.settings_boot_title),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Text(
                            text = stringResource(R.string.settings_boot_supporting),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = state.settings.autoStartOnBoot,
                        onCheckedChange = viewModel::setAutoStartOnBoot,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.settings_fallbacks_title),
                    style = MaterialTheme.typography.labelLarge,
                )
                Text(
                    text = stringResource(R.string.settings_fallbacks_supporting),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!state.loaded) {
                    Text(
                        text = stringResource(R.string.common_loading),
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                } else {
                    val fallbackCount = state.settings.fallbackResolverIds.size
                    state.resolvers.forEach { resolver ->
                        val isActive = resolver.id == state.settings.activeResolverId
                        val isFallback = resolver.id in state.settings.fallbackResolverIds
                        val canToggle = !isActive &&
                            (isFallback || fallbackCount < ValidationRules.MAX_FALLBACKS)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = isFallback,
                                onCheckedChange = {
                                    if (!isActive) viewModel.toggleFallback(resolver.id)
                                },
                                enabled = canToggle,
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(text = resolver.name)
                                Text(
                                    text = if (isActive) {
                                        stringResource(R.string.badge_active_resolver)
                                    } else {
                                        protocolLabel(resolver.protocol)
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            SettingsCard(title = stringResource(R.string.settings_backup_title)) {
                Text(
                    text = stringResource(R.string.settings_backup_supporting),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                Button(
                    onClick = {
                        includeSecrets = false
                        showExportDialog = true
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.backup_export))
                }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = {
                        importLauncher.launch(
                            arrayOf("application/json", "text/plain", "application/octet-stream"),
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.backup_import))
                }
            }

            SettingsCard(title = stringResource(R.string.settings_more_title)) {
                OutlinedButton(
                    onClick = onOpenDiagnostics,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.diagnostics_title))
                }
                OutlinedButton(
                    onClick = onOpenLogs,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.logs_title))
                }
                OutlinedButton(
                    onClick = onOpenAbout,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.about_title))
                }
                Text(
                    text = stringResource(R.string.settings_unimplemented_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    if (showExportDialog) {
        AlertDialog(
            onDismissRequest = { showExportDialog = false },
            title = { Text(stringResource(R.string.backup_export_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = includeSecrets,
                            onCheckedChange = { includeSecrets = it },
                        )
                        Text(stringResource(R.string.backup_include_secrets))
                    }
                    Text(
                        text = stringResource(
                            if (includeSecrets) {
                                R.string.backup_include_secrets_warning
                            } else {
                                R.string.backup_redacted_note
                            },
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (includeSecrets) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingIncludeSecrets = includeSecrets
                        showExportDialog = false
                        exportLauncher.launch("aetherdns-backup.json")
                    },
                ) {
                    Text(stringResource(R.string.backup_choose_file))
                }
            },
            dismissButton = {
                TextButton(onClick = { showExportDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    importSuccessCount?.let { count ->
        AlertDialog(
            onDismissRequest = { importSuccessCount = null },
            title = { Text(stringResource(R.string.backup_import_success_title)) },
            text = { Text(stringResource(R.string.backup_import_success_body, count.toString())) },
            confirmButton = {
                TextButton(onClick = { importSuccessCount = null }) {
                    Text(stringResource(R.string.action_ok))
                }
            },
        )
    }

    importErrors?.let { errors ->
        AlertDialog(
            onDismissRequest = { importErrors = null },
            title = {
                Text(stringResource(R.string.backup_import_failed_title, errors.size.toString()))
            },
            text = {
                Column(
                    modifier = Modifier
                        .verticalScroll(rememberScrollState())
                        .height(320.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    errors.take(50).forEach { error ->
                        Text(
                            text = stringResource(
                                R.string.import_error_line,
                                error.path,
                                importErrorMessage(error),
                            ),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { importErrors = null }) {
                    Text(stringResource(R.string.action_ok))
                }
            },
        )
    }
}

@Composable
private fun SettingsCard(
    title: String,
    content: @Composable () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            content()
        }
    }
}
