// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.ui

import androidx.compose.runtime.Composable
import dev.icerock.moko.resources.StringResource
import komikun.vpn.model.VpnFailure
import tachiyomi.i18n.kun.KUNMR
import tachiyomi.presentation.core.i18n.stringResource

/**
 * A user-facing message: a string resource plus its positional arguments. Stored as data (not a
 * rendered string) so coroutine callbacks can set it without a composable context; surfaces
 * render it with `stringResource` during composition.
 */
internal data class VpnMessage(
    val resource: StringResource,
    val args: List<Any> = emptyList(),
)

/**
 * Maps a typed failure code onto its localized message. The `when` is exhaustive over
 * [VpnFailure] (plus `null` for unknown failures): a new failure code cannot silently fall
 * through to the generic text without a compile error. No raw exception message (which may carry
 * config material) is ever shown.
 */
internal fun vpnFailureResource(failure: VpnFailure?): StringResource = when (failure) {
    VpnFailure.INVALID_CONFIG -> KUNMR.strings.vpn_failure_invalid_config
    VpnFailure.NO_DNS -> KUNMR.strings.vpn_failure_no_dns
    VpnFailure.INVALID_DNS_OVERRIDE -> KUNMR.strings.vpn_failure_invalid_dns_override
    VpnFailure.INVALID_MTU -> KUNMR.strings.vpn_failure_invalid_mtu
    VpnFailure.PROFILE_UNDECRYPTABLE -> KUNMR.strings.vpn_failure_profile_undecryptable
    VpnFailure.PROFILE_NOT_FOUND -> KUNMR.strings.vpn_failure_profile_not_found
    VpnFailure.NO_ACTIVE_PROFILE -> KUNMR.strings.vpn_failure_no_active_profile
    VpnFailure.PROFILE_MISMATCH -> KUNMR.strings.vpn_failure_profile_mismatch
    VpnFailure.ON_DEMAND_DISABLED -> KUNMR.strings.vpn_failure_on_demand_disabled
    VpnFailure.USER_DISCONNECTED -> KUNMR.strings.vpn_failure_user_disconnected
    VpnFailure.TUNNEL_ERROR -> KUNMR.strings.vpn_failure_tunnel_error
    VpnFailure.BACKOFF -> KUNMR.strings.vpn_failure_backoff
    VpnFailure.CIRCUIT_OPEN -> KUNMR.strings.vpn_failure_circuit_open
    VpnFailure.SYSTEM_VPN_ACTIVE -> KUNMR.strings.vpn_failure_system_vpn_active
    VpnFailure.PROXY_PORT_UNAVAILABLE -> KUNMR.strings.vpn_failure_proxy_port_unavailable
    VpnFailure.PROXY_PROBE_FAILED -> KUNMR.strings.vpn_failure_proxy_probe_failed
    VpnFailure.PROXY_ENDPOINT_INVALID -> KUNMR.strings.vpn_failure_proxy_endpoint_invalid
    VpnFailure.ENDPOINT_RESOLUTION_FAILED -> KUNMR.strings.vpn_failure_endpoint_resolution_failed
    VpnFailure.ROUTE_CHANGED -> KUNMR.strings.vpn_failure_route_changed
    VpnFailure.WEBVIEW_BUSY -> KUNMR.strings.vpn_failure_webview_busy
    VpnFailure.WEBVIEW_PROXY_UNAVAILABLE -> KUNMR.strings.vpn_failure_webview_proxy_unavailable
    VpnFailure.WEBVIEW_PROXY_FAILED -> KUNMR.strings.vpn_failure_webview_proxy_failed
    VpnFailure.ENGINE_START_TIMEOUT -> KUNMR.strings.vpn_failure_engine_start_timeout
    VpnFailure.NETWORK_UNAVAILABLE -> KUNMR.strings.vpn_failure_network_unavailable
    VpnFailure.MAIN_THREAD_BLOCKED -> KUNMR.strings.vpn_failure_main_thread
    VpnFailure.TUNNEL_SWITCHING -> KUNMR.strings.vpn_failure_tunnel_switching
    VpnFailure.FEATURE_DISABLED -> KUNMR.strings.vpn_failure_feature_disabled
    VpnFailure.PROFILE_STORAGE_ERROR -> KUNMR.strings.vpn_failure_profile_storage
    VpnFailure.INVALID_PROFILE_NAME -> KUNMR.strings.vpn_failure_invalid_profile_name
    VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED -> KUNMR.strings.vpn_failure_local_network_permission_required
    null -> KUNMR.strings.vpn_failure_generic
}

/** Maps a stable failure-code string (e.g. `KunRouteException.code`) to its localized text. */
internal fun vpnFailureResourceForCode(code: String?): StringResource =
    vpnFailureResource(VpnFailure.entries.firstOrNull { it.name == code })

/**
 * Maps one `ConfigProcessor` warning token onto its localized text, or `null` for an unknown
 * token. Token shapes produced by `ConfigProcessor.sanitizeAndParse`: `split_tunnel`,
 * `missing_dns`, `ignored_app_list:<key>`, `ignored_wg_quick:<key>`, `ignored_unsupported:<key>`,
 * `ignored_section:<header>`, `hostname_endpoint:<host>` and
 * `dns_hostname_as_search_domain:<token>`.
 */
@Composable
internal fun vpnWarningText(warning: String): String? = when {
    warning == "split_tunnel" -> stringResource(KUNMR.strings.vpn_warning_split_tunnel)
    warning == "missing_dns" -> stringResource(KUNMR.strings.vpn_warning_missing_dns)
    warning.startsWith("ignored_app_list:") ->
        stringResource(KUNMR.strings.vpn_warning_ignored_app_list, warning.removePrefix("ignored_app_list:"))
    warning.startsWith("ignored_wg_quick:") ->
        stringResource(KUNMR.strings.vpn_warning_ignored_wg_quick, warning.removePrefix("ignored_wg_quick:"))
    warning.startsWith("ignored_unsupported:") ->
        stringResource(KUNMR.strings.vpn_warning_ignored_unsupported, warning.removePrefix("ignored_unsupported:"))
    warning.startsWith("ignored_section:") ->
        stringResource(KUNMR.strings.vpn_warning_ignored_section, warning.removePrefix("ignored_section:"))
    warning.startsWith("hostname_endpoint:") ->
        stringResource(KUNMR.strings.vpn_warning_hostname_endpoint, warning.removePrefix("hostname_endpoint:"))
    warning.startsWith("dns_hostname_as_search_domain:") ->
        stringResource(KUNMR.strings.vpn_warning_dns_hostname, warning.removePrefix("dns_hostname_as_search_domain:"))
    else -> null
}
