// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.routing

import komikun.network.KunRouteInfo
import komikun.network.KunRouteScope
import komikun.vpn.tunnel.BoundTunnelLease

/**
 * The pure seam between the OkHttp routing classes ([KunRoutedClientFactory] and its
 * interceptors) and the tunnel side (the manager, via the host's provider implementation).
 *
 * Everything here is synchronous-or-suspend plain Kotlin — no Android classes — so the factory,
 * both interceptors and the WebView session manager are unit-testable on the JVM with a fake
 * gateway. The production implementation delegates to [komikun.vpn.tunnel.VpnTunnelManager].
 */
interface KunRoutingGateway {

    /**
     * Cheap, non-suspending epoch identity for [scope]'s connection isolation: 0 when the scope
     * currently routes DIRECT, a non-zero epoch when it routes PROXY or FAIL. The epoch is derived
     * ONLY from the endpoint port generation (credential rotation and profile switches keep it
     * stable; a port rotation or route-class change moves it), so cached connections never cross
     * routes or listen-port generations. Mirrors
     * [komikun.network.KunNetworkRoutingProvider.routingToken].
     */
    fun currentToken(scope: KunRouteScope): Long

    /** The route [scope] resolves to right now (DIRECT / PROXY / FAIL); never throws. */
    fun routeInfo(scope: KunRouteScope): KunRouteInfo

    /** True when the calling thread is the app's main thread (the lease path must not run there). */
    fun isMainThread(): Boolean

    /**
     * Ensures the tunnel is up for [profileId] (null = the active profile) and returns its
     * generation-bound request lease. Throws [komikun.vpn.model.VpnRouteException] for every
     * refused start (latches, missing profile, on-demand off, backoff/circuit, ...).
     */
    suspend fun acquireLease(profileId: String?): BoundTunnelLease

    /**
     * Registers a side-effect handle bound to [generation] (cancelled exactly once when that
     * generation retires; registration for a dead generation cancels [cancel] immediately).
     */
    fun registerTrackedHandle(generation: Long, cancel: () -> Unit): AutoCloseable

    /**
     * Tracks an in-flight DIRECT call. The returned [AutoCloseable] unregisters the call when it
     * finishes (body EOF/close/error, zero body, or handshake/exception); [cancel] is invoked if
     * the host decides to cancel all direct calls (routing-policy change).
     */
    fun trackDirectCall(cancel: () -> Unit): AutoCloseable
}
