// SPDX-License-Identifier: Apache-2.0
package komikun.vpn

import komikun.vpn.webview.VpnWebViewBackgroundReleasePolicy
import komikun.vpn.webview.VpnWebViewBackgroundReleasePolicy.TimerDecision
import komikun.vpn.webview.VpnWebViewGateTransitions
import komikun.vpn.webview.VpnWebViewGateTransitions.AcquireOutcome
import komikun.vpn.webview.VpnWebViewGateTransitions.ReleaseAction
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

class VpnWebViewBackgroundReleasePolicyTest {

    private val grace = 5_000L

    @Test
    fun `stop schedules release only after the full grace and releases once`() {
        val policy = VpnWebViewBackgroundReleasePolicy(grace)
        assertFalse(policy.isStopped)
        assertFalse(policy.isReleased)

        assertEquals(grace, policy.onStop(1_000L))
        assertTrue(policy.isStopped)
        assertFalse(policy.isReleased)

        // One millisecond before the grace expires: reschedule for the remainder, do not release.
        assertEquals(TimerDecision.Reschedule(1L), policy.onGraceTimerFired(1_000L + grace - 1L))
        assertFalse(policy.isReleased)

        assertEquals(TimerDecision.Release, policy.onGraceTimerFired(1_000L + grace))
        assertTrue(policy.isReleased)
        // A second timer after release is a no-op.
        assertEquals(TimerDecision.Cancel, policy.onGraceTimerFired(1_000L + grace + 1L))
    }

    @Test
    fun `returning before the grace cancels the release and a fresh stop restarts the timer`() {
        val policy = VpnWebViewBackgroundReleasePolicy(grace)
        assertEquals(grace, policy.onStop(0L))

        assertFalse(policy.onStart(), "no release happened before the grace")
        assertFalse(policy.isStopped)
        assertFalse(policy.isReleased)
        // The pending timer from the cancelled stop must not release anything.
        assertEquals(TimerDecision.Cancel, policy.onGraceTimerFired(grace))

        // A later stop starts a fresh full grace (not a continuation of the cancelled one).
        assertEquals(grace, policy.onStop(10_000L))
        assertEquals(TimerDecision.Reschedule(1L), policy.onGraceTimerFired(10_000L + grace - 1L))
        assertEquals(TimerDecision.Release, policy.onGraceTimerFired(10_000L + grace))
    }

    @Test
    fun `returning after a background release asks for a re-acquire and re-arms for the next stop`() {
        val policy = VpnWebViewBackgroundReleasePolicy(grace)
        assertEquals(grace, policy.onStop(0L))
        assertEquals(TimerDecision.Release, policy.onGraceTimerFired(grace))
        assertTrue(policy.isReleased)

        assertTrue(policy.onStart(), "a released session must be re-acquired on return")
        assertFalse(policy.isReleased)

        assertEquals(grace, policy.onStop(20_000L))
        assertEquals(TimerDecision.Release, policy.onGraceTimerFired(20_000L + grace))
    }

    @Test
    fun `a repeated stop keeps the original stop time instead of extending the grace`() {
        val policy = VpnWebViewBackgroundReleasePolicy(grace)
        assertEquals(grace, policy.onStop(1_000L))
        assertEquals(grace - 2_000L, policy.onStop(3_000L))
        assertEquals(TimerDecision.Release, policy.onGraceTimerFired(1_000L + grace))
    }

    @Test
    fun `dispose cancels any pending release and never schedules again`() {
        val policy = VpnWebViewBackgroundReleasePolicy(grace)
        assertEquals(grace, policy.onStop(0L))
        policy.onDispose()

        assertEquals(TimerDecision.Cancel, policy.onGraceTimerFired(grace))
        assertNull(policy.onStop(grace + 1L), "a disposed policy must not schedule another release")
    }

    @Test
    fun `an in-flight acquire that finishes after the background release is discarded and returns reacquire`() {
        val policy = VpnWebViewBackgroundReleasePolicy(grace)
        val releaseEpoch = AtomicInteger(0)

        // Acquire starts while visible.
        val acquireEpoch = releaseEpoch.get()
        assertEquals(grace, policy.onStop(1_000L))

        // Grace expires while the acquire is still in flight.
        assertEquals(TimerDecision.Release, policy.onGraceTimerFired(1_000L + grace))
        releaseEpoch.incrementAndGet()

        // The late acquire must close its session and stay uninstalled (not install after release).
        assertEquals(
            AcquireOutcome.DISCARD_CLOSE,
            VpnWebViewGateTransitions.onAcquireFinished(
                acquireEpoch = acquireEpoch,
                currentReleaseEpoch = releaseEpoch.get(),
                released = policy.isReleased,
            ),
        )

        // Returning to the foreground asks for a fresh acquire, which may install.
        assertTrue(policy.onStart())
        assertEquals(
            AcquireOutcome.INSTALL_IF_VALID,
            VpnWebViewGateTransitions.onAcquireFinished(
                acquireEpoch = releaseEpoch.get(),
                currentReleaseEpoch = releaseEpoch.get(),
                released = policy.isReleased,
            ),
        )
    }

    @Test
    fun `an acquire started after the release but before foreground still cannot install`() {
        val policy = VpnWebViewBackgroundReleasePolicy(grace)
        val releaseEpoch = AtomicInteger(0)
        policy.onStop(0L)
        assertEquals(TimerDecision.Release, policy.onGraceTimerFired(grace))
        releaseEpoch.incrementAndGet()

        // Same epoch, but the policy says released: keep it discarded while backgrounded.
        assertEquals(
            AcquireOutcome.DISCARD_CLOSE,
            VpnWebViewGateTransitions.onAcquireFinished(
                acquireEpoch = releaseEpoch.get(),
                currentReleaseEpoch = releaseEpoch.get(),
                released = policy.isReleased,
            ),
        )
    }

    @Test
    fun `a blocked gate keeps its blocked state on grace release and never auto-reacquires on return`() {
        val policy = VpnWebViewBackgroundReleasePolicy(grace)
        policy.onStop(0L)
        // The screen becomes Blocked after ON_STOP (e.g. the tunnel drops while backgrounded).
        assertEquals(ReleaseAction.KEEP_BLOCKED, VpnWebViewGateTransitions.onGraceTimerRelease(isBlocked = true))
        assertEquals(ReleaseAction.RELEASE_TO_LOADING, VpnWebViewGateTransitions.onGraceTimerRelease(isBlocked = false))

        assertEquals(TimerDecision.Release, policy.onGraceTimerFired(grace))
        assertTrue(policy.onStart(), "the timer did release the backgrounded session state")
        // A released Blocked screen still must not auto-retry on return: only explicit Retry.
        assertFalse(
            VpnWebViewGateTransitions.shouldReacquireOnStart(wasReleased = true, isBlocked = true),
            "Blocked must stay Blocked on return until explicit Retry",
        )
        assertTrue(
            VpnWebViewGateTransitions.shouldReacquireOnStart(wasReleased = true, isBlocked = false),
            "an Allowed/Loading screen released in the background re-acquires on return",
        )
        assertFalse(VpnWebViewGateTransitions.shouldReacquireOnStart(wasReleased = false, isBlocked = false))
        assertFalse(VpnWebViewGateTransitions.shouldReacquireOnStart(wasReleased = false, isBlocked = true))
    }
}
