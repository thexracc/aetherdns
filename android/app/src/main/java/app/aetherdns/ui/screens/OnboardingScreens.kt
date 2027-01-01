package app.aetherdns.ui.screens

import android.Manifest
import android.content.ActivityNotFoundException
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.aetherdns.R

@Composable
private fun OnboardingPage(
    title: String,
    body: List<String>,
    primaryLabel: String,
    onPrimary: () -> Unit,
    secondaryLabel: String? = null,
    onSecondary: (() -> Unit)? = null,
) {
    Scaffold { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Column {
                Text(
                    text = title,
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(16.dp))
                body.forEach { paragraph ->
                    Text(
                        text = paragraph,
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.padding(bottom = 12.dp),
                    )
                }
            }
            Column(modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = onPrimary,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(primaryLabel)
                }
                if (secondaryLabel != null && onSecondary != null) {
                    Spacer(Modifier.height(8.dp))
                    TextButton(
                        onClick = onSecondary,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(secondaryLabel)
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

@Composable
fun OnboardingWelcomeScreen(
    onNext: () -> Unit,
    onSkip: (() -> Unit)? = null,
) {
    OnboardingPage(
        title = stringResource(R.string.onboarding_welcome_title),
        body = listOf(stringResource(R.string.onboarding_welcome_body)),
        primaryLabel = stringResource(R.string.action_next),
        onPrimary = onNext,
        secondaryLabel = if (onSkip != null) stringResource(R.string.action_skip) else null,
        onSecondary = onSkip,
    )
}

@Composable
fun OnboardingHowItWorksScreen(
    onNext: () -> Unit,
    onBack: () -> Unit,
) {
    OnboardingPage(
        title = stringResource(R.string.onboarding_how_title),
        body = listOf(
            stringResource(R.string.onboarding_how_item_dns_only),
            stringResource(R.string.onboarding_how_item_bypass),
            stringResource(R.string.onboarding_how_item_no_leaks),
            stringResource(R.string.onboarding_how_item_private_dns),
        ),
        primaryLabel = stringResource(R.string.action_next),
        onPrimary = onNext,
        secondaryLabel = stringResource(R.string.action_back),
        onSecondary = onBack,
    )
}

@Composable
fun OnboardingVpnConsentScreen(
    onNext: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val consentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { onNext() }

    OnboardingPage(
        title = stringResource(R.string.onboarding_vpn_consent_title),
        body = listOf(stringResource(R.string.onboarding_vpn_consent_body)),
        primaryLabel = stringResource(R.string.onboarding_vpn_consent_allow),
        onPrimary = {
            val consent = VpnService.prepare(context)
            if (consent == null) {
                onNext()
            } else {
                try {
                    consentLauncher.launch(consent)
                } catch (_: ActivityNotFoundException) {
                    onNext()
                }
            }
        },
        secondaryLabel = stringResource(R.string.action_back),
        onSecondary = onBack,
    )
}

@Composable
fun OnboardingNotificationPermissionScreen(
    onNext: () -> Unit,
    onBack: () -> Unit,
) {
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { onNext() }

    OnboardingPage(
        title = stringResource(R.string.onboarding_notification_title),
        body = listOf(stringResource(R.string.onboarding_notification_body)),
        primaryLabel = stringResource(R.string.action_allow_notifications),
        onPrimary = {
            permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        },
        secondaryLabel = stringResource(R.string.action_back),
        onSecondary = onBack,
    )
}

@Composable
fun OnboardingGuidanceScreen(
    onFinish: () -> Unit,
    onBack: () -> Unit,
) {
    OnboardingPage(
        title = stringResource(R.string.onboarding_guidance_title),
        body = listOf(
            stringResource(R.string.onboarding_guidance_always_on),
            stringResource(R.string.onboarding_guidance_m1_status),
            stringResource(R.string.onboarding_guidance_private_dns),
        ),
        primaryLabel = stringResource(R.string.action_get_started),
        onPrimary = onFinish,
        secondaryLabel = stringResource(R.string.action_back),
        onSecondary = onBack,
    )
}
