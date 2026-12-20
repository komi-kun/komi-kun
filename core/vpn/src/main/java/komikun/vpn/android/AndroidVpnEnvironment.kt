// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.wgtunnel.backend.system.NetworkMonitor
import com.wgtunnel.backend.system.NetworkSnapshot
import komikun.vpn.policy.LocalNetworkPermissionState
import komikun.vpn.tunnel.VpnEnvironment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Android [VpnEnvironment]: system-VPN detection through [ConnectivityManager].
 *
 * The active-network probe is the cheap signal: a network whose capabilities carry
 * [NetworkCapabilities.TRANSPORT_VPN] means a system VPN owns the default route. The conservative
 * probe additionally walks [ConnectivityManager.getAllNetworks] — a second VPN (or a split tunnel
 * we cannot see on the active network) is still a conflict we refuse to paper over, matching the
 * "conservative allNetworks probe" policy of the routing design. Own-package ownership is not
 * detectable for the userspace proxy (we own no network), so every TRANSPORT_VPN network counts.
 *
 * [systemVpnActive] is the observable mirror of the probe (kept in sync by the connectivity
 * callbacks and the initial scoped probe); the [VpnEnvironment] methods re-probe on demand.
 */
class AndroidVpnEnvironment(
    context: Context,
    scope: CoroutineScope,
) : VpnEnvironment {

    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    private val localNetworkPermission = AndroidLocalNetworkPermission(context)

    private val _systemVpnActive = MutableStateFlow(false)

    /** Observable system-VPN state, refreshed by the connectivity callbacks and the first probe. */
    val systemVpnActive: StateFlow<Boolean> = _systemVpnActive.asStateFlow()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            refresh()
        }

        override fun onLost(network: Network) {
            refresh()
        }

        override fun onCapabilitiesChanged(
            network: Network,
            capabilities: NetworkCapabilities,
        ) {
            refresh()
        }
    }

    init {
        // Registration stays synchronous: the no-Handler overload binds to the calling thread's
        // Looper, and the host constructs this on the main thread. The initial probe itself is a
        // binder round-trip, so it runs off the main thread on [scope].
        runCatching {
            connectivity.registerDefaultNetworkCallback(callback)
        }.onFailure {
            // A failed registration degrades to on-demand probing only — the VpnEnvironment
            // methods re-probe every call; never crash the feature over the monitor.
        }
        scope.launch { refresh() }
    }

    override fun hasSystemVpnActive(): Boolean = probeSystemVpn()

    override fun isNetworkAvailable(): Boolean = probeNetworkAvailable()

    override fun localNetworkPermissionState(): LocalNetworkPermissionState =
        localNetworkPermission.state()

    /** Stops the connectivity monitor (called by the host on close). */
    fun stop() {
        runCatching { connectivity.unregisterNetworkCallback(callback) }
    }

    private fun refresh() {
        _systemVpnActive.value = probeSystemVpn()
    }

    /** Pure-probe seam: the real implementation queries [ConnectivityManager]. */
    fun probeSystemVpn(): Boolean {
        val active = connectivity.activeNetwork
        if (active != null) {
            val caps = connectivity.getNetworkCapabilities(active)
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) return true
        }
        return runCatching {
            connectivity.allNetworks.any { network ->
                connectivity.getNetworkCapabilities(network)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
        }.getOrDefault(false)
    }

    private fun probeNetworkAvailable(): Boolean {
        val active = connectivity.activeNetwork ?: return false
        val caps = connectivity.getNetworkCapabilities(active)
        return caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }
}

/**
 * [NetworkMonitor] implementation for the WG Tunnel backend: a [StateFlow] of the
 * last-known android snapshot, refreshed from [ConnectivityManager] callbacks. The key is the
 * network instance's identity hash as a string: [Network]'s numeric net id is hidden API, and
 * a recreated network is a distinct instance anyway, so two networks are never confused.
 */
class AndroidNetworkMonitor(
    context: Context,
    scope: CoroutineScope,
) : NetworkMonitor {

    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val _networkState = MutableStateFlow<NetworkSnapshot?>(null)
    override val networkState: StateFlow<NetworkSnapshot?> = _networkState.asStateFlow()

    /**
     * Stable per-instance key for a [Network]. [Network]'s numeric net id is hidden API, so the
     * identity hash stands in: the same [Network] instance always hashes the same, and a recreated
     * network is a distinct instance (hence a distinct snapshot) by construction.
     */
    private fun networkKey(network: Network): String = System.identityHashCode(network).toString()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            snapshotFor(network)
        }

        override fun onLost(network: Network) {
            if (_networkState.value?.key == networkKey(network)) {
                _networkState.value = null
            }
        }

        override fun onCapabilitiesChanged(
            network: Network,
            capabilities: NetworkCapabilities,
        ) {
            snapshotFor(network, capabilities)
        }
    }

    init {
        runCatching {
            connectivity.registerDefaultNetworkCallback(callback)
        }
        // The initial snapshot is a binder round-trip; keep it off the main thread.
        scope.launch {
            connectivity.activeNetwork?.let { snapshotFor(it) }
        }
    }

    fun close() {
        runCatching { connectivity.unregisterNetworkCallback(callback) }
    }

    private fun snapshotFor(network: Network) {
        snapshotFor(network, connectivity.getNetworkCapabilities(network))
    }

    private fun snapshotFor(
        network: Network,
        capabilities: NetworkCapabilities?,
    ) {
        // hasIpv6 is only a real reading on a usable/validated network (the library treats
        // anything else as Unknown); onCapabilitiesChanged on a non-validated network must not
        // claim an IPv6 reading. The platform exposes no NET_CAPABILITY_IPV6, so the reading
        // comes from the host interface table (non-loopback interfaces with a global IPv6
        // address); phase 2 owns the full implementation.
        val validated =
            capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ?: false
        val hasIpv6 = if (validated) {
            hostHasGlobalIpv6()
        } else {
            null
        }
        _networkState.value = NetworkSnapshot(
            key = networkKey(network),
            hasIpv6 = hasIpv6,
            isUsable = validated,
            network = network,
            isValidated = validated,
        )
    }

    private fun hostHasGlobalIpv6(): Boolean = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces().asSequence().any { iface ->
            !iface.isLoopback && iface.isUp && iface.interfaceAddresses.asSequence().any {
                it.address is java.net.Inet6Address && !(it.address as java.net.Inet6Address).isLinkLocalAddress
            }
        }
    }.getOrDefault(false)
}
