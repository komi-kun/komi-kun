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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/** Platform proxy-override driver (Android: `ProxyController` over WebView's SOCKS5 override). */
interface WebViewProxyDriver {
    fun isSupported(): Boolean

    suspend fun setProxy(host: String, port: Int)

    suspend fun clearProxy()

    fun close() {}
}

/** Raised by a [WebViewProxyDriver] implementation; the manager maps every failure to WEBVIEW_PROXY_FAILED. */
class WebViewProxyDriverException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/** Pure seam the WebView session manager consults for routes/endpoint/lease. */
interface WebViewTunnelDeps {
    fun route(sourceId: Long?): KunRouteInfo

    fun endpoint(): ProxyEndpoint?

    fun isTunnelUpForActiveProfile(): Boolean

    suspend fun acquireLease(sourceId: Long?): KunLease
}

/**
 * Pure Option-C WebView session manager: stock WebView + androidx `PROXY_OVERRIDE` pointed at the
 * tunnel's unauthenticated loopback SOCKS5 port — no in-process relay, no WebView fork.
 *
 * Lifecycle:
 * - DIRECT route: no proxy override, no tunnel lease; multiple direct sessions are allowed. A
 *   direct session conflicts (`WEBVIEW_BUSY`) with active proxy sessions, and a direct acquire
 *   waits for / drives a pending override clear (failing closed `WEBVIEW_PROXY_FAILED` when the
 *   clear cannot be confirmed).
 * - PROXY route: requires driver support and a current loopback endpoint; acquires a session lease
 *   first, then applies the SOCKS5 override when it is the first proxy session or the endpoint's
 *   port generation changed. All proxy sessions share the process-wide override (refcounted); the
 *   override is cleared asynchronously when the last proxy session closes.
 * - FAIL route: throws the route's failure without touching the driver or acquiring a lease.
 *
 * Concurrency: [operationLock] serializes every driver operation and the session transitions that
 * drive it; session [KunWebViewSession.close] is synchronous and only removes the session under
 * [stateLock] and schedules cleanup, so it can never block. A pending cleanup job is awaited by
 * every new acquire before any driver call (and a cleanup that loses a race with a newly created
 * session checks state under the operation lock and becomes a no-op). A monotonic
 * `appliedPortGeneration` re-applies the override after a port rotation; stale sessions turn
 * invalid.
 */
class WebViewProxySessionManager(
    private val driver: WebViewProxyDriver,
    private val deps: WebViewTunnelDeps,
    private val appScope: CoroutineScope,
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MS,
) {

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 5_000L
    }

    private val stateLock = Any()
    private val operationLock = Mutex()

    private val proxySessions = mutableSetOf<ProxySession>()
    private val directSessions = mutableSetOf<DirectSession>()

    private var overrideActive: Boolean = false
    private var overrideClearFailed: Boolean = false
    private var appliedPortGeneration: Long? = null
    private var pendingCleanupJob: Job? = null
    private val closed = AtomicBoolean(false)

    /**
     * Opens a WebView session for [sourceId] (null = the app-wide WebView route).
     * Fails closed ([KunRouteException]) for FAIL routes, busy conflicts, unsupported engines,
     * missing endpoints and driver apply/clear failures. Acquiring a PROXY session holds a
     * session lease until [KunWebViewSession.close].
     */
    suspend fun acquire(sourceId: Long?): KunWebViewSession {
        if (closed.get()) {
            throw KunRouteException(
                "The WebView proxy session manager is closed",
                VpnFailure.WEBVIEW_PROXY_FAILED.name,
            )
        }
        while (true) {
            val pending = synchronized(stateLock) { pendingCleanupJob }
            if (pending != null) {
                try {
                    pending.join()
                } catch (e: CancellationException) {
                    throw e
                }
                continue
            }
            val acquired = operationLock.withLock {
                val stillPending = synchronized(stateLock) { pendingCleanupJob }
                if (stillPending != null) {
                    null
                } else {
                    Acquired(acquireLocked(sourceId))
                }
            }
            if (acquired != null) return acquired.session
        }
    }

    /** Clears the override (when no proxy session is open) and closes the driver. Idempotent. */
    suspend fun close() {
        if (!closed.compareAndSet(false, true)) return
        val proxies = synchronized(stateLock) { proxySessions.toList() }
        val directs = synchronized(stateLock) { directSessions.toList() }
        proxies.forEach { it.close() }
        directs.forEach { it.close() }
        while (true) {
            val pending = synchronized(stateLock) { pendingCleanupJob } ?: break
            try {
                pending.join()
            } catch (e: CancellationException) {
                throw e
            }
        }
        val stillNeedsClear = synchronized(stateLock) {
            proxySessions.isEmpty() && (overrideActive || overrideClearFailed)
        }
        if (stillNeedsClear) {
            operationLock.withLock { clearOverrideLocked() }
        }
    }

    fun closeDriver() {
        runCatching { driver.close() }
    }

    // --- Internals ----------------------------------------------------------------------

    private class Acquired(val session: KunWebViewSession)

    private suspend fun acquireLocked(sourceId: Long?): KunWebViewSession {
        val route = deps.route(sourceId)
        return when (route.action) {
            KunRouteAction.FAIL -> throw failureFor(route)
            KunRouteAction.DIRECT -> acquireDirectLocked(sourceId)
            KunRouteAction.PROXY -> acquireProxyLocked(sourceId)
        }
    }

    private suspend fun acquireDirectLocked(sourceId: Long?): KunWebViewSession {
        if (synchronized(stateLock) { proxySessions.isNotEmpty() }) {
            throw KunRouteException(
                "Close the tunneled WebView before opening a direct one",
                VpnFailure.WEBVIEW_BUSY.name,
            )
        }
        val needsClear = synchronized(stateLock) { overrideActive || overrideClearFailed }
        if (needsClear) {
            if (!clearOverrideLocked()) {
                throw KunRouteException(
                    "The WebView proxy override could not be cleared",
                    VpnFailure.WEBVIEW_PROXY_FAILED.name,
                )
            }
            // A clear suspends: verify the route still wants DIRECT before opening the session.
            val routeNow = deps.route(sourceId)
            if (routeNow.action != KunRouteAction.DIRECT) throw failureFor(routeNow)
        }
        val session = DirectSession(sourceId)
        synchronized(stateLock) { directSessions += session }
        return session
    }

    private suspend fun acquireProxyLocked(sourceId: Long?): KunWebViewSession {
        if (!safeIsSupported()) {
            throw KunRouteException(
                "WebView proxy override is not supported on this WebView version",
                VpnFailure.WEBVIEW_PROXY_UNAVAILABLE.name,
            )
        }
        if (synchronized(stateLock) { directSessions.isNotEmpty() }) {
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
        try {
            val routeNow = deps.route(sourceId)
            if (routeNow.action != KunRouteAction.PROXY) throw failureFor(routeNow)
            if (synchronized(stateLock) { directSessions.isNotEmpty() }) {
                throw KunRouteException(
                    "Close the direct WebView before opening a tunneled one",
                    VpnFailure.WEBVIEW_BUSY.name,
                )
            }
            val endpoint = deps.endpoint()
            if (endpoint == null || !isValidWebViewEndpoint(endpoint)) {
                throw KunRouteException(
                    "No loopback WebView proxy endpoint is available",
                    VpnFailure.WEBVIEW_PROXY_UNAVAILABLE.name,
                )
            }
            val needsApply = synchronized(stateLock) {
                proxySessions.isEmpty() || !overrideActive || appliedPortGeneration != endpoint.portGeneration
            }
            if (needsApply && !applyOverrideLocked(endpoint)) {
                throw KunRouteException(
                    "The WebView proxy override could not be applied",
                    VpnFailure.WEBVIEW_PROXY_FAILED.name,
                )
            }
            val session = ProxySession(sourceId, lease, endpoint.portGeneration)
            synchronized(stateLock) { proxySessions += session }
            handedOff = true
            return session
        } finally {
            if (!handedOff) runCatching { lease.close() }
        }
    }

    private suspend fun applyOverrideLocked(endpoint: ProxyEndpoint): Boolean {
        val ok = try {
            val completed = withTimeoutOrNull(timeoutMillis) {
                driver.setProxy(endpoint.webViewHost, endpoint.webViewPort)
                true
            }
            completed == true
        } catch (e: CancellationException) {
            // Cancelled mid-apply: the override state is uncertain, so record the conservative
            // clear-required state before propagating cancellation.
            synchronized(stateLock) {
                overrideActive = false
                overrideClearFailed = true
            }
            throw e
        } catch (_: Throwable) {
            false
        }
        synchronized(stateLock) {
            if (ok) {
                overrideActive = true
                overrideClearFailed = false
                appliedPortGeneration = endpoint.portGeneration
            } else {
                // Apply failed or timed out: the override state is uncertain, so require a
                // confirmed clear before any direct session may open.
                overrideActive = false
                overrideClearFailed = true
            }
        }
        return ok
    }

    private suspend fun clearOverrideLocked(): Boolean {
        if (!safeIsSupported()) {
            synchronized(stateLock) {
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
            // Cancelled mid-clear: keep the blocking unknown state so direct WebViews stay
            // blocked until a confirmed clear succeeds.
            synchronized(stateLock) {
                overrideActive = true
                overrideClearFailed = true
            }
            throw e
        } catch (_: Throwable) {
            false
        }
        synchronized(stateLock) {
            if (ok) {
                overrideActive = false
                overrideClearFailed = false
                appliedPortGeneration = null
            } else {
                overrideActive = true
                overrideClearFailed = true
            }
        }
        return ok
    }

    private suspend fun runCleanup() {
        operationLock.withLock {
            val needsClear = synchronized(stateLock) {
                proxySessions.isEmpty() && (overrideActive || overrideClearFailed)
            }
            if (needsClear) clearOverrideLocked()
        }
    }

    private fun scheduleCleanup() {
        val job = appScope.launch(start = CoroutineStart.LAZY) { runCleanup() }
        job.invokeOnCompletion {
            synchronized(stateLock) {
                if (pendingCleanupJob === job) pendingCleanupJob = null
            }
        }
        synchronized(stateLock) { pendingCleanupJob = job }
        job.start()
    }

    private fun safeIsSupported(): Boolean =
        try {
            driver.isSupported()
        } catch (_: Throwable) {
            false
        }

    private fun isValidWebViewEndpoint(endpoint: ProxyEndpoint): Boolean =
        ProxyEndpointStore.isValidLoopbackHost(endpoint.webViewHost) &&
            endpoint.webViewPort in ProxyEndpointStore.PORT_MIN..ProxyEndpointStore.PORT_MAX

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
                    runCatching { deps.isTunnelUpForActiveProfile() }.getOrDefault(false)

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            val shouldScheduleCleanup = synchronized(stateLock) {
                proxySessions.remove(this)
                proxySessions.isEmpty()
            }
            runCatching { lease.close() }
            if (shouldScheduleCleanup) scheduleCleanup()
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
                    runCatching { deps.route(sourceId).action == KunRouteAction.DIRECT }.getOrDefault(false)

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            synchronized(stateLock) { directSessions.remove(this) }
        }
    }
}
