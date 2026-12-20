// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.routing

import komikun.network.KunRouteAction
import komikun.network.KunRouteInfo
import komikun.network.KunRouteScope
import komikun.vpn.model.VpnFailure
import komikun.vpn.tunnel.ProxyEndpoint
import komikun.vpn.tunnel.ProxyEndpointStore
import okhttp3.Authenticator
import okhttp3.ConnectionPool
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import java.net.InetSocketAddress
import java.net.Proxy

/**
 * Configures an [OkHttpClient.Builder] for one [KunRouteScope]: the proxy transport, the shared
 * live authenticator, a fresh connection pool and the routing interceptor — all derived from the
 * route the scope resolves to RIGHT NOW.
 *
 * This is the single place the PROXY/DIRECT transport split happens; the host's `configureClient`
 * delegates here. The interceptor is always attached (even for DIRECT and even while the feature
 * is inert), as the FIRST application interceptor, so a cached client's next request still passes
 * the route checks.
 *
 * Idempotence: [configureClient] may be called repeatedly on the same builder (a client rebuilt
 * through the same pipeline); any routing interceptor a previous call attached is removed first,
 * so exactly one remains — always at index 0.
 *
 * Fail-closed notes:
 * - DIRECT binds `Proxy.NO_PROXY` (explicit, never relying on the system proxy selector) and
 *   clears the proxy authenticator, so a direct client can never answer a proxy challenge or ride
 *   a proxy; the cache is left as configured by the caller;
 * - PROXY/FAIL use an explicit fixed loopback `Proxy.Type.HTTP` bound to the endpoint's
 *   `httpHost:httpPort` and the shared live authenticator; the cache is disabled and a fresh pool
 *   is created, so a cached response/connection never crosses routes or epochs;
 * - a PROXY route with no endpoint fails closed as PROXY_PORT_UNAVAILABLE; a FAIL route with no
 *   endpoint binds a dead loopback placeholder (`127.0.0.1:1`) so the interceptor still throws its
 *   FAIL code before any connect attempt and nothing can fall back to direct;
 * - staleness is detected per request by the attached interceptor (token check → ROUTE_CHANGED);
 *   the remediation is always a rebuild, never an in-place downgrade.
 */
object KunRoutedClientFactory {

    /** Port 1 on loopback: a dead placeholder for a FAIL route without an endpoint. */
    private const val FAIL_PLACEHOLDER_PORT: Int = 1

    /**
     * @param onPoolCreated optional observer of the freshly created [ConnectionPool] and the
     *   effective route action (DIRECT vs proxy-class), used by the host to evict pools on route
     *   changes.
     */
    fun configureClient(
        builder: OkHttpClient.Builder,
        scope: KunRouteScope,
        gateway: KunRoutingGateway,
        endpoint: ProxyEndpoint?,
        liveAuthenticator: Authenticator,
        onPoolCreated: ((ConnectionPool, KunRouteAction) -> Unit)? = null,
        /**
         * Explicit snapshot taken by the caller ([komikun.vpn.routing.ClientRouteSnapshotPolicy]).
         * When supplied, the transport, proxy binding and initial token use this snapshot and the
         * factory never re-reads the route/token from [gateway]; the gateway is still consulted by
         * the attached interceptor on every request. Defaults keep unit tests able to pass a
         * gateway-only configuration.
         */
        route: KunRouteInfo? = null,
        tokenAtConfig: Long? = null,
    ): OkHttpClient.Builder {
        // Builder.interceptors() is the LIVE list (OkHttp 5's documented modifiable view): drop
        // any routing interceptor a previous configureClient call attached.
        val interceptors = builder.interceptors()
        interceptors.removeAll { it.isRoutingInterceptor() }

        val effectiveToken = tokenAtConfig ?: gateway.currentToken(scope)
        val resolvedRoute = route ?: gateway.routeInfo(scope)
        val effectiveRoute =
            if (resolvedRoute.action == KunRouteAction.PROXY && endpoint == null) {
                KunRouteInfo(
                    action = KunRouteAction.FAIL,
                    failureCode = VpnFailure.PROXY_PORT_UNAVAILABLE.name,
                    failureMessage = "Local proxy port is unavailable",
                )
            } else {
                resolvedRoute
            }

        when (effectiveRoute.action) {
            KunRouteAction.DIRECT -> {
                val pool = ConnectionPool()
                builder.proxy(Proxy.NO_PROXY)
                // Clear (OkHttp 5: `Authenticator.NONE` — no proxy authentication at all).
                builder.proxyAuthenticator(Authenticator.NONE)
                builder.connectionPool(pool)
                // The cache is deliberately preserved for DIRECT.
                interceptors.add(0, KunDirectRouteGuardInterceptor(scope, gateway, effectiveToken))
                onPoolCreated?.invoke(pool, KunRouteAction.DIRECT)
            }

            KunRouteAction.PROXY,
            KunRouteAction.FAIL,
            -> {
                val host = endpoint?.httpHost ?: ProxyEndpointStore.HOST
                val port = endpoint?.httpPort ?: FAIL_PLACEHOLDER_PORT
                val pool = ConnectionPool()
                builder.proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port)))
                builder.proxyAuthenticator(liveAuthenticator)
                builder.connectionPool(pool)
                // No cache across routes/epochs: a cached body must never be served to a client
                // whose route (or endpoint generation) has moved on.
                builder.cache(null)
                val forcedFailure =
                    if (resolvedRoute.action == KunRouteAction.PROXY && endpoint == null) {
                        effectiveRoute
                    } else {
                        null
                    }
                interceptors.add(
                    0,
                    KunTunnelLeaseInterceptor(
                        scope = scope,
                        gateway = gateway,
                        tokenAtConfig = effectiveToken,
                        forcedFailure = forcedFailure,
                    ),
                )
                onPoolCreated?.invoke(pool, effectiveRoute.action)
            }
        }
        return builder
    }

    private fun Interceptor.isRoutingInterceptor(): Boolean =
        this is KunTunnelLeaseInterceptor || this is KunDirectRouteGuardInterceptor
}
