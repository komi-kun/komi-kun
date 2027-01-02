// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.e2e

import androidx.test.ext.junit.runners.AndroidJUnit4
import komikun.vpn.tunnel.TunnelPhase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Revocation-hold phase: brings the tunnel UP against the lab, emits the `VPN_E2E_EVENT:TUNNEL_UP`
 * marker (instrumentation status + println + logcat) for the host runner, then keeps the process
 * alive polling the tunnel state while the runner issues
 * `adb shell pm revoke app.komikun.dev android.permission.ACCESS_LOCAL_NETWORK`.
 *
 * On a real revoke Android kills this process (permissions revoked); that kill is the expected
 * fail-closed outcome and the test simply dies with it. If the process survives and the state
 * leaves UP (e.g. a graceful in-process retirement), the event is logged and the test returns. If
 * the process survives the full 90s window with the tunnel still UP, revocation did not happen and
 * the test fails.
 */
@RunWith(AndroidJUnit4::class)
class VpnE2eRevokeHoldTest {

    private val context = VPN_E2E_CONTEXT
    private val controller get() = context.vpnE2eController
    private lateinit var labA: String

    // Deliberately no @After cleanup: the real `pm revoke` kills this process while UP, and the
    // persisted profile/preferences are what VpnE2eAfterRevokeTest asserts in the next process.

    @Test
    fun holdTunnelUpForRevoke() {
        val args = E2eArgs.load()
        runBlocking {
            resetVpnState(controller)
            labA = importProfile(controller, "LabA", args.configA)
            controller.setEnabled(true)
            controller.selectActiveProfile(labA)
            connectExpectSuccess(controller)
            waitForState(controller, 15_000, "tunnel UP for revocation hold") {
                it.phase == TunnelPhase.UP && it.activeProfileId == labA && it.generation > 0
            }
        }
        assertEquals(TunnelPhase.UP, controller.state.value.phase)

        emitE2eEvent("TUNNEL_UP")

        val deadline = System.currentTimeMillis() + 90_000
        while (System.currentTimeMillis() < deadline) {
            val phase = controller.state.value.phase
            if (phase != TunnelPhase.UP) {
                emitE2eEvent("STATE_LEFT_UP", mapOf("vpn_e2e_phase" to phase.name))
                return
            }
            Thread.sleep(250)
        }
        throw AssertionError(
            "revocation did not occur within 90s: tunnel stayed UP " +
                "(state=${controller.state.value})",
        )
    }
}
