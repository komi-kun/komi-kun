// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.routing

import komikun.network.KunLease
import komikun.network.KunRouteAction
import komikun.network.KunRouteException
import komikun.network.KunRouteInfo
import komikun.network.KunWebViewSession
import komikun.vpn.model.VpnException
import komikun.vpn.model.VpnFailure
import komikun.vpn.tunnel.ProxyEndpoint
import komikun.vpn.tunnel.ProxyEndpointStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/** Platform proxy-override driver (Android: `ProxyController` over WebView's HTTP proxy override). */
interface WebViewProxyDriver {
    fun isSupported(): Boolean

    suspend fun setProxy(host: String, port: Int)

    suspend fun clearProxy()

    /**
     * Whether the platform override is currently installed for `[host]:[port]`, i.e. the VPN
     * driver's last set is still what the shared coordinator (and therefore `ProxyController`)
     * actually has applied. Used to verify/re-apply instead of trusting a cached boolean.
     */
    fun isProxyActive(host: String, port: Int): Boolean = false

    fun close() {}
}

/** A bound loopback HTTP relay endpoint the WebView proxy override points at. */
data class WebViewRelayEndpoint(
    val host: String,
    val port: Int,
)

/**
 * The app-owned loopback HTTP relay that injects the tunnel's authenticated HTTP proxy
 * credentials for WebView traffic. [start] binds loopback on an ephemeral port (idempotent while
 * running); [stop] closes the listener and every active connection immediately (idempotent).
 */
interface WebViewProxyRelay {
    /** Binds the loopback listener (or returns the already running one) and returns its endpoint. */
    fun start(): WebViewRelayEndpoint

    /** Stops the listener and closes every active client/upstream connection. */
    fun stop()

    /** The currently bound endpoint, or null while stopped. */
    val endpoint: WebViewRelayEndpoint?
}

/** Raised by a [WebViewProxyDriver] implementation; the manager maps every failure to WEBVIEW_PROXY_FAILED. */
class WebViewProxyDriverException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * Global WebView proxy mode state, exposed for activation retry/reconcile callers:
 * [INACTIVE] = deactivated (direct mode), [ACTIVE] = relay bound and override applied,
 * [FAILED] = activation failed / uncertain (fail-closed until a later successful apply, or a
 * confirmed clear when deactivating/direct).
 */
enum class WebViewGlobalModeStatus { INACTIVE, ACTIVE, FAILED }

/** Pure seam the WebView session manager consults for routes/endpoint/lease. */
interface WebViewTunnelDeps {
    fun route(sourceId: Long?): KunRouteInfo

    fun endpoint(): ProxyEndpoint?

    fun isTunnelUpForActiveProfile(): Boolean

    suspend fun acquireLease(sourceId: Long?): KunLease
}

/**
 * Pure global-only WebView session manager: stock WebView + androidx `PROXY_OVERRIDE` pointed at
 * the app-owned loopback HTTP relay ([WebViewProxyRelay]), which injects the tunnel HTTP proxy
 * credentials — no WebView fork, no unauthenticated SOCKS listener.
 *
 * Why global-only: AndroidX WebKit's process-wide `ProxyController` override is global and extensions create plain
 * `WebView(context)` instances the app cannot gate. While the feature is enabled and the global
 * WebView tunneling setting is on, **all** WebViews in the process (app screens, login screens,
 * the hidden Cloudflare challenge and extension-created WebViews) share the same global route.
 * Per-source `DIRECT` is OkHttp-only for WebViews.
 *
 * Lifecycle:
 * - **Global mode** ([setGlobalMode]): while active (after a successful apply), the relay is
 *   bound and the process-wide override is installed once for the WHOLE enabled period and kept
 *   stable until global mode is deactivated. Before the tunnel is UP / with no active profile /
 *   while the tunnel is down the relay stays bound and fails closed (502; no direct fallback, no
 *   implicit direct rule, never a dead port another local app could claim). Tunnel stop does not
 *   stop the relay or clear the override; only deactivation (feature off or WebView tunneling
 *   off) clears the override (confirming the clear) and stops the relay. Apply/clear failure
 *   stays fail-closed: a failed apply records the uncertain override state and marks direct
 *   unsafe until a confirmed clear; the manager reports `FAILED` via [globalModeStatus] so the
 *   host can retry activation with bounded backoff while the feature stays enabled.
 * - **App WebView sessions** ([acquire]): still acquire a `WEBVIEW` session lease (keeps the
 *   tunnel alive / starts it on demand for app WebViews), validate against the global route,
 *   tunnel UP for the active profile and global override readiness, and release only that lease
 *   on close. Closing the last app session never stops the global relay or clears the override.
 * - **Extension WebViews** cannot be gated and hold no session/lease: they simply follow the
 *   already-installed global override. While the tunnel is down they fail closed through the
 *   bound relay's 502 (they never start the tunnel); retry becomes possible after an explicit
 *   connect or an on-demand app request brings the tunnel UP.
 * - **Direct mode** (global mode inactive: feature off or WebView tunneling off): the legacy
 *   direct path works. A direct session is only opened when the VPN override is confirmed
 *   cleared; if the override state is active/uncertain the manager drives a bounded clear first
 *   (failing closed `WEBVIEW_PROXY_FAILED` when it cannot be confirmed). Multiple direct sessions
 *   are allowed. The manager never clears the upstream direct-align owner's override (the shared
 *   coordinator owns that precedence).
 * - **FAIL route**: throws the route's failure without touching driver/relay/lease.
 * - **Opposite-route conflicts** only exist while transitioning between global inactive (direct
 *   WebViews) and global active (proxy): a bounded [busyWaitMillis] wait then typed
 *   `WEBVIEW_BUSY`; the route is never silently changed.
 *
 * Concurrency: [operationLock] serializes every driver operation, global-mode transition and
 * session transition, including [close]; [close] marks the manager closed and tears down under
 * the lock. Session [KunWebViewSession.close] is synchronous: it only removes the session (and
 * closes its lease) under [stateLock], so it never blocks. A global-mode activation or acquire
 * waits behind any in-flight apply/clear, so no WebView is created/loaded while the override is
 * still pending. A monotonic captured endpoint port generation invalidates stale proxy sessions
 * when the tunnel endpoint rotates (the relay itself stays bound on the same port).
 */
class WebViewProxySessionManager(
    private val driver: WebViewProxyDriver,
    private val deps: WebViewTunnelDeps,
    private val relay: WebViewProxyRelay,
    private val appScope: CoroutineScope,
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MS,
    private val busyWaitMillis: Long = DEFAULT_BUSY_WAIT_MS,
) {

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 5_000L
        const val DEFAULT_BUSY_WAIT_MS: Long = 2_000L
    }

    private val stateLock = Any()
    private val operationLock = Mutex()
    private var sessionChangeSignal = CompletableDeferred<Unit>()

    private val proxySessions = mutableSetOf<ProxySession>()
    private val directSessions = mutableSetOf<DirectSession>()

    private var globalState: WebViewGlobalModeStatus = WebViewGlobalModeStatus.INACTIVE
    private var overrideActive: Boolean = false
    private var overrideClearFailed: Boolean = false
    private var relayEndpoint: WebViewRelayEndpoint? = null
    private val closed = AtomicBoolean(false)

    /** Current global proxy-mode state (for retry/reconcile callers, e.g. activation retry). */
    val globalModeStatus: WebViewGlobalModeStatus
        get() = synchronized(stateLock) { globalState }

    // `appScope` is kept for API compatibility with callers/tests; session cleanup no longer
    // schedules asynchronous work (closing an app session never tears down the global relay).
    @Suppress("unused")
    private val unusedScope = appScope

    /**
     * Activates/deactivates global WebView routing. While active the process-wide override is
     * applied to the bound loopback relay and stays installed for the whole enabled period
     * (including while the tunnel is down / no profile is active, where the relay fails closed).
     * Enabling returns only after the relay is bound and the override applied (or records a
     * fail-closed state on unsupported/apply failure); disabling confirms the clear and stops the
     * relay (a failed clear keeps direct WebViews blocked until a later confirmed clear).
     */
    suspend fun setGlobalMode(active: Boolean) {
        operationLock.withLock {
            if (closed.get()) return
            if (active) {
                ensureGlobalModeActiveLocked()
            } else {
                deactivateGlobalModeLocked()
            }
        }
    }

    /**
     * Opens a WebView session for [sourceId] (null = the app-wide WebView route; the route itself
     * is global and ignores the source). Fails closed ([KunRouteException]) for FAIL routes, busy
     * conflicts, unsupported engines, missing endpoints and driver apply/clear failures. Acquiring
     * a PROXY session holds a session lease until [KunWebViewSession.close]; closing it never
     * stops the global relay or clears the override.
     */
    suspend fun acquire(sourceId: Long?): KunWebViewSession = operationLock.withLock {
        if (closed.get()) throw closedFailure()
        acquireLocked(sourceId)
    }

    /** Clears the override (confirmed where possible) and stops the relay. Idempotent; does not close the driver (call [closeDriver]). */
    suspend fun close() {
        if (!closed.compareAndSet(false, true)) return
        operationLock.withLock {
            val proxies = synchronized(stateLock) { proxySessions.toList() }
            val directs = synchronized(stateLock) { directSessions.toList() }
            proxies.forEach { it.close() }
            directs.forEach { it.close() }
            deactivateGlobalModeLocked()
            synchronized(stateLock) { stopRelayLocked() }
        }
    }

    fun closeDriver() {
        runCatching { driver.close() }
    }

    // --- Internals ----------------------------------------------------------------------

    private suspend fun acquireLocked(sourceId: Long?): KunWebViewSession {
        val route = deps.route(sourceId)
        return when (route.action) {
            KunRouteAction.FAIL -> throw failureFor(route)
            KunRouteAction.DIRECT -> acquireDirectLocked(sourceId)
            KunRouteAction.PROXY -> acquireProxyLocked(sourceId)
        }
    }

    /**
     * Ensures global mode is active: the relay is bound on one stable loopback port and the
     * process-wide override is applied/verified against it. Records a fail-closed state on any
     * failure and returns false (the caller fails closed). Never requires the tunnel to be up —
     * the relay itself returns 502 while the tunnel is unavailable.
     */
    private suspend fun ensureGlobalModeActiveLocked(): Boolean {
        if (!safeIsSupported()) {
            synchronized(stateLock) {
                // The platform override may have been installed by a previous activation: never
                // erase that uncertainty (an unconfirmed clear keeps direct WebViews blocked).
                val hadOverride = overrideMayExistLocked()
                stopRelayLocked()
                overrideActive = false
                overrideClearFailed = hadOverride
                globalState = WebViewGlobalModeStatus.FAILED
            }
            return false
        }
        val current = synchronized(stateLock) {
            if (globalState == WebViewGlobalModeStatus.ACTIVE && overrideActive && relayEndpoint != null) {
                relayEndpoint
            } else {
                null
            }
        }
        if (current != null && driverIsActive(current)) {
            return true
        }
        val started = synchronized(stateLock) {
            val hadOverride = overrideMayExistLocked()
            val bound = try {
                relay.endpoint ?: relay.start()
            } catch (_: Throwable) {
                null
            }
            if (bound == null || !isValidRelayEndpoint(bound)) {
                stopRelayLocked()
                overrideActive = false
                // Preserve a prior active/uncertain override: only a confirmed clear resolves it.
                overrideClearFailed = hadOverride
                globalState = WebViewGlobalModeStatus.FAILED
                null
            } else {
                relayEndpoint = bound
                bound
            }
        }
        if (started == null) return false
        return applyGlobalOverrideLocked(started)
    }

    /**
     * True when a platform override may currently be installed (or its clear is unconfirmed).
     * Computed before any state mutation so a failure path can never drop the clear-required
     * state without a confirmed clear.
     */
    private fun overrideMayExistLocked(): Boolean =
        overrideActive ||
            overrideClearFailed ||
            relayEndpoint != null ||
            globalState == WebViewGlobalModeStatus.ACTIVE

    private suspend fun applyGlobalOverrideLocked(endpoint: WebViewRelayEndpoint): Boolean {
        val ok = try {
            val completed = withTimeoutOrNull(timeoutMillis) {
                driver.setProxy(endpoint.host, endpoint.port)
                true
            }
            completed == true
        } catch (e: CancellationException) {
            // Cancelled mid-apply: stop the relay and record the conservative clear-required
            // state before propagating cancellation.
            synchronized(stateLock) {
                stopRelayLocked()
                overrideActive = false
                overrideClearFailed = true
                globalState = WebViewGlobalModeStatus.FAILED
            }
            throw e
        } catch (_: Throwable) {
            false
        }
        return synchronized(stateLock) {
            if (ok && relayEndpoint == endpoint) {
                overrideActive = true
                overrideClearFailed = false
                globalState = WebViewGlobalModeStatus.ACTIVE
                true
            } else {
                // Apply failed, timed out, was cancelled or the relay moved underneath: stop the
                // relay and require a confirmed clear before any direct session can open.
                stopRelayLocked()
                overrideActive = false
                overrideClearFailed = true
                globalState = WebViewGlobalModeStatus.FAILED
                false
            }
        }
    }

    /**
     * Deactivates global mode. When any platform override may exist (active, uncertain or
     * clear-required, including a prior FAILED state reached from an active override) a
     * confirmed clear is required: the state only becomes INACTIVE after that clear succeeds;
     * otherwise it stays FAILED with the uncertain flags set so direct sessions remain blocked.
     * Returns true only when the override is confirmed cleared (or none could exist).
     */
    private suspend fun deactivateGlobalModeLocked(): Boolean {
        val hadOverride = synchronized(stateLock) { overrideMayExistLocked() }
        if (hadOverride) {
            // clearOverrideLocked stops the relay and records a conservative still-blocking state
            // when the clear cannot be confirmed.
            val cleared = clearOverrideLocked()
            synchronized(stateLock) {
                globalState = if (cleared) {
                    WebViewGlobalModeStatus.INACTIVE
                } else {
                    WebViewGlobalModeStatus.FAILED
                }
            }
            return cleared
        }
        synchronized(stateLock) {
            stopRelayLocked()
            globalState = WebViewGlobalModeStatus.INACTIVE
        }
        return true
    }

    private suspend fun acquireDirectLocked(sourceId: Long?): KunWebViewSession {
        if (!awaitOppositeSessionsLocked { proxySessions.isNotEmpty() }) {
            throw KunRouteException(
                "Close the tunneled WebView before opening a direct one",
                VpnFailure.WEBVIEW_BUSY.name,
            )
        }
        // A wait (or a clear) suspends: verify the route still wants DIRECT before opening.
        val routeNow = deps.route(sourceId)
        if (routeNow.action != KunRouteAction.DIRECT) throw failureFor(routeNow)
        val needsClear = synchronized(stateLock) {
            overrideActive ||
                overrideClearFailed ||
                relayEndpoint != null ||
                globalState == WebViewGlobalModeStatus.ACTIVE ||
                globalState == WebViewGlobalModeStatus.FAILED
        }
        if (needsClear) {
            if (!clearOverrideLocked()) {
                throw KunRouteException(
                    "The WebView proxy override could not be cleared",
                    VpnFailure.WEBVIEW_PROXY_FAILED.name,
                )
            }
            synchronized(stateLock) {
                if (!overrideActive && !overrideClearFailed && relayEndpoint == null) {
                    globalState = WebViewGlobalModeStatus.INACTIVE
                }
            }
            // A clear suspends: verify the route still wants DIRECT before opening the session.
            val routeAfterClear = deps.route(sourceId)
            if (routeAfterClear.action != KunRouteAction.DIRECT) throw failureFor(routeAfterClear)
        }
        val session = DirectSession(sourceId)
        val accepted = synchronized(stateLock) {
            if (closed.get()) {
                false
            } else {
                directSessions += session
                true
            }
        }
        if (!accepted) throw closedFailure()
        return session
    }

    private suspend fun acquireProxyLocked(sourceId: Long?): KunWebViewSession {
        if (!safeIsSupported()) {
            throw KunRouteException(
                "WebView proxy override is not supported on this WebView version",
                VpnFailure.WEBVIEW_PROXY_UNAVAILABLE.name,
            )
        }
        if (!awaitOppositeSessionsLocked { directSessions.isNotEmpty() }) {
            throw KunRouteException(
                "Close the direct WebView before opening a tunneled one",
                VpnFailure.WEBVIEW_BUSY.name,
            )
        }
        val lease = try {
            deps.acquireLease(sourceId)
        } catch (e: KunRouteException) {
            throw e
        } catch (e: VpnException) {
            throw KunRouteException(e.message ?: e.failure.name, e.failure.name, e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw KunRouteException(
                "The WebView tunnel session lease could not be acquired",
                VpnFailure.TUNNEL_ERROR.name,
                e,
            )
        }
        var handedOff = false
        var reservedSession: ProxySession? = null
        try {
            if (closed.get()) throw closedFailure()
            val routeNow = deps.route(sourceId)
            if (routeNow.action != KunRouteAction.PROXY) throw failureFor(routeNow)
            if (synchronized(stateLock) { directSessions.isNotEmpty() }) {
                throw KunRouteException(
                    "Close the direct WebView before opening a tunneled one",
                    VpnFailure.WEBVIEW_BUSY.name,
                )
            }
            if (!safeTunnelUp()) {
                throw KunRouteException(
                    "The VPN tunnel is not up for the WebView proxy",
                    VpnFailure.WEBVIEW_PROXY_UNAVAILABLE.name,
                )
            }
            val endpoint = deps.endpoint()
            if (endpoint == null || !isValidEndpoint(endpoint)) {
                throw KunRouteException(
                    "No loopback WebView proxy endpoint is available",
                    VpnFailure.WEBVIEW_PROXY_UNAVAILABLE.name,
                )
            }
            // The global override/relay must be installed and confirmed before any WebView can be
            // created or loaded; this also waits for a pending startup/runtime apply.
            if (!ensureGlobalModeActiveLocked()) {
                throw KunRouteException(
                    "The WebView proxy override could not be applied",
                    VpnFailure.WEBVIEW_PROXY_FAILED.name,
                )
            }
            val session = ProxySession(sourceId, lease, endpoint.portGeneration)
            val accepted = synchronized(stateLock) {
                if (closed.get()) {
                    false
                } else {
                    proxySessions += session
                    reservedSession = session
                    true
                }
            }
            if (!accepted) throw closedFailure()
            reservedSession = null
            handedOff = true
            return session
        } finally {
            if (!handedOff) {
                reservedSession?.let { session ->
                    synchronized(stateLock) { proxySessions.remove(session) }
                }
                runCatching { lease.close() }
            }
        }
    }

    private suspend fun clearOverrideLocked(): Boolean {
        if (!safeIsSupported()) {
            synchronized(stateLock) {
                stopRelayLocked()
                overrideActive = true
                overrideClearFailed = true
            }
            return false
        }
        val ok = try {
            val completed = withTimeoutOrNull(timeoutMillis) {
                driver.clearProxy()
                true
            }
            completed == true
        } catch (e: CancellationException) {
            // Cancelled mid-clear: stop the relay and keep the blocking unknown state so direct
            // WebViews stay blocked until a confirmed clear succeeds.
            synchronized(stateLock) {
                stopRelayLocked()
                overrideActive = true
                overrideClearFailed = true
            }
            throw e
        } catch (_: Throwable) {
            false
        }
        synchronized(stateLock) {
            stopRelayLocked()
            if (ok) {
                overrideActive = false
                overrideClearFailed = false
            } else {
                overrideActive = true
                overrideClearFailed = true
            }
        }
        return ok
    }

    private fun closedFailure(): KunRouteException =
        KunRouteException(
            "The WebView proxy session manager is closed",
            VpnFailure.WEBVIEW_PROXY_FAILED.name,
        )

    /**
     * Waits a bounded [busyWaitMillis] for a short-lived opposite-route session (a hidden
     * Cloudflare challenge or a screen that is closing) to end. Returns true once
     * [oppositeExists] is false, or false when the bound expires and the opposite session is
     * still open — the caller then fails closed with `WEBVIEW_BUSY`; the route is never silently
     * changed. Uses the session change signal (no polling) and re-checks under [stateLock].
     */
    private suspend fun awaitOppositeSessionsLocked(oppositeExists: () -> Boolean): Boolean {
        if (!synchronized(stateLock) { oppositeExists() }) return true
        if (busyWaitMillis <= 0L) return false
        val cleared = withTimeoutOrNull(busyWaitMillis) {
            var done = false
            while (!done) {
                val signal = synchronized(stateLock) {
                    if (!oppositeExists()) {
                        done = true
                        null
                    } else {
                        sessionChangeSignal
                    }
                }
                if (signal != null) signal.await()
            }
            true
        }
        return cleared ?: !synchronized(stateLock) { oppositeExists() }
    }

    private fun signalSessionChangeLocked() {
        sessionChangeSignal.complete(Unit)
        sessionChangeSignal = CompletableDeferred()
    }

    /** True while global mode is active with the relay bound and the driver still has the override. */
    private fun globalProxyReady(): Boolean {
        val endpoint = synchronized(stateLock) {
            if (globalState == WebViewGlobalModeStatus.ACTIVE && overrideActive && relayEndpoint != null) {
                relayEndpoint
            } else {
                null
            }
        } ?: return false
        return driverIsActive(endpoint)
    }

    /**
     * True only when the VPN override is confirmed cleared and global mode is inactive. Any
     * uncertain/failed state (a failed or unconfirmed clear, an active/uncertain override or a
     * non-INACTIVE global state) keeps direct sessions blocked.
     */
    private fun directRouteSafe(): Boolean = synchronized(stateLock) {
        !overrideActive &&
            !overrideClearFailed &&
            relayEndpoint == null &&
            globalState == WebViewGlobalModeStatus.INACTIVE
    }

    private fun driverIsActive(endpoint: WebViewRelayEndpoint): Boolean =
        try {
            driver.isProxyActive(endpoint.host, endpoint.port)
        } catch (_: Throwable) {
            false
        }

    private fun safeIsSupported(): Boolean =
        try {
            driver.isSupported()
        } catch (_: Throwable) {
            false
        }

    private fun safeTunnelUp(): Boolean =
        try {
            deps.isTunnelUpForActiveProfile()
        } catch (_: Throwable) {
            false
        }

    private fun stopRelayLocked() {
        relayEndpoint = null
        runCatching { relay.stop() }
    }

    private fun isValidEndpoint(endpoint: ProxyEndpoint): Boolean =
        ProxyEndpointStore.isValidLoopbackHost(endpoint.httpHost) &&
            endpoint.httpPort in ProxyEndpointStore.PORT_MIN..ProxyEndpointStore.PORT_MAX

    private fun isValidRelayEndpoint(endpoint: WebViewRelayEndpoint): Boolean =
        ProxyEndpointStore.isValidLoopbackHost(endpoint.host) &&
            endpoint.port in ProxyEndpointStore.PORT_MIN..ProxyEndpointStore.PORT_MAX

    private fun failureFor(route: KunRouteInfo): KunRouteException =
        if (route.action == KunRouteAction.FAIL) {
            KunRouteException(
                route.failureMessage ?: "WebView VPN route failed",
                route.failureCode ?: VpnFailure.ROUTE_CHANGED.name,
            )
        } else {
            KunRouteException(
                "The WebView route changed while the session was being opened",
                VpnFailure.ROUTE_CHANGED.name,
            )
        }

    private inner class ProxySession(
        private val sourceId: Long?,
        private val lease: KunLease,
        private val capturedPortGeneration: Long,
    ) : KunWebViewSession {

        private val closed = AtomicBoolean(false)

        override val usesProxy: Boolean = true

        override val isValid: Boolean
            get() =
                !closed.get() &&
                    runCatching { deps.route(sourceId).action == KunRouteAction.PROXY }.getOrDefault(false) &&
                    runCatching { deps.endpoint()?.portGeneration == capturedPortGeneration }.getOrDefault(false) &&
                    runCatching { deps.isTunnelUpForActiveProfile() }.getOrDefault(false) &&
                    globalProxyReady()

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            // Closing an app session releases only its lease and session registration; the global
            // relay and process-wide override stay installed for the whole enabled period.
            synchronized(stateLock) {
                proxySessions.remove(this)
                signalSessionChangeLocked()
            }
            runCatching { lease.close() }
        }
    }

    private inner class DirectSession(
        private val sourceId: Long?,
    ) : KunWebViewSession {

        private val closed = AtomicBoolean(false)

        override val usesProxy: Boolean = false

        override val isValid: Boolean
            get() =
                !closed.get() &&
                    runCatching { deps.route(sourceId).action == KunRouteAction.DIRECT }.getOrDefault(false) &&
                    directRouteSafe()

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            synchronized(stateLock) {
                directSessions.remove(this)
                signalSessionChangeLocked()
            }
        }
    }
}
