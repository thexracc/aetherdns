package app.aetherdns.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.aetherdns.AppContainer
import app.aetherdns.R
import app.aetherdns.core.Resolver
import app.aetherdns.core.ResolverSource
import app.aetherdns.data.resolvers.DeleteResult
import app.aetherdns.ui.common.aetherViewModel
import app.aetherdns.ui.common.protocolLabel
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ResolversScreen(
    container: AppContainer,
    onOpenResolver: (String) -> Unit,
    onAddResolver: () -> Unit,
    onEditResolver: (String) -> Unit,
) {
    val viewModel = aetherViewModel<ResolversViewModel> { ResolversViewModel(container) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    var showCustomOnly by rememberSaveable { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<Resolver?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val deleteFailed = stringResource(R.string.error_storage_failed)

    Scaffold(
        topBar = { TopAppBar(title = { Text(stringResource(R.string.resolvers_title)) }) },
        floatingActionButton = {
            FloatingActionButton(onClick = onAddResolver) {
                Icon(
                    imageVector = Icons.Default.Add,
                    contentDescription = stringResource(R.string.resolver_add),
                )
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp),
        ) {
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = state.query,
                onValueChange = viewModel::setQuery,
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Default.Search,
                        contentDescription = stringResource(R.string.resolvers_search),
                    )
                },
                placeholder = { Text(stringResource(R.string.resolvers_search_hint)) },
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = !showCustomOnly,
                    onClick = { showCustomOnly = false },
                    label = { Text(stringResource(R.string.resolvers_tab_all)) },
                )
                FilterChip(
                    selected = showCustomOnly,
                    onClick = { showCustomOnly = true },
                    label = { Text(stringResource(R.string.resolvers_tab_custom)) },
                )
            }
            Spacer(Modifier.height(8.dp))

            if (!state.loaded) {
                Text(
                    text = stringResource(R.string.common_loading),
                    modifier = Modifier.padding(16.dp),
                )
            } else {
                val list = if (showCustomOnly) state.custom else state.all
                if (list.isEmpty()) {
                    Text(
                        text = stringResource(R.string.resolvers_empty),
                        modifier = Modifier.padding(16.dp),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 96.dp),
                    ) {
                        items(list, key = { it.id }) { resolver ->
                            ResolverCard(
                                resolver = resolver,
                                isActive = state.activeId == resolver.id,
                                isFallback = resolver.id in state.fallbackIds,
                                onClick = { onOpenResolver(resolver.id) },
                                onEdit = if (resolver.source == ResolverSource.CUSTOM) {
                                    { onEditResolver(resolver.id) }
                                } else {
                                    null
                                },
                                onDelete = if (resolver.source == ResolverSource.CUSTOM) {
                                    { deleteTarget = resolver }
                                } else {
                                    null
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text(stringResource(R.string.resolver_delete_title)) },
            text = { Text(stringResource(R.string.resolver_delete_confirm, target.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        deleteTarget = null
                        scope.launch {
                            when (viewModel.deleteCustom(target.id)) {
                                DeleteResult.Success -> Unit
                                DeleteResult.NotFound -> Unit
                                DeleteResult.Failure -> snackbarHostState.showSnackbar(deleteFailed)
                            }
                        }
                    },
                ) {
                    Text(stringResource(R.string.action_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun ResolverCard(
    resolver: Resolver,
    isActive: Boolean,
    isFallback: Boolean,
    onClick: () -> Unit,
    onEdit: (() -> Unit)?,
    onDelete: (() -> Unit)?,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = resolver.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = resolver.id,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(
                            R.string.resolver_summary_protocol,
                            protocolLabel(resolver.protocol),
                            resolver.effectivePort().toString(),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (isActive) {
                        Text(
                            text = stringResource(R.string.badge_active),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    if (isFallback) {
                        Text(
                            text = stringResource(R.string.badge_fallback),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                    }
                }
                if (resolver.protocol == app.aetherdns.core.DnsProtocol.DOH && resolver.dohPath == null) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.secret_missing_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            if (onEdit != null) {
                IconButton(onClick = onEdit) {
                    Icon(
                        imageVector = Icons.Default.Edit,
                        contentDescription = stringResource(R.string.resolver_edit),
                    )
                }
            }
            if (onDelete != null) {
                IconButton(onClick = onDelete) {
                    Icon(
                        imageVector = Icons.Default.Delete,
                        contentDescription = stringResource(R.string.action_delete),
                    )
                }
            }
        }
    }
}
