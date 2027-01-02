// SPDX-License-Identifier: Apache-2.0
package komikun.webview

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class KunWebViewDocumentMitigationStatusTest {

    @Test
    fun `direct-route WebViews are untouched and do not change the recorded status`() {
        var supportChecks = 0
        var registerCalls = 0
        val tracker = VpnWebRtcMitigationTracker {
            supportChecks++
            true
        }
        assertEquals(VpnWebRtcMitigationState.NOT_REPORTED, tracker.state.value)

        val applied = tracker.apply(tunnelRequired = false) { registerCalls++ }

        assertFalse(applied)
        assertEquals(0, supportChecks, "a direct WebView must not probe or register the script")
        assertEquals(0, registerCalls)
        assertEquals(VpnWebRtcMitigationState.NOT_REPORTED, tracker.state.value)
    }

    @Test
    fun `unsupported document-start scripts are recorded as unsupported instead of silently ignored`() {
        var registerCalls = 0
        val tracker = VpnWebRtcMitigationTracker { false }

        val applied = tracker.apply(tunnelRequired = true) { registerCalls++ }

        assertFalse(applied)
        assertEquals(0, registerCalls, "registration must not be attempted on an unsupported WebView")
        assertEquals(VpnWebRtcMitigationState.UNSUPPORTED, tracker.state.value)
    }

    @Test
    fun `a feature probe failure is treated as unsupported and never throws`() {
        val tracker = VpnWebRtcMitigationTracker { throw IllegalStateException("probe failed") }

        val applied = tracker.apply(tunnelRequired = true) {}

        assertFalse(applied)
        assertEquals(VpnWebRtcMitigationState.UNSUPPORTED, tracker.state.value)
    }

    @Test
    fun `registration failure is recorded as failed and never throws`() {
        val tracker = VpnWebRtcMitigationTracker { true }

        val applied = tracker.apply(tunnelRequired = true) { throw IllegalArgumentException("boom") }

        assertFalse(applied)
        assertEquals(VpnWebRtcMitigationState.FAILED, tracker.state.value)
    }

    @Test
    fun `successful registration records applied and a later success clears a prior failure`() {
        val tracker = VpnWebRtcMitigationTracker { true }
        tracker.apply(tunnelRequired = true) { throw IllegalStateException("first attempt failed") }
        assertEquals(VpnWebRtcMitigationState.FAILED, tracker.state.value)

        var registerCalls = 0
        val applied = tracker.apply(tunnelRequired = true) { registerCalls++ }

        assertTrue(applied)
        assertEquals(1, registerCalls)
        assertEquals(VpnWebRtcMitigationState.APPLIED, tracker.state.value)
    }

    @Test
    fun `reset returns the status to not reported`() {
        val tracker = VpnWebRtcMitigationTracker { false }
        tracker.apply(tunnelRequired = true) {}
        assertEquals(VpnWebRtcMitigationState.UNSUPPORTED, tracker.state.value)

        tracker.reset()

        assertEquals(VpnWebRtcMitigationState.NOT_REPORTED, tracker.state.value)
    }
}
