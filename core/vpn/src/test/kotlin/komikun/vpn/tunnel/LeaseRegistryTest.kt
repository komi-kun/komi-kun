// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.tunnel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lock-ordering contract of [LeaseRegistry]: every [LeaseRegistry.onCountChanged] callback must
 * fire strictly AFTER the registry lock is released. The manager's listener reenters the
 * manager's state lock, so a callback fired under the registry lock deadlocks (ABBA) against any
 * state-lock holder calling into the registry. Each test below reenters the registry from inside
 * a callback with a bounded wait: it deadlocks (and fails) iff the callback held the lock.
 */
class LeaseRegistryTest {

    @Test
    fun `acquire callback fires outside the registry lock so reentrant acquire cannot deadlock`() {
        val helperDone = CountDownLatch(1)
        val firstCallback = AtomicInteger(0)
        lateinit var registry: LeaseRegistry
        registry =
            LeaseRegistry(
                onCountChanged = {
                    // One-shot: the nested acquire below fires its own callback; only the first
                    // invocation spawns the reentrant helper.
                    if (firstCallback.getAndIncrement() == 0) {
                        val helper =
                            Thread {
                                // Needs the registry lock: deadlocks iff the callback held it.
                                val lease = registry.acquire(LeaseKind.REQUEST, 1L)
                                lease.close()
                                helperDone.countDown()
                            }
                        helper.start()
                        assertTrue(
                            helperDone.await(5, TimeUnit.SECONDS),
                            "reentrant acquire never completed: the acquire callback holds the registry lock",
                        )
                    }
                },
            )

        registry.acquire(LeaseKind.REQUEST, 1L)

        // Main lease + the helper's (already closed) lease: the helper ran to completion inside
        // the bounded wait, which is only possible without the lock held.
        assertEquals(1, registry.count)
    }

    @Test
    fun `invalidateGeneration callback fires outside the registry lock`() {
        val invocations = AtomicInteger(0)
        val reentrantDone = CountDownLatch(1)
        lateinit var registry: LeaseRegistry
        registry =
            LeaseRegistry(
                onCountChanged = {
                    if (invocations.incrementAndGet() == 2) {
                        // Callback #2 is the one invalidateGeneration fired. Reenter: the nested
                        // acquire AND its close callback both need the (free) registry lock.
                        val lease = registry.acquire(LeaseKind.REQUEST, null)
                        lease.close()
                        reentrantDone.countDown()
                    }
                },
            )

        registry.acquire(LeaseKind.REQUEST, 7L) // callback #1
        registry.invalidateGeneration(7L) // callback #2 (doomed set non-empty)

        assertTrue(
            reentrantDone.await(5, TimeUnit.SECONDS),
            "reentrant acquire/close never completed: the invalidateGeneration callback holds the registry lock",
        )
        assertEquals(0, registry.count)
    }

    @Test
    fun `releaseAll callback fires outside the registry lock`() {
        val invocations = AtomicInteger(0)
        val reentrantDone = CountDownLatch(1)
        lateinit var registry: LeaseRegistry
        registry =
            LeaseRegistry(
                onCountChanged = {
                    if (invocations.incrementAndGet() == 2) {
                        // Callback #2 is the one releaseAll fired. A reentrant releaseAll finds
                        // the registry already cleared (no nested callback) but still needs the
                        // (free) registry lock.
                        registry.releaseAll()
                        reentrantDone.countDown()
                    }
                },
            )

        registry.acquire(LeaseKind.REQUEST, null) // callback #1
        registry.releaseAll() // callback #2 (set non-empty)

        assertTrue(
            reentrantDone.await(5, TimeUnit.SECONDS),
            "reentrant releaseAll never completed: the releaseAll callback holds the registry lock",
        )
        assertEquals(0, registry.count)
    }
}
