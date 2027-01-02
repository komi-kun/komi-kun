// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.routing

import komikun.network.KunDefaultProxyDecision
import komikun.vpn.tunnel.TunnelPhase
import komikun.vpn.tunnel.VpnTunnelState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI

class ExtensionProxyWiringTest {

    private val publicUri = URI("https://example.com/page")

    private class FakeRelay : WebViewProxyRelay {
        var endpointValue: WebViewRelayEndpoint? = null
            private set
        var starts: Int = 0
            private set
        var stops: Int = 0
            private set

        override val endpoint: WebViewRelayEndpoint?
            get() = endpointValue

        override fun start(): WebViewRelayEndpoint {
            starts++
            return (endpointValue ?: WebViewRelayEndpoint("127.0.0.1", 43210)).also { endpointValue = it }
        }

        override fun stop() {
            stops++
            endpointValue = null
        }
    }

    private fun tunnel(phase: TunnelPhase, profile: String = "p1", generation: Long = 1L) =
        VpnTunnelState(phase = phase, activeProfileId = profile, generation = generation)

    @Test
    fun `ready state requires an enabled feature active profile and UP tunnel serving that profile`() {
        assertEquals(
            ExtensionProxyWiringState(true, "p1", true),
            ExtensionProxyWiring.state(
                featureEnabled = true,
                activeProfileId = "p1",
                tunnelState = tunnel(TunnelPhase.UP, "p1"),
            ),
        )
        // Feature off: not ready even though the tunnel is UP.
        assertFalse(
            ExtensionProxyWiring.state(false, "p1", tunnel(TunnelPhase.UP, "p1")).tunnelUpForActiveProfile,
        )
        // No active profile: not ready.
        assertFalse(
            ExtensionProxyWiring.state(true, " ", tunnel(TunnelPhase.UP, "p1")).tunnelUpForActiveProfile,
        )
        // Tunnel still bound to the old profile: not ready for the new one.
        assertFalse(
            ExtensionProxyWiring.state(true, "p2", tunnel(TunnelPhase.UP, "p1")).tunnelUpForActiveProfile,
        )
        // Any non-UP phase (including a retiring live phase) is not ready.
        listOf(TunnelPhase.IDLE, TunnelPhase.STARTING, TunnelPhase.DRAINING, TunnelPhase.DOWN, TunnelPhase.ERROR)
            .forEach { phase ->
                assertFalse(
                    ExtensionProxyWiring.state(true, "p1", tunnel(phase, "p1")).tunnelUpForActiveProfile,
                    "phase $phase must not be treated as ready",
                )
            }
    }

    @Test
    fun `refreshIfActive skips before routing install and after close`() {
        val calls = mutableListOf<ExtensionProxyWiringState>()
        val wiring = ExtensionProxyWiringState(true, "p1", tunnelUpForActiveProfile = true)

        assertTrue(
            ExtensionProxyWiring.refreshIfActive(
                routingInstalled = true,
                closed = false,
                wiring = wiring,
                refresh = { calls += it },
            ),
        )
        assertEquals(listOf(wiring), calls)

        calls.clear()
        assertFalse(
            ExtensionProxyWiring.refreshIfActive(
                routingInstalled = false,
                closed = false,
                wiring = wiring,
                refresh = { calls += it },
            ),
        )
        assertFalse(
            ExtensionProxyWiring.refreshIfActive(
                routingInstalled = true,
                closed = true,
                wiring = wiring,
                refresh = { calls += it },
            ),
        )
        assertTrue(calls.isEmpty(), "no relay refresh may run before install or after close: $calls")
    }

    @Test
    fun `extension relay lifecycle follows the host wiring snapshot across tunnel and feature changes`() {
        val relay = FakeRelay()
        val manager = ExtensionProxyRelayManager(relay)
        var routingInstalled = false
        var closed = false
        var featureEnabled = true
        var activeProfileId = "p1"
        var tunnelState = tunnel(TunnelPhase.UP, "p1")

        fun publish() {
            val wiring = ExtensionProxyWiring.state(featureEnabled, activeProfileId, tunnelState)
            ExtensionProxyWiring.refreshIfActive(routingInstalled, closed, wiring) { state ->
                manager.refresh(
                    featureEnabled = state.featureEnabled,
                    activeProfileId = state.activeProfileId,
                    tunnelUpForActiveProfile = state.tunnelUpForActiveProfile,
                )
            }
        }

        // Before installRouting the relay must stay unstarted and the selector delegate.
        publish()
        assertEquals(0, relay.starts)
        assertEquals(KunDefaultProxyDecision.DelegateSystem, manager.decide(publicUri))

        // Install + UP tunnel for p1: relay starts and the selector proxies to it.
        routingInstalled = true
        publish()
        assertEquals(1, relay.starts)
        assertEquals(KunDefaultProxyDecision.Proxy("127.0.0.1", 43210), manager.decide(publicUri))

        // Leaving UP stops the relay and fails closed (the snapshot is published before stop).
        tunnelState = tunnel(TunnelPhase.DOWN, "p1")
        publish()
        assertEquals(1, relay.stops)
        assertEquals(KunDefaultProxyDecision.Fail, manager.decide(publicUri))
        assertNull(manager.snapshot().relayEndpoint)

        // Tunnel returns UP for p1: relay restarts and proxies again.
        tunnelState = tunnel(TunnelPhase.UP, "p1", generation = 2L)
        publish()
        assertEquals(2, relay.starts)
        assertEquals(KunDefaultProxyDecision.Proxy("127.0.0.1", 43210), manager.decide(publicUri))

        // Feature off: relay stops and the selector delegates to the system.
        featureEnabled = false
        publish()
        assertEquals(2, relay.stops)
        assertEquals(KunDefaultProxyDecision.DelegateSystem, manager.decide(publicUri))

        // Re-enabled, but closed/uninstalled host must not restart the relay.
        featureEnabled = true
        closed = true
        publish()
        assertEquals(2, relay.starts)
        assertEquals(KunDefaultProxyDecision.DelegateSystem, manager.decide(publicUri))
    }
}
