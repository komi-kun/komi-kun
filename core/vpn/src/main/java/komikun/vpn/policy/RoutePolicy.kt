// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.policy

import komikun.network.KunRouteTarget
import komikun.vpn.model.VpnFailure
import komikun.vpn.prefs.SourceVpnMode
import komikun.vpn.tunnel.TunnelPhase
import komikun.vpn.tunnel.VpnTunnelState

/**
 * Where a request's traffic goes once routing has decided.
 *
 * The in-app tunnel is a userspace PROXY (authenticated loopback HTTP), not a TUN capture, so there is
 * no "normal/system default" state distinct from [Direct]: every request either goes around
 * the proxy entirely, through the proxy for one profile, or fails closed.
 */
sealed interface RouteDecision {
    /** System default network; the in-app proxy is not involved. */
    data object Direct : RouteDecision

    /** Through the in-app userspace proxy tunnel for [profileId]. */
    data class Proxy(val profileId: String) : RouteDecision

    /** Fail closed: the request must not be sent (the interceptor turns this into a failure). */
    data class Fail(
        val failure: VpnFailure,
        val message: String,
    ) : RouteDecision
}

/** Outcome of the system-VPN gate for a (re)start. */
enum class SystemVpnStartDecision {
    PROCEED,
    BLOCKED,
}

/**
 * Pure route decisions for the in-app proxy tunnel. No Android classes, no I/O: every function
 * is a total function of its inputs so the Android provider and the unit tests share one truth.
 *
 * Fail-closed rule: a route that is designated for the tunnel but has no active profile is
 * [RouteDecision.Fail] with NO_ACTIVE_PROFILE — the request fails; we never silently downgrade
 * it to [RouteDecision.Direct]. A [RouteDecision.Fail] counts as proxy-class for client
 * configuration: the caller must prevent the connect, never ride the system network.
 */
object RoutePolicy {

    /**
     * Resolves the outbound route for one source.
     *
     * - feature off → [RouteDecision.Direct] (the feature is inert);
     * - [SourceVpnMode.DIRECT] → [RouteDecision.Direct];
     * - [SourceVpnMode.USE_VPN] with no active profile → [RouteDecision.Fail]
     *   (NO_ACTIVE_PROFILE — fail closed, never downgrade to direct);
     * - [SourceVpnMode.USE_VPN] with an active profile → [RouteDecision.Proxy] of it.
     *
     * There is no per-source profile selection: one tunnel, one profile, manual switching.
     */
    fun resolveSourceRoute(
        featureEnabled: Boolean,
        activeProfileId: String,
        sourceMode: SourceVpnMode,
    ): RouteDecision {
        if (!featureEnabled) return RouteDecision.Direct
        if (sourceMode == SourceVpnMode.DIRECT) return RouteDecision.Direct
        if (activeProfileId.isBlank()) {
            return RouteDecision.Fail(
                VpnFailure.NO_ACTIVE_PROFILE,
                "Proxy route requested but no profile is active",
            )
        }
        return RouteDecision.Proxy(activeProfileId)
    }

    /**
     * Resolves the outbound route for app-wide traffic (no source): Direct while the feature is
     * off, Fail(NO_ACTIVE_PROFILE) when it is on but no profile is active (fail closed —
     * app-default traffic is tunnel-designated), Proxy(activeProfile) otherwise.
     */
    fun resolveAppRoute(
        featureEnabled: Boolean,
        activeProfileId: String,
    ): RouteDecision {
        if (!featureEnabled) return RouteDecision.Direct
        if (activeProfileId.isBlank()) {
            return RouteDecision.Fail(
                VpnFailure.NO_ACTIVE_PROFILE,
                "Proxy route requested but no profile is active",
            )
        }
        return RouteDecision.Proxy(activeProfileId)
    }

    /**
     * Resolves the outbound route for one named [target] (SyncYomi, WebDAV, OCR models, ...).
     *
     * Direct when the feature is off, the target is unavailable ([isTargetAvailable]) or the
     * target's tunnel toggle is off; Fail(NO_ACTIVE_PROFILE) when it is on, available and
     * toggled but no profile is active; Proxy(activeProfile) otherwise.
     */
    fun resolveTargetRoute(
        featureEnabled: Boolean,
        activeProfileId: String,
        target: KunRouteTarget,
        targetEnabled: Boolean,
    ): RouteDecision {
        if (!featureEnabled || !isTargetAvailable(target) || !targetEnabled) {
            return RouteDecision.Direct
        }
        if (activeProfileId.isBlank()) {
            return RouteDecision.Fail(
                VpnFailure.NO_ACTIVE_PROFILE,
                "Proxy route requested for target ${target.name} but no profile is active",
            )
        }
        return RouteDecision.Proxy(activeProfileId)
    }

    /**
     * Whether [target] can ever ride the tunnel. [KunRouteTarget.SYNC_GOOGLE_DRIVE] cannot: its
     * transport (Google's `NetHttpTransport`) is a raw `HttpURLConnection` that cannot use the
     * local proxy, so it is always direct and unavailable while the feature is armed — Drive sync
     * is not routed through the tunnel and follows the system network (there is no app-side block).
     */
    fun isTargetAvailable(target: KunRouteTarget): Boolean =
        target != KunRouteTarget.SYNC_GOOGLE_DRIVE

    /**
     * The default tunnel toggle per target (what [komikun.vpn.prefs.VpnPreferences] resolves an
     * unset key to). Sync targets, OCR models and dictionary audio default to direct (they are
     * background/bulk traffic that must not depend on the tunnel); extension/app updates and the
     * Discord RPC default to proxy (they are exactly the traffic users want behind the VPN).
     * Google Drive is unavailable regardless (its toggle is inert).
     */
    fun defaultTargetTunnelEnabled(target: KunRouteTarget): Boolean = when (target) {
        KunRouteTarget.SYNC_YOMI,
        KunRouteTarget.SYNC_WEBDAV,
        KunRouteTarget.SYNC_GOOGLE_DRIVE,
        KunRouteTarget.OCR_MODELS,
        KunRouteTarget.DICTIONARY_AUDIO,
        -> false

        KunRouteTarget.EXTENSION_UPDATES,
        KunRouteTarget.APP_UPDATES,
        KunRouteTarget.DISCORD_RPC,
        -> true
    }

    /** True when [decision] sends traffic through the proxy (and therefore needs a live tunnel). */
    fun isProxyRequired(decision: RouteDecision): Boolean = decision is RouteDecision.Proxy

    /**
     * Whether a source's traffic must go through the proxy right now (keep-alive accounting /
     * provider hook): feature on, a profile active AND the source in [SourceVpnMode.USE_VPN].
     * Never throws — a missing profile simply means "not required" here; the route resolution
     * ([resolveSourceRoute]) is the fail-closed path.
     */
    fun isTunnelRouteRequiredForSource(
        featureEnabled: Boolean,
        activeProfileId: String,
        sourceMode: SourceVpnMode,
    ): Boolean =
        featureEnabled && activeProfileId.isNotBlank() && sourceMode == SourceVpnMode.USE_VPN

    /**
     * Whether [target]'s traffic must go through the proxy right now: feature on, a profile
     * active, the target available and its toggle on. Never throws — see
     * [isTunnelRouteRequiredForSource].
     */
    fun isTunnelRouteRequiredForTarget(
        featureEnabled: Boolean,
        activeProfileId: String,
        target: KunRouteTarget,
        targetEnabled: Boolean,
    ): Boolean =
        featureEnabled &&
            activeProfileId.isNotBlank() &&
            isTargetAvailable(target) &&
            targetEnabled

    /**
     * The global WebView route. Android WebView's proxy override is process-wide, so WebViews
     * cannot be split per source or per app screen: while the feature is enabled and global
     * [webViewTunneling] is on, **every** WebView in the process (app screens, login screens, the
     * hidden Cloudflare challenge, and extension-created WebViews the app cannot gate) follows
     * the global app-default route — including the fail-closed NO_ACTIVE_PROFILE when no profile
     * is active. Per-source [SourceVpnMode.DIRECT] applies to OkHttp/source requests only and
     * never makes a WebView direct. With [webViewTunneling] off (or the feature off) WebViews are
     * direct and the legacy upstream direct path is used.
     */
    fun resolveWebViewRoute(
        featureEnabled: Boolean,
        activeProfileId: String,
        webViewTunneling: Boolean,
    ): RouteDecision {
        if (!webViewTunneling) return RouteDecision.Direct
        return resolveAppRoute(featureEnabled, activeProfileId)
    }

    /**
     * System-VPN gate for a (re)start. BLOCK_WHEN_VPN_ACTIVE refuses while any system VPN is
     * active; ALLOW_WITH_WARNING always proceeds (the userspace proxy rides above the OS TUN).
     */
    fun resolveSystemVpnStart(
        policy: SystemVpnPolicy,
        systemVpnActive: Boolean,
    ): SystemVpnStartDecision {
        if (!systemVpnActive) return SystemVpnStartDecision.PROCEED
        return when (policy) {
            SystemVpnPolicy.ALLOW_WITH_WARNING -> SystemVpnStartDecision.PROCEED
            SystemVpnPolicy.BLOCK_WHEN_VPN_ACTIVE -> SystemVpnStartDecision.BLOCKED
        }
    }

    /** True while the tunnel may be serving traffic (start in flight, up, or draining). */
    fun isTunnelLive(phase: TunnelPhase): Boolean {
        return phase == TunnelPhase.STARTING || phase == TunnelPhase.UP || phase == TunnelPhase.DRAINING
    }

    /**
     * Fail-closed "the tunnel is up for the user right now": UP *and* serving [activeProfileId].
     * A tunnel still bound to a previous (retiring) profile does NOT count.
     */
    fun isTunnelUpForActiveProfile(
        state: VpnTunnelState,
        activeProfileId: String,
    ): Boolean = state.phase == TunnelPhase.UP && state.activeProfileId == activeProfileId
}
