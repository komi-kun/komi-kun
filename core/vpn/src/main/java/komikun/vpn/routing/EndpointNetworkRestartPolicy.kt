// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.routing

import com.wgtunnel.parser.Config
import komikun.vpn.config.ConfigProcessor
import komikun.vpn.policy.RoutePolicy
import komikun.vpn.tunnel.TunnelPhase

/**
 * Pure decision for the host's network-change hook: a live tunnel whose peer endpoint is a
 * hostname was bootstrapped through the OLD network's DNS and must be rebuilt when the
 * underlying network changes; a numeric-endpoint profile (or an inactive/unarmed feature) is a
 * no-op. The manager owns the one-shot restart/backoff policy.
 */
object EndpointNetworkRestartPolicy {
    fun shouldRestart(
        config: Config,
        phase: TunnelPhase,
        featureEnabled: Boolean,
        userDisconnected: Boolean,
    ): Boolean =
        featureEnabled &&
            !userDisconnected &&
            RoutePolicy.isTunnelLive(phase) &&
            ConfigProcessor.hasHostnameEndpoints(config)
}
