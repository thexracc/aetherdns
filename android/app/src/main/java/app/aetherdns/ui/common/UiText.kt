package app.aetherdns.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import app.aetherdns.R
import app.aetherdns.core.AetherErrorCode
import app.aetherdns.core.ErrorMapper
import app.aetherdns.core.FieldError
import app.aetherdns.core.ImportError
import app.aetherdns.core.ImportErrorKind
import app.aetherdns.core.ValidationCode
import app.aetherdns.data.resolvers.RepositoryError

@Composable
fun validationMessage(error: FieldError?): String {
    if (error == null) return ""
    val code = error.code
    val detail = ErrorMapper.sanitizeDetail(error.detail).orEmpty()
    return when (code) {
        ValidationCode.ID_INVALID -> stringResource(R.string.validation_id_invalid)
        ValidationCode.ID_DUPLICATE -> stringResource(R.string.validation_id_duplicate, detail)
        ValidationCode.NAME_REQUIRED, ValidationCode.NAME_EMPTY ->
            stringResource(R.string.validation_name_required)
        ValidationCode.NAME_TOO_LONG -> stringResource(R.string.validation_name_too_long)
        ValidationCode.PORT_RANGE -> stringResource(R.string.validation_port_range)
        ValidationCode.PORT_NOT_NUMBER -> stringResource(R.string.validation_port_invalid)
        ValidationCode.HOST_REQUIRED -> stringResource(R.string.validation_host_required)
        ValidationCode.HOST_FORBIDDEN -> stringResource(R.string.validation_host_forbidden)
        ValidationCode.HOST_INVALID -> stringResource(R.string.validation_host_invalid)
        ValidationCode.DOH_PATH_REQUIRED -> stringResource(R.string.validation_doh_path_required)
        ValidationCode.DOH_PATH_FORBIDDEN -> stringResource(R.string.validation_doh_path_forbidden)
        ValidationCode.DOH_PATH_INVALID -> stringResource(R.string.validation_doh_path_invalid)
        ValidationCode.ADDRESS_REQUIRED -> stringResource(R.string.validation_address_required)
        ValidationCode.ADDRESS_INVALID -> stringResource(R.string.validation_address_invalid, detail)
        ValidationCode.ADDRESS_DISALLOWED -> stringResource(R.string.validation_address_disallowed)
        ValidationCode.ADDRESS_PRIVATE_NEEDS_LOCAL -> stringResource(R.string.validation_address_private)
        ValidationCode.ADDRESS_TOO_MANY -> stringResource(R.string.validation_address_too_many)
        ValidationCode.IPV6_NEEDS_IPV4 -> stringResource(R.string.validation_ipv6_needs_ipv4)
        ValidationCode.SECRET_REDACTED -> stringResource(R.string.validation_secret_redacted)
        ValidationCode.TOO_MANY_RESOLVERS -> stringResource(R.string.validation_too_many_resolvers)
    }
}

@Composable
fun repositoryErrorMessage(error: RepositoryError): String = when (error) {
    RepositoryError.STORAGE_FAILED -> stringResource(R.string.error_storage_failed)
    RepositoryError.SECRET_STORAGE_FAILED -> stringResource(R.string.error_secret_storage_failed)
    RepositoryError.NOT_FOUND -> stringResource(R.string.error_not_found)
}

@Composable
fun importErrorMessage(error: ImportError): String {
    val detail = when (error.kind) {
        ImportErrorKind.VALIDATION -> validationMessage(error.validation)
        ImportErrorKind.INVALID_JSON -> stringResource(R.string.import_error_invalid_json)
        ImportErrorKind.UNKNOWN_FIELD ->
            stringResource(R.string.import_error_unknown_field, error.arg?.take(64).orEmpty())
        ImportErrorKind.MISSING_FIELD ->
            stringResource(R.string.import_error_missing_field, error.arg?.take(64).orEmpty())
        ImportErrorKind.INVALID_TYPE ->
            stringResource(R.string.import_error_invalid_type, error.arg?.take(32).orEmpty())
        ImportErrorKind.INVALID_VALUE ->
            stringResource(
                R.string.import_error_invalid_value,
                ErrorMapper.sanitizeDetail(error.arg)?.take(64).orEmpty(),
            )
        ImportErrorKind.UNSUPPORTED_SCHEMA ->
            stringResource(R.string.import_error_unsupported_schema, error.arg?.take(16).orEmpty())
        ImportErrorKind.TOO_MANY_RESOLVERS -> stringResource(R.string.validation_too_many_resolvers)
        ImportErrorKind.TOO_LARGE -> stringResource(R.string.import_error_too_large)
        ImportErrorKind.STORAGE_FAILED -> stringResource(R.string.error_storage_failed)
        ImportErrorKind.SECRET_STORAGE_FAILED -> stringResource(R.string.error_secret_storage_failed)
    }
    return if (error.kind == ImportErrorKind.VALIDATION) {
        stringResource(R.string.error_at_path, detail, error.path)
    } else {
        detail
    }
}

@Composable
fun errorCodeMessage(code: AetherErrorCode): String = when (code) {
    AetherErrorCode.PERMISSION_DENIED -> stringResource(R.string.error_permission_denied)
    AetherErrorCode.CONFIG_INVALID -> stringResource(R.string.error_config_invalid)
    AetherErrorCode.ENGINE_START_FAILED -> stringResource(R.string.error_engine_start_failed)
    AetherErrorCode.TUN_ESTABLISH_FAILED -> stringResource(R.string.error_tun_establish_failed)
    AetherErrorCode.PROTECT_FAILED -> stringResource(R.string.error_protect_failed)
    AetherErrorCode.UPSTREAM_UNAVAILABLE -> stringResource(R.string.error_upstream_unavailable)
    AetherErrorCode.UPSTREAM_TLS -> stringResource(R.string.error_upstream_tls)
    AetherErrorCode.RESOURCE_EXHAUSTED -> stringResource(R.string.error_resource_exhausted)
    AetherErrorCode.INTERNAL -> stringResource(R.string.error_internal)
}

@Composable
fun protocolLabel(protocol: app.aetherdns.core.DnsProtocol): String = when (protocol) {
    app.aetherdns.core.DnsProtocol.PLAIN_UDP -> stringResource(R.string.protocol_plain_udp)
    app.aetherdns.core.DnsProtocol.DOT -> stringResource(R.string.protocol_dot)
    app.aetherdns.core.DnsProtocol.DOH -> stringResource(R.string.protocol_doh)
}

@Composable
fun vpnStateLabel(state: app.aetherdns.core.VpnState): String = when (state) {
    app.aetherdns.core.VpnState.Idle -> stringResource(R.string.vpn_state_idle)
    app.aetherdns.core.VpnState.NeedsRestore -> stringResource(R.string.vpn_state_needs_restore)
    app.aetherdns.core.VpnState.PermissionRequired ->
        stringResource(R.string.vpn_state_permission_required)
    is app.aetherdns.core.VpnState.Starting -> stringResource(R.string.vpn_state_starting)
    is app.aetherdns.core.VpnState.Connected -> stringResource(R.string.vpn_state_connected)
    is app.aetherdns.core.VpnState.Reconnecting -> stringResource(R.string.vpn_state_reconnecting)
    is app.aetherdns.core.VpnState.Stopping -> stringResource(R.string.vpn_state_stopping)
    is app.aetherdns.core.VpnState.Revoked -> stringResource(R.string.vpn_state_revoked)
    is app.aetherdns.core.VpnState.Error -> stringResource(R.string.vpn_state_error)
}
