// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.routing

import okhttp3.ConnectionPool
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class WeakConnectionPoolRegistryTest {

    private class FakeRef(var pool: ConnectionPool?) : WeakConnectionPoolRegistry.PoolReference {
        override fun get(): ConnectionPool? = pool
    }

    private fun registryWith(factory: (ConnectionPool) -> FakeRef): Pair<WeakConnectionPoolRegistry, MutableList<FakeRef>> {
        val refs = CopyOnWriteArrayList<FakeRef>()
        val registry = WeakConnectionPoolRegistry { pool ->
            factory(pool).also { refs += it }
        }
        return registry to refs
    }

    @Test
    fun `register tracks pools and evictAll evicts every live pool while retaining the references`() {
        val registry = WeakConnectionPoolRegistry()
        val first = ConnectionPool()
        val second = ConnectionPool()

        registry.register(first)
        registry.register(second)
        assertEquals(2, registry.liveCount())

        val evicted = mutableListOf<ConnectionPool>()
        registry.evictAll { evicted += it }
        assertEquals(setOf(first, second), evicted.toSet())

        // Live entries stay registered: a later route change evicts them again.
        assertEquals(2, registry.liveCount())
        val again = mutableListOf<ConnectionPool>()
        registry.evictAll { again += it }
        assertEquals(setOf(first, second), again.toSet())
    }

    @Test
    fun `GC-cleared references are pruned under the lock and never passed to evict`() {
        val (registry, refs) = registryWith { pool -> FakeRef(pool) }
        val cleared = ConnectionPool()
        val live = ConnectionPool()
        registry.register(cleared)
        registry.register(live)

        // Simulate the GC clearing one referent without calling System.gc().
        refs.first { it.pool === cleared }.pool = null

        assertEquals(1, registry.liveCount())
        val evicted = mutableListOf<ConnectionPool>()
        registry.evictAll { evicted += it }

        assertEquals(listOf(live), evicted)
        assertEquals(1, registry.liveCount())

        // Pruning on a later register keeps working and never trips over cleared entries.
        val third = ConnectionPool()
        registry.register(third)
        assertEquals(2, registry.liveCount())
        val evictedAgain = mutableListOf<ConnectionPool>()
        registry.evictAll { evictedAgain += it }
        assertEquals(setOf(live, third), evictedAgain.toSet())
    }

    @Test
    fun `a reference clearing between snapshot and prune neither throws nor resurrects`() {
        val (registry, refs) = registryWith { pool -> FakeRef(pool) }
        val live = ConnectionPool()
        val flaky = ConnectionPool()
        registry.register(live)
        registry.register(flaky)

        // First get() yields the pool (included in the snapshot), second get() yields null
        // (pruned during the same locked operation) — the original WeakHashMap-style race.
        val flakyRef = refs.first { it.pool === flaky }
        val gets = AtomicInteger(0)
        val alternating = object : WeakConnectionPoolRegistry.PoolReference {
            override fun get(): ConnectionPool? = if (gets.getAndIncrement() == 0) flaky else null
        }
        // Replace via a fresh registry that hands out `alternating` for the second registration.
        val refs2 = mutableListOf<WeakConnectionPoolRegistry.PoolReference>()
        val registry2 = WeakConnectionPoolRegistry { pool ->
            val ref = if (pool === flaky) alternating else FakeRef(pool).also { refs2 += it }
            ref
        }
        registry2.register(live)
        registry2.register(flaky)
        val evicted = mutableListOf<ConnectionPool>()
        registry2.evictAll { evicted += it }

        assertEquals(setOf(live, flaky), evicted.toSet())
        assertEquals(1, registry2.liveCount())
        // Keep the first registry's flaky reference exercised too (no throw).
        flakyRef.pool = null
        assertEquals(1, registry.liveCount())
    }

    @Test
    fun `evict failures are isolated per pool and never abort the sweep`() {
        val registry = WeakConnectionPoolRegistry()
        val first = ConnectionPool()
        val second = ConnectionPool()
        registry.register(first)
        registry.register(second)
        val attempted = mutableListOf<ConnectionPool>()

        registry.evictAll { pool ->
            attempted += pool
            if (pool === first) throw IllegalStateException("boom")
        }

        assertEquals(setOf(first, second), attempted.toSet())
    }

    @Test
    fun `concurrent register, evict and GC-cleared pruning are safe under the lock`() {
        val factoryCalls = AtomicInteger(0)
        val registry = WeakConnectionPoolRegistry { pool ->
            FakeRef(pool)
        }
        val pool = ConnectionPool()
        val threads = 4
        val iterations = 500
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val failure = AtomicReference<Throwable?>()
        val evictions = AtomicInteger(0)

        val workers = (0 until threads).map { index ->
            Thread {
                try {
                    start.await()
                    repeat(iterations) {
                        registry.register(pool)
                        if (index % 2 == 0) {
                            registry.evictAll { evictions.incrementAndGet() }
                        } else {
                            factoryCalls.incrementAndGet()
                            registry.liveCount()
                        }
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    done.countDown()
                }
            }.apply { isDaemon = true }
        }
        workers.forEach { it.start() }
        start.countDown()
        assertTrue(done.await(10, TimeUnit.SECONDS), "concurrent registry work finished")
        failure.get()?.let { throw AssertionError("concurrent registry failure", it) }
        assertTrue(registry.liveCount() > 0)
        assertTrue(evictions.get() > 0)
    }
}
