// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.routing

import komikun.network.KunRouteAction
import komikun.network.KunRouteInfo
import komikun.network.KunRouteScope
import komikun.vpn.model.VpnFailure
import komikun.vpn.tunnel.ProxyEndpoint
import okhttp3.Authenticator
import okhttp3.ConnectionPool
import okhttp3.Interceptor
import okhttp3.OkHttpClient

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
 * Proxy selector identity: every configure call installs a NEW immutable
 * [KunFixedRouteProxySelector] and clears any explicit OkHttp proxy field. OkHttp replaces the
 * selector with the shared `NullProxySelector` whenever an explicit proxy is set, and a shared
 * selector identity lets extension Cronet helpers treat a source client as equivalent to the
 * app-default one and bypass the tunnel. The selector carries the route decision instead:
 * - DIRECT selects through the real system selector (live delegation to the previous platform
 *   default, ignoring the in-app VPN's process-default wrapper), keeps the system/corporate proxy
 *   and resets the proxy authenticator to `Authenticator.NONE`. The cache is left as configured by
 *   the caller;
 * - PROXY selects exactly one fixed loopback HTTP proxy bound to the endpoint's
 *   `httpHost:httpPort`; FAIL selects exactly one dead loopback HTTP proxy (`127.0.0.1:1`), never
 *   empty, null or NO_PROXY. Both use the shared live authenticator, disable the cache and create
 *   a fresh pool, so a cached response/connection never crosses routes or epochs;
 * - a PROXY route with no endpoint fails closed as PROXY_PORT_UNAVAILABLE (and selects the dead
 *   placeholder); an invalid endpoint normalizes to the dead placeholder; nothing can fall back to
 *   direct;
 * - staleness is detected per request by the attached interceptor (token check → ROUTE_CHANGED);
 *   the remediation is always a rebuild, never an in-place downgrade.
 */
object KunRoutedClientFactory {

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
                // Always clear an explicit proxy (a caller's or a previous configure call's VPN
                // proxy) so OkHttp cannot swap our per-client selector for the shared
                // NullProxySelector; the route is carried only by the fresh selector below.
                builder.proxy(null)
                // OkHttp's default proxy authenticator.
                builder.proxyAuthenticator(Authenticator.NONE)
                // Opt out of the in-app VPN's process-default ProxySelector wrapper explicitly
                // while keeping the REAL system/corporate proxy: the unique selector delegates
                // live to the underlying system selector (ignoring the VPN wrapper).
                builder.proxySelector(KunFixedRouteProxySelector.direct())
                builder.connectionPool(pool)
                // The cache is deliberately preserved for DIRECT.
                interceptors.add(0, KunDirectRouteGuardInterceptor(scope, gateway, effectiveToken))
                onPoolCreated?.invoke(pool, KunRouteAction.DIRECT)
            }

            KunRouteAction.PROXY,
            KunRouteAction.FAIL,
            -> {
                val pool = ConnectionPool()
                val selector =
                    if (effectiveRoute.action == KunRouteAction.PROXY) {
                        KunFixedRouteProxySelector.fixedHttpProxy(endpoint?.httpHost, endpoint?.httpPort)
                    } else {
                        KunFixedRouteProxySelector.dead()
                    }
                builder.proxy(null)
                builder.proxyAuthenticator(liveAuthenticator)
                builder.proxySelector(selector)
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
