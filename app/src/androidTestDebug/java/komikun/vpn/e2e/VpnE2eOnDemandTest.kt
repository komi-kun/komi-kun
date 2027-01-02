// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.e2e

import androidx.test.ext.junit.runners.AndroidJUnit4
import komikun.network.KunNetworkRouting
import komikun.network.KunRouteScope
import komikun.network.KunSessionLeaseType
import komikun.vpn.prefs.VpnPreferences
import komikun.vpn.tunnel.TunnelPhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Granted phase: on-demand start via a session lease, the explicit user-disconnect latch (no
 * direct fallback while latched), the on-demand gate, explicit connect and the idle close timer.
 */
@RunWith(AndroidJUnit4::class)
class VpnE2eOnDemandTest {

    private val context = VPN_E2E_CONTEXT
    private val controller get() = context.vpnE2eController
    private lateinit var args: E2eArgs
    private lateinit var labA: String

    @Before
    fun setUp() {
        args = E2eArgs.load()
        val state = controller.localNetworkPermissionState()
        if (!state.enforced || !state.granted) {
            throw AssertionError(
                "Granted phase requires API 37+ / targetSdk 37+ with ACCESS_LOCAL_NETWORK granted; " +
                    "got enforced=${state.enforced}, granted=${state.granted}",
            )
        }
        runBlocking {
            resetVpnState(controller)
            labA = importProfile(controller, "LabA", args.configA)
        }
    }

    @After
    fun tearDown() {
        runBlocking { resetVpnState(controller) }
    }

    @Test
    fun onDemandStartsViaLeaseLatchAndExplicitConnect() {
        try {
            runBlocking {
                controller.setEnabled(true)
                controller.selectActiveProfile(labA)
                controller.setOnDemand(true)

                // 1. A session lease starts the tunnel on demand.
                val lease = withTimeout(45_000) {
                    KunNetworkRouting.acquireSessionLease(KunSessionLeaseType.OTHER)
                }
                assertNotNull("session lease must be returned", lease)
                waitForState(controller, 15_000, "tunnel UP via on-demand session lease") {
                    it.phase == TunnelPhase.UP && it.activeProfileId == labA && it.generation > 0
                }
                // Positive traffic proof: the on-demand launch really carries tunnel traffic
                // (host phase-D check requires this sentinel path).
                val onDemandBody = fetchOk(
                    scopedClient(KunRouteScope.AppDefault),
                    "${args.tunnelHttpBase}/tt/on-demand-up?cid=on-demand-lease",
                )
                assertSentinel(onDemandBody, "tunnel-http", "10.88.0.2", "on-demand lease")
                lease.close()

                // 2. Explicit disconnect latches DOWN; routed traffic fails closed, never direct.
                withTimeout(20_000) { controller.disconnect() }
                assertEquals(TunnelPhase.DOWN, controller.state.value.phase)
                val latchedFailure = expectGetFailure(
                    scopedClient(KunRouteScope.AppDefault),
                    "${args.tunnelHttpBase}/tt/latched?cid=on-demand-latched",
                )
                assertFailureCode(latchedFailure, "USER_DISCONNECTED", "request while latched")
                assertEquals(TunnelPhase.DOWN, controller.state.value.phase)

                // 3. Clear the latch + leave the tunnel down: explicit connect clears it, then disabling
                // and re-enabling keeps it cleared without auto-starting.
                connectExpectSuccess(controller)
                waitForState(controller, 15_000, "tunnel UP after explicit connect") {
                    it.phase == TunnelPhase.UP && it.activeProfileId == labA
                }
                val connectBody = fetchOk(
                    scopedClient(KunRouteScope.AppDefault),
                    "${args.tunnelHttpBase}/tt/on-demand-connect?cid=on-demand-connect",
                )
                assertSentinel(connectBody, "tunnel-http", "10.88.0.2", "explicit connect")
                withTimeout(20_000) { controller.setEnabled(false) }
                waitForState(controller, 10_000, "tunnel retired on disable") { it.phase != TunnelPhase.UP }
                withTimeout(20_000) { controller.setEnabled(true) }
                assertEquals(
                    "enabling must not auto-start the tunnel",
                    TunnelPhase.IDLE,
                    controller.state.value.phase,
                )

                // 4. On-demand disabled: a session lease fails typed ON_DEMAND_DISABLED.
                controller.setOnDemand(false)
                val onDemandFailure = try {
                    withTimeout(20_000) {
                        KunNetworkRouting.acquireSessionLease(KunSessionLeaseType.OTHER)
                    }
                    null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    e
                }
                assertNotNull("acquireSessionLease must fail with on-demand disabled", onDemandFailure)
                assertFailureCode(onDemandFailure!!, "ON_DEMAND_DISABLED", "on-demand disabled lease")

                // 5. Explicit connect still works while on-demand is disabled.
                connectExpectSuccess(controller)
                waitForState(controller, 15_000, "tunnel UP after explicit connect (on-demand off)") {
                    it.phase == TunnelPhase.UP && it.activeProfileId == labA
                }
                val explicitBody = fetchOk(
                    scopedClient(KunRouteScope.AppDefault),
                    "${args.tunnelHttpBase}/tt/on-demand-explicit?cid=on-demand-explicit",
                )
                assertSentinel(explicitBody, "tunnel-http", "10.88.0.2", "explicit connect with on-demand off")
                controller.setOnDemand(true)

                // 6. Preference coercion: out-of-range idle timeout falls back to the default (90s),
                // and the minimum accepted value is 15s.
                controller.setIdleTimeoutSeconds(1)
                assertEquals(
                    "out-of-range idle timeout must fall back to the default",
                    VpnPreferences.IDLE_TIMEOUT_DEFAULT,
                    controller.preferences.idleTimeoutSeconds(),
                )
                controller.setIdleTimeoutSeconds(15)
                assertEquals(
                    "15s is the minimum accepted idle timeout",
                    VpnPreferences.IDLE_TIMEOUT_MIN,
                    controller.preferences.idleTimeoutSeconds(),
                )
                controller.setMinHoldSeconds(0)
                assertEquals(0, controller.preferences.minHoldSeconds())

                // 7. Idle close: zero leases, max(idle=15s, minHold=0s) -> IDLE within 25s.
                // Explicit connect on the already-UP tunnel reschedules the idle timer from now.
                connectExpectSuccess(controller)
                waitForState(controller, 25_000, "idle close retires the tunnel to IDLE") {
                    it.phase == TunnelPhase.IDLE || it.phase == TunnelPhase.DOWN
                }
                assertEquals(
                    "idle close must retire to IDLE (no user latch)",
                    TunnelPhase.IDLE,
                    controller.state.value.phase,
                )
                logStep("on-demand lease, latch, gates and idle close verified")
            }
        } finally {
            controller.setIdleTimeoutSeconds(VpnPreferences.IDLE_TIMEOUT_DEFAULT)
            controller.setMinHoldSeconds(VpnPreferences.MIN_HOLD_DEFAULT)
            controller.setOnDemand(true)
        }
    }
}
