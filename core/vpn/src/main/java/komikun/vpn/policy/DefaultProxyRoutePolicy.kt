// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.policy

import java.net.URI

/** A loopback relay endpoint published to the process-default proxy selector. */
data class ExtensionRelayEndpoint(
    val host: String,
    val port: Int,
)

/** Pure outcome for one unmanaged-client request in [DefaultProxyRoutePolicy]. */
sealed interface DefaultProxyRoute {
    /** Delegate to the system/previous ProxySelector (feature off, direct route, local target). */
    data object DelegateSystem : DefaultProxyRoute

    /** Route through the feature's extension relay at [host]:[port]. */
    data class Proxy(val host: String, val port: Int) : DefaultProxyRoute

    /** Fail closed: the selector returns a dead loopback HTTP proxy (never a direct fallback). */
    data object Fail : DefaultProxyRoute
}

/**
 * Pure policy for traffic from clients without an explicit routing scope (extension-created
 * `OkHttpClient()` / `OkHttpClient.Builder().build()`, `HttpURLConnection`, Jsoup, ...).
 *
 * Such clients have no source identity, so they follow the AppDefault route
 * ([RoutePolicy.resolveAppRoute]): feature off or direct → delegate to the system proxy
 * configuration; a FAIL route (e.g. armed with no active profile) → fail closed; a PROXY route
 * requires a tunnel that is UP for the active profile AND a bound extension relay endpoint —
 * otherwise it fails closed too. No function here starts a tunnel or performs I/O/DNS: until the
 * user (or an app request) brings the tunnel UP, selector-routed extension traffic fails closed.
 *
 * Loopback and local destinations (loopback literals/`localhost`, RFC1918/link-local/ULA/
 * multicast literals, `.local` hostnames) are excluded from the tunnel and delegated to the
 * system selector using the pure [LocalNetworkPolicy] classification — no DNS lookup happens.
 * This keeps the relay's own loopback endpoint, LAN source URLs and local network policy out of
 * the tunnel. Explicit per-client `.proxy(...)`, `.proxySelector(...)`, `newBuilder()` copies
 * that captured another selector, raw sockets and native libraries bypass all of this.
 */
object DefaultProxyRoutePolicy {

    /** Resolves one selector request from a snapshot of the feature state (pure, never throws). */
    fun resolve(
        uri: URI?,
        featureEnabled: Boolean,
        activeProfileId: String,
        tunnelUpForActiveProfile: Boolean,
        relayEndpoint: ExtensionRelayEndpoint?,
    ): DefaultProxyRoute {
        if (uri == null) return DefaultProxyRoute.DelegateSystem
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return DefaultProxyRoute.DelegateSystem
        val host = uri.host
        if (host.isNullOrBlank()) return DefaultProxyRoute.DelegateSystem
        if (isLocalOrLoopbackHost(host)) return DefaultProxyRoute.DelegateSystem
        return when (val decision = RoutePolicy.resolveAppRoute(featureEnabled, activeProfileId)) {
            RouteDecision.Direct -> DefaultProxyRoute.DelegateSystem
            is RouteDecision.Fail -> DefaultProxyRoute.Fail
            is RouteDecision.Proxy -> {
                if (!featureEnabled || activeProfileId.isBlank() || !tunnelUpForActiveProfile ||
                    decision.profileId != activeProfileId || relayEndpoint == null
                ) {
                    DefaultProxyRoute.Fail
                } else {
                    DefaultProxyRoute.Proxy(relayEndpoint.host, relayEndpoint.port)
                }
            }
        }
    }

    /**
     * True for destinations the tunnel must not touch: loopback, local-network literals and
     * `.local`/`localhost` hostnames. Pure host-string classification (no DNS), shared with the
     * Android Local Network Protection policy.
     */
    fun isLocalOrLoopbackHost(host: String): Boolean = when (LocalNetworkPolicy.classifyHost(host)) {
        LocalNetworkHostKind.LOOPBACK,
        LocalNetworkHostKind.LOCAL_LITERAL,
        LocalNetworkHostKind.LOCAL_SUFFIX_HOSTNAME,
        -> true

        LocalNetworkHostKind.PUBLIC_LITERAL,
        LocalNetworkHostKind.HOSTNAME,
        -> false
    }
}
