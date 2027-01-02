// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.prefs

import komikun.network.KunRouteTarget
import komikun.vpn.policy.RoutePolicy
import komikun.vpn.policy.SystemVpnPolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore

class VpnPreferencesTest {

    private fun prefs() = VpnPreferences(InMemoryPreferenceStore())

    @Test
    fun `defaults match the contract`() {
        val prefs = prefs()
        assertFalse(prefs.isEnabled())
        assertTrue(prefs.isOnDemand())
        assertEquals("", prefs.activeProfileId.get())
        assertEquals("[]", prefs.profilesMetadata.get())
        assertEquals("", prefs.dnsOverride.get())
        assertEquals(0, prefs.mtuOverride())
        assertEquals(90, prefs.idleTimeoutSeconds())
        assertEquals(15, prefs.minHoldSeconds())
        assertEquals(SystemVpnPolicy.ALLOW_WITH_WARNING, prefs.systemVpnPolicy())
        assertFalse(prefs.isUserDisconnectedLatched())
        assertTrue(prefs.isWebViewTunneling())
        assertTrue(prefs.isWebRtcMitigationEnabled())
        assertTrue(prefs.isWebRtcMitigationEnabled(null))
        assertEquals(SourceWebRtcMitigation.INHERIT, prefs.sourceWebRtcMitigation(7))
        assertEquals(
            SourceWebRtcMitigation.entries,
            listOf(
                SourceWebRtcMitigation.INHERIT,
                SourceWebRtcMitigation.ENABLED,
                SourceWebRtcMitigation.DISABLED,
            ),
        )
        assertEquals(576, VpnPreferences.MTU_OVERRIDE_MIN)
        assertEquals(9000, VpnPreferences.MTU_OVERRIDE_MAX)
    }

    @Test
    fun `every owned key carries the pref_vpn_ prefix`() {
        val prefs = prefs()
        assertTrue(prefs.isVpnPreferenceKey("pref_vpn_enabled"))
        assertTrue(prefs.isVpnPreferenceKey("pref_vpn_webview_tunneling"))
        assertTrue(prefs.isVpnPreferenceKey("pref_vpn_webview_webrtc_mitigation"))
        assertTrue(prefs.isVpnPreferenceKey(VpnPreferences.sourceModeKey(7)))
        assertTrue(prefs.isVpnPreferenceKey(VpnPreferences.sourceWebRtcMitigationKey(7)))
        KunRouteTarget.entries.forEach { target ->
            assertTrue(prefs.isVpnPreferenceKey(VpnPreferences.targetKey(target)), "$target key not prefixed")
        }
        assertFalse(prefs.isVpnPreferenceKey("pref_other"))
        assertFalse(prefs.isVpnPreferenceKey("vpn_enabled"))
        assertFalse(prefs.isVpnPreferenceKey(""))

        // The per-source and per-target key formats are exact.
        assertEquals("pref_vpn_source_7_mode", VpnPreferences.sourceModeKey(7))
        assertEquals(
            "pref_vpn_source_7_webrtc_mitigation",
            VpnPreferences.sourceWebRtcMitigationKey(7),
        )
        assertEquals("pref_vpn_target_sync_yomi", VpnPreferences.targetKey(KunRouteTarget.SYNC_YOMI))
        assertEquals("pref_vpn_target_sync_webdav", VpnPreferences.targetKey(KunRouteTarget.SYNC_WEBDAV))
        assertEquals(
            "pref_vpn_target_sync_google_drive",
            VpnPreferences.targetKey(KunRouteTarget.SYNC_GOOGLE_DRIVE),
        )
        assertEquals("pref_vpn_target_ocr_models", VpnPreferences.targetKey(KunRouteTarget.OCR_MODELS))
        assertEquals(
            "pref_vpn_target_dictionary_audio",
            VpnPreferences.targetKey(KunRouteTarget.DICTIONARY_AUDIO),
        )
        assertEquals(
            "pref_vpn_target_extension_updates",
            VpnPreferences.targetKey(KunRouteTarget.EXTENSION_UPDATES),
        )
        assertEquals("pref_vpn_target_app_updates", VpnPreferences.targetKey(KunRouteTarget.APP_UPDATES))
        assertEquals("pref_vpn_target_discord_rpc", VpnPreferences.targetKey(KunRouteTarget.DISCORD_RPC))
    }

    @Test
    fun `setters round-trip through the store`() {
        val prefs = prefs()
        prefs.setEnabled(true)
        prefs.setOnDemand(false)
        prefs.activeProfileId.set("abc")
        prefs.dnsOverride.set("1.1.1.1, 9.9.9.9")
        prefs.setMtuOverride(1380)
        prefs.setWebViewTunneling(false)
        prefs.setWebRtcMitigation(false)

        assertTrue(prefs.isEnabled())
        assertFalse(prefs.isOnDemand())
        assertEquals("abc", prefs.activeProfileId.get())
        assertEquals("1.1.1.1, 9.9.9.9", prefs.dnsOverride.get())
        assertEquals(1380, prefs.mtuOverride())
        assertFalse(prefs.isWebViewTunneling())
        assertFalse(prefs.isWebRtcMitigationEnabled())
    }

    @Test
    fun `global webrtc mitigation uses its pref_vpn key and defaults enabled`() {
        val store = InMemoryPreferenceStore()
        val prefs = VpnPreferences(store)
        assertTrue(prefs.isWebRtcMitigationEnabled())
        assertTrue(store.getAll().containsKey("pref_vpn_webview_webrtc_mitigation"))
        assertTrue(store.getBoolean("pref_vpn_webview_webrtc_mitigation", false).get())

        prefs.setWebRtcMitigation(false)
        assertFalse(prefs.isWebRtcMitigationEnabled())
        assertFalse(store.getBoolean("pref_vpn_webview_webrtc_mitigation", true).get())
    }

    @Test
    fun `per source webrtc mitigation defaults to inherit and round-trips every mode`() {
        val prefs = prefs()
        assertEquals(SourceWebRtcMitigation.INHERIT, prefs.sourceWebRtcMitigation(42))
        for (mode in SourceWebRtcMitigation.entries) {
            prefs.setSourceWebRtcMitigation(42, mode)
            assertEquals(mode, prefs.sourceWebRtcMitigation(42), "$mode round-trip")
        }
        // Sources are independent.
        assertEquals(SourceWebRtcMitigation.INHERIT, prefs.sourceWebRtcMitigation(43))
    }

    @Test
    fun `unknown stored source webrtc mitigation falls back to inherit`() {
        val store = InMemoryPreferenceStore()
        val prefs = VpnPreferences(store)
        store.getString(
            VpnPreferences.sourceWebRtcMitigationKey(1),
            SourceWebRtcMitigation.INHERIT.name,
        ).set("GARBAGE")
        assertEquals(SourceWebRtcMitigation.INHERIT, prefs.sourceWebRtcMitigation(1))
        // A corrupt override must follow the global setting, not force the mitigation off.
        assertTrue(prefs.isWebRtcMitigationEnabled(1))
    }

    @Test
    fun `webrtc mitigation resolver applies source overrides in both directions`() {
        val prefs = prefs()
        // Global default is enabled and covers unknown/null sources and INHERIT sources.
        assertTrue(prefs.isWebRtcMitigationEnabled())
        assertTrue(prefs.isWebRtcMitigationEnabled(null))
        assertTrue(prefs.isWebRtcMitigationEnabled(1))
        assertTrue(prefs.isWebRtcMitigationEnabled(2))

        // A source DISABLED override beats a globally enabled setting.
        prefs.setSourceWebRtcMitigation(1, SourceWebRtcMitigation.DISABLED)
        assertFalse(prefs.isWebRtcMitigationEnabled(1))
        assertTrue(prefs.isWebRtcMitigationEnabled(2))
        assertTrue(prefs.isWebRtcMitigationEnabled())

        // A source ENABLED override beats a globally disabled setting.
        prefs.setWebRtcMitigation(false)
        assertFalse(prefs.isWebRtcMitigationEnabled())
        assertFalse(prefs.isWebRtcMitigationEnabled(null))
        assertFalse(prefs.isWebRtcMitigationEnabled(2))
        prefs.setSourceWebRtcMitigation(2, SourceWebRtcMitigation.ENABLED)
        assertTrue(prefs.isWebRtcMitigationEnabled(2))
        assertFalse(prefs.isWebRtcMitigationEnabled(1))

        // Explicit INHERIT returns to the global setting.
        prefs.setSourceWebRtcMitigation(2, SourceWebRtcMitigation.INHERIT)
        assertFalse(prefs.isWebRtcMitigationEnabled(2))
        prefs.setWebRtcMitigation(true)
        assertTrue(prefs.isWebRtcMitigationEnabled(2))
        assertFalse(prefs.isWebRtcMitigationEnabled(1))
    }

    @Test
    fun `idle timeout clamps out-of-range values to the default`() {
        val prefs = prefs()
        prefs.setIdleTimeoutSeconds(60)
        assertEquals(60, prefs.idleTimeoutSeconds())

        prefs.setIdleTimeoutSeconds(14) // below the 15s minimum
        assertEquals(90, prefs.idleTimeoutSeconds())

        prefs.setIdleTimeoutSeconds(3601) // above the 3600s maximum
        assertEquals(90, prefs.idleTimeoutSeconds())

        prefs.setIdleTimeoutSeconds(3600) // boundary inclusive
        assertEquals(3600, prefs.idleTimeoutSeconds())
    }

    @Test
    fun `min hold clamps out-of-range values to the default`() {
        val prefs = prefs()
        prefs.setMinHoldSeconds(120)
        assertEquals(120, prefs.minHoldSeconds())

        prefs.setMinHoldSeconds(-1)
        assertEquals(15, prefs.minHoldSeconds())

        prefs.setMinHoldSeconds(301)
        assertEquals(15, prefs.minHoldSeconds())

        prefs.setMinHoldSeconds(0) // boundary: zero is allowed
        assertEquals(0, prefs.minHoldSeconds())
    }

    @Test
    fun `negative mtu override coerces to zero`() {
        val prefs = prefs()
        prefs.setMtuOverride(-5)
        assertEquals(0, prefs.mtuOverride())
    }

    @Test
    fun `system vpn policy round-trips and unknown values fall back to the default`() {
        val prefs = prefs()
        SystemVpnPolicy.entries.forEach { policy ->
            prefs.setSystemVpnPolicy(policy)
            assertEquals(policy, prefs.systemVpnPolicy())
        }
        // A value written by an older/other build that this enum does not know: fall to the default.
        val store = InMemoryPreferenceStore()
        store.getString("pref_vpn_system_vpn_policy", SystemVpnPolicy.ALLOW_WITH_WARNING.name).set("SOMETHING_ELSE")
        assertEquals(SystemVpnPolicy.ALLOW_WITH_WARNING, VpnPreferences(store).systemVpnPolicy())
    }

    @Test
    fun `clear connection latches clears the user disconnect latch`() {
        val prefs = prefs()
        prefs.setUserDisconnectedLatched(true)
        assertTrue(prefs.isUserDisconnectedLatched())

        prefs.clearConnectionLatches()
        assertFalse(prefs.isUserDisconnectedLatched())
    }

    @Test
    fun `per source mode defaults to use vpn and round-trips`() {
        val prefs = prefs()
        assertEquals(SourceVpnMode.USE_VPN, prefs.sourceMode(42))
        assertEquals(SourceVpnMode.entries, listOf(SourceVpnMode.USE_VPN, SourceVpnMode.DIRECT))

        prefs.setSourceMode(42, SourceVpnMode.DIRECT)
        assertEquals(SourceVpnMode.DIRECT, prefs.sourceMode(42))

        // Sources are independent.
        assertEquals(SourceVpnMode.USE_VPN, prefs.sourceMode(43))
    }

    @Test
    fun `unknown stored source mode falls back to use vpn`() {
        val store = InMemoryPreferenceStore()
        val prefs = VpnPreferences(store)
        store.getString(VpnPreferences.sourceModeKey(1), SourceVpnMode.USE_VPN.name).set("GARBAGE")
        assertEquals(SourceVpnMode.USE_VPN, prefs.sourceMode(1))
        // A pre-v1 value (INHERIT/TUNNEL) is unknown now and MUST not downgrade to direct.
        store.getString(VpnPreferences.sourceModeKey(2), SourceVpnMode.USE_VPN.name).set("TUNNEL")
        assertEquals(SourceVpnMode.USE_VPN, prefs.sourceMode(2))
    }

    @Test
    fun `per target toggle defaults mirror route policy and round-trip`() {
        KunRouteTarget.entries.forEach { target ->
            val prefs = prefs()
            val expected = RoutePolicy.defaultTargetTunnelEnabled(target)
            assertEquals(expected, prefs.isTargetTunnelEnabled(target), "$target default")
            if (RoutePolicy.isTargetAvailable(target)) {
                prefs.setTargetTunnelEnabled(target, !expected)
                assertEquals(!expected, prefs.isTargetTunnelEnabled(target), "$target override")
                prefs.setTargetTunnelEnabled(target, expected)
                assertEquals(expected, prefs.isTargetTunnelEnabled(target), "$target back to default")
            }
        }
    }

    @Test
    fun `google drive toggle is inert and never persists`() {
        val store = InMemoryPreferenceStore()
        val prefs = VpnPreferences(store)
        prefs.setTargetTunnelEnabled(KunRouteTarget.SYNC_GOOGLE_DRIVE, true)
        assertFalse(prefs.isTargetTunnelEnabled(KunRouteTarget.SYNC_GOOGLE_DRIVE))
        assertEquals(
            "",
            store.getString(VpnPreferences.targetKey(KunRouteTarget.SYNC_GOOGLE_DRIVE), "").get(),
            "the unavailable target must not write a toggle key",
        )
    }

    @Test
    fun `unknown stored target value falls back to the per-target default`() {
        val store = InMemoryPreferenceStore()
        val prefs = VpnPreferences(store)
        store.getString(VpnPreferences.targetKey(KunRouteTarget.EXTENSION_UPDATES), "").set("garbage")
        assertTrue(prefs.isTargetTunnelEnabled(KunRouteTarget.EXTENSION_UPDATES))
        store.getString(VpnPreferences.targetKey(KunRouteTarget.OCR_MODELS), "").set("garbage")
        assertFalse(prefs.isTargetTunnelEnabled(KunRouteTarget.OCR_MODELS))
    }

    @Test
    fun `webrtc mitigation revision advances on global and per-source setters only`() {
        val prefs = prefs()
        assertEquals(0L, prefs.webRtcMitigationRevision.value)

        prefs.setWebRtcMitigation(false)
        val afterGlobal = prefs.webRtcMitigationRevision.value
        assertTrue(afterGlobal > 0L, "global mitigation setter must bump the revision")

        prefs.setSourceWebRtcMitigation(42, SourceWebRtcMitigation.ENABLED)
        val afterSource = prefs.webRtcMitigationRevision.value
        assertTrue(afterSource > afterGlobal, "per-source mitigation setter must bump the revision")
        assertTrue(prefs.isWebRtcMitigationEnabled(42))

        // Setters that do not touch either mitigation key keep the revision unchanged.
        prefs.setWebViewTunneling(false)
        prefs.setSourceMode(42, SourceVpnMode.DIRECT)
        prefs.setEnabled(true)
        prefs.setOnDemand(false)
        assertEquals(afterSource, prefs.webRtcMitigationRevision.value)
    }
}
