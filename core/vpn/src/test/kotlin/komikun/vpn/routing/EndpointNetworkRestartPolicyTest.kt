// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.routing

import com.wgtunnel.parser.Config
import komikun.vpn.config.ConfigProcessor
import komikun.vpn.tunnel.TunnelPhase
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EndpointNetworkRestartPolicyTest {

    private companion object {
        const val PRIVATE_KEY = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE="
        const val PEER_PUBLIC_KEY = "AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI="
    }

    private fun config(endpoint: String): Config {
        val raw = """
            [Interface]
            PrivateKey = $PRIVATE_KEY
            Address = 10.13.0.2/32
            DNS = 1.1.1.1

            [Peer]
            PublicKey = $PEER_PUBLIC_KEY
            AllowedIPs = 0.0.0.0/0, ::/0
            Endpoint = $endpoint
        """.trimIndent()
        val canonical = ConfigProcessor.sanitizeAndParse(raw).canonicalConfig
        return Config.parseQuickString(canonical)
    }

    @Test
    fun `hostname endpoint restarts on live enabled unlatched phases`() {
        val hostname = config("vpn.example.com:51820")
        for (phase in listOf(TunnelPhase.STARTING, TunnelPhase.UP, TunnelPhase.DRAINING)) {
            assertTrue(
                EndpointNetworkRestartPolicy.shouldRestart(hostname, phase, featureEnabled = true, userDisconnected = false),
                "phase $phase",
            )
        }
    }

    @Test
    fun `hostname endpoint does not restart when not live or disabled or latched`() {
        val hostname = config("vpn.example.com:51820")
        for (phase in listOf(TunnelPhase.IDLE, TunnelPhase.DOWN, TunnelPhase.ERROR)) {
            assertFalse(
                EndpointNetworkRestartPolicy.shouldRestart(hostname, phase, featureEnabled = true, userDisconnected = false),
                "phase $phase",
            )
        }
        assertFalse(
            EndpointNetworkRestartPolicy.shouldRestart(hostname, TunnelPhase.UP, featureEnabled = false, userDisconnected = false),
        )
        assertFalse(
            EndpointNetworkRestartPolicy.shouldRestart(hostname, TunnelPhase.UP, featureEnabled = true, userDisconnected = true),
        )
    }

    @Test
    fun `numeric endpoint never restarts`() {
        val numeric = config("198.51.100.1:51820")
        assertFalse(
            EndpointNetworkRestartPolicy.shouldRestart(numeric, TunnelPhase.UP, featureEnabled = true, userDisconnected = false),
        )
    }
}
