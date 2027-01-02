// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.webview

/**
 * Pure timing/state policy for releasing an app WebView VPN session while the app is in the
 * background.
 *
 * A tunneled app WebView session holds a tunnel lease. Leaving the app must not keep that app
 * session lease alive until process death, so [VpnWebViewGate] schedules a bounded release
 * after the lifecycle stops; a quick return (app switch, configuration change) cancels it
 * before it fires, and a return after release asks the gate to re-acquire a fresh session.
 * Under global-only WebView routing this release drops only the app session lease: the loopback
 * HTTP relay and the process-wide proxy override are owned by the session manager and stay bound
 * while global mode is active. Keeping the decision/time arithmetic here makes every transition
 * unit-testable without Android lifecycle or a clock.
 */
class VpnWebViewBackgroundReleasePolicy(
    private val graceMillis: Long = DEFAULT_GRACE_MILLIS,
) {
    init {
        require(graceMillis >= 0L) { "graceMillis must not be negative" }
    }

    companion object {
        /**
         * Grace between the screen lifecycle stopping and releasing the app session lease. Long
         * enough for a quick activity switch or rotation to come back to the same session, short
         * enough that a backgrounded app does not keep the app session's tunnel lease alive. The
         * global relay/override stay bound while global mode is active regardless of this timer.
         */
        const val DEFAULT_GRACE_MILLIS: Long = 5_000L
    }

    /** What a fired grace timer should do next. */
    sealed interface TimerDecision {
        /** The screen is visible again (or gone): do nothing. */
        data object Cancel : TimerDecision

        /** The grace period elapsed: release the app session lease (the global relay is untouched). */
        data object Release : TimerDecision

        /** The timer fired early; wait [delayMillis] more before checking again. */
        data class Reschedule(val delayMillis: Long) : TimerDecision
    }

    private var stoppedAtMillis: Long? = null

    /** True while the screen is stopped and a background release is pending (or already done). */
    val isStopped: Boolean
        get() = stoppedAtMillis != null

    /** True once a background release has fired for the current stop. */
    var isReleased: Boolean = false
        private set

    /**
     * Records that the screen stopped at [nowMillis]. Returns the delay until release, or null
     * when there is nothing to schedule (already released, or no session to release). A repeated
     * stop while already stopped keeps the original stop time and returns the remaining delay.
     */
    fun onStop(nowMillis: Long): Long? {
        if (isReleased) return null
        val stoppedAt = stoppedAtMillis
        if (stoppedAt != null) {
            val elapsed = nowMillis - stoppedAt
            return (graceMillis - elapsed).coerceAtLeast(0L)
        }
        stoppedAtMillis = nowMillis
        return graceMillis
    }

    /**
     * Records that the screen became visible again. Cancels any pending background release and
     * returns true when the session was already released and must be re-acquired.
     */
    fun onStart(): Boolean {
        stoppedAtMillis = null
        val wasReleased = isReleased
        isReleased = false
        return wasReleased
    }

    /** Decides what to do when the scheduled grace timer fires at [nowMillis]. */
    fun onGraceTimerFired(nowMillis: Long): TimerDecision {
        if (isReleased) return TimerDecision.Cancel
        val stoppedAt = stoppedAtMillis ?: return TimerDecision.Cancel
        val elapsed = nowMillis - stoppedAt
        if (elapsed < graceMillis) return TimerDecision.Reschedule(graceMillis - elapsed)
        isReleased = true
        return TimerDecision.Release
    }

    /** Composition was disposed: the session is closed immediately and no timer may release it. */
    fun onDispose() {
        stoppedAtMillis = null
        isReleased = true
    }
}

/**
 * Pure decisions for [VpnWebViewGate]'s background-release/in-flight-acquire race and its
 * Blocked-state contract: a Blocked screen is only ever retried explicitly (or on a routing
 * policy change), never automatically when returning from the background.
 */
internal object VpnWebViewGateTransitions {

    /** What the fired grace timer does to the currently displayed gate state. */
    enum class ReleaseAction {
        /** Close the session (if any) and show Loading while backgrounded. */
        RELEASE_TO_LOADING,

        /** Keep the explicit Blocked state; never overwrite it with Loading. */
        KEEP_BLOCKED,
    }

    /** What an acquire that finished must do with its session and state update. */
    enum class AcquireOutcome {
        /** The acquire belongs to the current release epoch: install/blocked state as acquired. */
        INSTALL_IF_VALID,

        /** A background release happened while acquiring: close the session, stay uninstalled. */
        DISCARD_CLOSE,
    }

    fun onGraceTimerRelease(isBlocked: Boolean): ReleaseAction =
        if (isBlocked) ReleaseAction.KEEP_BLOCKED else ReleaseAction.RELEASE_TO_LOADING

    fun onAcquireFinished(
        acquireEpoch: Int,
        currentReleaseEpoch: Int,
        released: Boolean,
    ): AcquireOutcome =
        if (acquireEpoch == currentReleaseEpoch && !released) {
            AcquireOutcome.INSTALL_IF_VALID
        } else {
            AcquireOutcome.DISCARD_CLOSE
        }

    fun shouldReacquireOnStart(wasReleased: Boolean, isBlocked: Boolean): Boolean =
        wasReleased && !isBlocked
}
