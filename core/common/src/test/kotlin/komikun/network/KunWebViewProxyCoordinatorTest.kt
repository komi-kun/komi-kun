// SPDX-License-Identifier: Apache-2.0
package komikun.network

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class KunWebViewProxyCoordinatorTest {

    private class FakePlatform : KunWebViewProxyPlatform<String> {
        var supported: Boolean = true
        val operations = CopyOnWriteArrayList<Operation>()

        override fun isSupported(): Boolean = supported

        override fun setProxy(config: String, onResult: (Throwable?) -> Unit) {
            operations += Operation("set:$config", onResult)
        }

        override fun clearProxy(onResult: (Throwable?) -> Unit) {
            operations += Operation("clear", onResult)
        }

        class Operation(val name: String, val onResult: (Throwable?) -> Unit) {
            fun complete(failure: Throwable? = null) = onResult(failure)
        }
    }

    @Test
    fun `a pending direct clear is awaited before the VPN override is applied`() {
        val platform = FakePlatform()
        val coordinator = KunWebViewProxyCoordinator(platform)
        val directResults = mutableListOf<Throwable?>()
        val vpnResults = mutableListOf<Throwable?>()

        // A direct override was applied, and its stop has issued a clear that has not completed.
        coordinator.requestSet(KunWebViewProxyOwner.DIRECT_ALIGNMENT, "align") {}
        platform.operations[0].complete(null)
        coordinator.requestClear(KunWebViewProxyOwner.DIRECT_ALIGNMENT) { directResults += it }
        assertEquals(listOf("set:align", "clear"), platform.operations.map { it.name })

        // The VPN apply is queued behind the still-pending direct clear: never issued while the
        // earlier clear has not completed, so no stale clear callback can land after the set.
        coordinator.requestSet(KunWebViewProxyOwner.VPN_RELAY, "relay") { vpnResults += it }
        assertEquals(listOf("set:align", "clear"), platform.operations.map { it.name })
        assertTrue(directResults.isEmpty())
        assertTrue(vpnResults.isEmpty())

        platform.operations[1].complete(null)
        assertEquals(listOf("set:align", "clear", "set:relay"), platform.operations.map { it.name })
        assertEquals(listOf(null), directResults)
        // The VPN override is not considered active until its own apply callback completes.
        assertTrue(vpnResults.isEmpty())
        assertFalse(coordinator.isOwnerActive(KunWebViewProxyOwner.VPN_RELAY))

        platform.operations[2].complete(null)
        assertEquals(listOf(null), vpnResults)
        assertTrue(coordinator.isOwnerActive(KunWebViewProxyOwner.VPN_RELAY))
    }

    @Test
    fun `direct stop while the VPN override is active never clears the platform override`() {
        val platform = FakePlatform()
        val coordinator = KunWebViewProxyCoordinator(platform)
        coordinator.requestSet(KunWebViewProxyOwner.VPN_RELAY, "relay") {}
        assertEquals(listOf("set:relay"), platform.operations.map { it.name })
        platform.operations[0].complete(null)
        assertTrue(coordinator.isOwnerActive(KunWebViewProxyOwner.VPN_RELAY))

        val directResults = mutableListOf<Throwable?>()
        coordinator.requestClear(KunWebViewProxyOwner.DIRECT_ALIGNMENT) { directResults += it }

        assertEquals(listOf(null), directResults)
        assertEquals(listOf("set:relay"), platform.operations.map { it.name })
        assertTrue(coordinator.isOwnerActive(KunWebViewProxyOwner.VPN_RELAY))
    }

    @Test
    fun `direct stop during an in-flight VPN apply never clears the applied override`() {
        val platform = FakePlatform()
        val coordinator = KunWebViewProxyCoordinator(platform)
        coordinator.requestSet(KunWebViewProxyOwner.DIRECT_ALIGNMENT, "align") {}
        platform.operations[0].complete(null)

        val vpnResults = mutableListOf<Throwable?>()
        coordinator.requestSet(KunWebViewProxyOwner.VPN_RELAY, "relay") { vpnResults += it }
        assertEquals(listOf("set:align", "set:relay"), platform.operations.map { it.name })

        val directResults = mutableListOf<Throwable?>()
        coordinator.requestClear(KunWebViewProxyOwner.DIRECT_ALIGNMENT) { directResults += it }
        // The direct clear is preempted by the VPN claim: no clear is ever issued.
        assertEquals(listOf(null), directResults)
        assertEquals(listOf("set:align", "set:relay"), platform.operations.map { it.name })

        platform.operations[1].complete(null)
        assertEquals(listOf(null), vpnResults)
        assertTrue(coordinator.isOwnerActive(KunWebViewProxyOwner.VPN_RELAY))

        val vpnCleared = mutableListOf<Throwable?>()
        coordinator.requestClear(KunWebViewProxyOwner.VPN_RELAY) { vpnCleared += it }
        assertEquals(listOf("set:align", "set:relay", "clear"), platform.operations.map { it.name })
        platform.operations[2].complete(null)
        assertEquals(listOf(null), vpnCleared)
        assertFalse(coordinator.isOwnerActive(KunWebViewProxyOwner.VPN_RELAY))
    }

    @Test
    fun `direct apply while the VPN override is active is deferred and applied after VPN release`() {
        val platform = FakePlatform()
        val coordinator = KunWebViewProxyCoordinator(platform)
        coordinator.requestSet(KunWebViewProxyOwner.VPN_RELAY, "relay") {}
        platform.operations[0].complete(null)
        assertTrue(coordinator.isOwnerActive(KunWebViewProxyOwner.VPN_RELAY))

        val directResults = mutableListOf<Throwable?>()
        coordinator.requestSet(KunWebViewProxyOwner.DIRECT_ALIGNMENT, "align") { directResults += it }
        // Preempted: the direct request is marked ready but never replaces the VPN override.
        assertEquals(listOf(null), directResults)
        assertEquals(listOf("set:relay"), platform.operations.map { it.name })
        assertTrue(coordinator.isOwnerActive(KunWebViewProxyOwner.VPN_RELAY))

        val vpnCleared = mutableListOf<Throwable?>()
        coordinator.requestClear(KunWebViewProxyOwner.VPN_RELAY) { vpnCleared += it }
        // The still-desired direct override becomes the target once the VPN releases.
        assertEquals(listOf("set:relay", "set:align"), platform.operations.map { it.name })
        assertTrue(vpnCleared.isEmpty())
        platform.operations[1].complete(null)
        assertEquals(listOf(null), vpnCleared)
        assertFalse(coordinator.isOwnerActive(KunWebViewProxyOwner.VPN_RELAY))
        assertTrue(coordinator.isOwnerActive(KunWebViewProxyOwner.DIRECT_ALIGNMENT))
    }

    @Test
    fun `VPN release with no other owner clears the platform override`() {
        val platform = FakePlatform()
        val coordinator = KunWebViewProxyCoordinator(platform)
        coordinator.requestSet(KunWebViewProxyOwner.VPN_RELAY, "relay") {}
        platform.operations[0].complete(null)

        val vpnCleared = mutableListOf<Throwable?>()
        coordinator.requestClear(KunWebViewProxyOwner.VPN_RELAY) { vpnCleared += it }
        assertEquals(listOf("set:relay", "clear"), platform.operations.map { it.name })
        assertTrue(vpnCleared.isEmpty())
        platform.operations[1].complete(null)
        assertEquals(listOf(null), vpnCleared)
        assertFalse(coordinator.isOwnerActive(KunWebViewProxyOwner.VPN_RELAY))
    }

    @Test
    fun `stale callback from a timed-out operation is ignored`() {
        val platform = FakePlatform()
        val coordinator = KunWebViewProxyCoordinator(platform, timeoutMillis = 100L)
        val vpnResults = mutableListOf<Throwable?>()
        val latch = CountDownLatch(1)
        coordinator.requestSet(KunWebViewProxyOwner.VPN_RELAY, "relay") {
            vpnResults += it
            latch.countDown()
        }
        assertEquals(listOf("set:relay"), platform.operations.map { it.name })
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertNotNull(vpnResults.single())
        assertFalse(coordinator.isOwnerActive(KunWebViewProxyOwner.VPN_RELAY))

        val cleared = mutableListOf<Throwable?>()
        coordinator.requestClear(KunWebViewProxyOwner.VPN_RELAY) { cleared += it }
        assertEquals(listOf("set:relay", "clear"), platform.operations.map { it.name })

        // A late success callback from the timed-out generation must not clobber the new state.
        platform.operations[0].complete(null)
        assertFalse(coordinator.isOwnerActive(KunWebViewProxyOwner.VPN_RELAY))
        assertTrue(cleared.isEmpty())

        platform.operations[1].complete(null)
        assertEquals(listOf(null), cleared)
        assertFalse(coordinator.isOwnerActive(KunWebViewProxyOwner.VPN_RELAY))
        assertEquals(listOf("set:relay", "clear"), platform.operations.map { it.name })
    }

    @Test
    fun `platform failure fails waiting requests and a new request retries`() {
        val platform = FakePlatform()
        val coordinator = KunWebViewProxyCoordinator(platform)
        val results = mutableListOf<Throwable?>()
        coordinator.requestSet(KunWebViewProxyOwner.VPN_RELAY, "relay") { results += it }
        platform.operations[0].complete(RuntimeException("rejected"))

        assertEquals(1, results.size)
        assertNotNull(results.single())
        assertFalse(coordinator.isOwnerActive(KunWebViewProxyOwner.VPN_RELAY))
        // No automatic retry loop of the failed SET: the failed owner's desired state is
        // dropped and the coordinator falls back to resetting the platform override with CLEAR.
        assertEquals(listOf("set:relay", "clear"), platform.operations.map { it.name })
        platform.operations[1].complete(null)

        val retry = mutableListOf<Throwable?>()
        coordinator.requestSet(KunWebViewProxyOwner.VPN_RELAY, "relay") { retry += it }
        assertEquals(listOf("set:relay", "clear", "set:relay"), platform.operations.map { it.name })
        platform.operations[2].complete(null)
        assertEquals(listOf(null), retry)
        assertTrue(coordinator.isOwnerActive(KunWebViewProxyOwner.VPN_RELAY))
    }

    @Test
    fun `failed direct apply drops its desired state and falls back to clear without auto retry`() {
        val platform = FakePlatform()
        val coordinator = KunWebViewProxyCoordinator(platform)
        val results = mutableListOf<Throwable?>()
        coordinator.requestSet(KunWebViewProxyOwner.DIRECT_ALIGNMENT, "align") { results += it }
        assertEquals(listOf("set:align"), platform.operations.map { it.name })

        platform.operations[0].complete(RuntimeException("apply rejected"))

        assertEquals(1, results.size)
        assertNotNull(results.single())
        assertFalse(coordinator.isOwnerActive(KunWebViewProxyOwner.DIRECT_ALIGNMENT))
        // The blocked desired DIRECT SET is dropped and CLEAR is issued instead of leaving the
        // desired target wedged on the failed SET; the failed SET itself is not retried.
        assertEquals(listOf("set:align", "clear"), platform.operations.map { it.name })
        platform.operations[1].complete(null)
        assertEquals(listOf("set:align", "clear"), platform.operations.map { it.name })

        // A later direct apply succeeds normally.
        val retry = mutableListOf<Throwable?>()
        coordinator.requestSet(KunWebViewProxyOwner.DIRECT_ALIGNMENT, "align") { retry += it }
        assertEquals(listOf("set:align", "clear", "set:align"), platform.operations.map { it.name })
        platform.operations[2].complete(null)
        assertEquals(listOf(null), retry)
        assertTrue(coordinator.isOwnerActive(KunWebViewProxyOwner.DIRECT_ALIGNMENT))
    }

    @Test
    fun `failed direct apply while the VPN takes over issues clear and every later request works`() {
        val platform = FakePlatform()
        val coordinator = KunWebViewProxyCoordinator(platform)

        // Direct alignment apply fails: the coordinator drops the still-active direct desired state
        // and falls back to CLEAR.
        val directResults = mutableListOf<Throwable?>()
        coordinator.requestSet(KunWebViewProxyOwner.DIRECT_ALIGNMENT, "align") { directResults += it }
        platform.operations[0].complete(RuntimeException("direct apply failed"))
        assertEquals(listOf("set:align", "clear"), platform.operations.map { it.name })
        assertNotNull(directResults.single())

        // VPN acquires while that fallback clear is still in flight: it waits for the clear.
        val vpnResults = mutableListOf<Throwable?>()
        coordinator.requestSet(KunWebViewProxyOwner.VPN_RELAY, "relay") { vpnResults += it }
        assertEquals(listOf("set:align", "clear"), platform.operations.map { it.name })
        assertTrue(vpnResults.isEmpty())

        platform.operations[1].complete(null)
        assertEquals(listOf("set:align", "clear", "set:relay"), platform.operations.map { it.name })
        platform.operations[2].complete(null)
        assertEquals(listOf(null), vpnResults)
        assertTrue(coordinator.isOwnerActive(KunWebViewProxyOwner.VPN_RELAY))

        // VPN releases: with the direct owner already cleared, the platform is cleared.
        val vpnCleared = mutableListOf<Throwable?>()
        coordinator.requestClear(KunWebViewProxyOwner.VPN_RELAY) { vpnCleared += it }
        assertEquals(
            listOf("set:align", "clear", "set:relay", "clear"),
            platform.operations.map { it.name },
        )
        platform.operations[3].complete(null)
        assertEquals(listOf(null), vpnCleared)
        assertFalse(coordinator.isOwnerActive(KunWebViewProxyOwner.VPN_RELAY))

        // A subsequent direct alignment apply works again (no wedged override).
        val directApplied = mutableListOf<Throwable?>()
        coordinator.requestSet(KunWebViewProxyOwner.DIRECT_ALIGNMENT, "align") { directApplied += it }
        assertEquals(
            listOf("set:align", "clear", "set:relay", "clear", "set:align"),
            platform.operations.map { it.name },
        )
        platform.operations[4].complete(null)
        assertEquals(listOf(null), directApplied)
        assertTrue(coordinator.isOwnerActive(KunWebViewProxyOwner.DIRECT_ALIGNMENT))
    }

    @Test
    fun `timed out direct apply drops its desired state and a later apply recovers`() {
        val platform = FakePlatform()
        val coordinator = KunWebViewProxyCoordinator(platform, timeoutMillis = 100L)
        val results = mutableListOf<Throwable?>()
        val latch = CountDownLatch(1)
        coordinator.requestSet(KunWebViewProxyOwner.DIRECT_ALIGNMENT, "align") {
            results += it
            latch.countDown()
        }
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertNotNull(results.single())
        assertFalse(coordinator.isOwnerActive(KunWebViewProxyOwner.DIRECT_ALIGNMENT))

        // Wait for the scheduler-thread drain to issue the fallback clear.
        awaitOperationCount(platform, 2)
        assertEquals(listOf("set:align", "clear"), platform.operations.map { it.name })
        platform.operations[1].complete(null)

        val retry = mutableListOf<Throwable?>()
        coordinator.requestSet(KunWebViewProxyOwner.DIRECT_ALIGNMENT, "align") { retry += it }
        assertEquals(listOf("set:align", "clear", "set:align"), platform.operations.map { it.name })
        platform.operations[2].complete(null)
        assertEquals(listOf(null), retry)
        assertTrue(coordinator.isOwnerActive(KunWebViewProxyOwner.DIRECT_ALIGNMENT))
    }

    private fun awaitOperationCount(platform: FakePlatform, count: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (platform.operations.size < count && System.nanoTime() < deadline) {
            Thread.sleep(5)
        }
        assertEquals(count, platform.operations.size, "timed out waiting for platform operations")
    }

    @Test
    fun `VPN deactivation resumes a deferred upstream direct owner and never sends a clear`() {
        val platform = FakePlatform()
        val coordinator = KunWebViewProxyCoordinator(platform)
        coordinator.requestSet(KunWebViewProxyOwner.VPN_RELAY, "relay") {}
        platform.operations.single().complete(null)
        assertTrue(coordinator.isOwnerActive(KunWebViewProxyOwner.VPN_RELAY))

        // While global VPN mode owns the override, an upstream direct set is deferred: its caller
        // is released immediately but the platform override stays the VPN relay.
        val directSetResults = mutableListOf<Throwable?>()
        coordinator.requestSet(KunWebViewProxyOwner.DIRECT_ALIGNMENT, "align") { directSetResults += it }
        assertEquals(listOf(null), directSetResults)
        assertEquals(listOf("set:relay"), platform.operations.map { it.name })
        assertTrue(coordinator.isOwnerActive(KunWebViewProxyOwner.VPN_RELAY))

        // VPN deactivation clears the VPN owner but resumes (re-applies) the upstream direct
        // owner instead of clearing the platform override.
        val vpnClearResults = mutableListOf<Throwable?>()
        coordinator.requestClear(KunWebViewProxyOwner.VPN_RELAY) { vpnClearResults += it }
        assertEquals(listOf("set:relay", "set:align"), platform.operations.map { it.name })
        platform.operations[1].complete(null)
        assertEquals(listOf(null), vpnClearResults)
        assertTrue(coordinator.isOwnerActive(KunWebViewProxyOwner.DIRECT_ALIGNMENT))
        assertFalse(coordinator.isOwnerActive(KunWebViewProxyOwner.VPN_RELAY))

        // And the direct owner's own clear finally clears the process-wide override.
        val directClearResults = mutableListOf<Throwable?>()
        coordinator.requestClear(KunWebViewProxyOwner.DIRECT_ALIGNMENT) { directClearResults += it }
        assertEquals(listOf("set:relay", "set:align", "clear"), platform.operations.map { it.name })
        platform.operations[2].complete(null)
        assertEquals(listOf(null), directClearResults)
    }
}
