package app.aetherdns.ui.screens

import android.provider.Settings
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
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.aetherdns.AppContainer
import app.aetherdns.BuildConfig
import app.aetherdns.R
import app.aetherdns.core.EngineStats
import app.aetherdns.core.ErrorMapper
import app.aetherdns.ui.common.aetherViewModel
import app.aetherdns.ui.common.vpnStateLabel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticsScreen(
    container: AppContainer,
    onBack: () -> Unit,
    onOpenLogs: () -> Unit,
) {
    val context = LocalContext.current
    val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull()
        ?: stringResource(R.string.diagnostics_unknown)
    val viewModel = aetherViewModel<DiagnosticsViewModel> {
        DiagnosticsViewModel(
            container = container,
            versionName = BuildConfig.VERSION_NAME,
            packageName = context.packageName,
            abi = abi,
        )
    }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val privateDnsMode = remember(context) {
        runCatching {
            Settings.Global.getString(context.contentResolver, "private_dns_mode")
        }.getOrNull()
    }
    val privateDnsSpecifier = remember(context) {
        runCatching {
            Settings.Global.getString(context.contentResolver, "private_dns_specifier")
        }.getOrNull()
    }
    val privateDnsText = when (privateDnsMode) {
        "off" -> stringResource(R.string.diagnostics_private_dns_off)
        "opportunistic" -> stringResource(R.string.diagnostics_private_dns_opportunistic)
        "hostname" -> stringResource(
            R.string.diagnostics_private_dns_hostname,
            privateDnsSpecifier ?: stringResource(R.string.diagnostics_unknown),
        )
        else -> stringResource(R.string.diagnostics_private_dns_unknown)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.diagnostics_title)) },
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
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.diagnostics_engine_title),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    DiagnosticLine(
                        label = stringResource(R.string.diagnostics_vpn_state_label),
                        value = vpnStateLabel(state.vpnState),
                    )
                    val stats = state.stats
                    if (stats == null) {
                        Text(
                            text = stringResource(R.string.diagnostics_engine_not_running),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    } else {
                        EngineStatsSection(stats)
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.diagnostics_stats_poll_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.diagnostics_device_title),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    DiagnosticLine(
                        label = stringResource(R.string.diagnostics_native_smoke_label),
                        value = state.nativeSmoke ?: stringResource(R.string.native_smoke_running),
                    )
                    DiagnosticLine(
                        label = stringResource(R.string.diagnostics_version_label),
                        value = state.versionName,
                    )
                    DiagnosticLine(
                        label = stringResource(R.string.diagnostics_package_label),
                        value = state.packageName,
                    )
                    DiagnosticLine(
                        label = stringResource(R.string.diagnostics_abi_label),
                        value = state.abi,
                    )
                    DiagnosticLine(
                        label = stringResource(R.string.diagnostics_resolvers_label),
                        value = stringResource(
                            R.string.diagnostics_resolvers_value,
                            state.presetCount.toString(),
                            state.customCount.toString(),
                        ),
                    )
                    DiagnosticLine(
                        label = stringResource(R.string.diagnostics_log_events_label),
                        value = state.logCount.toString(),
                    )
                    DiagnosticLine(
                        label = stringResource(R.string.diagnostics_active_resolver_label),
                        value = state.activeResolverName ?: stringResource(R.string.diagnostics_none),
                    )
                    DiagnosticLine(
                        label = stringResource(R.string.diagnostics_ipv6_label),
                        value = stringResource(
                            if (state.ipv6) R.string.toggle_on else R.string.toggle_off,
                        ),
                    )
                    DiagnosticLine(
                        label = stringResource(R.string.diagnostics_private_dns_label),
                        value = privateDnsText,
                    )
                }
            }

            Text(
                text = stringResource(R.string.diagnostics_private_dns_advisory),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(R.string.diagnostics_no_telemetry_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(
                onClick = onOpenLogs,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.logs_title))
            }
        }
    }
}

@Composable
private fun EngineStatsSection(stats: EngineStats) {
    DiagnosticLine(
        label = stringResource(R.string.diagnostics_engine_version_label),
        value = stats.engineVersion,
    )
    DiagnosticLine(
        label = stringResource(R.string.diagnostics_engine_state_label),
        value = stats.state,
    )
    DiagnosticLine(
        label = stringResource(R.string.diagnostics_uptime_label),
        value = stringResource(R.string.diagnostics_seconds_value, (stats.uptimeMs / 1000).toString()),
    )
    DiagnosticLine(
        label = stringResource(R.string.diagnostics_queries_label),
        value = stats.queries.toString(),
    )
    DiagnosticLine(
        label = stringResource(R.string.diagnostics_upstream_attempts_label),
        value = stats.upstreamAttempts.toString(),
    )
    DiagnosticLine(
        label = stringResource(R.string.diagnostics_timeouts_label),
        value = stats.timeouts.toString(),
    )
    DiagnosticLine(
        label = stringResource(R.string.diagnostics_upstream_errors_label),
        value = stats.upstreamErrors.toString(),
    )
    DiagnosticLine(
        label = stringResource(R.string.diagnostics_protect_failures_label),
        value = stats.protectFailures.toString(),
    )
    DiagnosticLine(
        label = stringResource(R.string.diagnostics_truncated_client_label),
        value = stats.truncatedClient.toString(),
    )
    DiagnosticLine(
        label = stringResource(R.string.diagnostics_queue_label),
        value = stringResource(
            R.string.diagnostics_queue_value,
            stats.queue.`in`.toString(),
            stats.queue.out.toString(),
        ),
    )
    Text(
        text = stringResource(R.string.diagnostics_drops_title),
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.padding(top = 4.dp),
    )
    DiagnosticLine(
        label = stringResource(R.string.diagnostics_drop_malformed),
        value = stats.drops.ipMalformed.toString(),
    )
    DiagnosticLine(
        label = stringResource(R.string.diagnostics_drop_fragments),
        value = stats.drops.ipFragment.toString(),
    )
    DiagnosticLine(
        label = stringResource(R.string.diagnostics_drop_non_udp),
        value = stats.drops.nonUdp.toString(),
    )
    DiagnosticLine(
        label = stringResource(R.string.diagnostics_drop_non_dns),
        value = stats.drops.nonDns.toString(),
    )
    DiagnosticLine(
        label = stringResource(R.string.diagnostics_drop_backpressure),
        value = stats.drops.backpressure.toString(),
    )
    DiagnosticLine(
        label = stringResource(R.string.diagnostics_drop_dns_malformed),
        value = stats.drops.dnsMalformed.toString(),
    )
    DiagnosticLine(
        label = stringResource(R.string.diagnostics_drop_unexpected_destination),
        value = stats.drops.unexpectedDestination.toString(),
    )
    DiagnosticLine(
        label = stringResource(R.string.diagnostics_drop_family_disabled),
        value = stats.drops.ipFamilyDisabled.toString(),
    )
    DiagnosticLine(
        label = stringResource(R.string.diagnostics_drop_oversize_udp),
        value = stats.drops.oversizeUdp.toString(),
    )
    DiagnosticLine(
        label = stringResource(R.string.diagnostics_drop_client_tcp),
        value = stats.drops.clientTcpUnsupported.toString(),
    )
    if (stats.resolvers.isNotEmpty()) {
        Text(
            text = stringResource(R.string.diagnostics_resolver_stats_title),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(top = 4.dp),
        )
        stats.resolvers.forEach { resolver ->
            val latency = resolver.latencyMsP50
            Text(
                text = if (latency == null) {
                    stringResource(
                        R.string.diagnostics_resolver_stat_no_latency,
                        resolver.id,
                        resolver.protocol,
                        resolver.failures.toString(),
                    )
                } else {
                    stringResource(
                        R.string.diagnostics_resolver_stat,
                        resolver.id,
                        resolver.protocol,
                        latency.toString(),
                        resolver.failures.toString(),
                    )
                },
                style = MaterialTheme.typography.bodySmall,
            )
            ErrorMapper.sanitizeDetail(resolver.lastError)?.let { detail ->
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun DiagnosticLine(label: String, value: String) {
    Column {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}
