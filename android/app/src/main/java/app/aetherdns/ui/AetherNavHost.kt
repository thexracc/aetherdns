package app.aetherdns.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import app.aetherdns.AppContainer
import app.aetherdns.R
import app.aetherdns.ui.screens.AboutScreen
import app.aetherdns.ui.screens.DashboardScreen
import app.aetherdns.ui.screens.DiagnosticsScreen
import app.aetherdns.ui.screens.LogsScreen
import app.aetherdns.ui.screens.OnboardingGuidanceScreen
import app.aetherdns.ui.screens.OnboardingHowItWorksScreen
import app.aetherdns.ui.screens.OnboardingNotificationPermissionScreen
import app.aetherdns.ui.screens.OnboardingVpnConsentScreen
import app.aetherdns.ui.screens.OnboardingWelcomeScreen
import app.aetherdns.ui.screens.ResolverDetailScreen
import app.aetherdns.ui.screens.ResolverEditorScreen
import app.aetherdns.ui.screens.ResolversScreen
import app.aetherdns.ui.screens.SettingsScreen
import kotlinx.coroutines.launch

@Composable
fun AetherRoot(container: AppContainer) {
    val snapshot by container.settings.state.collectAsStateWithLifecycle()
    if (!snapshot.loaded) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        }
        return
    }
    if (!snapshot.settings.onboardingCompleted) {
        val scope = rememberCoroutineScope()
        OnboardingNavHost(
            onFinish = {
                scope.launch { container.settings.setOnboardingCompleted(true) }
            },
        )
    } else {
        AetherNavHost(container = container)
    }
}

@Composable
private fun OnboardingNavHost(onFinish: () -> Unit) {
    val navController = rememberNavController()
    NavHost(
        navController = navController,
        startDestination = WelcomeRoute,
        modifier = Modifier.fillMaxSize(),
    ) {
        composable<WelcomeRoute> {
            OnboardingWelcomeScreen(
                onNext = { navController.navigate(HowItWorksRoute) },
                onSkip = onFinish,
            )
        }
        composable<HowItWorksRoute> {
            OnboardingHowItWorksScreen(
                onNext = { navController.navigate(VpnConsentRoute) },
                onBack = { navController.popBackStack() },
            )
        }
        composable<VpnConsentRoute> {
            OnboardingVpnConsentScreen(
                onNext = { navController.navigate(NotificationPermissionRoute) },
                onBack = { navController.popBackStack() },
            )
        }
        composable<NotificationPermissionRoute> {
            OnboardingNotificationPermissionScreen(
                onNext = { navController.navigate(GuidanceRoute) },
                onBack = { navController.popBackStack() },
            )
        }
        composable<GuidanceRoute> {
            OnboardingGuidanceScreen(
                onFinish = onFinish,
                onBack = { navController.popBackStack() },
            )
        }
    }
}

@Composable
private fun AetherNavHost(container: AppContainer) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val destination = backStackEntry?.destination
    val showBottomBar = destination?.hierarchy?.any { navDestination ->
        navDestination.hasRoute<DashboardRoute>() ||
            navDestination.hasRoute<ResolversRoute>() ||
            navDestination.hasRoute<SettingsRoute>()
    } == true

    fun navigateMain(route: Any) {
        navController.navigate(route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = {
            if (showBottomBar) {
                val hierarchy = destination.hierarchy.orEmpty()
                NavigationBar {
                    val onDashboard = hierarchy.any {
                        it.hasRoute<DashboardRoute>()
                    }
                    val onResolvers = hierarchy.any {
                        it.hasRoute<ResolversRoute>()
                    }
                    val onSettings = hierarchy.any {
                        it.hasRoute<SettingsRoute>()
                    }
                    NavigationBarItem(
                        selected = onDashboard,
                        onClick = { navigateMain(DashboardRoute) },
                        icon = {
                            Icon(
                                imageVector = Icons.Default.Home,
                                contentDescription = stringResource(R.string.dashboard_title),
                            )
                        },
                        label = { Text(stringResource(R.string.dashboard_title)) },
                    )
                    NavigationBarItem(
                        selected = onResolvers,
                        onClick = { navigateMain(ResolversRoute) },
                        icon = {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.List,
                                contentDescription = stringResource(R.string.resolvers_title),
                            )
                        },
                        label = { Text(stringResource(R.string.resolvers_title)) },
                    )
                    NavigationBarItem(
                        selected = onSettings,
                        onClick = { navigateMain(SettingsRoute) },
                        icon = {
                            Icon(
                                imageVector = Icons.Default.Settings,
                                contentDescription = stringResource(R.string.settings_title),
                            )
                        },
                        label = { Text(stringResource(R.string.settings_title)) },
                    )
                }
            }
        },
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = DashboardRoute,
            modifier = Modifier.padding(innerPadding),
        ) {
            composable<DashboardRoute> {
                DashboardScreen(
                    container = container,
                    onOpenResolvers = { navigateMain(ResolversRoute) },
                    onOpenSettings = { navigateMain(SettingsRoute) },
                    onOpenDiagnostics = { navController.navigate(DiagnosticsRoute) },
                    onOpenLogs = { navController.navigate(LogsRoute) },
                    onOpenAbout = { navController.navigate(AboutRoute) },
                )
            }
            composable<ResolversRoute> {
                ResolversScreen(
                    container = container,
                    onOpenResolver = { id -> navController.navigate(ResolverDetailRoute(id)) },
                    onAddResolver = { navController.navigate(ResolverEditorRoute()) },
                    onEditResolver = { id -> navController.navigate(ResolverEditorRoute(id)) },
                )
            }
            composable<ResolverDetailRoute> { entry ->
                val route = entry.toRoute<ResolverDetailRoute>()
                ResolverDetailScreen(
                    container = container,
                    resolverId = route.resolverId,
                    onBack = { navController.popBackStack() },
                    onEdit = { id -> navController.navigate(ResolverEditorRoute(id)) },
                    onOpenResolver = { id -> navController.navigate(ResolverDetailRoute(id)) },
                )
            }
            composable<ResolverEditorRoute> { entry ->
                val route = entry.toRoute<ResolverEditorRoute>()
                ResolverEditorScreen(
                    container = container,
                    resolverId = route.resolverId,
                    onBack = { navController.popBackStack() },
                    onSaved = { navController.popBackStack() },
                    onDeleted = {
                        val startId = navController.graph.findStartDestination().id
                        navController.navigate(ResolversRoute) {
                            popUpTo(startId) { inclusive = false }
                            launchSingleTop = true
                        }
                    },
                )
            }
            composable<SettingsRoute> {
                SettingsScreen(
                    container = container,
                    onOpenDiagnostics = { navController.navigate(DiagnosticsRoute) },
                    onOpenLogs = { navController.navigate(LogsRoute) },
                    onOpenAbout = { navController.navigate(AboutRoute) },
                )
            }
            composable<DiagnosticsRoute> {
                DiagnosticsScreen(
                    container = container,
                    onBack = { navController.popBackStack() },
                    onOpenLogs = { navController.navigate(LogsRoute) },
                )
            }
            composable<LogsRoute> {
                LogsScreen(
                    container = container,
                    onBack = { navController.popBackStack() },
                )
            }
            composable<AboutRoute> {
                AboutScreen(onBack = { navController.popBackStack() })
            }
        }
    }
}
