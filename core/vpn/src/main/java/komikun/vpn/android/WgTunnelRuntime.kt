// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.android

import android.content.Context
import com.wgtunnel.backend.Backend
import com.wgtunnel.backend.Tunnel
import com.wgtunnel.backend.TunnelBackend
import com.wgtunnel.backend.model.BackendMode
import com.wgtunnel.backend.model.ProxyConfig
import com.wgtunnel.backend.system.NetworkSnapshot
import komikun.vpn.config.ConfigProcessor
import komikun.vpn.config.PreparedTunnelSpec
import komikun.vpn.config.TunnelDnsResolution
import komikun.vpn.model.VpnConfigException
import komikun.vpn.model.VpnFailure
import komikun.vpn.model.VpnRouteException
import komikun.vpn.policy.LocalNetworkPermissionState
import komikun.vpn.policy.LocalNetworkPolicy
import komikun.vpn.policy.LocalNetworkRuntimePolicy
import komikun.vpn.tunnel.HostResolver
import komikun.vpn.tunnel.HttpProxyProbe
import komikun.vpn.tunnel.HttpProxyProbeFailure
import komikun.vpn.tunnel.HttpProxyProbeResult
import komikun.vpn.tunnel.ProxyEndpoint
import komikun.vpn.tunnel.ProxyEndpointStore
import komikun.vpn.tunnel.TunnelReadinessPolicy
import komikun.vpn.tunnel.TunnelRuntime
import komikun.vpn.tunnel.VpnTunnelState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * The [TunnelRuntime] over the WG Tunnel userspace backend, in PROXY mode: the wg-go engine
 * listens on a single authenticated loopback HTTP port ([ProxyEndpoint]) and no OS-level TUN
 * slot, VPN service or system VPN is involved at all.
 *
 * Start contract:
 * - peer endpoint hostnames are resolved BEFORE the backend starts (bounded resolver on IO,
 *   [HOST_RESOLVE_TIMEOUT_MS]) and rewritten to literal IPs so the engine never needs its own
 *   underlay bootstrap resolution;
 * - up to [MAX_START_ATTEMPTS] attempts; attempt 1 rotates the credentials, every later attempt
 *   rotates the loopback ports AND credentials ([ProxyEndpointStore.rotatePorts]); a backend port
 *   bind conflict (`Socks5PortUnavailable` / `HttpPortUnavailable` / `ListenPortUnavailable` /
 *   `InternalError`) or a failed HTTP proxy probe stops the half-started tunnel and retries with
 *   fresh ports; every retry rotates credentials as well;
 * - after a successful native start, readiness is waited for through `backend.status`
 *   ([READY_TIMEOUT_MS]): only `Up.Healthy` is ready; a handshake failure, a missing active entry
 *   or a timeout fails closed — the half-started tunnel is stopped and the start throws;
 * - a ready tunnel is then verified by the real [HttpProxyProbe] (407 + Basic challenge, then a
 *   non-407 answer with the current credentials) within [PROBE_TIMEOUT_MS]; listeners bind
 *   asynchronously, so transient probe failures are retried within the deadline; a failure retries
 *   the whole start with rotated ports and finally fails `PROXY_PROBE_FAILED`;
 * - a status observer reports an UNEXPECTED death of the ready tunnel to [onRuntimeLost] exactly
 *   once per generation (active entry missing or transport no longer `Up.Healthy`), and never
 *   while this runtime is stopping on its own.
 *
 * Stop is idempotent and bounded ([STOP_TIMEOUT_MS]); the manager may call it for an already-dead
 * generation (e.g. after [onRuntimeLost]).
 */
class WgTunnelRuntime(
    context: Context,
    private val notificationStrings: VpnNotificationStrings,
    private val store: ProxyEndpointStore,
    private val appScope: CoroutineScope,
    private val onRuntimeLost: (generation: Long) -> Unit,
    private val hostResolver: HostResolver = HostResolver.DEFAULT,
    private val httpProxyProbe: HttpProxyProbe = HttpProxyProbe(),
    /**
     * Android Local Network Protection probe shared with the manager (through
     * `AndroidVpnEnvironment`). Default is "not enforced, not granted", i.e. never gated for
     * older API/targetSdk or tests that do not wire it.
     */
    private val localNetworkPermissionState: () -> LocalNetworkPermissionState = {
        LocalNetworkPermissionState(enforced = false, granted = false)
    },
) : TunnelRuntime {

    companion object {
        /** The single tunnel slot: one active profile/tunnel at a time, fixed id. */
        const val TUNNEL_ID: Int = 1

        /** How long a started engine may take to reach `Up.Healthy`. */
        const val READY_TIMEOUT_MS: Long = 15_000L

        /** How long the HTTP proxy probe may keep retrying after the engine is healthy. */
        const val PROBE_TIMEOUT_MS: Long = 5_000L

        /** Bounded start attempts (port-conflict / probe-failure rotation). */
        const val MAX_START_ATTEMPTS: Int = 3

        /** Bound on our own stop call. */
        const val STOP_TIMEOUT_MS: Long = 5_000L

        /** Bound on peer-endpoint hostname resolution before start. */
        const val HOST_RESOLVE_TIMEOUT_MS: Long = 10_000L

        private const val READY_POLL_MS: Long = 150L
        private const val PROBE_RETRY_MS: Long = 150L
        private const val DEFAULT_TUNNEL_NAME: String = "komikun"
    }

    /** Last state the manager pushed through [updateNotification]; feeds the notification copy. */
    @Volatile
    private var tunnelState: VpnTunnelState = VpnTunnelState()

    val applicationProvider: WgApplicationProvider =
        WgApplicationProvider(context, notificationStrings, TUNNEL_ID) { tunnelState }

    private val networkMonitor = AndroidNetworkMonitor(context, appScope)

    /** Underlying-network snapshots (for the host's hostname-endpoint network-change hook). */
    val networkState: StateFlow<NetworkSnapshot?> = networkMonitor.networkState

    private val backend: Backend = TunnelBackend(appScope, applicationProvider, networkMonitor)

    // The store allocates lazily and rotates per start; the runtime is a passthrough.
    override val proxyEndpoint: StateFlow<ProxyEndpoint?> = store.endpoint

    /** The generation whose tunnel is considered ready; 0 while nothing is ready. */
    @Volatile
    private var readyGeneration: Long = 0L

    /** Set while [stop] runs: the observer must not read our own teardown as a runtime loss. */
    @Volatile
    private var stopInProgress: Boolean = false

    /** Guards "once per generation" for [onRuntimeLost]. */
    @Volatile
    private var lostNotifiedGeneration: Long = 0L

    /** Generation whose active tunnel needs local-network access; 0 when none does. */
    @Volatile
    private var localNetworkRequiredGeneration: Long = 0L

    /** Per-start resolved local-network requirement (single start at a time by manager contract). */
    @Volatile
    private var startRequiresLocalNetwork: Boolean = false

    private val closed = AtomicBoolean(false)

    private val statusObserver: Job = appScope.launch {
        backend.status.collect { status ->
            val generation = readyGeneration
            if (generation == 0L || stopInProgress || lostNotifiedGeneration == generation) {
                return@collect
            }
            val transportState = status.activeTunnels[TUNNEL_ID]?.transportState
            if (!TunnelReadinessPolicy.isReady(transportState) && !stopInProgress) {
                // The engine is gone (Up.HandshakeFailure / Down / Stopping / missing entry)
                // while we consider this generation ready: the runtime died unexpectedly. One
                // notification per generation, ever.
                lostNotifiedGeneration = generation
                readyGeneration = 0L
                runCatching { onRuntimeLost(generation) }
            }
        }
    }

    override suspend fun start(
        spec: PreparedTunnelSpec,
        generation: Long,
    ) {
        require(generation > 0) { "A tunnel generation must be positive" }
        localNetworkRequiredGeneration = 0L
        startRequiresLocalNetwork = false
        val preResolutionRequired = LocalNetworkPolicy.endpointRequiresLocalNetwork(spec)
        permissionFailureIfBlocked(preResolutionRequired)?.let { throw it }
        val resolvedSpec = resolvePeerEndpoints(spec)
        val localRequired = preResolutionRequired ||
            LocalNetworkPolicy.endpointRequiresLocalNetwork(resolvedSpec)
        permissionFailureIfBlocked(localRequired)?.let { throw it }
        localNetworkRequiredGeneration = if (localRequired) generation else 0L
        startRequiresLocalNetwork = localRequired
        var succeeded = false
        try {
            var lastKind: AttemptKind? = null
            var lastCause: Throwable? = null
            for (attempt in 1..MAX_START_ATTEMPTS) {
                // Attempt 1 rotates the credentials (allocating ports on first use); every retry
                // rotates the ports too, which also rotates credentials.
                val endpoint = if (attempt == 1) store.rotateCredentials() else store.rotatePorts()
                try {
                    startAttempt(resolvedSpec, endpoint)
                    // Re-check readiness after the probe: the engine may have died while the HTTP
                    // probe was retrying. Never publish readyGeneration for a non-healthy tunnel.
                    if (!TunnelReadinessPolicy.isReady(backend.status.value.activeTunnels[TUNNEL_ID]?.transportState)) {
                        throw VpnRouteException(
                            VpnFailure.TUNNEL_ERROR,
                            "The local tunnel stopped before becoming ready",
                        )
                    }
                    readyGeneration = generation
                    lostNotifiedGeneration = 0L
                    // Close the race with a status emission processed while readyGeneration was 0:
                    // if the tunnel is already gone, undo readiness and fail the start (the outer
                    // catch stops the backend).
                    if (!TunnelReadinessPolicy.isReady(backend.status.value.activeTunnels[TUNNEL_ID]?.transportState)) {
                        readyGeneration = 0L
                        throw VpnRouteException(
                            VpnFailure.TUNNEL_ERROR,
                            "The local tunnel stopped before becoming ready",
                        )
                    }
                    succeeded = true
                    return
                } catch (e: CancellationException) {
                    stopBackendBestEffort()
                    throw e
                } catch (e: RetryableAttemptFailure) {
                    // Never leave a half-started tunnel behind.
                    stopBackendBestEffort()
                    // A local-network target that lost/has no permission must fail with the
                    // permission failure, never as a retryable port failure. Probe failures
                    // (loopback proxy/relay/probe) stay with their existing error path.
                    if (LocalNetworkRuntimePolicy.attemptFailurePermissionRequired(
                            requiresLocalNetwork = localRequired,
                            permission = localNetworkPermissionState(),
                            probeFailure = e.kind == AttemptKind.PROBE,
                        )
                    ) {
                        throw permissionRequiredFailure()
                    }
                    lastKind = e.kind
                    lastCause = e.failureCause
                } catch (e: VpnRouteException) {
                    stopBackendBestEffort()
                    if (e.failure == VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED) throw e
                    if (LocalNetworkRuntimePolicy.attemptFailurePermissionRequired(
                            requiresLocalNetwork = localRequired,
                            permission = localNetworkPermissionState(),
                            probeFailure = e.failure == VpnFailure.PROXY_PROBE_FAILED,
                        )
                    ) {
                        throw permissionRequiredFailure()
                    }
                    throw e
                } catch (e: Exception) {
                    stopBackendBestEffort()
                    backendPermissionFailureIfBlocked(localRequired)?.let { throw it }
                    throw VpnRouteException(VpnFailure.TUNNEL_ERROR, "Tunnel start failed", e)
                }
            }
            if (LocalNetworkRuntimePolicy.attemptFailurePermissionRequired(
                    requiresLocalNetwork = localRequired,
                    permission = localNetworkPermissionState(),
                    probeFailure = lastKind == AttemptKind.PROBE,
                )
            ) {
                throw permissionRequiredFailure()
            }
            val cause = lastCause
            throw when (lastKind) {
                AttemptKind.PORT -> VpnRouteException(
                    VpnFailure.PROXY_PORT_UNAVAILABLE,
                    "Local proxy ports could not be bound",
                    cause,
                )

                AttemptKind.PROBE -> VpnRouteException(
                    VpnFailure.PROXY_PROBE_FAILED,
                    "Local proxy listener did not pass the HTTP probe",
                    cause,
                )

                AttemptKind.STALE -> VpnRouteException(
                    VpnFailure.TUNNEL_ERROR,
                    "A previous local proxy tunnel is still active",
                    cause,
                )

                null -> VpnRouteException(VpnFailure.TUNNEL_ERROR, "Tunnel start failed", cause)
            }
        } finally {
            startRequiresLocalNetwork = false
            if (!succeeded) clearLocalNetworkRequired(generation)
        }
    }

    override suspend fun stop(generation: Long) {
        clearLocalNetworkRequired(generation)
        stopInProgress = true
        try {
            withContext(NonCancellable) {
                withTimeoutOrNull(STOP_TIMEOUT_MS) {
                    // Idempotent: stopping an already-dead tunnel is a normal outcome, not an error.
                    runCatching { backend.stop(TUNNEL_ID) }
                }
            }
        } finally {
            readyGeneration = 0L
            stopInProgress = false
        }
    }

    override fun requiresLocalNetwork(generation: Long): Boolean =
        generation > 0L && localNetworkRequiredGeneration == generation

    private fun clearLocalNetworkRequired(generation: Long) {
        if (generation <= 0L || localNetworkRequiredGeneration == generation) {
            localNetworkRequiredGeneration = 0L
        }
    }

    override suspend fun updateNotification(state: VpnTunnelState) {
        tunnelState = state
        applicationProvider.emitSignal()
    }

    /** Teardown: observer off, best-effort backend stop, monitor off. Safe and idempotent. */
    suspend fun close() {
        if (!closed.compareAndSet(false, true)) return
        statusObserver.cancel()
        withContext(NonCancellable) {
            withTimeoutOrNull(STOP_TIMEOUT_MS) {
                runCatching { backend.stop(TUNNEL_ID) }
            }
        }
        readyGeneration = 0L
        localNetworkRequiredGeneration = 0L
        runCatching { networkMonitor.close() }
    }

    // --- Internals ----------------------------------------------------------------------

    private enum class AttemptKind { PORT, PROBE, STALE }

    private class RetryableAttemptFailure(
        val kind: AttemptKind,
        val failureCause: Throwable,
    ) : Exception()

    private suspend fun startAttempt(
        spec: PreparedTunnelSpec,
        endpoint: ProxyEndpoint,
    ) {
        val localRequired = startRequiresLocalNetwork
        clearStaleTunnel()
        val proxyConfig = ProxyConfig(
            // No unauthenticated SOCKS5 listener: WebView traffic goes through the app-owned
            // loopback HTTP relay, which injects the authenticated HTTP proxy credentials and
            // forwards to the authenticated listener below.
            socks5 = null,
            // Authenticated HTTP proxy: OkHttp directly, WebView through the app-owned relay.
            http = ProxyConfig.Http(
                host = endpoint.httpHost,
                port = endpoint.httpPort,
                username = endpoint.username,
                password = endpoint.password,
            ),
        )
        val mode = BackendMode.Proxy.Standard(
            config = spec.config,
            proxyConfig = proxyConfig,
        )
        val tunnel = buildTunnel(spec)
        // App-DoH DNS: the engine replaces the interface DNS with fakeDns and resolves
        // through the provider; the profile's search domains are NOT forwarded with DoH
        // (documented limitation — numeric-DNS profiles keep them).
        val tunnelDnsConfig = (spec.dns as? TunnelDnsResolution.AppDoh)?.tunnelDnsConfig
        val result = try {
            backend.start(tunnel, mode, tunnelDnsConfig)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // Engine/FGS/runtime-manager exceptions (ForegroundServiceStartNotAllowedException,
            // SecurityException, IllegalStateException, ...) are wrapped; no raw exception escapes
            // and the caller gets a bounded, secret-free VpnRouteException. A local-network target
            // without LNP permission maps to the typed permission failure, never a retryable port
            // failure or generic TUNNEL_ERROR.
            backendPermissionFailureIfBlocked(localRequired)?.let { throw it }
            throw VpnRouteException(VpnFailure.TUNNEL_ERROR, "Tunnel engine start failed", e)
        }
        val failure = result.exceptionOrNull()
        if (failure != null) {
            if (LocalNetworkRuntimePolicy.isRetryableStartFailure(failure)) {
                // Checked before the port-retry mapping: a missing LNP permission is never a
                // retryable port failure.
                backendPermissionFailureIfBlocked(localRequired)?.let { throw it }
                throw RetryableAttemptFailure(AttemptKind.PORT, failure)
            }
            backendPermissionFailureIfBlocked(localRequired)?.let { throw it }
            throw VpnRouteException(VpnFailure.TUNNEL_ERROR, "Tunnel engine start failed", failure)
        }
        val active = backend.status.value.activeTunnels[TUNNEL_ID]
        if (active == null) {
            backendPermissionFailureIfBlocked(localRequired)?.let { throw it }
            throw VpnRouteException(VpnFailure.TUNNEL_ERROR, "Tunnel engine did not start")
        }
        val activeProxy = (active.mode as? BackendMode.Proxy.Standard)?.proxyConfig
        if (activeProxy != null && activeProxy != proxyConfig) {
            // backend.start is a no-op when a tunnel with this id is already active; never mark a
            // different (stale) tunnel ready. Retry with fresh ports after stopping it.
            backendPermissionFailureIfBlocked(localRequired)?.let { throw it }
            throw RetryableAttemptFailure(
                AttemptKind.PORT,
                VpnRouteException(VpnFailure.PROXY_PORT_UNAVAILABLE, "Local proxy ports were already in use"),
            )
        }
        awaitReadyWithPermission(localRequired)
        awaitProbe(endpoint)
    }

    /**
     * Handshake failure and readiness timeout map to the typed LNP failure when the target is
     * local and permission is missing/revoked; otherwise the original error is rethrown
     * unchanged (loopback probe errors stay with [awaitProbe] and are never mapped).
     */
    private suspend fun awaitReadyWithPermission(localRequired: Boolean) {
        try {
            awaitReady()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            awaitReadyPermissionFailureIfBlocked(localRequired)?.let { throw it }
            throw e
        }
    }

    private suspend fun clearStaleTunnel() {
        if (!backend.status.value.activeTunnels.containsKey(TUNNEL_ID)) return
        stopBackendBestEffort()
        if (backend.status.value.activeTunnels.containsKey(TUNNEL_ID)) {
            throw RetryableAttemptFailure(
                AttemptKind.STALE,
                VpnRouteException(VpnFailure.TUNNEL_ERROR, "A previous local proxy tunnel is still active"),
            )
        }
    }

    private suspend fun stopBackendBestEffort() {
        withContext(NonCancellable) {
            withTimeoutOrNull(STOP_TIMEOUT_MS) {
                runCatching { backend.stop(TUNNEL_ID) }
            }
        }
    }

    /**
     * Resolves every hostname peer endpoint to a literal bootstrap address before the engine
     * starts, so the userspace backend needs no underlay DNS bootstrap of its own. Ports, peer
     * order and IPv6 brackets are preserved by [ConfigProcessor.rewritePeerEndpoints].
     */
    private suspend fun resolvePeerEndpoints(spec: PreparedTunnelSpec): PreparedTunnelSpec {
        if (!ConfigProcessor.hasHostnameEndpoints(spec.config)) return spec
        // Pre-resolution: an mDNS `.local` hostname needs local-network permission before any
        // resolver is touched. Normal hostnames are deferred to post-resolution classification.
        val preResolutionPermissionRequired = ConfigProcessor.hostnameEndpointHosts(spec.config).any {
            LocalNetworkPolicy.hostRequiresPreResolutionPermission(it)
        }
        if (preResolutionPermissionRequired && LocalNetworkPolicy.isBlocked(true, localNetworkPermissionState())) {
            throw permissionRequiredFailure()
        }
        // The failing host + cause of the resolver call, for the pure resolver mapping. Loopback
        // is exempt in LocalNetworkRuntimePolicy.resolverPermissionFailure.
        val resolverFailure = AtomicReference<Pair<String, Throwable>?>(null)
        val rewritten = try {
            withTimeoutOrNull(HOST_RESOLVE_TIMEOUT_MS) {
                runInterruptible(Dispatchers.IO) {
                    ConfigProcessor.rewritePeerEndpoints(spec.config) { host ->
                        try {
                            hostResolver.resolve(host)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            resolverFailure.set(host to e)
                            throw e
                        }
                    }
                }
            } ?: throw VpnRouteException(
                VpnFailure.ENDPOINT_RESOLUTION_FAILED,
                "Timed out resolving the peer endpoint hostname",
            )
        } catch (e: VpnConfigException) {
            val failure = resolverFailure.get()
            if (failure != null && resolverPermissionFailure(failure.first, failure.second) != null) {
                throw permissionRequiredFailure()
            }
            throw VpnRouteException(
                e.failure,
                e.message ?: "Could not resolve the peer endpoint hostname",
            )
        } catch (e: VpnRouteException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val failure = resolverFailure.get()
            if (failure != null && resolverPermissionFailure(failure.first, failure.second) != null) {
                throw permissionRequiredFailure()
            }
            throw VpnRouteException(
                VpnFailure.ENDPOINT_RESOLUTION_FAILED,
                "Could not resolve the peer endpoint hostname",
            )
        }
        return spec.copy(config = rewritten)
    }

    /**
     * Runtime mapping wrapper around [LocalNetworkRuntimePolicy.resolverPermissionFailure]:
     * loopback hosts are exempt; a local endpoint or a permission-like resolver failure for a
     * non-loopback hostname maps to the typed LNP permission failure when enforced without the
     * permission; granted/not-enforced/public-generic failures stay normal resolution failures.
     */
    private fun resolverPermissionFailure(host: String, failure: Throwable?): VpnRouteException? =
        if (LocalNetworkRuntimePolicy.resolverPermissionFailure(
                host = host,
                permission = localNetworkPermissionState(),
                failure = failure,
            )
        ) {
            permissionRequiredFailure()
        } else {
            null
        }

    private fun permissionRequiredFailure(): VpnRouteException =
        VpnRouteException(
            VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED,
            LocalNetworkPolicy.PERMISSION_REQUIRED_MESSAGE,
        )

    /** Generic local-network gate (pre/post-resolution classification) before starting. */
    private fun permissionFailureIfBlocked(localRequired: Boolean): VpnRouteException? =
        if (LocalNetworkPolicy.isBlocked(localRequired, localNetworkPermissionState())) {
            permissionRequiredFailure()
        } else {
            null
        }

    /** Backend start/attempt failure mapping through the pure runtime policy. */
    private fun backendPermissionFailureIfBlocked(localRequired: Boolean): VpnRouteException? =
        if (LocalNetworkRuntimePolicy.backendStartPermissionFailure(
                requiresLocalNetwork = localRequired,
                permission = localNetworkPermissionState(),
            )
        ) {
            permissionRequiredFailure()
        } else {
            null
        }

    /** awaitReady/handshake/timeout mapping through the pure runtime policy. */
    private fun awaitReadyPermissionFailureIfBlocked(localRequired: Boolean): VpnRouteException? =
        if (LocalNetworkRuntimePolicy.awaitReadyPermissionFailure(
                requiresLocalNetwork = localRequired,
                permission = localNetworkPermissionState(),
            )
        ) {
            permissionRequiredFailure()
        } else {
            null
        }

    private fun buildTunnel(spec: PreparedTunnelSpec): Tunnel = object : Tunnel {
        override val id: Int = TUNNEL_ID
        override val name: String = spec.profileName.ifBlank {
            spec.profileId.ifBlank { DEFAULT_TUNNEL_NAME }
        }
        override val isMetered: Boolean = false

        // The profile sanitizer strips pre/post-up directives; the userspace proxy never runs
        // shell scripts.
        override val scriptsEnabled: Boolean = false
        override val strictSplitTunnel: Boolean = false
        override val ipStrategy: Tunnel.IpStrategy =
            Tunnel.IpStrategy.PreferIpv6(recoveryEnabled = false)

        // No recovery/monitoring features: an unexpected death is reported to the manager
        // (onRuntimeLost), which owns the retry policy — the engine must not bounce on its own.
        override val features: Set<Tunnel.Feature> = emptySet()

        override fun updateState(state: Tunnel.State) {
            // The library drives state through backend.status; nothing to do here.
        }
    }

    /** Waits for `Up.Healthy`; throws (fail closed) on handshake failure, missing entry or timeout. */
    private suspend fun awaitReady() {
        val deadline = System.currentTimeMillis() + READY_TIMEOUT_MS
        while (true) {
            val active = backend.status.value.activeTunnels[TUNNEL_ID]
                ?: throw VpnRouteException(
                    VpnFailure.TUNNEL_ERROR,
                    "The tunnel engine did not register an active tunnel",
                )
            when {
                TunnelReadinessPolicy.isReady(active.transportState) -> return
                active.transportState == Tunnel.State.Up.HandshakeFailure -> throw VpnRouteException(
                    VpnFailure.TUNNEL_ERROR,
                    "The tunnel handshake failed; the endpoint is unreachable",
                )

                else -> {
                    if (System.currentTimeMillis() >= deadline) {
                        throw VpnRouteException(
                            VpnFailure.ENGINE_START_TIMEOUT,
                            "The tunnel engine did not reach UP within ${READY_TIMEOUT_MS}ms",
                        )
                    }
                    delay(READY_POLL_MS)
                }
            }
        }
    }

    /** Retries the real HTTP proxy probe until [PROBE_TIMEOUT_MS]; throws a retryable PROBE failure. */
    private suspend fun awaitProbe(endpoint: ProxyEndpoint) {
        val deadline = System.currentTimeMillis() + PROBE_TIMEOUT_MS
        while (true) {
            val result = withContext(Dispatchers.IO) {
                runCatching { httpProxyProbe.probe(endpoint) }.getOrElse {
                    HttpProxyProbeResult.Failed(
                        HttpProxyProbeFailure.IO_FAILED,
                        "The local proxy probe failed",
                    )
                }
            }
            when (result) {
                HttpProxyProbeResult.Accepted -> return
                is HttpProxyProbeResult.Failed -> {
                    val authRejected = result.reason == HttpProxyProbeFailure.AUTH_REJECTED ||
                        result.reason == HttpProxyProbeFailure.INVALID_ENDPOINT
                    if (authRejected || System.currentTimeMillis() >= deadline) {
                        throw RetryableAttemptFailure(
                            AttemptKind.PROBE,
                            VpnRouteException(
                                VpnFailure.PROXY_PROBE_FAILED,
                                "Local proxy listener did not pass the HTTP probe",
                            ),
                        )
                    }
                    delay(PROBE_RETRY_MS)
                }
            }
        }
    }

    private fun Throwable.isRetryableStartFailure(): Boolean =
        LocalNetworkRuntimePolicy.isRetryableStartFailure(this)
}
