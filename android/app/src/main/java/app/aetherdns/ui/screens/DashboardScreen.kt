package app.aetherdns.ui.screens

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.net.VpnService
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.aetherdns.AppContainer
import app.aetherdns.R
import app.aetherdns.core.DnsProtocol
import app.aetherdns.core.VpnState
import app.aetherdns.ui.common.aetherViewModel
import app.aetherdns.ui.common.errorCodeMessage
import app.aetherdns.ui.common.protocolLabel
import app.aetherdns.ui.common.vpnStateLabel
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DashboardScreen(
    container: AppContainer,
    onOpenResolvers: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onOpenLogs: () -> Unit,
    onOpenAbout: () -> Unit,
) {
    val viewModel = aetherViewModel<DashboardViewModel> { DashboardViewModel(container) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var restoring by remember { mutableStateOf(false) }
    var notificationsGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }

    val consentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            viewModel.onConsentGranted()
        } else {
            viewModel.onConsentDenied()
        }
    }
    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        notificationsGranted = granted
    }

    fun requestConsent(consent: android.content.Intent) {
        try {
            consentLauncher.launch(consent)
        } catch (_: ActivityNotFoundException) {
            viewModel.onConsentDenied()
        }
    }

    val startConnect: () -> Unit = {
        when (val prepared = viewModel.prepareConnect()) {
            is ConnectPreparation.Invalid -> viewModel.reportError(prepared.error)
            is ConnectPreparation.Ready -> {
                val consent = VpnService.prepare(context)
                if (consent == null) {
                    viewModel.connect(prepared.spec, consentRequired = false)
                } else {
                    viewModel.connect(prepared.spec, consentRequired = true)
                    requestConsent(consent)
                }
            }
        }
    }

    val startRestore: () -> Unit = {
        if (!restoring) {
            restoring = true
            scope.launch {
                try {
                    when (val prepared = viewModel.prepareRestore()) {
                        RestorePreparation.NotDesired -> viewModel.disconnect()
                        is RestorePreparation.Invalid -> viewModel.reportError(prepared.error)
                        is RestorePreparation.Ready -> {
                            val consent = VpnService.prepare(context)
                            if (consent == null) {
                                viewModel.restore(prepared.spec, consentRequired = false)
                            } else {
                                viewModel.restore(prepared.spec, consentRequired = true)
                                requestConsent(consent)
                            }
                        }
                    }
                } finally {
                    restoring = false
                }
            }
        }
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text(stringResource(R.string.dashboard_title)) }) },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.dashboard_connection_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    val vpnState = state.vpnState
                    Text(
                        text = vpnStateLabel(vpnState),
                        style = MaterialTheme.typography.headlineSmall,
                        color = if (vpnState is VpnState.Error || vpnState is VpnState.Revoked) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                    )
                    when (vpnState) {
                        is VpnState.NeedsRestore -> {
                            Text(
                                text = stringResource(R.string.dashboard_restore_body),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Button(
                                onClick = startRestore,
                                enabled = !restoring && state.loaded,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(stringResource(R.string.action_restore))
                            }
                        }

                        is VpnState.Starting,
                        is VpnState.Connected,
                        is VpnState.Reconnecting -> {
                            OutlinedButton(
                                onClick = viewModel::disconnect,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(stringResource(R.string.action_disconnect))
                            }
                        }

                        is VpnState.Stopping -> {
                            Button(
                                onClick = {},
                                enabled = false,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(stringResource(R.string.vpn_state_stopping))
                            }
                        }

                        is VpnState.PermissionRequired -> {
                            Text(
                                text = stringResource(R.string.dashboard_permission_required_note),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            OutlinedButton(
                                onClick = viewModel::disconnect,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(stringResource(R.string.action_cancel))
                            }
                        }

                        is VpnState.Error,
                        is VpnState.Revoked,
                        VpnState.Idle -> {
                            Button(
                                onClick = startConnect,
                                enabled = state.loaded && state.activeResolver != null,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    stringResource(
                                        if (vpnState is VpnState.Error || vpnState is VpnState.Revoked) {
                                            R.string.action_retry
                                        } else {
                                            R.string.action_connect
                                        },
                                    ),
                                )
                            }
                            if (state.loaded && state.activeResolver == null) {
                                Text(
                                    text = stringResource(R.string.dashboard_connect_requires_resolver),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (vpnState is VpnState.Revoked) {
                                Text(
                                    text = stringResource(R.string.dashboard_revoked_note),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                    }
                    if (vpnState is VpnState.Error) {
                        Text(
                            text = stringResource(R.string.dashboard_error_title),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Text(
                            text = errorCodeMessage(vpnState.error.code),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        vpnState.error.detail?.let { detail ->
                            Text(
                                text = detail,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        TextButton(onClick = viewModel::dismissError) {
                            Text(stringResource(R.string.action_dismiss))
                        }
                    }
                    if (vpnState is VpnState.Revoked) {
                        TextButton(onClick = viewModel::acknowledgeRevoked) {
                            Text(stringResource(R.string.action_dismiss))
                        }
                    }
                    Text(
                        text = stringResource(R.string.dashboard_plain_udp_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (!notificationsGranted) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.dashboard_notifications_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = stringResource(R.string.dashboard_notifications_body),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        OutlinedButton(
                            onClick = {
                                notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.action_allow_notifications))
                        }
                    }
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = stringResource(R.string.dashboard_active_resolver_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(8.dp))
                    if (!state.loaded) {
                        CircularProgressIndicator(modifier = Modifier.padding(8.dp))
                    } else {
                        val active = state.activeResolver
                        if (active == null) {
                            Text(
                                text = stringResource(R.string.dashboard_no_active_resolver),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        } else {
                            Text(
                                text = active.name,
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = stringResource(
                                    R.string.resolver_summary_protocol,
                                    protocolLabel(active.protocol),
                                    active.effectivePort().toString(),
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            val endpoint = active.host ?: active.addresses.joinToString(", ")
                            if (endpoint.isNotBlank()) {
                                Text(
                                    text = endpoint,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (active.protocol != DnsProtocol.PLAIN_UDP) {
                                Text(
                                    text = stringResource(R.string.dashboard_protocol_unsupported),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Button(onClick = onOpenResolvers) {
                            Text(
                                if (active == null) {
                                    stringResource(R.string.action_choose_resolver)
                                } else {
                                    stringResource(R.string.action_manage_resolvers)
                                },
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = stringResource(R.string.dashboard_config_change_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = stringResource(R.string.dashboard_fallbacks_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(8.dp))
                    if (state.fallbacks.isEmpty()) {
                        Text(
                            text = stringResource(R.string.dashboard_no_fallbacks),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    } else {
                        state.fallbacks.forEach { resolver ->
                            Text(
                                text = stringResource(
                                    R.string.dashboard_fallback_item,
                                    resolver.name,
                                    protocolLabel(resolver.protocol),
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = stringResource(R.string.dashboard_local_catalog_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(
                            R.string.dashboard_catalog_counts,
                            state.presetCount.toString(),
                            state.customCount.toString(),
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(
                            R.string.dashboard_ipv6_status,
                            stringResource(
                                if (state.ipv6) R.string.toggle_on else R.string.toggle_off,
                            ),
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
                TextButton(
                    onClick = onOpenSettings,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.settings_title))
                }
                TextButton(
                    onClick = onOpenAbout,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.about_title))
                }
            }
        }
    }
}
