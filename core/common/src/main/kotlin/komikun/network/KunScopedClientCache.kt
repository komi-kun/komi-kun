// SPDX-License-Identifier: Apache-2.0
// Generation-aware OkHttp client cache for the in-app VPN routing seam (`komikun.network`).
//
// Every app-owned OkHttp client is configured once for the route/epoch its [KunRouteScope]
// resolved to at build time (`KunRoutedClientFactory.configureClient` fixes the proxy, pool and
// token-checking interceptor). When the route or endpoint generation changes, the existing client
// fails closed with ROUTE_CHANGED; the remediation is to rebuild it. This cache owns that rebuild:
// `builderFactory` describes the client's features (cache, timeouts, interceptors), and [get]
// re-runs it — then applies `KunNetworkRouting.scopeClient` as the last step — whenever
// `routingToken(scope)` moves. Clients within one generation are reused, including their
// connection pool and dispatcher.
//
// This file is part of the GPL-free seam: it depends only on OkHttp and the seam itself.
package komikun.network

import okhttp3.OkHttpClient

/**
 * Thread-safe, generation-aware cache of one [OkHttpClient] for [scope].
 *
 * [builderFactory] must return an *unscoped* builder (features/interceptors only); [get] applies
 * [KunNetworkRouting.scopeClient] before building, so a build made while no routing provider is
 * installed is an ordinary untouched client (token 0) and a provider installed later still forces
 * a rebuild on the next [get]. A failure while building (factory, scope hook or `build()`)
 * propagates and leaves the cache untouched — no broken client is ever stored.
 */
class KunScopedClientCache(
    private val scope: KunRouteScope,
    private val builderFactory: () -> OkHttpClient.Builder,
) {

    private class Entry(val token: Long, val client: OkHttpClient)

    private val lock = Any()

    @Volatile
    private var entry: Entry? = null

    /** Returns this generation's client, rebuilding it when the routing token changed. */
    fun get(): OkHttpClient {
        var attempt = 0
        while (true) {
            attempt++
            val tokenBefore = KunNetworkRouting.routingToken(scope)
            entry?.takeIf { it.token == tokenBefore }?.let { return it.client }
            val result = synchronized(lock) {
                entry?.takeIf { it.token == tokenBefore }?.let { return it.client }
                val builder = builderFactory()
                val built = KunNetworkRouting.scopeClient(builder, scope).build()
                // Re-read after building: the route/token may have moved while the provider
                // configured the client. Only a build that matches its starting token is
                // cached; otherwise discard it and retry a bounded number of times.
                val tokenAfter = KunNetworkRouting.routingToken(scope)
                if (tokenAfter == tokenBefore) {
                    entry = Entry(tokenAfter, built)
                    BuildResult.Cached(built)
                } else {
                    BuildResult.Unstable(built)
                }
            }
            when (result) {
                is BuildResult.Cached -> return result.client
                is BuildResult.Unstable -> if (attempt >= MAX_BUILD_ATTEMPTS) return result.client
            }
        }
    }

    private sealed interface BuildResult {
        class Cached(val client: OkHttpClient) : BuildResult
        class Unstable(val client: OkHttpClient) : BuildResult
    }

    private companion object {
        const val MAX_BUILD_ATTEMPTS = 3
    }

    /** Drops the cached client so the next [get] rebuilds it even if the token is unchanged. */
    fun invalidate() {
        synchronized(lock) {
            entry = null
        }
    }
}
