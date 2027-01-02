// SPDX-License-Identifier: Apache-2.0
package komikun.vpn

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.network.NetworkPreferences
import komikun.network.KunRouteTarget
import komikun.vpn.android.VpnHost
import komikun.vpn.model.VpnException
import komikun.vpn.policy.LocalNetworkPermissionState
import komikun.vpn.policy.SystemVpnPolicy
import komikun.vpn.prefs.SourceVpnMode
import komikun.vpn.prefs.SourceWebRtcMitigation
import komikun.vpn.prefs.VpnPreferences
import komikun.vpn.profile.ProfileImportResult
import komikun.vpn.profile.VpnProfileMetadata
import komikun.vpn.profile.VpnProfileRepository
import komikun.vpn.tunnel.ProxyEndpoint
import komikun.vpn.tunnel.VpnTunnelManager
import komikun.vpn.tunnel.VpnTunnelState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import mihon.core.metro.AppCoroutineScope
import tachiyomi.core.common.preference.PreferenceStore

/**
 * The app-facing controller of the in-app VPN feature: the single entry point the settings
 * screens, the startup wiring and every feature caller go through. It owns the [VpnHost]
 * (the whole Android feature graph + the process-wide [komikun.network.KunNetworkRoutingProvider])
 * and translates user intents into host/manager calls.
 *
 * The tunnel is a userspace WireGuard proxy over WG Tunnel's authenticated loopback HTTP
 * listener (WebView traffic goes through the app-owned authenticated loopback relay): there is
 * no OS-level VPN slot, no system consent flow and no VPN service lifecycle. Construction is
 * graph-scoped ([SingleIn] over [AppScope]); [installRouting] is called once from `App.onCreate`
 * — main process only.
 */
@SingleIn(AppScope::class)
@Inject
class VpnController(
    context: Context,
    preferenceStore: PreferenceStore,
    @AppCoroutineScope appScope: CoroutineScope,
    private val networkPreferences: NetworkPreferences,
) {

    /** The feature graph (manager, profiles, preferences) and the routing provider itself. */
    val host: VpnHost = VpnHost(
        context = context,
        preferenceStore = preferenceStore,
        notificationStrings = AndroidVpnNotificationStrings(context),
        dohProviderId = { networkPreferences.dohProvider.get() },
        appScope = appScope,
    )

    val preferences: VpnPreferences = host.preferences
    val profiles: VpnProfileRepository = host.profiles
    val manager: VpnTunnelManager = host.manager

    /** Live tunnel state (phase, active profile, generation, last failure). */
    val state: StateFlow<VpnTunnelState> = manager.state

    /** Bumped when a route-affecting preference changes (app-default/source clients observe it). */
    val routeGeneration: StateFlow<Long> = host.routeGeneration

    /** Bumped when a change also affects the per-source route (master switch / source mode). */
    val sourceRouteGeneration: StateFlow<Long> = host.sourceRouteGeneration

    /** Whether an OS-level (system) VPN is currently connected, as observed by the feature host. */
    val systemVpnActive: StateFlow<Boolean> = host.systemVpnActive

    /** The current loopback proxy endpoint (listeners + credentials); null until allocated. */
    val proxyEndpoint: StateFlow<ProxyEndpoint?> = host.proxyEndpoint

    /**
     * Bumped when the global or a per-source WebRTC/WebTransport mitigation setting is written.
     * Not a routing change: nothing is evicted, but WebView creators observe it so a live change
     * applies to newly created WebViews.
     */
    val webRtcMitigationRevision: StateFlow<Long> = preferences.webRtcMitigationRevision

    /**
     * Starts the tunnel for the active profile, clearing the user-disconnect latch and the
     * backoff/circuit state. Throws [komikun.vpn.model.VpnRouteException] (fail closed) when the
     * start is refused; callers surface it.
     */
    suspend fun connect() {
        withContext(Dispatchers.IO + NonCancellable) { manager.connect() }
    }

    /** Stops the tunnel and latches the explicit-user-disconnect state. */
    suspend fun disconnect() {
        withContext(Dispatchers.IO + NonCancellable) { manager.disconnect() }
    }

    /**
     * Master switch. The new value is persisted FIRST, then the manager is told: disabling
     * retires the tunnel and releases every lease; enabling deliberately does not auto-start
     * anything (the next explicit connect / on-demand request starts it). Enabling/disabling
     * changes both app-default and source routes, so both generations bump.
     */
    suspend fun setEnabled(enabled: Boolean) {
        withContext(Dispatchers.IO + NonCancellable) {
            preferences.setEnabled(enabled)
            if (enabled) {
                manager.onFeatureEnabled()
            } else {
                manager.onFeatureDisabled()
            }
            // Global WebView routing: enabling applies the process-wide override + binds the
            // loopback relay before returning; disabling confirms the clear and stops the relay.
            host.syncWebViewGlobalMode()
            host.notifyRoutingPolicyChanged(affectsSources = true)
        }
    }

    /**
     * Selects the active profile (null/blank clears it). While a tunnel is live the manager
     * retires the old generation and starts the new profile; leases survive the switch.
     */
    suspend fun selectActiveProfile(profileId: String?) {
        withContext(Dispatchers.IO + NonCancellable) {
            val old = profiles.activeProfileId().ifBlank { null }
            profiles.setActive(profileId)
            val new = profiles.activeProfileId().ifBlank { null }
            if (old != new) {
                manager.onActiveProfileChanged(old, new)
            }
        }
    }

    /**
     * Deletes a profile (metadata + encrypted blob). Deleting the ACTIVE profile clears it and
     * retires/restarts the tunnel accordingly, so no generation keeps serving a deleted config.
     */
    suspend fun deleteProfile(profileId: String): Boolean {
        return withContext(Dispatchers.IO + NonCancellable) {
            val old = profiles.activeProfileId().ifBlank { null }
            val deleted = profiles.delete(profileId)
            if (deleted && old != null && profiles.activeProfileId().isBlank()) {
                manager.onActiveProfileChanged(old, null)
            }
            deleted
        }
    }

    /** Renames a profile; throws [komikun.vpn.model.VpnProfileException] on an invalid name. */
    fun renameProfile(profileId: String, name: String): Boolean =
        profiles.rename(profileId, name)

    /** Imports a WireGuard config (raw text); [displayName] overrides the inferred name. */
    fun importConfig(rawText: String, displayName: String? = null): ProfileImportResult =
        profiles.importConfig(rawText, displayName)

    fun listProfiles(): List<VpnProfileMetadata> = profiles.list()

    /** Whether the active profile's encrypted blob can be decrypted and parsed right now. */
    fun isProfileReadable(id: String): Boolean = profiles.isReadable(id)

    fun activeProfileId(): String = profiles.activeProfileId()

    /** The source's routing mode ([SourceVpnMode.USE_VPN] unless explicitly direct). */
    fun sourceMode(sourceId: Long): SourceVpnMode = preferences.sourceMode(sourceId)

    /** Persists a source's routing mode and refreshes every source client's route generation. */
    fun setSourceMode(sourceId: Long, mode: SourceVpnMode) {
        preferences.setSourceMode(sourceId, mode)
        host.notifyRoutingPolicyChanged(affectsSources = true)
    }

    /** Whether [target]'s traffic tunnels when the feature is on and a profile is active. */
    fun isTargetTunnelEnabled(target: KunRouteTarget): Boolean =
        preferences.isTargetTunnelEnabled(target)

    /**
     * Persists a target's tunnel toggle and refreshes app-default clients. Per-target clients
     * (sync, OCR models, audio, uploaders, Discord) resolve their own target route per request.
     */
    fun setTargetTunnelEnabled(target: KunRouteTarget, enabled: Boolean) {
        preferences.setTargetTunnelEnabled(target, enabled)
        host.notifyRoutingPolicyChanged(affectsSources = false)
    }

    /** Whether WebView traffic rides the tunnel when it is up. */
    fun webViewTunneling(): Boolean = preferences.isWebViewTunneling()

    /**
     * Persists the global WebView tunneling switch and refreshes app-default clients. Suspends:
     * turning it on applies the process-wide WebView proxy override and binds the loopback relay
     * before returning; turning it off confirms the override clear and stops the relay (fail
     * closed if the clear cannot be confirmed; direct WebViews stay blocked until it is).
     */
    suspend fun setWebViewTunneling(enabled: Boolean) {
        withContext(Dispatchers.IO + NonCancellable) {
            preferences.setWebViewTunneling(enabled)
            host.syncWebViewGlobalMode()
            host.notifyRoutingPolicyChanged(affectsSources = false)
        }
    }

    /** Whether tunneled WebViews get the WebRTC/WebTransport document-start mitigation. */
    fun webRtcMitigation(): Boolean = preferences.isWebRtcMitigationEnabled()

    /**
     * Persists the global WebRTC mitigation switch. This never changes routing, so no client
     * or generation refresh is needed.
     */
    fun setWebRtcMitigation(enabled: Boolean) {
        preferences.setWebRtcMitigation(enabled)
    }

    /** The source's WebRTC mitigation override ([SourceWebRtcMitigation.INHERIT] by default). */
    fun sourceWebRtcMitigation(sourceId: Long): SourceWebRtcMitigation =
        preferences.sourceWebRtcMitigation(sourceId)

    /** Persists a source's WebRTC mitigation override; routing is unchanged. */
    fun setSourceWebRtcMitigation(sourceId: Long, mode: SourceWebRtcMitigation) {
        preferences.setSourceWebRtcMitigation(sourceId, mode)
    }

    /** Resolved mitigation setting for [sourceId] (null = global), without changing routes. */
    fun isWebRtcMitigationEnabled(sourceId: Long?): Boolean =
        preferences.isWebRtcMitigationEnabled(sourceId)

    /** Persists the numeric DNS override and restarts a live tunnel with the new config. */
    suspend fun setDnsOverride(value: String) {
        withContext(Dispatchers.IO + NonCancellable) {
            preferences.dnsOverride.set(value.trim())
            manager.onProfileConfigChanged()
        }
    }

    /** Persists the MTU override and restarts a live tunnel with the new config. */
    suspend fun setMtuOverride(value: Int) {
        withContext(Dispatchers.IO + NonCancellable) {
            preferences.setMtuOverride(value)
            manager.onProfileConfigChanged()
        }
    }

    /** Persists the system-VPN policy and applies it to the current system-VPN state. */
    suspend fun setSystemVpnPolicy(policy: SystemVpnPolicy) {
        withContext(Dispatchers.IO + NonCancellable) {
            preferences.setSystemVpnPolicy(policy)
            manager.onSystemVpnChanged(systemVpnActive.value)
        }
    }

    /** Whether on-demand starts are allowed (the tunnel still never auto-starts on enable). */
    fun setOnDemand(enabled: Boolean) {
        preferences.setOnDemand(enabled)
    }

    fun setIdleTimeoutSeconds(value: Int) {
        preferences.setIdleTimeoutSeconds(value)
    }

    fun setMinHoldSeconds(value: Int) {
        preferences.setMinHoldSeconds(value)
    }

    /** Registers the host as the process-wide routing provider. Idempotent. */
    fun installRouting() {
        host.installRouting()
    }

    /**
     * Current Android Local Network Protection state (enforced only on API 37+ with targetSdk
     * 37+). Loopback/public endpoints are never gated; a local-network peer endpoint or direct
     * LAN source URL needs the permission while enforced.
     */
    fun localNetworkPermissionState(): LocalNetworkPermissionState =
        host.localNetworkPermissionState()

    /**
     * Re-evaluates Local Network Protection after a grant/revocation or a return from OS
     * settings: the manager retires a live local-network tunnel fail-closed on revocation and
     * clears a prior permission failure once granted. Records the state only; it never prompts.
     *
     * Best effort: a long transition can refuse the refresh (e.g. TUNNEL_SWITCHING), which must
     * never crash the settings screen; the failure is swallowed (never logged or surfaced) and
     * the caller's subsequent state read still reflects the current permission state.
     */
    suspend fun refreshLocalNetworkPermission() {
        withContext(Dispatchers.IO + NonCancellable) {
            try {
                host.refreshLocalNetworkPermission()
            } catch (_: VpnException) {
                // Transition still in flight: the next resume/refresh retries.
            } catch (_: Exception) {
                // Best effort for any other failure; state read still updates.
            }
        }
    }
}
