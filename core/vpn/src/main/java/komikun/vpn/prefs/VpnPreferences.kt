// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.prefs

import komikun.network.KunRouteTarget
import komikun.vpn.policy.RoutePolicy
import komikun.vpn.policy.SystemVpnPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore

/**
 * Per-source routing mode for the in-app VPN. There is exactly one tunnel/profile and switching
 * is manual: a source either rides the active profile or goes direct — there is no per-source
 * profile selection (a per-source profile override would mean more than one tunnel).
 */
enum class SourceVpnMode {
    /** Ride the active profile through the in-app proxy (the default). */
    USE_VPN,

    /** Never route through the in-app proxy. */
    DIRECT,
}

/**
 * Per-source override of the WebRTC/WebTransport document-start mitigation for tunneled
 * WebViews. [INHERIT] follows the global setting; the source's explicit choice overrides it in
 * either direction without changing routing.
 */
enum class SourceWebRtcMitigation {
    /** Follow the global WebRTC mitigation setting. */
    INHERIT,

    /** Apply the mitigation in this source's tunneled WebViews. */
    ENABLED,

    /** Skip the mitigation in this source's tunneled WebViews; proxying continues. */
    DISABLED,
}

/**
 * All persisted state of the in-app VPN feature, stored under the `pref_vpn_` key prefix so
 * backup/SyncYomi exclusion can be decided by prefix alone ([isVpnPreferenceKey]).
 *
 * Pure `PreferenceStore`-based (no Android classes): unit-testable with `InMemoryPreferenceStore`.
 */
class VpnPreferences(
    private val preferenceStore: PreferenceStore,
) {

    companion object {
        const val KEY_PREFIX = "pref_vpn_"

        private const val KEY_ENABLED = "${KEY_PREFIX}enabled"
        private const val KEY_ON_DEMAND = "${KEY_PREFIX}on_demand"
        private const val KEY_ACTIVE_PROFILE = "${KEY_PREFIX}active_profile"
        private const val KEY_PROFILES_METADATA = "${KEY_PREFIX}profiles"
        private const val KEY_DNS_OVERRIDE = "${KEY_PREFIX}dns_override"
        private const val KEY_MTU_OVERRIDE = "${KEY_PREFIX}mtu_override"
        private const val KEY_IDLE_TIMEOUT = "${KEY_PREFIX}idle_timeout"
        private const val KEY_MIN_HOLD = "${KEY_PREFIX}min_hold"
        private const val KEY_SYSTEM_VPN_POLICY = "${KEY_PREFIX}system_vpn_policy"
        private const val KEY_USER_DISCONNECTED = "${KEY_PREFIX}user_disconnected"
        private const val KEY_WEBVIEW_TUNNELING = "${KEY_PREFIX}webview_tunneling"
        private const val KEY_WEBVIEW_WEBRTC_MITIGATION = "${KEY_PREFIX}webview_webrtc_mitigation"

        const val IDLE_TIMEOUT_DEFAULT = 90
        const val IDLE_TIMEOUT_MIN = 15
        const val IDLE_TIMEOUT_MAX = 3600
        const val MIN_HOLD_DEFAULT = 15
        const val MIN_HOLD_MIN = 0
        const val MIN_HOLD_MAX = 300

        /**
         * MTU override range. 0 means "use the profile/default MTU"; any other accepted value is
         * within [MTU_OVERRIDE_MIN]..[MTU_OVERRIDE_MAX] (the WG Tunnel parser's own MTU bounds).
         */
        const val MTU_OVERRIDE_MIN = 576
        const val MTU_OVERRIDE_MAX = 9000
        const val PROFILE_NAME_MAX_LENGTH = 64

        fun sourceModeKey(sourceId: Long): String = "${KEY_PREFIX}source_${sourceId}_mode"

        fun sourceWebRtcMitigationKey(sourceId: Long): String =
            "${KEY_PREFIX}source_${sourceId}_webrtc_mitigation"

        /** Per-route-target tunnel toggle key; one key per [KunRouteTarget] entry. */
        fun targetKey(target: KunRouteTarget): String = "${KEY_PREFIX}target_${target.name.lowercase()}"
    }

    /** True for every key this feature owns (master + metadata + per-source + per-target keys). */
    fun isVpnPreferenceKey(key: String): Boolean = key.startsWith(KEY_PREFIX)

    // --- Master state ---------------------------------------------------------------

    val enabled: Preference<Boolean> = preferenceStore.getBoolean(KEY_ENABLED, false)

    val onDemand: Preference<Boolean> = preferenceStore.getBoolean(KEY_ON_DEMAND, true)

    val activeProfileId: Preference<String> = preferenceStore.getString(KEY_ACTIVE_PROFILE, "")

    /** JSON array of [komikun.vpn.profile.VpnProfileMetadata]; kept as a raw string here. */
    val profilesMetadata: Preference<String> = preferenceStore.getString(KEY_PROFILES_METADATA, "[]")

    val dnsOverride: Preference<String> = preferenceStore.getString(KEY_DNS_OVERRIDE, "")

    val userDisconnectedLatch: Preference<Boolean> = preferenceStore.getBoolean(KEY_USER_DISCONNECTED, false)

    val mtuOverrideRaw: Preference<Int> = preferenceStore.getInt(KEY_MTU_OVERRIDE, 0)

    val idleTimeoutSecondsRaw: Preference<Int> = preferenceStore.getInt(KEY_IDLE_TIMEOUT, IDLE_TIMEOUT_DEFAULT)

    val minHoldSecondsRaw: Preference<Int> = preferenceStore.getInt(KEY_MIN_HOLD, MIN_HOLD_DEFAULT)

    private val webViewTunnelingRaw: Preference<Boolean> =
        preferenceStore.getBoolean(KEY_WEBVIEW_TUNNELING, true)

    private val webViewWebRtcMitigationRaw: Preference<Boolean> =
        preferenceStore.getBoolean(KEY_WEBVIEW_WEBRTC_MITIGATION, true)

    private val _webRtcMitigationRevision = MutableStateFlow(0L)

    /**
     * Monotonic revision bumped whenever the global or a per-source WebRTC mitigation setting is
     * written. Compose callers observe it so a live change reaches newly created WebViews instead
     * of reading a stale value at composition time.
     */
    val webRtcMitigationRevision: StateFlow<Long> = _webRtcMitigationRevision.asStateFlow()

    // --- Typed, coerced views ----------------------------------------------------------

    fun isEnabled(): Boolean = enabled.get()

    fun setEnabled(value: Boolean) {
        enabled.set(value)
    }

    fun isOnDemand(): Boolean = onDemand.get()

    fun setOnDemand(value: Boolean) {
        onDemand.set(value)
    }

    /** Idle timeout in seconds; values outside [IDLE_TIMEOUT_MIN]..[IDLE_TIMEOUT_MAX] fall back to the default. */
    fun idleTimeoutSeconds(): Int = coerce(idleTimeoutSecondsRaw.get(), IDLE_TIMEOUT_MIN, IDLE_TIMEOUT_MAX, IDLE_TIMEOUT_DEFAULT)

    fun setIdleTimeoutSeconds(value: Int) {
        idleTimeoutSecondsRaw.set(value)
    }

    /** Minimum hold in seconds; values outside [MIN_HOLD_MIN]..[MIN_HOLD_MAX] fall back to the default. */
    fun minHoldSeconds(): Int = coerce(minHoldSecondsRaw.get(), MIN_HOLD_MIN, MIN_HOLD_MAX, MIN_HOLD_DEFAULT)

    fun setMinHoldSeconds(value: Int) {
        minHoldSecondsRaw.set(value)
    }

    /** MTU override; negative values are coerced to 0 (= use the profile/default MTU). */
    fun mtuOverride(): Int = mtuOverrideRaw.get().coerceAtLeast(0)

    fun setMtuOverride(value: Int) {
        mtuOverrideRaw.set(value.coerceAtLeast(0))
    }

    /**
     * What to do while a system VPN is active. An unknown stored value falls back to the
     * default ([SystemVpnPolicy.ALLOW_WITH_WARNING]) rather than failing closed, matching the
     * other enum-backed settings.
     */
    fun systemVpnPolicy(): SystemVpnPolicy {
        val raw = preferenceStore.getString(KEY_SYSTEM_VPN_POLICY, SystemVpnPolicy.ALLOW_WITH_WARNING.name).get()
        return SystemVpnPolicy.entries.firstOrNull { it.name == raw }
            ?: SystemVpnPolicy.ALLOW_WITH_WARNING
    }

    fun setSystemVpnPolicy(policy: SystemVpnPolicy) {
        preferenceStore.getString(KEY_SYSTEM_VPN_POLICY, SystemVpnPolicy.ALLOW_WITH_WARNING.name).set(policy.name)
    }

    fun isUserDisconnectedLatched(): Boolean = userDisconnectedLatch.get()

    fun setUserDisconnectedLatched(value: Boolean) {
        userDisconnectedLatch.set(value)
    }

    /** Clears the connection latch (called by an explicit connect). */
    fun clearConnectionLatches() {
        userDisconnectedLatch.set(false)
    }

    /**
     * Whether WebView traffic (main WebView + login WebViews) rides the tunnel when it is up.
     * Default true: WebView sessions are app activities that should follow the VPN like any
     * other app-default traffic.
     */
    fun isWebViewTunneling(): Boolean = webViewTunnelingRaw.get()

    fun setWebViewTunneling(value: Boolean) {
        webViewTunnelingRaw.set(value)
    }

    /**
     * Global WebRTC/WebTransport document-start mitigation for tunneled WebViews. Default true:
     * tunnel-required WebViews get the best-effort script unless explicitly disabled.
     */
    fun isWebRtcMitigationEnabled(): Boolean = webViewWebRtcMitigationRaw.get()

    fun setWebRtcMitigation(value: Boolean) {
        webViewWebRtcMitigationRaw.set(value)
        bumpWebRtcMitigationRevision()
    }

    // --- Per-source overrides ------------------------------------------------------------

    /**
     * The source's mode. An unknown stored value (or none) resolves to [SourceVpnMode.USE_VPN]:
     * the VPN default is "ride the active profile", and a corrupt setting must not silently
     * downgrade a source to direct.
     */
    fun sourceMode(sourceId: Long): SourceVpnMode {
        val name = sourceModePreference(sourceId).get()
        return SourceVpnMode.entries.firstOrNull { it.name == name } ?: SourceVpnMode.USE_VPN
    }

    fun setSourceMode(sourceId: Long, mode: SourceVpnMode) {
        sourceModePreference(sourceId).set(mode.name)
    }

    /**
     * This source's WebRTC mitigation override. An unknown stored value (or none) resolves to
     * [SourceWebRtcMitigation.INHERIT], so a corrupt setting follows the global choice.
     */
    fun sourceWebRtcMitigation(sourceId: Long): SourceWebRtcMitigation {
        val name = sourceWebRtcMitigationPreference(sourceId).get()
        return SourceWebRtcMitigation.entries.firstOrNull { it.name == name }
            ?: SourceWebRtcMitigation.INHERIT
    }

    fun setSourceWebRtcMitigation(sourceId: Long, mode: SourceWebRtcMitigation) {
        sourceWebRtcMitigationPreference(sourceId).set(mode.name)
        bumpWebRtcMitigationRevision()
    }

    private fun bumpWebRtcMitigationRevision() {
        _webRtcMitigationRevision.value = _webRtcMitigationRevision.value + 1L
    }

    /**
     * Whether tunneled WebViews for [sourceId] should receive the WebRTC/WebTransport
     * document-start mitigation: a source's ENABLED/DISABLED overrides the global setting in
     * either direction; null or INHERIT uses the global setting. This never affects routing.
     */
    fun isWebRtcMitigationEnabled(sourceId: Long?): Boolean =
        when (sourceId?.let { sourceWebRtcMitigation(it) } ?: SourceWebRtcMitigation.INHERIT) {
            SourceWebRtcMitigation.INHERIT -> isWebRtcMitigationEnabled()
            SourceWebRtcMitigation.ENABLED -> true
            SourceWebRtcMitigation.DISABLED -> false
        }

    // --- Per-target toggles ----------------------------------------------------------------

    /**
     * Whether [target]'s traffic tunnels when the feature is on and a profile is active. The
     * default per target comes from [RoutePolicy.defaultTargetTunnelEnabled]; an unknown stored
     * value falls back to that default. [KunRouteTarget.SYNC_GOOGLE_DRIVE] is always direct
     * (its transport cannot bind), so its toggle is inert — see [setTargetTunnelEnabled].
     */
    fun isTargetTunnelEnabled(target: KunRouteTarget): Boolean {
        val default = RoutePolicy.defaultTargetTunnelEnabled(target)
        return when (targetPreference(target).get()) {
            "true" -> true
            "false" -> false
            else -> default // unset or unknown value: the per-target default
        }
    }

    fun setTargetTunnelEnabled(target: KunRouteTarget, value: Boolean) {
        if (!RoutePolicy.isTargetAvailable(target)) return // Google Drive is always direct; no toggle
        targetPreference(target).set(value.toString())
    }

    private fun sourceModePreference(sourceId: Long): Preference<String> =
        preferenceStore.getString(sourceModeKey(sourceId), SourceVpnMode.USE_VPN.name)

    private fun sourceWebRtcMitigationPreference(sourceId: Long): Preference<String> =
        preferenceStore.getString(
            sourceWebRtcMitigationKey(sourceId),
            SourceWebRtcMitigation.INHERIT.name,
        )

    private fun targetPreference(target: KunRouteTarget): Preference<String> =
        preferenceStore.getString(targetKey(target), "")

    private fun coerce(value: Int, min: Int, max: Int, fallback: Int): Int =
        if (value in min..max) value else fallback
}
