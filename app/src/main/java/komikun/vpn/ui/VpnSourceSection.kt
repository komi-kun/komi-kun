// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.more.settings.widget.ListPreferenceWidget
import eu.kanade.presentation.more.settings.widget.PreferenceGroupHeader
import komikun.vpn.VpnController
import komikun.vpn.prefs.SourceVpnMode
import komikun.vpn.prefs.SourceWebRtcMitigation
import tachiyomi.i18n.kun.KUNMR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState

/**
 * Per-source VPN routing override, rendered inside the source's own preferences screen.
 *
 * There is exactly one tunnel/profile and switching is manual, so the per-source routing mode has
 * only two choices: [SourceVpnMode.USE_VPN] (follow the global switch and active profile; fail
 * closed when no profile is active) and [SourceVpnMode.DIRECT] (bypass the app's local tunnel for
 * this source). There is no per-source profile selector. A separate tri-state
 * [SourceWebRtcMitigation] selector (inherit / enabled / disabled) controls WebRTC mitigation for
 * this source.
 *
 * The mode is written through [VpnController.setSourceMode], which persists the preference and
 * regenerates the source's routing/client epoch. The section is hidden while the feature master
 * switch is off.
 */
@Composable
fun VpnSourceSection(
    sourceId: Long,
    controller: VpnController,
) {
    val featureEnabled by controller.preferences.enabled.collectAsState()
    if (!featureEnabled) return

    var mode by remember(sourceId, controller) { mutableStateOf(controller.sourceMode(sourceId)) }
    var webrtcMitigation by remember(sourceId, controller) {
        mutableStateOf(controller.sourceWebRtcMitigation(sourceId))
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        PreferenceGroupHeader(title = stringResource(KUNMR.strings.vpn_source_title))

        ListPreferenceWidget(
            value = mode.name,
            title = stringResource(KUNMR.strings.vpn_source_mode),
            subtitle = stringResource(KUNMR.strings.vpn_source_mode_summary),
            icon = null,
            entries = mapOf(
                SourceVpnMode.USE_VPN.name to stringResource(KUNMR.strings.vpn_source_mode_use_vpn),
                SourceVpnMode.DIRECT.name to stringResource(KUNMR.strings.vpn_source_mode_direct),
            ),
            onValueChange = { value ->
                val next = SourceVpnMode.entries.firstOrNull { it.name == value }
                if (next != null) {
                    mode = next
                    controller.setSourceMode(sourceId, next)
                }
            },
        )

        ListPreferenceWidget(
            value = webrtcMitigation.name,
            title = stringResource(KUNMR.strings.vpn_source_webrtc_mitigation),
            subtitle = stringResource(KUNMR.strings.vpn_source_webrtc_mitigation_summary),
            icon = null,
            entries = mapOf(
                SourceWebRtcMitigation.INHERIT.name to
                    stringResource(KUNMR.strings.vpn_source_webrtc_inherit),
                SourceWebRtcMitigation.ENABLED.name to
                    stringResource(KUNMR.strings.vpn_source_webrtc_enabled),
                SourceWebRtcMitigation.DISABLED.name to
                    stringResource(KUNMR.strings.vpn_source_webrtc_disabled),
            ),
            onValueChange = { value ->
                val next = SourceWebRtcMitigation.entries.firstOrNull { it.name == value }
                if (next != null) {
                    webrtcMitigation = next
                    controller.setSourceWebRtcMitigation(sourceId, next)
                }
            },
        )

        Text(
            text = stringResource(KUNMR.strings.vpn_source_note),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
        Text(
            text = stringResource(KUNMR.strings.vpn_source_webview_note),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
    }
}
