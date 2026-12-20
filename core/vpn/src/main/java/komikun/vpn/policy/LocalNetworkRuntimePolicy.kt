// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.policy

import com.wgtunnel.backend.exception.BackendException

/**
 * Pure Android 17 (API 37) Local Network Protection failure mapping for the userspace tunnel.
 *
 * Every decision is a total function of its inputs (host/kind, the permission state and the
 * failure/cause), so [komikun.vpn.android.WgTunnelRuntime] and
 * [komikun.vpn.tunnel.VpnTunnelManager.onRuntimeLost] share one testable truth with
 * `LocalNetworkRuntimePolicyTest`: no Android imports, no coroutines and no I/O.
 *
 * Rules:
 * - Loopback is exempt everywhere (checked first in the resolver mapping; a loopback-only
 *   endpoint never sets `requiresLocalNetwork` in the first place).
 * - Mapping only happens when the target requires local-network access AND LNP is enforced
 *   without the permission (`enforced && !granted`). A granted permission, a non-enforced
 *   API/target combination, or a loopback/public endpoint keeps the existing failure unchanged.
 * - A permission-like resolver failure (`SecurityException` or a permission-named exception in
 *   the cause chain) on a non-loopback hostname is treated conservatively as LNP when blocked,
 *   because a deferred hostname may resolve to a local literal. A generic resolver failure on a
 *   public hostname stays a normal resolution failure.
 * - Probe failures (`AttemptKind.PROBE` / `PROXY_PROBE_FAILED`) are never mapped: loopback
 *   proxy/relay/probe failures keep their existing error path.
 */
object LocalNetworkRuntimePolicy {

    /**
     * Resolver failure mapping. Loopback is exempt. When LNP is enforced without the permission,
     * a local endpoint (local literal / `.local`, or a hostname whose address is local) or a
     * permission-like [failure] for a non-loopback host maps to the typed permission failure.
     * Everything else (granted, not enforced, public endpoint with a generic failure) stays a
     * normal resolution failure.
     */
    fun resolverPermissionFailure(
        host: String,
        permission: LocalNetworkPermissionState,
        failure: Throwable? = null,
    ): Boolean {
        if (LocalNetworkPolicy.isLoopbackHost(host)) return false
        if (!LocalNetworkPolicy.isBlocked(requiresLocalNetwork = true, permission = permission)) {
            return false
        }
        if (LocalNetworkPolicy.isLocalNetworkLiteral(host) ||
            LocalNetworkPolicy.hostRequiresPreResolutionPermission(host) ||
            LocalNetworkPolicy.endpointRequiresLocalNetwork(listOf(host))
        ) {
            return true
        }
        return failure != null && isPermissionLike(failure)
    }

    /**
     * Backend start/attempt failure mapping: a local-network target with enforced-but-missing
     * permission maps to the non-retryable typed permission failure (checked before the port
     * retry mapping). Loopback/public targets (`requiresLocalNetwork = false`) and a granted or
     * non-enforced permission are unchanged.
     */
    fun backendStartPermissionFailure(
        requiresLocalNetwork: Boolean,
        permission: LocalNetworkPermissionState,
    ): Boolean = requiresLocalNetwork &&
        LocalNetworkPolicy.isBlocked(requiresLocalNetwork = true, permission = permission)

    /**
     * Attempt-loop mapping: a probe failure is never mapped to a local-network permission failure
     * (loopback proxy/relay/probe errors stay unchanged); any other attempt failure uses the
     * backend mapping.
     */
    fun attemptFailurePermissionRequired(
        requiresLocalNetwork: Boolean,
        permission: LocalNetworkPermissionState,
        probeFailure: Boolean,
    ): Boolean = !probeFailure &&
        backendStartPermissionFailure(requiresLocalNetwork, permission)

    /**
     * awaitReady/handshake/timeout mapping: a local-network target with enforced-but-missing
     * permission maps to the typed permission failure; loopback/public targets, granted
     * permission and non-enforced API/target keep the original handshake/timeout/error unchanged.
     */
    fun awaitReadyPermissionFailure(
        requiresLocalNetwork: Boolean,
        permission: LocalNetworkPermissionState,
    ): Boolean = requiresLocalNetwork &&
        LocalNetworkPolicy.isBlocked(requiresLocalNetwork = true, permission = permission)

    /**
     * Runtime-loss mapping: a local-network tunnel with enforced-but-missing permission maps to
     * the typed permission failure; otherwise the existing `TUNNEL_ERROR` path applies.
     */
    fun runtimeLossPermissionFailure(
        requiresLocalNetwork: Boolean,
        permission: LocalNetworkPermissionState,
    ): Boolean = requiresLocalNetwork &&
        LocalNetworkPolicy.isBlocked(requiresLocalNetwork = true, permission = permission)

    /**
     * True when [failure] is a [SecurityException] or its cause chain (bounded) carries a
     * permission-like name. Conservative by design: a deferred hostname may resolve local.
     */
    fun isPermissionLike(failure: Throwable): Boolean {
        var current: Throwable? = failure
        var depth = 0
        while (current != null && depth < 8) {
            if (current is SecurityException) return true
            if (current.javaClass.simpleName.contains("Permission", ignoreCase = true)) return true
            current = current.cause
            depth++
        }
        return false
    }

    /** Backend start failures that stay retryable with rotated ports (unchanged). */
    fun isRetryableStartFailure(failure: Throwable): Boolean = when (failure) {
        is BackendException.Socks5PortUnavailable,
        is BackendException.HttpPortUnavailable,
        is BackendException.ListenPortUnavailable,
        is BackendException.InternalError,
        -> true

        else -> false
    }
}
