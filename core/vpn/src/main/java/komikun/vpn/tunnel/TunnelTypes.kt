// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.tunnel

import komikun.network.KunLease
import komikun.vpn.config.PreparedTunnelSpec
import kotlinx.coroutines.flow.StateFlow

/** Lifecycle phase of the in-app proxy tunnel. */
enum class TunnelPhase {
    /** No tunnel; an on-demand request may start one. */
    IDLE,

    /** A start is in flight. */
    STARTING,

    /** The tunnel is up and serving the proxy endpoints. */
    UP,

    /** A stop is in flight (idle close, disconnect, system-VPN policy, profile switch, network change). */
    DRAINING,

    /** Stopped after an explicit user disconnect (latched until an explicit connect). */
    DOWN,

    /** The last start failed; details in the state's failure fields. */
    ERROR,
}

/** Observable tunnel state exposed as a StateFlow. */
data class VpnTunnelState(
    val phase: TunnelPhase = TunnelPhase.IDLE,
    val activeProfileId: String = "",
    val profileName: String? = null,
    /** Monotonic epoch; 0 when no tunnel. Every start/stop/handle is bound to one generation. */
    val generation: Long = 0L,
    val connectedAtMillis: Long? = null,
    val lastFailureCode: String? = null,
    val lastFailureMessage: String? = null,
)

/**
 * The side-effecting tunnel backend (Android: starts the wg-go userspace engine, owns the proxy
 * sockets and the notification).
 *
 * Implementations must NOT call back into [VpnTunnelManager] from `start`/`stop`; the manager
 * serializes transitions itself and a re-entrant call would deadlock.
 */
interface TunnelRuntime {
    /**
     * The loopback endpoints the running (or last-run) proxy serves; updated by the backend.
     * Null until the backend allocates its first endpoint (the store allocates lazily).
     */
    val proxyEndpoint: StateFlow<ProxyEndpoint?>

    /** Starts the tunnel for [spec]; throws on failure (the manager records ERROR + backoff). */
    suspend fun start(spec: PreparedTunnelSpec, generation: Long)

    /** Stops the tunnel of [generation]; best-effort, failures are swallowed by the manager. */
    suspend fun stop(generation: Long)

    /** Best-effort notification refresh; failures are swallowed by the manager. */
    suspend fun updateNotification(state: VpnTunnelState)
}

/** Pure environment probes the manager consults before starting (Android-backed in production). */
interface VpnEnvironment {
    /** True when an OS-level (system) VPN is currently connected. */
    fun hasSystemVpnActive(): Boolean

    /** True when some usable network (physical or otherwise) is available. */
    fun isNetworkAvailable(): Boolean
}

/**
 * A [KunLease] together with the tunnel generation it was acquired under, read under the same
 * transition serialization as the lease itself. Callers binding side effects to a generation
 * (tracked handles, proxy rebinding) must use the returned generation instead of re-reading
 * [VpnTunnelState.generation] afterwards — the state may have moved on in between.
 */
data class BoundTunnelLease(
    val lease: KunLease,
    val generation: Long,
)

/** Lease kinds tracked by the [LeaseRegistry]. */
enum class LeaseKind {
    /** Bound to one tunnel generation; invalidated when that generation retires. */
    REQUEST,

    /** App activity (WebView session, ...); survives a profile-switch retire. */
    SESSION,

    /** Keep-alive counter; never starts the tunnel. */
    KEEP_ALIVE,
}
