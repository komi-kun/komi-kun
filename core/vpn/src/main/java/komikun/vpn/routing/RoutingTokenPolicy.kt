// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.routing

import komikun.network.KunRouteAction

/**
 * Pure routing-token rules shared by the ready [komikun.vpn.android.VpnHost] and the JVM tests.
 *
 * DIRECT always routes without the proxy (token 0). PROXY and FAIL share the proxy-family token
 * derived ONLY from the endpoint's [komikun.vpn.tunnel.ProxyEndpoint.portGeneration]; credential
 * rotation and profile switches keep the port generation (and therefore the token) stable so
 * existing clients/sources stay valid. When no endpoint exists yet the failed-endpoint constant
 * is returned so a proxy-class route fails closed instead of colliding with DIRECT.
 */
object RoutingTokenPolicy {

    /** Non-zero token for a proxy-class route with no allocated endpoint. */
    const val FAILED_ENDPOINT_TOKEN: Long = Long.MIN_VALUE

    fun token(
        action: KunRouteAction,
        portGeneration: Long?,
    ): Long {
        if (action == KunRouteAction.DIRECT) return 0L
        if (portGeneration == null || portGeneration <= 0L) return FAILED_ENDPOINT_TOKEN
        return portGeneration * 2L + 1L
    }
}
