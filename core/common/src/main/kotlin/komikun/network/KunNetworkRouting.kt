// SPDX-License-Identifier: Apache-2.0
// Routing hook for the in-app VPN feature (`:core:vpn` foundation). This file is the ONLY seam
// between the app's OkHttp clients / WebView hosts and the VPN feature: it is deliberately
// GPL-free and depends on nothing but OkHttp, so every client-creation site can call it
// unconditionally.
//
// The concrete `KunNetworkRoutingProvider` is installed by the app layer (the Android VPN
// feature) once the feature graph is available. Until then — or after `uninstall` — every
// method below is a no-op that returns the untouched builder / a no-op lease / a DIRECT route /
// routing token 0, so clients built before the feature exists (or while it is off) keep working
// exactly as before.
//
// The in-app tunnel is a userspace PROXY (loopback HTTP proxy endpoints over a wg-go engine),
// NOT a TUN capture: routes resolve to DIRECT (system default), PROXY(profileId) (through the
// in-app proxy for one profile) or FAIL (fail closed — the caller must refuse the request,
// never downgrade it to DIRECT).
//
// Contract notes for implementers of `KunNetworkRoutingProvider`:
// - `configureClient` must attach its routing interceptor as the FIRST application interceptor,
//   even while the feature is disabled, so a client cached before enabling the feature still
//   routes afterwards.
// - `routingToken(scope)` is a cheap, non-suspending epoch identity for connection isolation:
//   it changes when the effective route/epoch of the scope changes, so cached connections are
//   never reused across routes. 0 means "no routing" (feature off / not installed).
// - Session/keep-alive leases are `suspend`: call sites (Downloader, Reader, WebView screens)
//   all have a coroutine context; `close()` stays synchronous and idempotent.
// - WebView sessions are `suspend` and single-use per gate check: `webViewRoute` is the cheap
//   non-suspending pre-check, `acquireWebViewSession` holds the lease for the session's life.
package komikun.network

import okhttp3.OkHttpClient

/**
 * Raised by the routing layer when a request/route decision fails closed (e.g. a proxy-required
 * route whose tunnel is not up, a profile mismatch, a latched disconnect). Extends [java.io.IOException]
 * so OkHttp call sites already handling IO errors see it as one.
 */
class KunRouteException(
    message: String,
    val code: String? = null,
    cause: Throwable? = null,
) : java.io.IOException(message, cause)

/**
 * Routing scope attached to an [OkHttpClient]. The in-app proxy keeps its own per-route
 * connection isolation internally; scopes only classify WHOSE traffic this is.
 */
sealed class KunRouteScope {
    /** Catalogue/tracker source; id resolved lazily at request time (never in constructors). */
    class Source(val sourceId: () -> Long) : KunRouteScope() {
        override fun toString(): String = "Source"
    }

    /** App-wide clients: NetworkHelper default, trackers, updater, Coil, configurator, audio, ... */
    data object AppDefault : KunRouteScope()

    /**
     * A named feature target with its own tunneling default/override (SyncYomi, WebDAV,
     * Google Drive, OCR models, dictionary audio, extension/app updates, Discord RPC). The
     * per-target enable state lives on the feature side; the seam only carries WHICH target.
     */
    class Target(val target: KunRouteTarget) : KunRouteScope() {
        override fun toString(): String = "Target"
    }
}

/**
 * The feature targets the in-app VPN can route individually. Names map 1:1 to the
 * `pref_vpn_target_<lowercase-name>` preference keys on the feature side.
 */
enum class KunRouteTarget {
    SYNC_YOMI,
    SYNC_WEBDAV,
    SYNC_GOOGLE_DRIVE,
    OCR_MODELS,
    DICTIONARY_AUDIO,
    EXTENSION_UPDATES,
    APP_UPDATES,
    DISCORD_RPC,
}

/** Why a session lease was acquired; lets the feature account for activity without inspecting callers. */
enum class KunSessionLeaseType { DOWNLOAD_BATCH, READER, WEBVIEW, WEBSOCKET, OTHER }

/** A held routing/tunnel lease. [close] is synchronous and idempotent. */
interface KunLease : AutoCloseable {
    override fun close()

    object Noop : KunLease {
        override fun close() = Unit
    }
}

/** What happens to traffic on a resolved route. */
enum class KunRouteAction {
    /** System default network; the in-app proxy is not involved. */
    DIRECT,

    /** Through the in-app userspace proxy for [KunRouteInfo.profileId]. */
    PROXY,

    /** Fail closed; [KunRouteInfo.failureCode]/[KunRouteInfo.failureMessage] explain why. */
    FAIL,
}

/** The resolved route of one source/app request: an action plus (for PROXY/FAIL) its details. */
data class KunRouteInfo(
    val action: KunRouteAction,
    val profileId: String? = null,
    val failureCode: String? = null,
    val failureMessage: String? = null,
)

/**
 * Request-scoped routing context attached to every request the routing interceptors forward
 * (OkHttp `Request.tag`). WebView/Cloudflare helpers can read the originating route without
 * inspecting the client's fixed transport configuration.
 */
data class KunRequestRouteTag(
    val action: KunRouteAction,
    val sourceId: Long? = null,
    val target: KunRouteTarget? = null,
)

/** A loopback proxy endpoint a WebView session loads through (host is always the loopback literal). */
data class KunWebViewProxyEndpoint(
    val host: String,
    val port: Int,
)

/**
 * A WebView session bound to the proxy (or to nothing, when the route is DIRECT). [isValid]
 * turns false when the underlying tunnel retired while the session is open — the host must then
 * stop loading through the (now dead) session. [close] is synchronous and idempotent.
 */
interface KunWebViewSession : AutoCloseable {
    /** Whether this session's traffic goes through the in-app proxy. */
    val usesProxy: Boolean

    /** False once the session can no longer serve loads (tunnel retired, engine gone). */
    val isValid: Boolean

    override fun close()

    object Noop : KunWebViewSession {
        override val usesProxy: Boolean = false
        override val isValid: Boolean = true
        override fun close() = Unit
    }
}

/**
 * The feature-side implementation, installed into [KunNetworkRouting] by the app layer. Every
 * method must be safe to call at any time (feature on or off, before/after install).
 */
interface KunNetworkRoutingProvider {
    /**
     * Add/refresh the routing interceptor (as the FIRST application interceptor). Must always
     * attach the interceptor when the provider is installed, even if the feature is currently
     * disabled, so a client cached before enabling the feature still routes afterwards.
     */
    fun configureClient(builder: OkHttpClient.Builder, scope: KunRouteScope): OkHttpClient.Builder

    /**
     * Cheap, non-suspending epoch identity for [scope]'s connection isolation: changes when the
     * effective route/epoch changes so cached connections never cross routes. 0 = no routing.
     */
    fun routingToken(scope: KunRouteScope): Long

    /** Resolve the outbound route of one source (DIRECT / PROXY / FAIL — never throws). */
    fun sourceRoute(sourceId: Long): KunRouteInfo

    /** Resolve the outbound route of app-wide traffic (DIRECT / PROXY — never throws). */
    fun appRoute(): KunRouteInfo

    /** Resolve the outbound route of one named feature target (DIRECT / PROXY / FAIL — never throws). */
    fun targetRoute(target: KunRouteTarget): KunRouteInfo

    /** Suspend: ensure tunnel if the route requires it (respecting on-demand/latches/policy) and hold a session lease. */
    suspend fun acquireSessionLease(type: KunSessionLeaseType, sourceId: Long? = null): KunLease

    /**
     * Cheap keep-alive: increments the session counter only when the feature is enabled and (if
     * [sourceId] is non-null) that source resolves to the proxy route; never starts the tunnel.
     */
    suspend fun acquireKeepAliveLease(type: KunSessionLeaseType, sourceId: Long? = null): KunLease

    /** Whether a source currently resolves to the proxy route (feature enabled + active profile + mode). */
    fun isTunnelRouteRequiredForSource(sourceId: Long): Boolean

    /** True when an OS-level (system) VPN is currently connected. */
    fun isSystemVpnActive(): Boolean

    /**
     * Suspend: open the WebView session for [sourceId] (proxy-bound when the route requires the
     * proxy). Fails closed (throws) when the route is FAIL and no session can be opened.
     */
    suspend fun acquireWebViewSession(sourceId: Long? = null): KunWebViewSession

    /**
     * Cheap, non-suspending pre-check for WebView hosts: the route a WebView for [sourceId]
     * (null = app-wide) would take. FAIL means the host must refuse to load.
     */
    fun webViewRoute(sourceId: Long? = null): KunRouteInfo

    /**
     * Whether tunneled WebView pages for [sourceId] (null = app-wide, global setting) should
     * get the WebRTC/WebTransport document-start mitigation. This never changes routing.
     * Defaults to false so a provider that does not model the preference injects nothing.
     */
    fun isWebRtcMitigationEnabled(sourceId: Long? = null): Boolean = false
}

/**
 * Process-wide hook object. Thread-safe: [install]/[uninstall] may happen on any thread while
 * clients are being built elsewhere; readers see either the previous or the new provider, never
 * a torn state.
 */
object KunNetworkRouting {

    @Volatile
    private var provider: KunNetworkRoutingProvider? = null

    /** Install (or replace) the active provider. */
    fun install(provider: KunNetworkRoutingProvider) {
        this.provider = provider
    }

    /**
     * Remove the active provider. When [expected] is given, only clears if the current provider
     * is that instance (tests / safety: a stale uninstall must not drop a newer provider).
     */
    fun uninstall(expected: KunNetworkRoutingProvider? = null) {
        val current = provider ?: return
        if (expected == null || expected === current) {
            provider = null
        }
    }

    fun isInstalled(): Boolean = provider != null

    fun scopeClient(builder: OkHttpClient.Builder, scope: KunRouteScope): OkHttpClient.Builder {
        val current = provider ?: return builder
        return current.configureClient(builder, scope)
    }

    fun routingToken(scope: KunRouteScope): Long {
        val current = provider ?: return 0L
        return current.routingToken(scope)
    }

    fun sourceRoute(sourceId: Long): KunRouteInfo {
        val current = provider ?: return KunRouteInfo(KunRouteAction.DIRECT)
        return current.sourceRoute(sourceId)
    }

    fun appRoute(): KunRouteInfo {
        val current = provider ?: return KunRouteInfo(KunRouteAction.DIRECT)
        return current.appRoute()
    }

    fun targetRoute(target: KunRouteTarget): KunRouteInfo {
        val current = provider ?: return KunRouteInfo(KunRouteAction.DIRECT)
        return current.targetRoute(target)
    }

    suspend fun acquireSessionLease(type: KunSessionLeaseType, sourceId: Long? = null): KunLease {
        val current = provider ?: return KunLease.Noop
        return current.acquireSessionLease(type, sourceId)
    }

    suspend fun acquireKeepAliveLease(type: KunSessionLeaseType, sourceId: Long? = null): KunLease {
        val current = provider ?: return KunLease.Noop
        return current.acquireKeepAliveLease(type, sourceId)
    }

    fun isTunnelRouteRequiredForSource(sourceId: Long): Boolean {
        val current = provider ?: return false
        return current.isTunnelRouteRequiredForSource(sourceId)
    }

    fun isSystemVpnActive(): Boolean {
        val current = provider ?: return false
        return current.isSystemVpnActive()
    }

    suspend fun acquireWebViewSession(sourceId: Long? = null): KunWebViewSession {
        val current = provider ?: return KunWebViewSession.Noop
        return current.acquireWebViewSession(sourceId)
    }

    fun webViewRoute(sourceId: Long? = null): KunRouteInfo {
        val current = provider ?: return KunRouteInfo(KunRouteAction.DIRECT)
        return current.webViewRoute(sourceId)
    }

    fun isWebRtcMitigationEnabled(sourceId: Long? = null): Boolean {
        val current = provider ?: return false
        return current.isWebRtcMitigationEnabled(sourceId)
    }
}
