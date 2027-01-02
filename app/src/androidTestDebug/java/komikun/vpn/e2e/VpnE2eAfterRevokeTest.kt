// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.e2e

import androidx.test.ext.junit.runners.AndroidJUnit4
import komikun.network.KunRouteScope
import komikun.vpn.model.VpnFailure
import komikun.vpn.policy.LocalNetworkPermissionState
import komikun.vpn.policy.LocalNetworkPolicy
import komikun.vpn.tunnel.TunnelPhase
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Fresh process AFTER the real `pm revoke`: LNP is enforced and ungranted, the app has NOT
 * auto-resumed the tunnel (phase IDLE, no failure), persisted profiles/active selection survive,
 * and an explicit connect fails closed with the typed permission failure and no direct fallback.
 *
 * Then the host runner grants `ACCESS_LOCAL_NETWORK` on `AWAITING_GRANT` while this process stays
 * alive: the test emits `AWAITING_GRANT` and polls the permission state, the host runner issues
 * the shell-UID `pm grant` (this is not a self-grant via `UiAutomation.executeShellCommand`, which
 * runs as the app UID, not the shell UID), and the test then verifies the grant clears the prior
 * permission ERROR to IDLE/null on refresh and that the retry reaches the tunnel.
 */
@RunWith(AndroidJUnit4::class)
class VpnE2eAfterRevokeTest {

    private val context = VPN_E2E_CONTEXT
    private val controller get() = context.vpnE2eController
    private lateinit var args: E2eArgs

    @After
    fun tearDown() {
        runBlocking {
            runCatching { withTimeoutOrNull(10_000) { controller.disconnect() } }
        }
    }

    @Test
    fun freshProcessIsIdleAndConnectFailsTyped() {
        args = E2eArgs.load()

        val permission = controller.localNetworkPermissionState()
        assertEquals(
            "LNP must be enforced after revoke",
            LocalNetworkPermissionState(enforced = true, granted = false),
            permission,
        )

        val freshState = controller.state.value
        assertEquals(
            "a fresh process after revocation must be IDLE (no auto-resume); state=$freshState",
            TunnelPhase.IDLE,
            freshState.phase,
        )
        assertNull(
            "a fresh process must not carry a failure code; state=$freshState",
            freshState.lastFailureCode,
        )

        val profiles = controller.listProfiles()
        assertTrue(
            "profiles must persist across process death; profiles=${profiles.map { it.name to it.id }}",
            profiles.isNotEmpty(),
        )
        val active = controller.activeProfileId()
        assertTrue(
            "the active profile selection must persist; active='$active', " +
                "ids=${profiles.map { it.id }}",
            active.isNotBlank() && profiles.any { it.id == active },
        )

        val connectFailure = runBlocking { connectExpectFailure(controller) }
        assertPermissionRequiredFailure(controller, connectFailure)
        assertEquals(
            "connect after revoke must fail with LOCAL_NETWORK_PERMISSION_REQUIRED",
            VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED.name,
            controller.state.value.lastFailureCode,
        )

        // Host-coordinated grant: the runner sees AWAITING_GRANT and issues `pm grant` from the
        // host shell UID while this process stays alive.
        emitE2eEvent("AWAITING_GRANT")
        waitFor(30_000, "host runner to grant ACCESS_LOCAL_NETWORK") {
            controller.localNetworkPermissionState().granted
        }
        assertTrue(
            "ACCESS_LOCAL_NETWORK must be granted after AWAITING_GRANT; " +
                "state=${controller.localNetworkPermissionState()}",
            controller.localNetworkPermissionState().granted,
        )

        // Grant clears the prior permission ERROR to IDLE/null on refresh.
        runBlocking {
            withTimeout(20_000) { controller.refreshLocalNetworkPermission() }
            waitForState(controller, 10_000, "grant refresh clears the permission failure to IDLE") {
                it.phase == TunnelPhase.IDLE && it.lastFailureCode == null
            }
            assertEquals(TunnelPhase.IDLE, controller.state.value.phase)
            assertNull(controller.state.value.lastFailureCode)

            // Retry works after the grant.
            connectExpectSuccess(controller)
            waitForState(controller, 15_000, "tunnel UP after regrant") {
                it.phase == TunnelPhase.UP && it.activeProfileId == active && it.generation > 0
            }
            val body = fetchOk(
                scopedClient(KunRouteScope.AppDefault),
                "${args.tunnelHttpBase}/tt/regrant?cid=after-revoke-regrant",
            )
            assertSentinel(body, "tunnel-http", "10.88.0.2", "after revoke regrant")

            withTimeout(20_000) { controller.disconnect() }
            assertEquals(TunnelPhase.DOWN, controller.state.value.phase)
        }
        assertEquals(
            "failure message must remain static/safe",
            LocalNetworkPolicy.PERMISSION_REQUIRED_MESSAGE,
            connectFailure.message,
        )
        logStep("fresh process after revoke: IDLE, typed permission failure, shell grant + refresh + retry works")
    }
}
