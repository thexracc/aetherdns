package app.aetherdns.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.aetherdns.AppContainer
import app.aetherdns.R
import app.aetherdns.core.DnsProtocol
import app.aetherdns.core.ResolverSource
import app.aetherdns.data.resolvers.DeleteResult
import app.aetherdns.data.resolvers.SaveResult
import app.aetherdns.ui.common.aetherViewModel
import app.aetherdns.ui.common.protocolLabel
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ResolverDetailScreen(
    container: AppContainer,
    resolverId: String,
    onBack: () -> Unit,
    onEdit: (String) -> Unit,
    onOpenResolver: (String) -> Unit,
) {
    val viewModel = aetherViewModel<ResolverDetailViewModel>(key = "detail-$resolverId") {
        ResolverDetailViewModel(container, resolverId)
    }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    var showDeleteDialog by remember { mutableStateOf(false) }
    val fallbackLimitMessage = stringResource(R.string.fallback_limit_reached)
    val deleteFailedMessage = stringResource(R.string.error_storage_failed)
    val duplicateFailedMessage = stringResource(R.string.resolver_duplicate_failed)

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(state.resolver?.name ?: stringResource(R.string.resolver_detail_title))
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.action_back),
                        )
                    }
                },
                actions = {
                    val resolver = state.resolver
                    if (resolver != null && resolver.source == ResolverSource.CUSTOM) {
                        IconButton(onClick = { onEdit(resolver.id) }) {
                            Icon(
                                imageVector = Icons.Default.Edit,
                                contentDescription = stringResource(R.string.resolver_edit),
                            )
                        }
                        IconButton(onClick = { showDeleteDialog = true }) {
                            Icon(
                                imageVector = Icons.Default.Delete,
                                contentDescription = stringResource(R.string.action_delete),
                            )
                        }
                    }
                },
            )
        },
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
            val resolver = state.resolver
            when {
                !state.loaded -> Text(stringResource(R.string.common_loading))
                resolver == null -> {
                    Text(stringResource(R.string.resolver_not_found))
                    OutlinedButton(onClick = onBack) {
                        Text(stringResource(R.string.action_back))
                    }
                }
                else -> {
                    if (state.secretMissing) {
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(16.dp)) {
                                Text(
                                    text = stringResource(R.string.secret_missing_warning),
                                    color = MaterialTheme.colorScheme.error,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Spacer(Modifier.height(8.dp))
                                OutlinedButton(onClick = { onEdit(resolver.id) }) {
                                    Text(stringResource(R.string.resolver_edit))
                                }
                            }
                        }
                    }

                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            DetailRow(
                                label = stringResource(R.string.field_name),
                                value = resolver.name,
                            )
                            DetailRow(
                                label = stringResource(R.string.field_id),
                                value = resolver.id,
                            )
                            DetailRow(
                                label = stringResource(R.string.field_source),
                                value = stringResource(
                                    if (resolver.source == ResolverSource.PRESET) {
                                        R.string.source_preset
                                    } else {
                                        R.string.source_custom
                                    },
                                ),
                            )
                            DetailRow(
                                label = stringResource(R.string.field_protocol),
                                value = protocolLabel(resolver.protocol),
                            )
                            if (resolver.protocol != DnsProtocol.PLAIN_UDP) {
                                DetailRow(
                                    label = stringResource(R.string.field_host),
                                    value = resolver.host.orEmpty(),
                                )
                            }
                            DetailRow(
                                label = stringResource(R.string.field_port),
                                value = resolver.port?.toString() ?: stringResource(
                                    R.string.port_default_value,
                                    resolver.effectivePort().toString(),
                                ),
                            )
                            if (resolver.protocol == DnsProtocol.DOH) {
                                DetailRow(
                                    label = stringResource(R.string.field_doh_path),
                                    value = if (resolver.dohPath == null) {
                                        stringResource(R.string.secret_missing_short)
                                    } else {
                                        stringResource(R.string.secret_stored_encrypted)
                                    },
                                )
                            }
                            DetailRow(
                                label = stringResource(R.string.field_addresses),
                                value = resolver.addresses.joinToString(", "),
                            )
                            DetailRow(
                                label = stringResource(R.string.field_local_resolver),
                                value = stringResource(
                                    if (resolver.localResolver) R.string.toggle_on else R.string.toggle_off,
                                ),
                            )
                            if (resolver.localResolver) {
                                Text(
                                    text = stringResource(R.string.local_resolver_warning),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }

                    if (resolver.source == ResolverSource.PRESET) {
                        Text(
                            text = stringResource(R.string.preset_read_only_note),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }

                    if (state.isActive) {
                        Text(
                            text = stringResource(R.string.detail_active_resolver),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        OutlinedButton(
                            onClick = {
                                scope.launch { viewModel.clearActive() }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.action_clear_active))
                        }
                    } else {
                        Button(
                            onClick = {
                                scope.launch { viewModel.setActive() }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.action_set_active))
                        }
                    }

                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                val toggled = viewModel.toggleFallback()
                                if (!toggled) snackbarHostState.showSnackbar(fallbackLimitMessage)
                            }
                        },
                        enabled = !state.isActive && (state.isFallback || !state.fallbackLimitReached),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            if (state.isFallback) {
                                stringResource(R.string.action_remove_fallback)
                            } else {
                                stringResource(R.string.action_add_fallback)
                            },
                        )
                    }

                    if (resolver.source == ResolverSource.PRESET) {
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    when (val result = viewModel.duplicatePreset()) {
                                        is SaveResult.Success -> onOpenResolver(result.resolver.id)
                                        is SaveResult.Invalid -> snackbarHostState.showSnackbar(
                                            duplicateFailedMessage,
                                        )
                                        is SaveResult.Failure -> snackbarHostState.showSnackbar(
                                            duplicateFailedMessage,
                                        )
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.action_duplicate_to_custom))
                        }
                    }

                    if (resolver.source == ResolverSource.CUSTOM) {
                        OutlinedButton(
                            onClick = { onEdit(resolver.id) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.resolver_edit))
                        }
                    }
                }
            }
        }
    }

    if (showDeleteDialog) {
        val resolver = state.resolver
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text(stringResource(R.string.resolver_delete_title)) },
            text = {
                Text(stringResource(R.string.resolver_delete_confirm, resolver?.name.orEmpty()))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteDialog = false
                        scope.launch {
                            when (viewModel.deleteCustom()) {
                                DeleteResult.Success -> onBack()
                                DeleteResult.NotFound -> onBack()
                                DeleteResult.Failure -> snackbarHostState.showSnackbar(
                                    deleteFailedMessage,
                                )
                            }
                        }
                    },
                ) {
                    Text(stringResource(R.string.action_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    Column {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyLarge,
        )
    }
}
