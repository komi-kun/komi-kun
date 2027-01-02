// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.routing

import komikun.vpn.policy.RoutePolicy
import komikun.vpn.tunnel.VpnTunnelState

/**
 * Pure wiring state for the extension-selector relay: the snapshot of feature/profile/tunnel
 * inputs that decides whether the extension relay may be in its ready (proxy) state.
 */
data class ExtensionProxyWiringState(
    val featureEnabled: Boolean,
    val activeProfileId: String,
    val tunnelUpForActiveProfile: Boolean,
)

/**
 * Pure decisions used by the host's extension-relay wiring: derive the ready state from the
 * feature/profile/tunnel snapshot and only push it to the relay manager while the host is
 * routing-installed and not closed.
 */
object ExtensionProxyWiring {

    /** Ready only when the feature is enabled, a profile is active and the tunnel is UP for it. */
    fun state(
        featureEnabled: Boolean,
        activeProfileId: String,
        tunnelState: VpnTunnelState,
    ): ExtensionProxyWiringState = ExtensionProxyWiringState(
        featureEnabled = featureEnabled,
        activeProfileId = activeProfileId,
        tunnelUpForActiveProfile = featureEnabled &&
            activeProfileId.isNotBlank() &&
            RoutePolicy.isTunnelUpForActiveProfile(tunnelState, activeProfileId),
    )

    /**
     * Applies [wiring] to [refresh] only while the host is routing-installed and not closed.
     * Returns true when a refresh was issued.
     */
    fun refreshIfActive(
        routingInstalled: Boolean,
        closed: Boolean,
        wiring: ExtensionProxyWiringState,
        refresh: (ExtensionProxyWiringState) -> Unit,
    ): Boolean {
        if (!routingInstalled || closed) return false
        refresh(wiring)
        return true
    }
}
