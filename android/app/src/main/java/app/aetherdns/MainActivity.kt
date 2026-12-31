package app.aetherdns

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.aetherdns.native.NativeSmoke
import kotlin.concurrent.thread

class MainActivity : ComponentActivity() {
    private val nativeSmokeState = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            AetherTheme {
                AetherShell(nativeSmokeText = nativeSmokeState.value)
            }
        }
        runNativeSmoke()
    }

    private fun runNativeSmoke() {
        thread(name = "aetherdns-ffi-smoke") {
            val summary = runCatching { NativeSmoke.run() }.fold(
                onSuccess = { result ->
                    val badConfig = if (result.invalidConfigRejected) {
                        "INVALID_CONFIG"
                    } else {
                        "FAILED"
                    }
                    "OK ${result.engineVersion}; bad-config=$badConfig"
                },
                onFailure = { error ->
                    "FAILED ${error.javaClass.simpleName}: ${error.message.orEmpty()}"
                },
            )
            runOnUiThread {
                nativeSmokeState.value = summary
            }
        }
    }
}

@Composable
private fun AetherTheme(content: @Composable () -> Unit) {
    val colors = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
    MaterialTheme(colorScheme = colors, content = content)
}

@Composable
private fun AetherShell(nativeSmokeText: String?) {
    Surface(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = stringResource(R.string.hello),
                style = MaterialTheme.typography.headlineMedium,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = stringResource(R.string.vpn_not_implemented_note),
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = stringResource(
                    R.string.native_smoke_label,
                    nativeSmokeText ?: stringResource(R.string.native_smoke_running),
                ),
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = stringResource(R.string.version_label, BuildConfig.VERSION_NAME),
                style = MaterialTheme.typography.labelMedium,
                textAlign = TextAlign.Center,
            )
        }
    }
}
