// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.routing

import komikun.network.KunRouteAction
import komikun.vpn.tunnel.ProxyEndpointStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RoutingTokenPolicyTest {

    private companion object {
        const val PRIVATE_KEY = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE="
        const val PEER_PUBLIC_KEY = "AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI="
    }

    @Test
    fun `direct always routes with token zero`() {
        assertEquals(0L, RoutingTokenPolicy.token(KunRouteAction.DIRECT, null))
        assertEquals(0L, RoutingTokenPolicy.token(KunRouteAction.DIRECT, 1L))
        assertEquals(0L, RoutingTokenPolicy.token(KunRouteAction.DIRECT, 42L))
    }

    @Test
    fun `proxy and fail tokens derive only from port generation`() {
        assertEquals(3L, RoutingTokenPolicy.token(KunRouteAction.PROXY, 1L))
        assertEquals(5L, RoutingTokenPolicy.token(KunRouteAction.PROXY, 2L))
        assertEquals(5L, RoutingTokenPolicy.token(KunRouteAction.FAIL, 2L))
        assertEquals(3L, RoutingTokenPolicy.token(KunRouteAction.FAIL, 1L))
        assertNotEquals(0L, RoutingTokenPolicy.token(KunRouteAction.PROXY, 1L))
    }

    @Test
    fun `missing or non-positive port generation yields the failed endpoint token`() {
        assertEquals(
            RoutingTokenPolicy.FAILED_ENDPOINT_TOKEN,
            RoutingTokenPolicy.token(KunRouteAction.PROXY, null),
        )
        assertEquals(
            RoutingTokenPolicy.FAILED_ENDPOINT_TOKEN,
            RoutingTokenPolicy.token(KunRouteAction.FAIL, null),
        )
        assertEquals(
            RoutingTokenPolicy.FAILED_ENDPOINT_TOKEN,
            RoutingTokenPolicy.token(KunRouteAction.PROXY, 0L),
        )
        assertEquals(
            RoutingTokenPolicy.FAILED_ENDPOINT_TOKEN,
            RoutingTokenPolicy.token(KunRouteAction.PROXY, -1L),
        )
        assertNotEquals(0L, RoutingTokenPolicy.FAILED_ENDPOINT_TOKEN)
    }

    @Test
    fun `endpoint credential rotation keeps the token while port rotation changes it`() {
        var credentialsIssued = 0
        val store = ProxyEndpointStore(
            portAllocator = { 20000 to 20001 },
            credentialGenerator = {
                credentialsIssued++
                "user$credentialsIssued".padEnd(32, 'a') to "pass$credentialsIssued".padEnd(32, 'p')
            },
        )
        val first = store.ensureEndpoint()
        val firstToken = RoutingTokenPolicy.token(KunRouteAction.PROXY, first.portGeneration)

        val rotatedCredentials = store.rotateCredentials()
        assertEquals(first.portGeneration, rotatedCredentials.portGeneration)
        assertTrue(rotatedCredentials.credentialGeneration > first.credentialGeneration)
        assertEquals(
            firstToken,
            RoutingTokenPolicy.token(KunRouteAction.PROXY, rotatedCredentials.portGeneration),
        )

        val rotatedPorts = store.rotatePorts()
        assertTrue(rotatedPorts.portGeneration > rotatedCredentials.portGeneration)
        assertNotEquals(
            firstToken,
            RoutingTokenPolicy.token(KunRouteAction.PROXY, rotatedPorts.portGeneration),
        )
        assertFalse(firstToken == 0L)
    }
}
