// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.policy

import komikun.network.KunRouteTarget
import komikun.vpn.model.VpnFailure
import komikun.vpn.prefs.SourceVpnMode
import komikun.vpn.tunnel.TunnelPhase
import komikun.vpn.tunnel.VpnTunnelState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RoutePolicyTest {

    @Test
    fun `feature off resolves everything to direct`() {
        assertEquals(
            RouteDecision.Direct,
            RoutePolicy.resolveSourceRoute(false, "p1", SourceVpnMode.USE_VPN),
        )
        assertEquals(
            RouteDecision.Direct,
            RoutePolicy.resolveSourceRoute(false, "p1", SourceVpnMode.DIRECT),
        )
        assertEquals(RouteDecision.Direct, RoutePolicy.resolveAppRoute(false, "p1"))
        assertEquals(
            RouteDecision.Direct,
            RoutePolicy.resolveTargetRoute(false, "p1", KunRouteTarget.EXTENSION_UPDATES, targetEnabled = true),
        )
    }

    @Test
    fun `direct mode is always direct`() {
        assertEquals(
            RouteDecision.Direct,
            RoutePolicy.resolveSourceRoute(true, "p1", SourceVpnMode.DIRECT),
        )
        // Even with no active profile: a DIRECT source never fails closed.
        assertEquals(
            RouteDecision.Direct,
            RoutePolicy.resolveSourceRoute(true, "", SourceVpnMode.DIRECT),
        )
    }

    @Test
    fun `use vpn with no active profile fails closed`() {
        val blank = RoutePolicy.resolveSourceRoute(true, "", SourceVpnMode.USE_VPN)
        assertEquals(VpnFailure.NO_ACTIVE_PROFILE, (blank as RouteDecision.Fail).failure)
        // Whitespace-only is blank too.
        val whitespace = RoutePolicy.resolveSourceRoute(true, "   ", SourceVpnMode.USE_VPN)
        assertEquals(VpnFailure.NO_ACTIVE_PROFILE, (whitespace as RouteDecision.Fail).failure)

        val appBlank = RoutePolicy.resolveAppRoute(true, "")
        assertEquals(VpnFailure.NO_ACTIVE_PROFILE, (appBlank as RouteDecision.Fail).failure)

        // A Fail is NOT proxy-required: the caller must refuse the request, never downgrade.
        assertFalse(RoutePolicy.isProxyRequired(blank))
        assertTrue(RoutePolicy.isProxyRequired(RouteDecision.Proxy("p1")))
        assertFalse(RoutePolicy.isProxyRequired(RouteDecision.Direct))
    }

    @Test
    fun `use vpn with an active profile proxies through it`() {
        assertEquals(
            RouteDecision.Proxy("p1"),
            RoutePolicy.resolveSourceRoute(true, "p1", SourceVpnMode.USE_VPN),
        )
        assertEquals(RouteDecision.Proxy("p1"), RoutePolicy.resolveAppRoute(true, "p1"))
    }

    @Test
    fun `targets default their tunnel toggle per the contract`() {
        val defaults = KunRouteTarget.entries.associateWith { RoutePolicy.defaultTargetTunnelEnabled(it) }
        assertEquals(
            mapOf(
                KunRouteTarget.SYNC_YOMI to false,
                KunRouteTarget.SYNC_WEBDAV to false,
                KunRouteTarget.SYNC_GOOGLE_DRIVE to false,
                KunRouteTarget.OCR_MODELS to false,
                KunRouteTarget.DICTIONARY_AUDIO to false,
                KunRouteTarget.EXTENSION_UPDATES to true,
                KunRouteTarget.APP_UPDATES to true,
                KunRouteTarget.DISCORD_RPC to true,
            ),
            defaults,
        )
    }

    @Test
    fun `only google drive is unavailable as a tunnel target`() {
        assertFalse(RoutePolicy.isTargetAvailable(KunRouteTarget.SYNC_GOOGLE_DRIVE))
        KunRouteTarget.entries.filter { it != KunRouteTarget.SYNC_GOOGLE_DRIVE }.forEach { target ->
            assertTrue(RoutePolicy.isTargetAvailable(target), "$target should be available")
        }
    }

    @Test
    fun `target route honours feature, availability and toggle`() {
        // Feature off → direct, regardless of toggle.
        assertEquals(
            RouteDecision.Direct,
            RoutePolicy.resolveTargetRoute(false, "p1", KunRouteTarget.EXTENSION_UPDATES, targetEnabled = true),
        )
        // Toggle off → direct even with an active profile.
        assertEquals(
            RouteDecision.Direct,
            RoutePolicy.resolveTargetRoute(true, "p1", KunRouteTarget.OCR_MODELS, targetEnabled = false),
        )
        // Unavailable target (Google Drive) → direct even when toggled on.
        assertEquals(
            RouteDecision.Direct,
            RoutePolicy.resolveTargetRoute(true, "p1", KunRouteTarget.SYNC_GOOGLE_DRIVE, targetEnabled = true),
        )
        // Available, toggled on, no active profile → fail closed.
        val noProfile = RoutePolicy.resolveTargetRoute(true, "", KunRouteTarget.EXTENSION_UPDATES, targetEnabled = true)
        assertEquals(VpnFailure.NO_ACTIVE_PROFILE, (noProfile as RouteDecision.Fail).failure)
        // Available, toggled on, active profile → proxy.
        assertEquals(
            RouteDecision.Proxy("p1"),
            RoutePolicy.resolveTargetRoute(true, "p1", KunRouteTarget.EXTENSION_UPDATES, targetEnabled = true),
        )
    }

    @Test
    fun `tunnel route required for source needs enabled, profile and use vpn`() {
        assertTrue(RoutePolicy.isTunnelRouteRequiredForSource(true, "p1", SourceVpnMode.USE_VPN))
        assertFalse(RoutePolicy.isTunnelRouteRequiredForSource(false, "p1", SourceVpnMode.USE_VPN))
        assertFalse(RoutePolicy.isTunnelRouteRequiredForSource(true, "", SourceVpnMode.USE_VPN))
        assertFalse(RoutePolicy.isTunnelRouteRequiredForSource(true, "p1", SourceVpnMode.DIRECT))
    }

    @Test
    fun `tunnel route required for target needs enabled, profile, availability and toggle`() {
        assertTrue(RoutePolicy.isTunnelRouteRequiredForTarget(true, "p1", KunRouteTarget.EXTENSION_UPDATES, targetEnabled = true))
        assertFalse(RoutePolicy.isTunnelRouteRequiredForTarget(false, "p1", KunRouteTarget.EXTENSION_UPDATES, targetEnabled = true))
        assertFalse(RoutePolicy.isTunnelRouteRequiredForTarget(true, "", KunRouteTarget.EXTENSION_UPDATES, targetEnabled = true))
        assertFalse(RoutePolicy.isTunnelRouteRequiredForTarget(true, "p1", KunRouteTarget.EXTENSION_UPDATES, targetEnabled = false))
        // Google Drive is unavailable: never required, even toggled on with an active profile.
        assertFalse(
            RoutePolicy.isTunnelRouteRequiredForTarget(true, "p1", KunRouteTarget.SYNC_GOOGLE_DRIVE, targetEnabled = true),
        )
    }

    @Test
    fun `webview route follows the toggle then the app or source route`() {
        // Tunneling off → direct even with the feature on and a profile active.
        assertEquals(
            RouteDecision.Direct,
            RoutePolicy.resolveWebViewRoute(true, "p1", webViewTunneling = false),
        )
        // Tunneling on, no source → app route (fail closed without a profile).
        val appNoProfile = RoutePolicy.resolveWebViewRoute(true, "", webViewTunneling = true)
        assertEquals(VpnFailure.NO_ACTIVE_PROFILE, (appNoProfile as RouteDecision.Fail).failure)
        assertEquals(
            RouteDecision.Proxy("p1"),
            RoutePolicy.resolveWebViewRoute(true, "p1", webViewTunneling = true),
        )
        // With a source mode it resolves like that source.
        assertEquals(
            RouteDecision.Direct,
            RoutePolicy.resolveWebViewRoute(true, "p1", webViewTunneling = true, sourceMode = SourceVpnMode.DIRECT),
        )
        assertEquals(
            RouteDecision.Proxy("p1"),
            RoutePolicy.resolveWebViewRoute(true, "p1", webViewTunneling = true, sourceMode = SourceVpnMode.USE_VPN),
        )
        // Feature off → direct even with tunneling on.
        assertEquals(
            RouteDecision.Direct,
            RoutePolicy.resolveWebViewRoute(false, "p1", webViewTunneling = true),
        )
    }

    @Test
    fun `system vpn start decisions follow the policy`() {
        // No system VPN: always proceed regardless of policy.
        SystemVpnPolicy.entries.forEach { policy ->
            assertEquals(SystemVpnStartDecision.PROCEED, RoutePolicy.resolveSystemVpnStart(policy, false))
        }
        assertEquals(SystemVpnStartDecision.PROCEED, RoutePolicy.resolveSystemVpnStart(SystemVpnPolicy.ALLOW_WITH_WARNING, true))
        assertEquals(SystemVpnStartDecision.BLOCKED, RoutePolicy.resolveSystemVpnStart(SystemVpnPolicy.BLOCK_WHEN_VPN_ACTIVE, true))
    }

    @Test
    fun `tunnel is live while starting up or draining`() {
        assertTrue(RoutePolicy.isTunnelLive(TunnelPhase.STARTING))
        assertTrue(RoutePolicy.isTunnelLive(TunnelPhase.UP))
        assertTrue(RoutePolicy.isTunnelLive(TunnelPhase.DRAINING))
        assertFalse(RoutePolicy.isTunnelLive(TunnelPhase.IDLE))
        assertFalse(RoutePolicy.isTunnelLive(TunnelPhase.DOWN))
        assertFalse(RoutePolicy.isTunnelLive(TunnelPhase.ERROR))
    }

    @Test
    fun `up for the active profile requires UP and a matching profile`() {
        assertTrue(
            RoutePolicy.isTunnelUpForActiveProfile(
                VpnTunnelState(phase = TunnelPhase.UP, activeProfileId = "p1"),
                "p1",
            ),
        )
        // UP but for a retiring (previous) profile: not up for the active one.
        assertFalse(
            RoutePolicy.isTunnelUpForActiveProfile(
                VpnTunnelState(phase = TunnelPhase.UP, activeProfileId = "old"),
                "p1",
            ),
        )
        assertFalse(
            RoutePolicy.isTunnelUpForActiveProfile(
                VpnTunnelState(phase = TunnelPhase.STARTING, activeProfileId = "p1"),
                "p1",
            ),
        )
    }
}
