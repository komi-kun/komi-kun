// SPDX-License-Identifier: Apache-2.0
package komikun.vpn

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Guards the global WebView-mode activation retry/reconcile wiring: a transient startup/apply
 * failure latches the session manager FAILED, so the host retries with bounded backoff while the
 * feature and WebView tunneling remain enabled (on startup, routing-policy changes, tunnel state
 * transitions and app refresh), cancels on disable/close, only re-applies the relay/override
 * (never starts the tunnel), and exposes the manager's global-mode status for the decision.
 */
class WebViewGlobalModeRetryWiringTest {

    private fun core(relative: String): String =
        File("../core/vpn/src/main/java/$relative").readText()

    private fun functionBody(source: String, signature: String): String {
        val start = source.indexOf(signature)
        check(start >= 0) { "missing declaration: $signature" }
        val open = source.indexOf('{', start)
        check(open > start) { "no block for: $signature" }
        var depth = 0
        for (i in open until source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(open, i + 1)
                }
            }
        }
        error("unterminated block for $signature")
    }

    @Test
    fun `host schedules a bounded backoff retry for a failed global activation`() {
        val host = core("komikun/vpn/android/VpnHost.kt")
        assertTrue(Regex("""private\s+var\s+webViewGlobalRetryJob:\s*Job\?""").containsMatchIn(host))
        val schedule = functionBody(host, "private fun scheduleWebViewGlobalRetryIfNeeded()")
        assertTrue(
            Regex("""WebViewGlobalModeRetryPolicy\.shouldRetry\(""").containsMatchIn(schedule),
            "retry scheduling must use the pure retry policy",
        )
        assertTrue(Regex("""featureEnabled\s*=\s*preferences\.isEnabled\(\)""").containsMatchIn(schedule))
        assertTrue(Regex("""webViewTunneling\s*=\s*preferences\.isWebViewTunneling\(\)""").containsMatchIn(schedule))
        assertTrue(Regex("""status\s*=\s*webViewManager\.globalModeStatus""").containsMatchIn(schedule))
        assertTrue(
            Regex("""webViewGlobalRetryJob\?\.isActive\s*==\s*true""").containsMatchIn(schedule),
            "repeated triggers must not stack retry loops",
        )
        assertTrue(
            Regex("""appScope\.launch""").containsMatchIn(schedule),
            "retries must run on the host app scope",
        )
        assertTrue(
            Regex("""WebViewGlobalModeRetryPolicy\.retryLoop\(""").containsMatchIn(schedule),
            "retries must be bounded by the policy retry loop",
        )
        assertTrue(
            Regex("""reconcile\s*=\s*\{\s*syncWebViewGlobalMode\(\)\s*\}""").containsMatchIn(schedule),
            "a retry must only re-apply the global relay/override",
        )
        // Never auto-starts the tunnel from the retry path.
        for (forbidden in listOf("manager.connect(", "managerInstance.connect(", "connectNow(")) {
            check(!schedule.contains(forbidden)) {
                "WebView global-mode retry must not start the tunnel: $forbidden"
            }
        }
    }

    @Test
    fun `retry triggers cover startup policy changes tunnel transitions and app refresh`() {
        val host = core("komikun/vpn/android/VpnHost.kt")
        val sync = functionBody(host, "suspend fun syncWebViewGlobalMode()")
        assertTrue(
            Regex("""scheduleWebViewGlobalRetryIfNeeded\(\)""").containsMatchIn(sync),
            "sync (startup/enable/toggle) must schedule the bounded retry after a failure",
        )
        val notify = functionBody(host, "fun notifyRoutingPolicyChanged(")
        assertTrue(
            Regex("""scheduleWebViewGlobalRetryIfNeeded\(\)""").containsMatchIn(notify),
            "routing-policy changes must re-trigger the retry",
        )
        val refresh = functionBody(host, "suspend fun refreshLocalNetworkPermission()")
        assertTrue(
            Regex("""scheduleWebViewGlobalRetryIfNeeded\(\)""").containsMatchIn(refresh),
            "app refresh/resume must re-trigger the retry",
        )
        // Tunnel state transitions (live generation changes) also re-trigger.
        val stateObserver = host.substringAfter(".collect { liveGeneration ->")
            .substringBefore("// WebView routing is global-only")
        assertTrue(
            Regex("""scheduleWebViewGlobalRetryIfNeeded\(\)""").containsMatchIn(stateObserver),
            "tunnel state transitions must re-trigger the retry",
        )
        val install = functionBody(host, "fun installRouting()")
        assertTrue(
            Regex("""appScope\.launch[\s\S]{0,200}syncWebViewGlobalMode\(\)""").containsMatchIn(install),
            "startup restore must still apply/sync the global mode (and schedule retry on failure)",
        )
    }

    @Test
    fun `retry job is cancelled on close and when the feature or tunneling is off`() {
        val host = core("komikun/vpn/android/VpnHost.kt")
        val close = functionBody(host, "override fun close()")
        assertTrue(
            Regex("""webViewGlobalRetryJob\?\.cancel\(\)[\s\S]*webViewGlobalRetryJob\s*=\s*null""")
                .containsMatchIn(close),
            "VpnHost.close must cancel the WebView global-mode retry job",
        )
        val schedule = functionBody(host, "private fun scheduleWebViewGlobalRetryIfNeeded()")
        assertTrue(
            Regex("""if\s*\(!shouldRetry\)\s*\{[\s\S]*webViewGlobalRetryJob\?\.cancel\(\)""")
                .containsMatchIn(schedule),
            "a disallowed retry state (feature/tunneling off, active or closed) must cancel the job",
        )
    }

    @Test
    fun `session manager exposes global mode status for the retry decision`() {
        val manager = core("komikun/vpn/routing/WebViewProxySessionManager.kt")
        assertTrue(
            Regex("""enum class WebViewGlobalModeStatus \{ INACTIVE, ACTIVE, FAILED \}""")
                .containsMatchIn(manager),
        )
        assertTrue(
            Regex("""val\s+globalModeStatus:\s*WebViewGlobalModeStatus""").containsMatchIn(manager),
            "the manager must expose the global-mode status for retry/reconcile",
        )
    }
}
