// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.tunnel

import com.wgtunnel.backend.Tunnel
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TunnelReadinessPolicyTest {

    @Test
    fun `only Up Healthy counts as ready`() {
        assertTrue(TunnelReadinessPolicy.isReady(Tunnel.State.Up.Healthy))
        assertFalse(TunnelReadinessPolicy.isReady(Tunnel.State.Up.HandshakeFailure))
        assertFalse(TunnelReadinessPolicy.isReady(Tunnel.State.Down))
        assertFalse(TunnelReadinessPolicy.isReady(Tunnel.State.Starting))
        assertFalse(TunnelReadinessPolicy.isReady(Tunnel.State.Stopping))
        assertFalse(TunnelReadinessPolicy.isReady(null))
    }
}
