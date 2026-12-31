package app.aetherdns

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.aetherdns.ui.AetherRoot
import app.aetherdns.ui.applyAppLanguage
import app.aetherdns.ui.theme.AetherTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as AetherApp).container
        setContent {
            val snapshot by container.settings.state.collectAsStateWithLifecycle()
            LaunchedEffect(snapshot.loaded, snapshot.settings.language) {
                if (snapshot.loaded) {
                    applyAppLanguage(this@MainActivity, snapshot.settings.language)
                }
            }
            AetherTheme(themeMode = snapshot.settings.theme) {
                AetherRoot(container = container)
            }
        }
    }
}
