// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.android

import android.content.Context
import android.os.Looper
import komikun.network.KunLease
import komikun.network.KunNetworkRouting
import komikun.network.KunNetworkRoutingProvider
import komikun.network.KunRouteAction
import komikun.network.KunRouteException
import komikun.network.KunRouteInfo
import komikun.network.KunRouteScope
import komikun.network.KunRouteTarget
import komikun.network.KunSessionLeaseType
import komikun.network.KunWebViewSession
import komikun.vpn.model.VpnException
import komikun.vpn.model.VpnFailure
import komikun.vpn.policy.LocalNetworkPermissionState
import komikun.vpn.policy.RouteDecision
import komikun.vpn.policy.RoutePolicy
import komikun.vpn.prefs.VpnPreferences
import komikun.vpn.profile.VpnProfileRepository
import komikun.vpn.relay.LoopbackHttpRelay
import komikun.vpn.routing.ClientRouteSnapshot
import komikun.vpn.routing.ClientRouteSnapshotPolicy
import komikun.vpn.routing.EndpointNetworkRestartPolicy
import komikun.vpn.routing.KunRoutedClientFactory
import komikun.vpn.routing.KunRoutingGateway
import komikun.vpn.routing.LoopbackProxyAuthenticator
import komikun.vpn.routing.RoutingTokenPolicy
import komikun.vpn.routing.WebViewProxySessionManager
import komikun.vpn.routing.WebViewTunnelDeps
import komikun.vpn.tunnel.BoundTunnelLease
import komikun.vpn.tunnel.ProxyEndpoint
import komikun.vpn.tunnel.ProxyEndpointStore
import komikun.vpn.tunnel.VpnTunnelManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import tachiyomi.core.common.preference.PreferenceStore
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * The Android feature host and process-wide [KunNetworkRoutingProvider] for the in-app VPN:
 * owns the profile store, preferences, tunnel runtime/manager, the single shared live loopback
 * [LoopbackProxyAuthenticator], the OkHttp client/pool routing, the WebView Option-C session
 * manager and the lifecycle observation (system-VPN, port-generation, manager-generation and
 * network-change) hooks.
 *
 * Construction is early in `App.onCreate` (main process): the [WgTunnelRuntime] constructs the
 * WG Tunnel backend, which installs `BackendRuntime` immediately and starts the underlying
 * network monitor. The app layer calls [installRouting] once after the graph exists.
 */
class VpnHost(
    context: Context,
    preferenceStore: PreferenceStore,
    notificationStrings: VpnNotificationStrings,
    private val dohProviderId: () -> Int = { -1 },
    private val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) : KunNetworkRoutingProvider, AutoCloseable {

    companion object {
        /** How long the network-change hook waits after a connectivity change before reacting. */
        const val NETWORK_CHANGE_DEBOUNCE_MS: Long = 1_500L

        private const val TEARDOWN_TIMEOUT_MS: Long = 5_000L
    }

    private val applicationContext: Context = context.applicationContext

    private val endpointStore = ProxyEndpointStore()

    val preferences: VpnPreferences = VpnPreferences(preferenceStore)

    val profiles: VpnProfileRepository = VpnProfileRepository(
        prefs = preferences,
        cipher = AndroidKeyStoreProfileCipher(),
        storage = AndroidProfileBlobStorage(applicationContext),
    )

    private val environment = AndroidVpnEnvironment(applicationContext, appScope)

    val systemVpnActive: StateFlow<Boolean> = environment.systemVpnActive

    val proxyEndpoint: StateFlow<ProxyEndpoint?> = endpointStore.endpoint

    // Exactly ONE shared live authenticator per host: every tunnel-bound client builder gets
    // this SAME object; it reads the current endpoint/credentials on every 407 challenge, so a
    // credential rotation or profile switch needs no client/source regeneration.
    private val liveProxyAuthenticator: LoopbackProxyAuthenticator =
        LoopbackProxyAuthenticator { endpointStore.currentOrNull() }

    private val _routeGeneration = MutableStateFlow(0L)
    val routeGeneration: StateFlow<Long> = _routeGeneration.asStateFlow()

    private val _sourceRouteGeneration = MutableStateFlow(0L)
    val sourceRouteGeneration: StateFlow<Long> = _sourceRouteGeneration.asStateFlow()

    private val generationCounter = AtomicLong(0L)

    private val poolLock = Any()

    // Connection pools are tracked weakly so a live client's pool can still be evicted on a route
    // change without pinning old pools forever. WeakHashMap-backed sets are avoided: their
    // iterator is not safe to use while GC clears referents (a WeakHashMap-backed set with a
    // single entry can throw NoSuchElementException from toList() when the entry is collected
    // between size() and next()). Every access runs under poolLock and prunes cleared entries.
    private val directPools = mutableListOf<WeakReference<ConnectionPool>>()
    private val tunnelPools = mutableListOf<WeakReference<ConnectionPool>>()

    private val directCallsLock = Any()
    private val directCalls = mutableSetOf<DirectCallHandle>()

    private var lastPortGeneration: Long = 0L
    private var lastLiveGeneration: Long = 0L

    private val observerJobs = mutableListOf<Job>()
    private val closed = AtomicBoolean(false)

    private var managerRef: VpnTunnelManager? = null
    private val runtime: WgTunnelRuntime
    val manager: VpnTunnelManager
    private val webViewProxyDriver = AndroidWebViewProxyDriver(applicationContext)
    private val webViewDeps: WebViewTunnelDeps
    private val webViewRelay: LoopbackHttpRelay
    private val webViewManager: WebViewProxySessionManager
    private val routingGateway: KunRoutingGateway

    init {
        runtime = WgTunnelRuntime(
            context = applicationContext,
            notificationStrings = notificationStrings,
            store = endpointStore,
            appScope = appScope,
            onRuntimeLost = { generation ->
                managerRef?.let { manager ->
                    appScope.launch { runCatching { manager.onRuntimeLost(generation) } }
                }
            },
            localNetworkPermissionState = {
                environment.localNetworkPermissionState()
            },
        )
        val managerInstance = VpnTunnelManager(
            scope = appScope,
            prefs = preferences,
            repository = profiles,
            runtime = runtime,
            environment = environment,
            dohProviderId = dohProviderId,
        )
        managerRef = managerInstance
        manager = managerInstance

        webViewDeps = object : WebViewTunnelDeps {
            override fun route(sourceId: Long?): KunRouteInfo = webViewRoute(sourceId)

            override fun endpoint(): ProxyEndpoint? = endpointStore.currentOrNull()

            override fun isTunnelUpForActiveProfile(): Boolean {
                val active = preferences.activeProfileId.get()
                return active.isNotBlank() &&
                    RoutePolicy.isTunnelUpForActiveProfile(managerInstance.state.value, active)
            }

            override suspend fun acquireLease(sourceId: Long?): KunLease =
                try {
                    managerInstance.acquireSessionLease(KunSessionLeaseType.WEBVIEW, sourceId)
                } catch (e: VpnException) {
                    throw e.toKunRouteException()
                }
        }
        webViewRelay = LoopbackHttpRelay(
            endpointProvider = { endpointStore.currentOrNull() },
            tunnelAvailable = {
                val active = preferences.activeProfileId.get()
                active.isNotBlank() &&
                    RoutePolicy.isTunnelUpForActiveProfile(managerInstance.state.value, active)
            },
        )
        webViewManager = WebViewProxySessionManager(
            driver = webViewProxyDriver,
            deps = webViewDeps,
            relay = webViewRelay,
            appScope = appScope,
        )
        routingGateway = object : KunRoutingGateway {
            override fun currentToken(scope: KunRouteScope): Long = routingToken(scope)

            override fun routeInfo(scope: KunRouteScope): KunRouteInfo = gatewayRouteInfo(scope)

            override fun isMainThread(): Boolean = Looper.myLooper() == Looper.getMainLooper()

            override suspend fun acquireLease(profileId: String?): BoundTunnelLease =
                try {
                    managerInstance.acquireTunnelLeaseWithGeneration(profileId)
                } catch (e: VpnException) {
                    throw e.toKunRouteException()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    throw KunRouteException(
                        "The tunnel lease could not be acquired",
                        VpnFailure.TUNNEL_ERROR.name,
                        e,
                    )
                }

            override fun registerTrackedHandle(generation: Long, cancel: () -> Unit): AutoCloseable =
                managerInstance.registerTrackedHandle(generation, cancel)

            override fun trackDirectCall(cancel: () -> Unit): AutoCloseable =
                registerDirectCall(cancel)
        }

        VpnRuntimeHolder.setDisconnectCallback {
            appScope.launch { runCatching { managerInstance.disconnect() } }
        }

        // System-VPN changes: manager retires a live tunnel under BLOCK policy (no auto-start).
        observerJobs += appScope.launch {
            environment.systemVpnActive
                .collect { active ->
                    try {
                        managerInstance.onSystemVpnChanged(active)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                    }
                }
        }

        // Network-change hook for hostname peer endpoints: debounced, live tunnel only.
        observerJobs += appScope.launch {
            runtime.networkState
                .map { it?.key }
                .filterNotNull()
                .distinctUntilChanged()
                .drop(1)
                .collectLatest {
                    delay(NETWORK_CHANGE_DEBOUNCE_MS)
                    onUnderlyingNetworkChanged(managerInstance)
                }
        }

        // Port rotation invalidates tunnel clients/sources (both route + source generations);
        // credential rotation and profile switches keep the port generation stable.
        observerJobs += appScope.launch {
            endpointStore.endpoint
                .map { it?.portGeneration ?: 0L }
                .distinctUntilChanged()
                .collect { portGeneration ->
                    if (portGeneration > 0L && portGeneration != lastPortGeneration) {
                        lastPortGeneration = portGeneration
                        onPortGenerationChanged()
                    }
                }
        }

        // New tunnel generation (or leaving live) evicts tunnel pools only — no source
        // regeneration, no direct-call cancellation, no route-generation bump.
        observerJobs += appScope.launch {
            managerInstance.state
                .map { state -> if (RoutePolicy.isTunnelLive(state.phase)) state.generation else 0L }
                .distinctUntilChanged()
                .collect { liveGeneration ->
                    if (liveGeneration != lastLiveGeneration) {
                        lastLiveGeneration = liveGeneration
                        evictTunnelPoolsInternal()
                    }
                }
        }

        // Tunnel stop/failure closes the WebView relay immediately (fail closed): the relay's
        // upstream listener belongs to the dead tunnel generation. The manager re-checks the
        // latest tunnel state under its lock, so a stale emission can never stop a relay that a
        // freshly UP tunnel just started.
        observerJobs += appScope.launch {
            managerInstance.state
                .map { state ->
                    val active = preferences.activeProfileId.get()
                    active.isNotBlank() &&
                        RoutePolicy.isTunnelUpForActiveProfile(state, active)
                }
                .distinctUntilChanged()
                .collect { tunnelUp ->
                    if (!tunnelUp) webViewManager.onTunnelStopped()
                }
        }
    }

    // --- Routing provider API -----------------------------------------------------------

    /** Installs this host as the process-wide routing provider (idempotent). */
    fun installRouting() {
        KunNetworkRouting.install(this)
    }

    /** Removes this host as the routing provider when it is still the installed one. */
    fun uninstallRouting() {
        KunNetworkRouting.uninstall(this)
    }

    /**
     * Called by the app controller after route-affecting user preferences change (master switch,
     * source mode, target toggles, WebView tunneling, ...): cancels in-flight direct calls, evicts
     * both direct and tunnel connection pools and bumps [routeGeneration] (and
     * [sourceRouteGeneration] when [affectsSources] is true, e.g. master/source-mode changes).
     * Profile switches and credential rotations do NOT call this.
     */
    fun notifyRoutingPolicyChanged(affectsSources: Boolean = false) {
        if (closed.get()) return
        val next = generationCounter.incrementAndGet()
        _routeGeneration.value = next
        if (affectsSources) {
            _sourceRouteGeneration.value = next
        }
        cancelAllDirectCalls()
        evictDirectPoolsInternal()
        evictTunnelPoolsInternal()
    }

    override fun configureClient(
        builder: OkHttpClient.Builder,
        scope: KunRouteScope,
    ): OkHttpClient.Builder {
        // Take ONE consistent (route, endpoint, token) snapshot and configure the client from it:
        // the factory never re-reads the gateway route/token, so a port rotation between reads can
        // never pin the old port to a new token. If the snapshot cannot settle, it is a fail-closed
        // ROUTE_CHANGED client. ensureEndpoint() is triggered on the raw (un-normalized) route so
        // gatewayRouteInfo() can still report a missing loopback port as PROXY_PORT_UNAVAILABLE.
        val snapshot = resolveClientRouteSnapshot(scope)
        return KunRoutedClientFactory.configureClient(
            builder = builder,
            scope = scope,
            gateway = routingGateway,
            endpoint = snapshot.endpoint,
            liveAuthenticator = liveProxyAuthenticator,
            onPoolCreated = { pool, action -> registerPool(pool, action) },
            route = snapshot.route,
            tokenAtConfig = snapshot.token,
        )
    }

    private fun resolveClientRouteSnapshot(scope: KunRouteScope): ClientRouteSnapshot =
        ClientRouteSnapshotPolicy.take(
            resolve = {
                val rawRoute = routeInfoForScope(scope)
                if (rawRoute.action != KunRouteAction.DIRECT && endpointStore.currentOrNull() == null) {
                    runCatching { endpointStore.ensureEndpoint() }
                }
                val route = gatewayRouteInfo(scope)
                val endpoint = if (route.action == KunRouteAction.DIRECT) null else endpointStore.currentOrNull()
                ClientRouteSnapshotPolicy.Candidate(route = route, endpoint = endpoint)
            },
            tokenFor = { route, endpoint -> tokenFor(route, endpoint) },
        )

    override fun routingToken(scope: KunRouteScope): Long =
        try {
            val route = gatewayRouteInfo(scope)
            val endpoint = endpointStore.currentOrNull()
            tokenFor(route, endpoint)
        } catch (_: Exception) {
            RoutingTokenPolicy.FAILED_ENDPOINT_TOKEN
        }

    private fun tokenFor(route: KunRouteInfo, endpoint: ProxyEndpoint?): Long =
        try {
            RoutingTokenPolicy.token(route.action, endpoint?.portGeneration)
        } catch (_: Exception) {
            RoutingTokenPolicy.FAILED_ENDPOINT_TOKEN
        }

    override fun sourceRoute(sourceId: Long): KunRouteInfo = routeDecisionToInfo(
        RoutePolicy.resolveSourceRoute(
            featureEnabled = preferences.isEnabled(),
            activeProfileId = preferences.activeProfileId.get(),
            sourceMode = preferences.sourceMode(sourceId),
        ),
    )

    override fun appRoute(): KunRouteInfo = routeDecisionToInfo(
        RoutePolicy.resolveAppRoute(
            featureEnabled = preferences.isEnabled(),
            activeProfileId = preferences.activeProfileId.get(),
        ),
    )

    override fun targetRoute(target: KunRouteTarget): KunRouteInfo = routeDecisionToInfo(
        RoutePolicy.resolveTargetRoute(
            featureEnabled = preferences.isEnabled(),
            activeProfileId = preferences.activeProfileId.get(),
            target = target,
            targetEnabled = preferences.isTargetTunnelEnabled(target),
        ),
    )

    override suspend fun acquireSessionLease(
        type: KunSessionLeaseType,
        sourceId: Long?,
    ): KunLease =
        try {
            manager.acquireSessionLease(type, sourceId)
        } catch (e: VpnException) {
            throw e.toKunRouteException()
        }

    override suspend fun acquireKeepAliveLease(
        type: KunSessionLeaseType,
        sourceId: Long?,
    ): KunLease =
        try {
            manager.acquireKeepAliveLease(type, sourceId)
        } catch (e: VpnException) {
            throw e.toKunRouteException()
        }

    override fun isTunnelRouteRequiredForSource(sourceId: Long): Boolean =
        RoutePolicy.isTunnelRouteRequiredForSource(
            featureEnabled = preferences.isEnabled(),
            activeProfileId = preferences.activeProfileId.get(),
            sourceMode = preferences.sourceMode(sourceId),
        )

    override fun isSystemVpnActive(): Boolean =
        try {
            environment.hasSystemVpnActive()
        } catch (_: Exception) {
            systemVpnActive.value
        }

    override fun isWebRtcMitigationEnabled(sourceId: Long?): Boolean =
        preferences.isWebRtcMitigationEnabled(sourceId)

    override suspend fun acquireWebViewSession(sourceId: Long?): KunWebViewSession =
        try {
            webViewManager.acquire(sourceId)
        } catch (e: VpnException) {
            throw e.toKunRouteException()
        }

    override fun webViewRoute(sourceId: Long?): KunRouteInfo {
        val enabled = preferences.isEnabled()
        val activeId = preferences.activeProfileId.get()
        val decision = if (sourceId != null) {
            RoutePolicy.resolveWebViewRoute(
                featureEnabled = enabled,
                activeProfileId = activeId,
                webViewTunneling = preferences.isWebViewTunneling(),
                sourceMode = preferences.sourceMode(sourceId),
            )
        } else {
            RoutePolicy.resolveWebViewRoute(
                featureEnabled = enabled,
                activeProfileId = activeId,
                webViewTunneling = preferences.isWebViewTunneling(),
                sourceMode = null,
            )
        }
        return routeDecisionToInfo(decision)
    }

    /**
     * Re-evaluates Android Local Network Protection for the live tunnel (app resume / returning
     * from OS settings): a revoked permission retires a local-network tunnel fail-closed to
     * ERROR; a granted permission clears a prior permission failure so the next request/connect
     * may retry immediately. Loopback/public tunnels are unaffected.
     */
    suspend fun refreshLocalNetworkPermission() {
        if (closed.get()) return
        manager.refreshLocalNetworkPermission()
    }

    /** Current LNP permission state (enforced only on API 37+ and targetSdk 37+). */
    fun localNetworkPermissionState(): LocalNetworkPermissionState =
        environment.localNetworkPermissionState()

    /** Idempotent teardown: unrouting, observers, WebView driver, manager and runtime. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        uninstallRouting()
        VpnRuntimeHolder.setDisconnectCallback(null)
        observerJobs.forEach { it.cancel() }
        observerJobs.clear()
        runCatching { environment.stop() }
        appScope.launch {
            try {
                withTimeoutOrNull(TEARDOWN_TIMEOUT_MS) { webViewManager.close() }
            } catch (_: Throwable) {
            } finally {
                // Clear the override and stop the relay before the tunnel runtime closes.
                runCatching { webViewRelay.stop() }
            }
            webViewManager.closeDriver()
            try {
                withTimeoutOrNull(TEARDOWN_TIMEOUT_MS) { manager.close() }
            } catch (_: Throwable) {
            }
            try {
                withTimeoutOrNull(TEARDOWN_TIMEOUT_MS) { runtime.close() }
            } catch (_: Throwable) {
            }
        }
    }

    // --- Internals ----------------------------------------------------------------------

    private fun routeDecisionToInfo(decision: RouteDecision): KunRouteInfo = when (decision) {
        RouteDecision.Direct -> KunRouteInfo(KunRouteAction.DIRECT)
        is RouteDecision.Proxy -> KunRouteInfo(KunRouteAction.PROXY, profileId = decision.profileId)
        is RouteDecision.Fail -> KunRouteInfo(
            action = KunRouteAction.FAIL,
            failureCode = decision.failure.name,
            failureMessage = decision.message,
        )
    }

    private fun routeInfoForScope(scope: KunRouteScope): KunRouteInfo = when (scope) {
        KunRouteScope.AppDefault -> appRoute()
        is KunRouteScope.Target -> targetRoute(scope.target)
        is KunRouteScope.Source -> {
            val id = try {
                scope.sourceId()
            } catch (_: Exception) {
                return KunRouteInfo(
                    action = KunRouteAction.FAIL,
                    failureCode = VpnFailure.ROUTE_CHANGED.name,
                    failureMessage = "Source routing id unavailable",
                )
            }
            sourceRoute(id)
        }
    }

    /**
     * Route used by the client factory/interceptors: a PROXY route whose endpoint has not been
     * allocated is reported as FAIL(PROXY_PORT_UNAVAILABLE) so it can never fall back to direct.
     */
    private fun gatewayRouteInfo(scope: KunRouteScope): KunRouteInfo {
        val info = routeInfoForScope(scope)
        if (info.action == KunRouteAction.PROXY && endpointStore.currentOrNull() == null) {
            return KunRouteInfo(
                action = KunRouteAction.FAIL,
                failureCode = VpnFailure.PROXY_PORT_UNAVAILABLE.name,
                failureMessage = "Local proxy port is unavailable",
            )
        }
        return info
    }

    private fun registerPool(
        pool: ConnectionPool,
        action: KunRouteAction,
    ) {
        synchronized(poolLock) {
            val pools = when (action) {
                KunRouteAction.DIRECT -> directPools
                KunRouteAction.PROXY, KunRouteAction.FAIL -> tunnelPools
            }
            pools.removeAll { it.get() == null }
            pools += WeakReference(pool)
        }
    }

    private fun evictPoolsInternal(pools: MutableList<WeakReference<ConnectionPool>>) {
        val snapshot = synchronized(poolLock) {
            val live = pools.mapNotNull { it.get() }
            pools.removeAll { it.get() == null }
            live
        }
        snapshot.forEach { runCatching { it.evictAll() } }
    }

    private fun evictDirectPoolsInternal() {
        evictPoolsInternal(directPools)
    }

    private fun evictTunnelPoolsInternal() {
        evictPoolsInternal(tunnelPools)
    }

    private fun onPortGenerationChanged() {
        val next = generationCounter.incrementAndGet()
        _routeGeneration.value = next
        _sourceRouteGeneration.value = next
        // Direct clients do not use the loopback ports; only tunnel pools are evicted and
        // direct calls are left to finish.
        evictTunnelPoolsInternal()
    }

    private fun registerDirectCall(cancel: () -> Unit): AutoCloseable {
        val handle = DirectCallHandle(cancel)
        synchronized(directCallsLock) { directCalls += handle }
        return AutoCloseable {
            synchronized(directCallsLock) { directCalls.remove(handle) }
        }
    }

    private fun cancelAllDirectCalls() {
        val snapshot = synchronized(directCallsLock) {
            directCalls.toList().also { directCalls.clear() }
        }
        snapshot.forEach { runCatching { it.cancel() } }
    }

    private suspend fun onUnderlyingNetworkChanged(managerInstance: VpnTunnelManager) {
        if (closed.get()) return
        val enabled = preferences.isEnabled()
        val latched = preferences.isUserDisconnectedLatched()
        val phase = managerInstance.state.value.phase
        if (!RoutePolicy.isTunnelLive(phase) || !enabled || latched) return
        val activeId = preferences.activeProfileId.get()
        if (activeId.isBlank()) return
        val spec = try {
            profiles.loadPreparedConfig(
                activeId,
                preferences.dnsOverride.get(),
                preferences.mtuOverride(),
                dohProviderId(),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return
        }
        val livePhase = managerInstance.state.value.phase
        if (!EndpointNetworkRestartPolicy.shouldRestart(spec.config, livePhase, enabled, latched)) return
        try {
            managerInstance.onNetworkChanged()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    private fun VpnException.toKunRouteException(): KunRouteException =
        KunRouteException(message ?: failure.name, failure.name, this)

    private class DirectCallHandle(val cancel: () -> Unit)
}
