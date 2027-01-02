// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.routing

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WebViewGlobalModeRetryPolicyTest {

    @Test
    fun `shouldRetry requires enabled feature and tunneling and an open host in the failed state`() {
        assertTrue(
            WebViewGlobalModeRetryPolicy.shouldRetry(
                featureEnabled = true,
                webViewTunneling = true,
                closed = false,
                status = WebViewGlobalModeStatus.FAILED,
            ),
        )
        assertFalse(
            WebViewGlobalModeRetryPolicy.shouldRetry(
                featureEnabled = false,
                webViewTunneling = true,
                closed = false,
                status = WebViewGlobalModeStatus.FAILED,
            ),
        )
        assertFalse(
            WebViewGlobalModeRetryPolicy.shouldRetry(
                featureEnabled = true,
                webViewTunneling = false,
                closed = false,
                status = WebViewGlobalModeStatus.FAILED,
            ),
        )
        assertFalse(
            WebViewGlobalModeRetryPolicy.shouldRetry(
                featureEnabled = true,
                webViewTunneling = true,
                closed = true,
                status = WebViewGlobalModeStatus.FAILED,
            ),
        )
        // Only a FAILED activation is retried, never ACTIVE or INACTIVE.
        assertFalse(
            WebViewGlobalModeRetryPolicy.shouldRetry(
                featureEnabled = true,
                webViewTunneling = true,
                closed = false,
                status = WebViewGlobalModeStatus.ACTIVE,
            ),
        )
        assertFalse(
            WebViewGlobalModeRetryPolicy.shouldRetry(
                featureEnabled = true,
                webViewTunneling = true,
                closed = false,
                status = WebViewGlobalModeStatus.INACTIVE,
            ),
        )
    }

    @Test
    fun `delays grow exponentially are capped and the attempt budget is bounded`() {
        val delays = (0 until WebViewGlobalModeRetryPolicy.MAX_ATTEMPTS).map {
            WebViewGlobalModeRetryPolicy.nextDelayMillis(it)
        }
        assertEquals(
            listOf(2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L),
            delays,
        )
        assertTrue(delays.all { it != null && it <= WebViewGlobalModeRetryPolicy.MAX_DELAY_MS })
        assertTrue(WebViewGlobalModeRetryPolicy.nextDelayMillis(1)!! > WebViewGlobalModeRetryPolicy.nextDelayMillis(0)!!)
        assertNull(WebViewGlobalModeRetryPolicy.nextDelayMillis(WebViewGlobalModeRetryPolicy.MAX_ATTEMPTS))
        assertNull(WebViewGlobalModeRetryPolicy.nextDelayMillis(-1))
        assertNull(WebViewGlobalModeRetryPolicy.nextDelayMillis(100))
    }

    @Test
    fun `retryLoop recovers after transient failures and stops when activation succeeds`() = runTest {
        var attempts = 0
        val sleeps = mutableListOf<Long>()
        val made = WebViewGlobalModeRetryPolicy.retryLoop(
            shouldRetry = { attempts < 3 },
            reconcile = { attempts++ },
            sleep = { sleeps += it },
        )
        assertEquals(3, made)
        assertEquals(3, attempts)
        assertEquals(listOf(2_000L, 4_000L, 8_000L), sleeps)
    }

    @Test
    fun `retryLoop stops as soon as the retry condition clears during the backoff wait`() = runTest {
        var enabled = true
        var attempts = 0
        val sleeps = mutableListOf<Long>()
        val made = WebViewGlobalModeRetryPolicy.retryLoop(
            shouldRetry = { enabled },
            reconcile = { attempts++ },
            sleep = {
                sleeps += it
                // Disabled while waiting for the first retry: the second attempt never runs.
                enabled = false
            },
        )
        assertEquals(0, made)
        assertEquals(0, attempts)
        assertEquals(listOf(2_000L), sleeps)
    }

    @Test
    fun `retryLoop is bounded to the attempt budget when failures persist`() = runTest {
        var attempts = 0
        val sleeps = mutableListOf<Long>()
        val made = WebViewGlobalModeRetryPolicy.retryLoop(
            shouldRetry = { true },
            reconcile = { attempts++ },
            sleep = { sleeps += it },
        )
        assertEquals(WebViewGlobalModeRetryPolicy.MAX_ATTEMPTS, made)
        assertEquals(WebViewGlobalModeRetryPolicy.MAX_ATTEMPTS, attempts)
        assertEquals(sleeps.size, WebViewGlobalModeRetryPolicy.MAX_ATTEMPTS)
        assertEquals(30_000L, sleeps.last())
    }

    @Test
    fun `retryLoop does nothing when already inactive or successful`() = runTest {
        var attempts = 0
        val sleeps = mutableListOf<Long>()
        val made = WebViewGlobalModeRetryPolicy.retryLoop(
            shouldRetry = { false },
            reconcile = { attempts++ },
            sleep = { sleeps += it },
        )
        assertEquals(0, made)
        assertEquals(0, attempts)
        assertTrue(sleeps.isEmpty())
    }

    @Test
    fun `retryLoop propagates cancellation while waiting and never reconciles`() = runTest {
        var reconciled = 0
        var caught: CancellationException? = null
        try {
            WebViewGlobalModeRetryPolicy.retryLoop(
                shouldRetry = { true },
                reconcile = { reconciled++ },
                sleep = { throw CancellationException("cancelled") },
            )
        } catch (e: CancellationException) {
            caught = e
        }
        assertNotNull(caught)
        assertEquals(0, reconciled)
    }

    @Test
    fun `real delay loop recovers on the second attempt after the backoff delays`() = runTest {
        var status = WebViewGlobalModeStatus.FAILED
        var attempts = 0
        val job = launch {
            WebViewGlobalModeRetryPolicy.retryLoop(
                shouldRetry = { status == WebViewGlobalModeStatus.FAILED },
                reconcile = {
                    attempts++
                    if (attempts == 2) status = WebViewGlobalModeStatus.ACTIVE
                },
            )
        }
        runCurrent()
        assertEquals(0, attempts, "the first reconcile must wait for the initial backoff")
        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals(1, attempts)
        assertEquals(WebViewGlobalModeStatus.FAILED, status)
        advanceTimeBy(4_000L)
        runCurrent()
        assertEquals(2, attempts)
        assertEquals(WebViewGlobalModeStatus.ACTIVE, status)
        advanceUntilIdle()
        assertTrue(job.isCompleted, "the retry loop must finish once activation succeeds")
    }
}
