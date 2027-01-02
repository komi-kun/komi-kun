// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.routing

import kotlinx.coroutines.delay

/**
 * Pure retry/backoff policy for global WebView proxy-mode activation.
 *
 * Global WebView routing is installed once for the whole enabled period; a transient failure
 * (relay bind, platform override apply, or a WebView/override not ready yet at cold start) leaves
 * the session manager's global state FAILED. While the feature and the global WebView tunneling
 * setting stay on, the host retries activation with bounded exponential backoff so unmanaged
 * extension WebViews do not stay unmanaged for the whole session. A retry only re-applies the
 * override/relay ([komikun.vpn.routing.WebViewProxySessionManager.setGlobalMode]); it never starts
 * the tunnel and never changes routing preferences.
 */
object WebViewGlobalModeRetryPolicy {
    /** First backoff delay after a failed activation. */
    const val INITIAL_DELAY_MS: Long = 2_000L

    /** Upper bound for one backoff delay (the delay never grows past this). */
    const val MAX_DELAY_MS: Long = 30_000L

    /** Maximum number of reconcile attempts in one bounded retry cycle. */
    const val MAX_ATTEMPTS: Int = 6

    /**
     * True only while the feature AND the global WebView tunneling setting are enabled, the host
     * is not closed and the manager reports a failed activation.
     */
    fun shouldRetry(
        featureEnabled: Boolean,
        webViewTunneling: Boolean,
        closed: Boolean,
        status: WebViewGlobalModeStatus,
    ): Boolean = featureEnabled &&
        webViewTunneling &&
        !closed &&
        status == WebViewGlobalModeStatus.FAILED

    /**
     * Delay before retry [attempt] (0-based), or null when the bounded attempt budget is spent.
     * The delay doubles per attempt and is capped at [MAX_DELAY_MS].
     */
    fun nextDelayMillis(attempt: Int): Long? {
        if (attempt < 0 || attempt >= MAX_ATTEMPTS) return null
        val shift = attempt.coerceAtMost(30)
        val delayMillis = INITIAL_DELAY_MS shl shift
        return if (delayMillis <= 0L || delayMillis > MAX_DELAY_MS) MAX_DELAY_MS else delayMillis
    }

    /**
     * Runs the bounded retry loop: waits for the next backoff delay, re-checks [shouldRetry],
     * calls [reconcile] and repeats while [shouldRetry] stays true and attempts remain. Returns
     * the number of reconcile calls made. [sleep] is injectable for tests; cancellation
     * propagates through it.
     */
    suspend fun retryLoop(
        shouldRetry: () -> Boolean,
        reconcile: suspend () -> Unit,
        sleep: suspend (Long) -> Unit = { delay(it) },
    ): Int {
        var attempts = 0
        while (attempts < MAX_ATTEMPTS) {
            if (!shouldRetry()) return attempts
            val waitMillis = nextDelayMillis(attempts) ?: return attempts
            sleep(waitMillis)
            if (!shouldRetry()) return attempts
            reconcile()
            attempts++
        }
        return attempts
    }
}
