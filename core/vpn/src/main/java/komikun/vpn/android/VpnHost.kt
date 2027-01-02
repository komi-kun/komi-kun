// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.android

import android.content.Context
import android.os.Looper
import komikun.network.KunDefaultProxyDecisionProvider
import komikun.network.KunDefaultProxySelector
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
import komikun.vpn.routing.ExtensionProxyRelayManager
import komikun.vpn.routing.ExtensionProxyWiring
import komikun.vpn.routing.KunRoutedClientFactory
import komikun.vpn.routing.KunRoutingGateway
import komikun.vpn.routing.LoopbackProxyAuthenticator
import komikun.vpn.routing.RoutingTokenPolicy
import komikun.vpn.routing.WeakConnectionPoolRegistry
import komikun.vpn.routing.WebViewGlobalModeRetryPolicy
import komikun.vpn.routing.WebViewProxySessionManager
import komikun.vpn.routing.WebViewTunnelDeps
import komikun.vpn.tunnel.BoundTunnelLease
import komikun.vpn.tunnel.ProxyEndpoint
import komikun.vpn.tunnel.ProxyEndpointStore
import komikun.vpn.tunnel.VpnTunnelManager
import komikun.vpn.tunnel.VpnTunnelState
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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import tachiyomi.core.common.preference.PreferenceStore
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

    // Connection pools are tracked weakly so a live client's pool can still be evicted on a route
    // change without pinning old pools forever. The registry serializes every access under its
    // own lock and prunes cleared references (no GC-clearing iterator race).
    private val directPools = WeakConnectionPoolRegistry()
    private val tunnelPools = WeakConnectionPoolRegistry()

    private val directCallsLock = Any()
    private val directCalls = mutableSetOf<DirectCallHandle>()

    private var lastPortGeneration: Long = 0L
    private var lastLiveGeneration: Long = 0L

    private val observerJobs = mutableListOf<Job>()
    private var webViewGlobalRetryJob: Job? = null
    private val closed = AtomicBoolean(false)

    private var managerRef: VpnTunnelManager? = null
    private val runtime: WgTunnelRuntime
    val manager: VpnTunnelManager
    private val webViewProxyDriver = AndroidWebViewProxyDriver(applicationContext)
    private val webViewDeps: WebViewTunnelDeps
    private val webViewRelay: LoopbackHttpRelay
    private val webViewManager: WebViewProxySessionManager
    private val extensionRelay: LoopbackHttpRelay
    private val extensionRelayManager: ExtensionProxyRelayManager
    private val defaultProxyDecisionProvider: KunDefaultProxyDecisionProvider
    private val routingInstalled = AtomicBoolean(false)
    private val webViewGlobalModeMutex = Mutex()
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

            // WebViews are global-only: the session lease uses the app-default route (sourceId
            // null), so a per-source DIRECT setting can never make a WebView lease/route direct.
            override suspend fun acquireLease(sourceId: Long?): KunLease =
                try {
                    managerInstance.acquireSessionLease(KunSessionLeaseType.WEBVIEW, null)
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
        // Extension clients (no routing scope) get their own loopback relay, independent of the
        // WebView relay and its ProxyController override, on the same live tunnel endpoint
        // provider. It is started eagerly only while the tunnel is UP for the active profile.
        extensionRelay = LoopbackHttpRelay(
            endpointProvider = { endpointStore.currentOrNull() },
            tunnelAvailable = {
                val active = preferences.activeProfileId.get()
                active.isNotBlank() &&
                    RoutePolicy.isTunnelUpForActiveProfile(managerInstance.state.value, active)
            },
            threadNamePrefix = "komikun-extension-relay",
        )
        extensionRelayManager = ExtensionProxyRelayManager(extensionRelay)
        defaultProxyDecisionProvider = KunDefaultProxyDecisionProvider { uri ->
            extensionRelayManager.decide(uri)
        }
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
                        // Tunnel transitions re-trigger a bounded retry when global WebView
                        // activation is still in its failed state (never starts the tunnel).
                        scheduleWebViewGlobalRetryIfNeeded()
                    }
                }
        }

        // WebView routing is global-only: once applied, the loopback relay and process-wide
        // ProxyController override stay installed while the feature/global-tunneling setting is
        // enabled, so a tunnel stop/drop never stops the relay or clears the override. While the
        // tunnel is down the bound relay fails closed (502) for every WebView (app and
        // extension-created); only deactivation (feature off or WebView tunneling off) clears the
        // override and stops it. A failed activation latches FAILED and is retried with bounded
        // backoff while still enabled (app WebViews fail closed meanwhile; unmanaged extension
        // WebViews may load directly until the retry applies the override).

        // Extension-selector relay + snapshot: eager start only once the feature is enabled,
        // a profile is active and the tunnel is UP for that profile; any other transition
        // publishes a fail-closed/delegated snapshot before stopping the relay. The selector
        // provider reads the last atomic snapshot without blocking or starting the tunnel.
        observerJobs += appScope.launch {
            combine(
                preferences.enabled.changes().distinctUntilChanged(),
                preferences.activeProfileId.changes().distinctUntilChanged(),
                managerInstance.state,
            ) { enabled, activeId, state ->
                ExtensionProxyWiringState(enabled, activeId, state)
            }
                .distinctUntilChanged()
                .collect { wiring ->
                    // Re-read the stored preferences on every trigger instead of trusting the
                    // emitted value of the sibling flow: the two preference-change flows are
                    // independent asynchronous listeners, so a combine emission triggered by a
                    // tunnel-state or one-preference change can still carry a stale value for
                    // the other preference (e.g. a transient featureEnabled=false while the
                    // feature is armed, which would delegate extension traffic to the system
                    // selector instead of failing closed).
                    val state = ExtensionProxyWiring.state(
                        featureEnabled = preferences.isEnabled(),
                        activeProfileId = preferences.activeProfileId.get(),
                        tunnelState = wiring.state,
                    )
                    ExtensionProxyWiring.refreshIfActive(
                        routingInstalled = routingInstalled.get(),
                        closed = closed.get(),
                        wiring = state,
                    ) {
                        try {
                            extensionRelayManager.refresh(
                                featureEnabled = state.featureEnabled,
                                activeProfileId = state.activeProfileId,
                                tunnelUpForActiveProfile = state.tunnelUpForActiveProfile,
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                        }
                    }
                }
        }
    }

    private data class ExtensionProxyWiringState(
        val enabled: Boolean,
        val activeProfileId: String,
        val state: VpnTunnelState,
    )

    // --- Routing provider API -----------------------------------------------------------

    /** Installs this host as the process-wide routing provider and default-proxy provider (idempotent). */
    fun installRouting() {
        routingInstalled.set(true)
        KunNetworkRouting.install(this)
        KunDefaultProxySelector.install(defaultProxyDecisionProvider)
        refreshExtensionProxyRelay()
        // Restore the global WebView override/relay as early as possible at main-process startup
        // when the persisted feature + WebView tunneling are enabled. App-gated WebViews wait for
        // this to settle in the session manager; extension WebViews may be created before the
        // async apply callback completes on a cold start, and a failed apply is retried with
        // bounded backoff by scheduleWebViewGlobalRetryIfNeeded.
        appScope.launch {
            try {
                syncWebViewGlobalMode()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Removes this host as the routing provider and default-proxy provider when it is still the
     * installed one, and deactivates the extension relay so no unauthenticated loopback listener
     * outlives the selector that points at it.
     */
    fun uninstallRouting() {
        routingInstalled.set(false)
        KunNetworkRouting.uninstall(this)
        KunDefaultProxySelector.uninstall(defaultProxyDecisionProvider)
        runCatching { extensionRelayManager.deactivate() }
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
        refreshExtensionProxyRelay()
        // A routing-policy change re-triggers a bounded retry when global WebView activation is
        // still in its failed state.
        scheduleWebViewGlobalRetryIfNeeded()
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
            // Session/lease route and validity are global (app-default): sourceId is kept only
            // for per-source WebRTC mitigation / route tags, never for WebView routing.
            webViewManager.acquire(null)
        } catch (e: VpnException) {
            throw e.toKunRouteException()
        }

    override fun webViewRoute(sourceId: Long?): KunRouteInfo {
        // Global-only: every WebView (app screens, login, hidden Cloudflare, extension-created
        // unmanaged WebViews) follows the global app-default route. Per-source DIRECT never makes
        // a WebView direct.
        val decision = RoutePolicy.resolveWebViewRoute(
            featureEnabled = preferences.isEnabled(),
            activeProfileId = preferences.activeProfileId.get(),
            webViewTunneling = preferences.isWebViewTunneling(),
        )
        return routeDecisionToInfo(decision)
    }

    /**
     * Serialized sync of the global WebView mode (feature enabled AND WebView tunneling on) with
     * the session manager: enabling binds the relay and applies the process-wide override and
     * returns only after that settles (or a fail-closed state is recorded); disabling confirms
     * the clear and stops the relay. Reads the persisted preferences inside the mutex so a stale
     * concurrent caller can never overwrite a newer state.
     */
    suspend fun syncWebViewGlobalMode() {
        if (closed.get()) return
        webViewGlobalModeMutex.withLock {
            if (closed.get()) return
            val active = preferences.isEnabled() && preferences.isWebViewTunneling()
            try {
                webViewManager.setGlobalMode(active)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
            // A transient activation failure while still enabled is retried with bounded backoff;
            // a successful apply/deactivation cancels any pending retry.
            scheduleWebViewGlobalRetryIfNeeded()
        }
    }

    /**
     * Schedules one bounded retry cycle when global WebView activation is FAILED while the feature
     * and the global WebView tunneling setting remain enabled. Retries run on the host scope with
     * exponential backoff, stop when activation succeeds / the feature or setting is turned off /
     * the host closes, and only re-apply the relay/override (they never start the tunnel). An
     * already-running retry job is reused, so repeated triggers never stack loops.
     */
    private fun scheduleWebViewGlobalRetryIfNeeded() {
        val shouldRetry = WebViewGlobalModeRetryPolicy.shouldRetry(
            featureEnabled = preferences.isEnabled(),
            webViewTunneling = preferences.isWebViewTunneling(),
            closed = closed.get(),
            status = webViewManager.globalModeStatus,
        )
        if (!shouldRetry) {
            webViewGlobalRetryJob?.cancel()
            webViewGlobalRetryJob = null
            return
        }
        if (webViewGlobalRetryJob?.isActive == true) return
        webViewGlobalRetryJob = appScope.launch {
            WebViewGlobalModeRetryPolicy.retryLoop(
                shouldRetry = {
                    WebViewGlobalModeRetryPolicy.shouldRetry(
                        featureEnabled = preferences.isEnabled(),
                        webViewTunneling = preferences.isWebViewTunneling(),
                        closed = closed.get(),
                        status = webViewManager.globalModeStatus,
                    )
                },
                reconcile = { syncWebViewGlobalMode() },
            )
        }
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
        // App resume/grant refresh also re-evaluates a pending failed WebView global activation.
        scheduleWebViewGlobalRetryIfNeeded()
    }

    /** Current LNP permission state (enforced only on API 37+ and targetSdk 37+). */
    fun localNetworkPermissionState(): LocalNetworkPermissionState =
        environment.localNetworkPermissionState()

    /** Idempotent teardown: unrouting, observers, WebView driver, manager and runtime. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        webViewGlobalRetryJob?.cancel()
        webViewGlobalRetryJob = null
        uninstallRouting()
        runCatching { extensionRelayManager.close() }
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
        when (action) {
            KunRouteAction.DIRECT -> directPools.register(pool)
            KunRouteAction.PROXY, KunRouteAction.FAIL -> tunnelPools.register(pool)
        }
    }

    private fun evictPoolsInternal(registry: WeakConnectionPoolRegistry) {
        registry.evictAll { pool -> runCatching { pool.evictAll() } }
    }

    private fun evictDirectPoolsInternal() {
        evictPoolsInternal(directPools)
    }

    private fun evictTunnelPoolsInternal() {
        evictPoolsInternal(tunnelPools)
    }

    /** Re-evaluates the extension relay from the current prefs/tunnel state (non-suspending). */
    private fun refreshExtensionProxyRelay() {
        val state = ExtensionProxyWiring.state(
            featureEnabled = preferences.isEnabled(),
            activeProfileId = preferences.activeProfileId.get(),
            tunnelState = manager.state.value,
        )
        ExtensionProxyWiring.refreshIfActive(
            routingInstalled = routingInstalled.get(),
            closed = closed.get(),
            wiring = state,
        ) {
            try {
                extensionRelayManager.refresh(
                    featureEnabled = it.featureEnabled,
                    activeProfileId = it.activeProfileId,
                    tunnelUpForActiveProfile = it.tunnelUpForActiveProfile,
                )
            } catch (_: Exception) {
            }
        }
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
