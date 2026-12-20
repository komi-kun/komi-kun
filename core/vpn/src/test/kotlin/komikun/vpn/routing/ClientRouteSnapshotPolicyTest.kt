// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.routing

import komikun.network.KunRouteAction
import komikun.network.KunRouteInfo
import komikun.vpn.model.VpnFailure
import komikun.vpn.tunnel.ProxyEndpoint
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

class ClientRouteSnapshotPolicyTest {

    private fun endpoint(
        portGeneration: Long = 1L,
        username: String = "u".repeat(16),
        password: String = "p".repeat(16),
    ) = ProxyEndpoint(
        httpHost = "127.0.0.1",
        httpPort = 20000,
        webViewHost = "127.0.0.1",
        webViewPort = 20001 + (portGeneration - 1L).toInt(),
        username = username,
        password = password,
        portGeneration = portGeneration,
        credentialGeneration = portGeneration,
    )

    private fun tokenFor(route: KunRouteInfo, endpoint: ProxyEndpoint?): Long =
        RoutingTokenPolicy.token(route.action, endpoint?.portGeneration)

    @Test
    fun `stable route and endpoint yield one snapshot with the derived token`() {
        val route = KunRouteInfo(KunRouteAction.PROXY, profileId = "p")
        val ep = endpoint(portGeneration = 1L)
        var resolves = 0
        val snapshot = ClientRouteSnapshotPolicy.take(
            resolve = {
                resolves++
                ClientRouteSnapshotPolicy.Candidate(route, ep)
            },
            tokenFor = ::tokenFor,
        )

        assertEquals(2, resolves)
        assertEquals(route, snapshot.route)
        assertSame(ep, snapshot.endpoint)
        assertEquals(RoutingTokenPolicy.token(KunRouteAction.PROXY, 1L), snapshot.token)
    }

    @Test
    fun `route change during the snapshot retries and returns the settled route`() {
        val proxy = KunRouteInfo(KunRouteAction.PROXY, profileId = "p")
        val direct = KunRouteInfo(KunRouteAction.DIRECT)
        val ep = endpoint()
        val candidates = ArrayDeque(
            listOf(
                ClientRouteSnapshotPolicy.Candidate(direct, null),
                ClientRouteSnapshotPolicy.Candidate(proxy, ep),
                ClientRouteSnapshotPolicy.Candidate(proxy, ep),
            ),
        )
        var resolves = 0
        val snapshot = ClientRouteSnapshotPolicy.take(
            resolve = {
                resolves++
                candidates.removeFirst()
            },
            tokenFor = ::tokenFor,
        )

        assertEquals(3, resolves)
        assertEquals(proxy, snapshot.route)
        assertEquals(ep, snapshot.endpoint)
        assertEquals(RoutingTokenPolicy.token(KunRouteAction.PROXY, 1L), snapshot.token)
    }

    @Test
    fun `endpoint port generation change retries and pins the new generation to its token`() {
        val route = KunRouteInfo(KunRouteAction.PROXY, profileId = "p")
        val first = endpoint(portGeneration = 1L)
        val second = endpoint(portGeneration = 2L)
        val candidates = ArrayDeque(
            listOf(
                ClientRouteSnapshotPolicy.Candidate(route, first),
                ClientRouteSnapshotPolicy.Candidate(route, second),
                ClientRouteSnapshotPolicy.Candidate(route, second),
            ),
        )
        val snapshot = ClientRouteSnapshotPolicy.take(
            resolve = { candidates.removeFirst() },
            tokenFor = ::tokenFor,
        )

        assertEquals(route, snapshot.route)
        assertSame(second, snapshot.endpoint)
        assertEquals(RoutingTokenPolicy.token(KunRouteAction.PROXY, 2L), snapshot.token)
    }

    @Test
    fun `credential rotation on the same ports does not destabilize the snapshot`() {
        val route = KunRouteInfo(KunRouteAction.PROXY, profileId = "p")
        val first = endpoint(portGeneration = 1L, username = "a".repeat(16))
        val rotated = endpoint(portGeneration = 1L, username = "b".repeat(16))
        val candidates = ArrayDeque(
            listOf(
                ClientRouteSnapshotPolicy.Candidate(route, first),
                ClientRouteSnapshotPolicy.Candidate(route, rotated),
            ),
        )
        var resolves = 0
        val snapshot = ClientRouteSnapshotPolicy.take(
            resolve = {
                resolves++
                candidates.removeFirst()
            },
            tokenFor = ::tokenFor,
        )

        assertEquals(2, resolves)
        assertSame(first, snapshot.endpoint)
        assertEquals(RoutingTokenPolicy.token(KunRouteAction.PROXY, 1L), snapshot.token)
    }

    @Test
    fun `a token that keeps moving fails closed with ROUTE_CHANGED after bounded attempts`() {
        val route = KunRouteInfo(KunRouteAction.PROXY, profileId = "p")
        val ep = endpoint()
        var resolves = 0
        var tokenCounter = 0L
        val snapshot = ClientRouteSnapshotPolicy.take(
            resolve = {
                resolves++
                ClientRouteSnapshotPolicy.Candidate(route, ep)
            },
            tokenFor = { _, _ -> ++tokenCounter },
        )

        assertEquals(ClientRouteSnapshotPolicy.MAX_ATTEMPTS, resolves)
        assertEquals(KunRouteAction.FAIL, snapshot.route.action)
        assertEquals(VpnFailure.ROUTE_CHANGED.name, snapshot.route.failureCode)
        assertNull(snapshot.endpoint)
        assertEquals(ClientRouteSnapshotPolicy.UNSTABLE_TOKEN, snapshot.token)
        // The unstable token can never equal a live routing token.
        assertEquals(false, snapshot.token == RoutingTokenPolicy.token(KunRouteAction.PROXY, 1L))
        assertEquals(false, snapshot.token == RoutingTokenPolicy.FAILED_ENDPOINT_TOKEN)
        assertEquals(false, snapshot.token == 0L)
    }

    @Test
    fun `an always-changing route never settles and fails closed`() {
        var resolves = 200
        val snapshot = ClientRouteSnapshotPolicy.take(
            resolve = {
                resolves++
                ClientRouteSnapshotPolicy.Candidate(
                    route = KunRouteInfo(
                        KunRouteAction.DIRECT.takeIf { resolves % 2 == 0 } ?: KunRouteAction.PROXY,
                    ),
                    endpoint = null,
                )
            },
            tokenFor = ::tokenFor,
        )

        assertEquals(200 + ClientRouteSnapshotPolicy.MAX_ATTEMPTS, resolves)
        assertEquals(KunRouteAction.FAIL, snapshot.route.action)
        assertEquals(VpnFailure.ROUTE_CHANGED.name, snapshot.route.failureCode)
        assertEquals(ClientRouteSnapshotPolicy.UNSTABLE_TOKEN, snapshot.token)
    }
}
