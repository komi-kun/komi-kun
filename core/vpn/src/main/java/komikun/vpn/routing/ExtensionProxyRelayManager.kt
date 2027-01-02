// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.routing

import komikun.network.KunDefaultProxyDecision
import komikun.vpn.policy.DefaultProxyRoute
import komikun.vpn.policy.DefaultProxyRoutePolicy
import komikun.vpn.policy.ExtensionRelayEndpoint
import komikun.vpn.tunnel.ProxyEndpointStore
import java.net.URI
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * One atomic snapshot of the extension-selector state, published together with its relay
 * endpoint and [generation]. Only a snapshot whose tunnel is UP for the active profile may carry
 * a non-null [relayEndpoint]; every other snapshot has no endpoint and therefore resolves to
 * delegate/fail closed.
 */
data class ExtensionProxySnapshot(
    val generation: Long = 0L,
    val featureEnabled: Boolean = false,
    val activeProfileId: String = "",
    val tunnelUpForActiveProfile: Boolean = false,
    val relayEndpoint: ExtensionRelayEndpoint? = null,
)

/**
 * Owns the feature's extension HTTP relay lifecycle (a dedicated [WebViewProxyRelay] instance,
 * separate from the WebView relay and its ProxyController override) and publishes the atomic
 * [ExtensionProxySnapshot] the process-default proxy selector reads without blocking.
 *
 * Lifecycle:
 * - Eager start only when the feature is enabled, a profile is active and the tunnel is UP for
 *   that profile (the caller passes the already-computed state); the relay bound endpoint is
 *   then published together with a fresh snapshot generation. Repeated refreshes while ready
 *   keep the relay running (no restart: credential rotation and port rotation are handled by the
 *   relay's live endpoint provider per connection).
 * - Leaving ready (tunnel stop/fail/leave-UP, feature disable, no active profile, profile
 *   change) publishes the next fail-closed/delegated snapshot BEFORE stopping the relay, so no
 *   new selector decision can observe an endpoint whose listener is going away.
 * - A relay bind failure keeps the relay stopped and publishes a snapshot with no endpoint:
 *   the selector then returns the dead loopback proxy (fail closed). No tunnel teardown happens.
 * - [close]/[deactivate] publish the delegated snapshot before stopping the relay. The manager
 *   never starts, stops or leases the tunnel; a listening relay alone does not keep the tunnel
 *   alive (the tunnel's idle close is unaffected), and active relay connections are closed when
 *   the relay stops on tunnel/feature/profile changes.
 *
 * Concurrency: every lifecycle mutation is serialized on one lock; readers of [snapshot] and
 * [decide] are lock-free over one volatile [AtomicReference].
 */
class ExtensionProxyRelayManager(
    private val relay: WebViewProxyRelay,
) {
    private val lock = Any()
    private val generation = AtomicLong(0L)
    private val snapshotRef = AtomicReference(ExtensionProxySnapshot())
    private var closed: Boolean = false

    /** The current atomic snapshot (lock-free). */
    fun snapshot(): ExtensionProxySnapshot = snapshotRef.get()

    /**
     * Cheap non-blocking selector decision from the current snapshot. Called on arbitrary client
     * threads by [komikun.network.KunDefaultProxySelector]; performs no I/O, DNS or locking.
     */
    fun decide(uri: URI): KunDefaultProxyDecision {
        val snapshot = snapshotRef.get()
        val route = DefaultProxyRoutePolicy.resolve(
            uri = uri,
            featureEnabled = snapshot.featureEnabled,
            activeProfileId = snapshot.activeProfileId,
            tunnelUpForActiveProfile = snapshot.tunnelUpForActiveProfile,
            relayEndpoint = snapshot.relayEndpoint,
        )
        return when (route) {
            DefaultProxyRoute.DelegateSystem -> KunDefaultProxyDecision.DelegateSystem
            is DefaultProxyRoute.Proxy -> KunDefaultProxyDecision.Proxy(route.host, route.port)
            DefaultProxyRoute.Fail -> KunDefaultProxyDecision.Fail
        }
    }

    /**
     * Re-evaluates the extension relay for the current feature/profile/tunnel state. [tunnelUp]
     * must already include "feature enabled + non-blank active profile + tunnel UP serving that
     * profile"; this method never inspects the tunnel itself.
     */
    fun refresh(
        featureEnabled: Boolean,
        activeProfileId: String,
        tunnelUpForActiveProfile: Boolean,
    ) {
        synchronized(lock) {
            if (closed) return
            val ready = featureEnabled && activeProfileId.isNotBlank() && tunnelUpForActiveProfile
            if (!ready) {
                publishLocked(
                    featureEnabled = featureEnabled,
                    activeProfileId = activeProfileId,
                    tunnelUpForActiveProfile = tunnelUpForActiveProfile,
                    endpoint = null,
                )
                stopRelay()
                return
            }
            val endpoint = relay.endpoint ?: try {
                relay.start()
            } catch (_: Throwable) {
                null
            }
            if (endpoint == null || !isValidEndpoint(endpoint)) {
                publishLocked(
                    featureEnabled = featureEnabled,
                    activeProfileId = activeProfileId,
                    tunnelUpForActiveProfile = tunnelUpForActiveProfile,
                    endpoint = null,
                )
                if (endpoint != null) stopRelay()
                return
            }
            publishLocked(
                featureEnabled = featureEnabled,
                activeProfileId = activeProfileId,
                tunnelUpForActiveProfile = true,
                endpoint = ExtensionRelayEndpoint(endpoint.host, endpoint.port),
            )
        }
    }

    /** Publishes the delegated (no-relay) snapshot and stops the relay; re-installable. */
    fun deactivate() {
        synchronized(lock) {
            publishLocked(
                featureEnabled = false,
                activeProfileId = "",
                tunnelUpForActiveProfile = false,
                endpoint = null,
            )
            stopRelay()
        }
    }

    /** Permanently deactivates the manager (idempotent): delegated snapshot first, then stop. */
    fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            publishLocked(
                featureEnabled = false,
                activeProfileId = "",
                tunnelUpForActiveProfile = false,
                endpoint = null,
            )
            stopRelay()
        }
    }

    private fun publishLocked(
        featureEnabled: Boolean,
        activeProfileId: String,
        tunnelUpForActiveProfile: Boolean,
        endpoint: ExtensionRelayEndpoint?,
    ) {
        val current = snapshotRef.get()
        if (current.featureEnabled == featureEnabled &&
            current.activeProfileId == activeProfileId &&
            current.tunnelUpForActiveProfile == tunnelUpForActiveProfile &&
            current.relayEndpoint == endpoint
        ) {
            return
        }
        snapshotRef.set(
            ExtensionProxySnapshot(
                generation = generation.incrementAndGet(),
                featureEnabled = featureEnabled,
                activeProfileId = activeProfileId,
                tunnelUpForActiveProfile = tunnelUpForActiveProfile,
                relayEndpoint = endpoint,
            ),
        )
    }

    private fun stopRelay() {
        runCatching { relay.stop() }
    }

    private fun isValidEndpoint(endpoint: WebViewRelayEndpoint): Boolean =
        ProxyEndpointStore.isValidLoopbackHost(endpoint.host) &&
            endpoint.port in ProxyEndpointStore.PORT_MIN..ProxyEndpointStore.PORT_MAX
}
