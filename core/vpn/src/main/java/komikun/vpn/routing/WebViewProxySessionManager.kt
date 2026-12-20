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

/** Platform proxy-override driver (Android: `ProxyController` over WebView's HTTP proxy override). */
interface WebViewProxyDriver {
    fun isSupported(): Boolean

    suspend fun setProxy(host: String, port: Int)

    suspend fun clearProxy()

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

/** Pure seam the WebView session manager consults for routes/endpoint/lease. */
interface WebViewTunnelDeps {
    fun route(sourceId: Long?): KunRouteInfo

    fun endpoint(): ProxyEndpoint?

    fun isTunnelUpForActiveProfile(): Boolean

    suspend fun acquireLease(sourceId: Long?): KunLease
}

/**
 * Pure Option-C WebView session manager: stock WebView + androidx `PROXY_OVERRIDE` pointed at the
 * app-owned loopback HTTP relay ([WebViewProxyRelay]), which injects the tunnel HTTP proxy
 * credentials — no WebView fork, no unauthenticated SOCKS listener.
 *
 * Lifecycle:
 * - DIRECT route: no proxy override, no tunnel lease, no relay; multiple direct sessions are
 *   allowed. A direct session conflicts (`WEBVIEW_BUSY`) with active proxy sessions, and a
 *   direct acquire waits for / drives a pending override clear (failing closed
 *   `WEBVIEW_PROXY_FAILED` when the clear cannot be confirmed).
 * - PROXY route: requires driver support, a current loopback HTTP endpoint and an up tunnel;
 *   acquires a session lease first, then starts the relay (if not running) and applies the
 *   override to the relay's real bound endpoint when it is the first proxy session, the
 *   endpoint's port generation changed, the override is not active or the relay was stopped.
 *   The relay is kept running while any proxy session is open and stopped synchronously when
 *   the last proxy session closes or the tunnel stops/fails ([onTunnelStopped]); a failed,
 *   timed-out or cancelled apply/clear also stops the relay and fails closed.
 * - FAIL route: throws the route's failure without touching the driver, relay or acquiring a lease.
 *
 * Concurrency: [operationLock] serializes every driver operation and the session transitions that
 * drive it, including [close]; [close] marks the manager closed and waits for any in-flight
 * acquire/cleanup before tearing down, so a resumed acquire fails closed and cleans up its lease.
 * Session [KunWebViewSession.close] is synchronous: it only removes the session and stops the
 * relay under [stateLock] before scheduling cleanup, and the relay's stop closes its listener and
 * sockets without joining threads, so it never blocks. A pending cleanup job is awaited by every
 * new acquire before any relay start or driver call (and a cleanup that loses a race with a newly
 * created session checks state under the operation lock and becomes a no-op), so a new acquire can
 * never start a relay before prior cleanup/clear completes. A proxy session is registered under
 * the same [stateLock] block that decides whether the override needs applying, so a last-session
 * close racing an acquire can never stop the new session's relay. A monotonic
 * `appliedPortGeneration` re-applies the override after a port rotation; stale sessions turn
 * invalid.
 */
class WebViewProxySessionManager(
    private val driver: WebViewProxyDriver,
    private val deps: WebViewTunnelDeps,
    private val relay: WebViewProxyRelay,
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
    private var relayEndpoint: WebViewRelayEndpoint? = null
    private var pendingCleanupJob: Job? = null
    private val closed = AtomicBoolean(false)

    /**
     * Opens a WebView session for [sourceId] (null = the app-wide WebView route).
     * Fails closed ([KunRouteException]) for FAIL routes, busy conflicts, unsupported engines,
     * missing endpoints and driver apply/clear failures. Acquiring a PROXY session holds a
     * session lease until [KunWebViewSession.close].
     */
    suspend fun acquire(sourceId: Long?): KunWebViewSession {
        while (true) {
            if (closed.get()) throw closedFailure()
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
                if (closed.get()) throw closedFailure()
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

    /** Clears the override (when no proxy session is open) and stops the relay. Idempotent; does not close the driver (call [closeDriver]). */
    suspend fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            // Synchronize with any in-flight acquire/cleanup: once this lock is held no acquire
            // can be mid-apply or register a session, and `closed` makes any queued/resumed
            // acquire fail and clean up its lease/relay/override.
            operationLock.withLock {
                val proxies = synchronized(stateLock) { proxySessions.toList() }
                val directs = synchronized(stateLock) { directSessions.toList() }
                synchronized(stateLock) { stopRelayLocked() }
                proxies.forEach { it.close() }
                directs.forEach { it.close() }
            }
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
                operationLock.withLock {
                    synchronized(stateLock) { stopRelayLocked() }
                    clearOverrideLocked()
                }
            }
        } finally {
            synchronized(stateLock) { stopRelayLocked() }
        }
    }

    fun closeDriver() {
        runCatching { driver.close() }
    }

    /**
     * Tunnel stop/failure hook: stops the relay immediately (fail closed) so no active WebView
     * stream can keep using a dead tunnel, and forces the next proxy acquire to restart the
     * relay/re-apply the override. Re-checks the current tunnel state under [stateLock] so a
     * stale callback can never stop a relay that a fresh UP tunnel just started. Idempotent and
     * non-suspending.
     */
    fun onTunnelStopped() {
        synchronized(stateLock) {
            if (!safeTunnelUp()) stopRelayLocked()
        }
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
        val needsClear = synchronized(stateLock) {
            overrideActive || overrideClearFailed || relayEndpoint != null
        }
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
            val session = ProxySession(sourceId, lease, endpoint.portGeneration)
            val needsApply = synchronized(stateLock) {
                if (closed.get()) throw closedFailure()
                val needs = proxySessions.isEmpty() ||
                    !overrideActive ||
                    appliedPortGeneration != endpoint.portGeneration ||
                    relayEndpoint == null
                // Register the session under the same lock that computes `needsApply`, so a
                // concurrent last-session close never observes an empty set while this acquire is
                // starting the relay and applying the override.
                proxySessions += session
                reservedSession = session
                needs
            }
            if (needsApply && !applyOverrideLocked(endpoint)) {
                throw KunRouteException(
                    "The WebView proxy override could not be applied",
                    VpnFailure.WEBVIEW_PROXY_FAILED.name,
                )
            }
            val accepted = synchronized(stateLock) {
                if (closed.get()) {
                    proxySessions.remove(session)
                    reservedSession = null
                    false
                } else {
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

    private suspend fun applyOverrideLocked(endpoint: ProxyEndpoint): Boolean {
        val relayTarget = synchronized(stateLock) {
            val current = deps.endpoint()
            val usable = safeTunnelUp() &&
                current != null &&
                isValidEndpoint(current) &&
                current.portGeneration == endpoint.portGeneration
            if (!usable) {
                val hadOverride = overrideActive || overrideClearFailed
                stopRelayLocked()
                overrideActive = false
                overrideClearFailed = hadOverride
                appliedPortGeneration = null
                return@synchronized null
            }
            val started = try {
                relay.endpoint ?: relay.start()
            } catch (_: Throwable) {
                null
            }
            if (started == null || !isValidRelayEndpoint(started)) {
                val hadOverride = overrideActive || overrideClearFailed
                stopRelayLocked()
                overrideActive = false
                overrideClearFailed = hadOverride
                appliedPortGeneration = null
                null
            } else {
                relayEndpoint = started
                started
            }
        }
        if (relayTarget == null) return false

        val ok = try {
            val completed = withTimeoutOrNull(timeoutMillis) {
                driver.setProxy(relayTarget.host, relayTarget.port)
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
                appliedPortGeneration = null
            }
            throw e
        } catch (_: Throwable) {
            false
        }
        return synchronized(stateLock) {
            if (ok && relayEndpoint == relayTarget && safeTunnelUp()) {
                overrideActive = true
                overrideClearFailed = false
                appliedPortGeneration = endpoint.portGeneration
                true
            } else {
                // Apply failed, timed out, was cancelled or the tunnel/relay moved underneath:
                // stop the relay and require a confirmed clear before any direct session opens.
                stopRelayLocked()
                overrideActive = false
                overrideClearFailed = true
                appliedPortGeneration = null
                false
            }
        }
    }

    private suspend fun clearOverrideLocked(): Boolean {
        if (!safeIsSupported()) {
            synchronized(stateLock) {
                stopRelayLocked()
                overrideActive = true
                overrideClearFailed = true
                appliedPortGeneration = null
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
                appliedPortGeneration = null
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
                appliedPortGeneration = null
            } else {
                overrideActive = true
                overrideClearFailed = true
                appliedPortGeneration = null
            }
        }
        return ok
    }

    private suspend fun runCleanup() {
        operationLock.withLock {
            val needsClear = synchronized(stateLock) {
                proxySessions.isEmpty() && (overrideActive || overrideClearFailed)
            }
            if (needsClear) {
                clearOverrideLocked()
            } else {
                synchronized(stateLock) {
                    // Only stop the relay when no proxy session owns it: a concurrent acquire may
                    // have started a fresh relay after this cleanup was scheduled.
                    if (proxySessions.isEmpty()) stopRelayLocked()
                }
            }
        }
    }

    private fun scheduleCleanupLocked(): Job {
        val job = appScope.launch(start = CoroutineStart.LAZY) { runCleanup() }
        job.invokeOnCompletion {
            synchronized(stateLock) {
                if (pendingCleanupJob === job) pendingCleanupJob = null
            }
        }
        pendingCleanupJob = job
        return job
    }

    private fun closedFailure(): KunRouteException =
        KunRouteException(
            "The WebView proxy session manager is closed",
            VpnFailure.WEBVIEW_PROXY_FAILED.name,
        )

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
                    runCatching { deps.isTunnelUpForActiveProfile() }.getOrDefault(false)

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            var cleanupJob: Job? = null
            synchronized(stateLock) {
                proxySessions.remove(this)
                if (proxySessions.isEmpty()) {
                    // Close the relay synchronously as soon as the last tunneled session ends,
                    // and register the pending cleanup under the same lock so a concurrent
                    // acquire cannot start a new relay before the override clear completes.
                    stopRelayLocked()
                    cleanupJob = scheduleCleanupLocked()
                }
            }
            runCatching { lease.close() }
            cleanupJob?.start()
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
