// SPDX-License-Identifier: Apache-2.0
package komikun.vpn

import android.content.Context
import komikun.vpn.android.VpnNotificationStrings
import komikun.vpn.tunnel.TunnelPhase
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.kun.KUNMR

/**
 * The user-facing copy of the in-app VPN persistent notification, resolved from `i18n-kun`
 * (`KUNMR`) and handed to the feature graph through [VpnController].
 *
 * The copy describes the userspace local proxy tunnel (no `VpnService`, no system VPN slot) and
 * never reveals configs/keys: [failureMessage] (developer-facing `VpnRouteException` text) is
 * deliberately not shown — the ERROR text is static, and the detailed failure stays in the
 * tunnel state for the settings surface to read.
 */
class AndroidVpnNotificationStrings(
    private val context: Context,
) : VpnNotificationStrings {

    override val channelName: String
        get() = context.stringResource(KUNMR.strings.vpn_notification_channel_name)

    override val channelDescription: String
        get() = context.stringResource(KUNMR.strings.vpn_notification_channel_description)

    override val disconnectAction: String
        get() = context.stringResource(KUNMR.strings.vpn_notification_disconnect)

    override fun title(phase: TunnelPhase): String = when (phase) {
        TunnelPhase.IDLE -> context.stringResource(KUNMR.strings.vpn_notification_title_idle)
        TunnelPhase.STARTING -> context.stringResource(KUNMR.strings.vpn_notification_title_starting)
        TunnelPhase.UP -> context.stringResource(KUNMR.strings.vpn_notification_title_up)
        TunnelPhase.DRAINING -> context.stringResource(KUNMR.strings.vpn_notification_title_draining)
        TunnelPhase.DOWN -> context.stringResource(KUNMR.strings.vpn_notification_title_down)
        TunnelPhase.ERROR -> context.stringResource(KUNMR.strings.vpn_notification_title_error)
    }

    override fun text(
        phase: TunnelPhase,
        profileName: String?,
        failureMessage: String?,
    ): String = when (phase) {
        TunnelPhase.IDLE -> context.stringResource(KUNMR.strings.vpn_notification_text_idle)
        TunnelPhase.STARTING -> context.stringResource(KUNMR.strings.vpn_notification_text_starting)
        TunnelPhase.UP ->
            if (profileName != null) {
                context.stringResource(KUNMR.strings.vpn_notification_text_up_profile, profileName)
            } else {
                context.stringResource(KUNMR.strings.vpn_notification_text_up)
            }
        TunnelPhase.DRAINING -> context.stringResource(KUNMR.strings.vpn_notification_text_draining)
        TunnelPhase.DOWN -> context.stringResource(KUNMR.strings.vpn_notification_text_down)
        TunnelPhase.ERROR -> context.stringResource(KUNMR.strings.vpn_notification_text_error)
    }
}
