// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.tunnel

import com.wgtunnel.backend.Tunnel

/**
 * Pure readiness predicate for the userspace tunnel: only `Up.Healthy` counts as ready. Used by
 * the runtime's readiness wait, its unexpected-loss observer and its post-probe re-check so a
 * tunnel that died between probe completion and readiness publication is failed (and stopped)
 * instead of being reported ready forever.
 */
object TunnelReadinessPolicy {

    fun isReady(transportState: Tunnel.State?): Boolean =
        transportState == Tunnel.State.Up.Healthy
}
