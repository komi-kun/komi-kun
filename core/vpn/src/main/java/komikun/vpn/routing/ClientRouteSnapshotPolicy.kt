// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.routing

import komikun.network.KunRouteAction
import komikun.network.KunRouteInfo
import komikun.vpn.model.VpnFailure
import komikun.vpn.tunnel.ProxyEndpoint

/** One immutable route/token/endpoint snapshot used to configure a client generation. */
data class ClientRouteSnapshot(
    val route: KunRouteInfo,
    val endpoint: ProxyEndpoint?,
    val token: Long,
)

/**
 * Takes a consistent `(route, endpoint, token)` snapshot for client configuration. A route or
 * endpoint port generation that moves while the snapshot is being read is retried a bounded
 * number of times; if it never settles the result is a fail-closed `ROUTE_CHANGED` snapshot with
 * a token that can never match a live generation, so the configured client refuses every request
 * instead of pinning an old port to a new token.
 */
object ClientRouteSnapshotPolicy {

    /** Maximum number of resolve/verify reads before giving up and failing closed. */
    const val MAX_ATTEMPTS: Int = 4

    /** Token that can never equal a live routing token, forcing ROUTE_CHANGED on every request. */
    const val UNSTABLE_TOKEN: Long = Long.MAX_VALUE

    /** One read of the route and its endpoint. */
    data class Candidate(
        val route: KunRouteInfo,
        val endpoint: ProxyEndpoint?,
    )

    fun take(
        resolve: () -> Candidate,
        tokenFor: (KunRouteInfo, ProxyEndpoint?) -> Long,
        maxAttempts: Int = MAX_ATTEMPTS,
    ): ClientRouteSnapshot {
        require(maxAttempts >= 2) { "at least one verification read is required" }
        var candidate = resolve()
        var token = tokenFor(candidate.route, candidate.endpoint)
        repeat(maxAttempts - 1) {
            val recheck = resolve()
            val recheckToken = tokenFor(recheck.route, recheck.endpoint)
            if (stable(candidate, token, recheck, recheckToken)) {
                return ClientRouteSnapshot(candidate.route, candidate.endpoint, token)
            }
            candidate = recheck
            token = recheckToken
        }
        return failClosed()
    }

    private fun stable(
        candidate: Candidate,
        token: Long,
        recheck: Candidate,
        recheckToken: Long,
    ): Boolean = candidate.route == recheck.route &&
        token == recheckToken &&
        sameEndpointIdentity(candidate.endpoint, recheck.endpoint)

    private fun sameEndpointIdentity(a: ProxyEndpoint?, b: ProxyEndpoint?): Boolean = when {
        a == null || b == null -> a == null && b == null
        else ->
            a.httpHost == b.httpHost &&
                a.httpPort == b.httpPort &&
                a.webViewHost == b.webViewHost &&
                a.webViewPort == b.webViewPort &&
                a.portGeneration == b.portGeneration
    }

    private fun failClosed(): ClientRouteSnapshot = ClientRouteSnapshot(
        route = KunRouteInfo(
            action = KunRouteAction.FAIL,
            failureCode = VpnFailure.ROUTE_CHANGED.name,
            failureMessage = "The tunnel route changed while the client was being configured",
        ),
        endpoint = null,
        token = UNSTABLE_TOKEN,
    )
}
