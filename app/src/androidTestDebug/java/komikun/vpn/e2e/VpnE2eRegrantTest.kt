// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.e2e

import androidx.test.ext.junit.runners.AndroidJUnit4
import komikun.network.KunRouteScope
import komikun.vpn.tunnel.TunnelPhase
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Fresh process with `ACCESS_LOCAL_NETWORK` already granted (the runner granted it from the host
 * shell UID in the previous phase).
 *
 * Note on split of responsibilities: the host-coordinated grant path — `ERROR` on the permission
 * failure, `AWAITING_GRANT`, host `pm grant`, `refreshLocalNetworkPermission()` clearing to
 * IDLE/null and retry connect — lives in [VpnE2eAfterRevokeTest], because a `pm revoke` from
 * inside the app's own process makes Android kill that process. This class instead verifies the
 * granted fresh process contract: IDLE with no failure code, a live tunnel UP with the granted
 * permission, a non-disruptive `refreshLocalNetworkPermission()` (tunnel stays UP, traffic still
 * flows), tunnel traffic, and explicit disconnect latching DOWN. It is independent of the
 * previous class (resets state itself).
 */
@RunWith(AndroidJUnit4::class)
class VpnE2eRegrantTest {

    private val context = VPN_E2E_CONTEXT
    private val controller get() = context.vpnE2eController

    @After
    fun tearDown() {
        runBlocking { resetVpnState(controller) }
    }

    @Test
    fun grantedProcessRefreshIsNonDisruptive() {
        val args = E2eArgs.load()
        val permission = controller.localNetworkPermissionState()
        assertTrue(
            "LNP must be enforced in the regrant phase (API 37+ / targetSdk 37+); got $permission",
            permission.enforced,
        )
        assertTrue(
            "ACCESS_LOCAL_NETWORK must be granted for this phase (runner `pm grant`); got $permission",
            permission.granted,
        )
        val freshState = controller.state.value
        assertEquals(
            "a fresh process after regrant must be IDLE (no auto-resume); state=$freshState",
            TunnelPhase.IDLE,
            freshState.phase,
        )
        assertNull(
            "a fresh process must not carry a failure code; state=$freshState",
            freshState.lastFailureCode,
        )

        runBlocking {
            resetVpnState(controller)
            val labA = importProfile(controller, "LabA", args.configA)
            controller.setEnabled(true)
            controller.selectActiveProfile(labA)
            connectExpectSuccess(controller)
            waitForState(controller, 15_000, "tunnel UP with granted permission") {
                it.phase == TunnelPhase.UP && it.activeProfileId == labA && it.generation > 0
            }
            val before = fetchOk(
                scopedClient(KunRouteScope.AppDefault),
                "${args.tunnelHttpBase}/tt/regrant-fresh?cid=regrant-fresh",
            )
            assertSentinel(before, "tunnel-http", "10.88.0.2", "fresh granted tunnel")

            // Refresh with permission granted must not retire a live tunnel.
            withTimeout(20_000) { controller.refreshLocalNetworkPermission() }
            assertEquals(
                "refresh with granted permission must leave the live tunnel UP",
                TunnelPhase.UP,
                controller.state.value.phase,
            )
            assertNull(controller.state.value.lastFailureCode)
            val after = fetchOk(
                scopedClient(KunRouteScope.AppDefault),
                "${args.tunnelHttpBase}/tt/regrant-after-refresh?cid=regrant-after-refresh",
            )
            assertSentinel(after, "tunnel-http", "10.88.0.2", "tunnel after refresh")

            withTimeout(20_000) { controller.disconnect() }
            assertEquals(TunnelPhase.DOWN, controller.state.value.phase)
        }
        logStep("granted fresh process: IDLE, tunnel works, refresh is non-disruptive")
    }
}
