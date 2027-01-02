// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.routing

import komikun.network.KunDefaultProxySelector
import komikun.vpn.tunnel.ProxyEndpointStore
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

/**
 * A fixed, immutable [ProxySelector] bound to one configured OkHttp client generation.
 *
 * [KunRoutedClientFactory.configureClient] creates a NEW instance on every call, so every routed
 * client (source vs app-default, each scope, each routing-token/route rebuild) carries a distinct
 * selector identity. Extension helpers such as Keiyoushi's `CronetInterceptor` decide whether
 * Cronet is safe by comparing `client.proxySelector === appDefaultClient.proxySelector` (and
 * `client.proxy`, which an explicit OkHttp proxy would replace with the shared `NullProxySelector`);
 * a shared selector identity let Cronet bypass the VPN. The distinct wrapper forces the OkHttp
 * fallback.
 *
 * The decision is fixed for the selector's lifetime (never a live mutable route):
 * - [direct] delegates live to the real system selector (`KunDefaultProxySelector`'s system view),
 *   preserving system/corporate proxy behaviour while opting out of the VPN's process-default
 *   wrapper; `connectFailed` is delegated too;
 * - [fixedHttpProxy] returns exactly one HTTP proxy for the endpoint, or the dead placeholder
 *   (`127.0.0.1:1`) when the endpoint is invalid/absent;
 * - [dead] returns exactly one dead HTTP proxy (`127.0.0.1:1`) — never empty, null or NO_PROXY;
 *   `connectFailed` is a no-op for fixed/dead routes.
 */
internal class KunFixedRouteProxySelector private constructor(
    private val fixedProxies: List<Proxy>?,
    private val systemDelegate: ProxySelector?,
) : ProxySelector() {

    override fun select(uri: URI?): List<Proxy> {
        if (uri == null) {
            throw IllegalArgumentException("The URI must not be null")
        }
        val delegate = systemDelegate
        if (delegate != null) {
            return delegate.select(uri)
        }
        return fixedProxies ?: DEAD_PROXIES
    }

    override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
        systemDelegate?.connectFailed(uri, sa, ioe)
    }

    override fun toString(): String =
        if (systemDelegate != null) {
            "KunFixedRouteProxySelector(direct)"
        } else {
            "KunFixedRouteProxySelector(${fixedProxies?.firstOrNull()})"
        }

    companion object {
        private const val DEAD_PORT: Int = 1
        private const val PORT_MIN: Int = 1
        private const val PORT_MAX: Int = 65535

        private val DEAD_PROXY: Proxy =
            Proxy(Proxy.Type.HTTP, InetSocketAddress(ProxyEndpointStore.HOST, DEAD_PORT))

        private val DEAD_PROXIES: List<Proxy> = listOf(DEAD_PROXY)

        /** A fresh selector that follows the real system proxy configuration (live delegation). */
        fun direct(): KunFixedRouteProxySelector =
            KunFixedRouteProxySelector(
                fixedProxies = null,
                systemDelegate = KunDefaultProxySelector.systemProxySelector(),
            )

        /**
         * A fresh selector pinned to one HTTP proxy. An absent or invalid endpoint fails closed to
         * the dead loopback placeholder instead of selecting an invalid proxy or falling back.
         */
        fun fixedHttpProxy(host: String?, port: Int?): KunFixedRouteProxySelector {
            if (host == null || port == null || !ProxyEndpointStore.isValidLoopbackHost(host) ||
                port !in PORT_MIN..PORT_MAX
            ) {
                return dead()
            }
            return KunFixedRouteProxySelector(
                fixedProxies = listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port))),
                systemDelegate = null,
            )
        }

        /** A fresh fail-closed selector returning exactly one dead loopback HTTP proxy. */
        fun dead(): KunFixedRouteProxySelector =
            KunFixedRouteProxySelector(fixedProxies = DEAD_PROXIES, systemDelegate = null)
    }
}
