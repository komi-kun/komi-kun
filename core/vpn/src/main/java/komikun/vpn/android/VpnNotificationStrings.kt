// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.android

import android.content.Context
import komikun.vpn.tunnel.TunnelPhase

/**
 * The user-facing copy of the in-app VPN notification, injected by the app layer (the app's
 * `AndroidVpnNotificationStrings` resolves it from `i18n-kun`/`KUNMR`).
 *
 * [komikun.vpn] must never depend on an i18n module or on Android string resources: this
 * interface is the only string surface of the feature's notification, and it deliberately
 * does NOT receive the raw failure message — the ERROR text is static, the detailed failure
 * stays in the tunnel state for the settings surface.
 */
interface VpnNotificationStrings {
    val channelName: String
    val channelDescription: String
    val disconnectAction: String

    fun title(phase: TunnelPhase): String

    fun text(
        phase: TunnelPhase,
        profileName: String?,
        failureMessage: String?,
    ): String
}
