package app.aetherdns.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.aetherdns.AppContainer
import app.aetherdns.R
import app.aetherdns.core.DnsProtocol
import app.aetherdns.ui.common.aetherViewModel
import app.aetherdns.ui.common.protocolLabel
import app.aetherdns.ui.common.repositoryErrorMessage
import app.aetherdns.ui.common.validationMessage

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ResolverEditorScreen(
    container: AppContainer,
    resolverId: String?,
    onBack: () -> Unit,
    onSaved: () -> Unit,
    onDeleted: () -> Unit,
) {
    val viewModel = aetherViewModel<ResolverEditorViewModel>(key = "editor-${resolverId ?: "new"}") {
        ResolverEditorViewModel(container, resolverId)
    }
    val state by viewModel.state.collectAsStateWithLifecycle()
    var showDeleteDialog by remember { mutableStateOf(false) }

    LaunchedEffect(state.saved) {
        if (state.saved) onSaved()
    }
    LaunchedEffect(state.deleted) {
        if (state.deleted) onDeleted()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        if (state.isNew) {
                            stringResource(R.string.resolver_add)
                        } else {
                            stringResource(R.string.resolver_edit)
                        },
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.action_back),
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        when {
            state.loading -> Text(
                text = stringResource(R.string.common_loading),
                modifier = Modifier.padding(innerPadding).padding(16.dp),
            )
            state.notFound -> Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(stringResource(R.string.resolver_not_found))
                OutlinedButton(onClick = onBack) {
                    Text(stringResource(R.string.action_back))
                }
            }
            state.editingPreset -> Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(stringResource(R.string.preset_read_only_note))
                OutlinedButton(onClick = onBack) {
                    Text(stringResource(R.string.action_back))
                }
            }
            else -> {
                val nameError = state.errors.firstOrNull { it.field == "name" }
                val idError = state.errors.firstOrNull { it.field == "id" }
                val hostError = state.errors.firstOrNull { it.field == "host" }
                val portError = state.errors.firstOrNull { it.field == "port" }
                val dohPathError = state.errors.firstOrNull { it.field == "dohPath" }
                val addressesError = state.errors.firstOrNull { it.field == "addresses" }

                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .verticalScroll(rememberScrollState())
                        .imePadding()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    OutlinedTextField(
                        value = state.name,
                        onValueChange = viewModel::setName,
                        label = { Text(stringResource(R.string.field_name)) },
                        singleLine = true,
                        isError = nameError != null,
                        supportingText = if (nameError != null) {
                            { Text(validationMessage(nameError)) }
                        } else {
                            null
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = state.id,
                        onValueChange = viewModel::setId,
                        label = { Text(stringResource(R.string.field_id)) },
                        singleLine = true,
                        enabled = state.isNew,
                        isError = idError != null,
                        supportingText = {
                            Text(
                                if (idError != null) {
                                    validationMessage(idError)
                                } else {
                                    stringResource(R.string.id_supporting)
                                },
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Text(
                        text = stringResource(R.string.field_protocol),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DnsProtocol.entries.forEach { protocol ->
                            FilterChip(
                                selected = state.protocol == protocol,
                                onClick = { viewModel.setProtocol(protocol) },
                                label = { Text(protocolLabel(protocol)) },
                            )
                        }
                    }

                    if (state.protocol != DnsProtocol.PLAIN_UDP) {
                        OutlinedTextField(
                            value = state.host,
                            onValueChange = viewModel::setHost,
                            label = { Text(stringResource(R.string.field_host)) },
                            singleLine = true,
                            isError = hostError != null,
                            supportingText = if (hostError != null) {
                                { Text(validationMessage(hostError)) }
                            } else {
                                { Text(stringResource(R.string.host_supporting)) }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    OutlinedTextField(
                        value = state.port,
                        onValueChange = viewModel::setPort,
                        label = { Text(stringResource(R.string.field_port_optional)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        isError = portError != null,
                        supportingText = if (portError != null) {
                            { Text(validationMessage(portError)) }
                        } else {
                            {
                                Text(
                                    stringResource(
                                        R.string.port_default_hint,
                                        when (state.protocol) {
                                            DnsProtocol.PLAIN_UDP -> "53"
                                            DnsProtocol.DOT -> "853"
                                            DnsProtocol.DOH -> "443"
                                        },
                                    ),
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )

                    if (state.protocol == DnsProtocol.DOH) {
                        OutlinedTextField(
                            value = state.dohPath,
                            onValueChange = viewModel::setDohPath,
                            label = { Text(stringResource(R.string.field_doh_path)) },
                            singleLine = true,
                            isError = dohPathError != null || state.secretMissing,
                            supportingText = {
                                Text(
                                    when {
                                        dohPathError != null -> validationMessage(dohPathError)
                                        state.secretMissing -> stringResource(R.string.secret_missing_warning)
                                        else -> stringResource(R.string.doh_path_supporting)
                                    },
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    OutlinedTextField(
                        value = state.addressesText,
                        onValueChange = viewModel::setAddressesText,
                        label = { Text(stringResource(R.string.field_addresses)) },
                        minLines = 2,
                        maxLines = 5,
                        isError = addressesError != null,
                        supportingText = {
                            Text(
                                if (addressesError != null) {
                                    validationMessage(addressesError)
                                } else {
                                    stringResource(R.string.addresses_supporting)
                                },
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.field_local_resolver),
                                style = MaterialTheme.typography.bodyLarge,
                            )
                            Text(
                                text = stringResource(R.string.local_resolver_warning),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = state.localResolver,
                            onCheckedChange = viewModel::setLocalResolver,
                        )
                    }

                    if (state.failure != null) {
                        Text(
                            text = repositoryErrorMessage(state.failure!!),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }

                    Spacer(Modifier.height(4.dp))
                    Button(
                        onClick = viewModel::save,
                        enabled = !state.saving && state.errors.isEmpty(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.action_save))
                    }
                    if (!state.isNew) {
                        OutlinedButton(
                            onClick = { showDeleteDialog = true },
                            enabled = !state.saving,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.action_delete))
                        }
                    }
                }
            }
        }
    }

    if (showDeleteDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text(stringResource(R.string.resolver_delete_title)) },
            text = { Text(stringResource(R.string.resolver_delete_confirm, state.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteDialog = false
                        viewModel.delete()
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
