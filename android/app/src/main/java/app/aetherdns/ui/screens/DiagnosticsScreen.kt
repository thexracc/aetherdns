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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.aetherdns.AppContainer
import app.aetherdns.BuildConfig
import app.aetherdns.R
import app.aetherdns.ui.common.aetherViewModel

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
                    Text(
                        text = stringResource(R.string.diagnostics_engine_not_implemented),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(Modifier.height(4.dp))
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
                }
            }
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
