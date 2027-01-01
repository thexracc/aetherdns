package app.aetherdns.ui

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
@SerialName("welcome")
data object WelcomeRoute

@Serializable
@SerialName("how_it_works")
data object HowItWorksRoute

@Serializable
@SerialName("vpn_consent")
data object VpnConsentRoute

@Serializable
@SerialName("notification_permission")
data object NotificationPermissionRoute

@Serializable
@SerialName("guidance")
data object GuidanceRoute

@Serializable
@SerialName("dashboard")
data object DashboardRoute

@Serializable
@SerialName("resolvers")
data object ResolversRoute

@Serializable
@SerialName("settings")
data object SettingsRoute

@Serializable
@SerialName("resolver_detail")
data class ResolverDetailRoute(val resolverId: String)

@Serializable
@SerialName("resolver_editor")
data class ResolverEditorRoute(val resolverId: String? = null)

@Serializable
@SerialName("diagnostics")
data object DiagnosticsRoute

@Serializable
@SerialName("logs")
data object LogsRoute

@Serializable
@SerialName("about")
data object AboutRoute
