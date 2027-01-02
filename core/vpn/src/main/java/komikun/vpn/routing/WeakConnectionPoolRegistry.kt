// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.routing

import okhttp3.ConnectionPool
import java.lang.ref.WeakReference

/**
 * Thread-safe weak-reference registry of [ConnectionPool]s created by the routed client factory,
 * used by the host to evict pools on route changes without pinning old pools forever.
 *
 * It deliberately does NOT use a `WeakHashMap`-backed collection: that collection's iterator is
 * not safe while GC clears referents (a single-entry set can throw `NoSuchElementException` from
 * `toList()` when the entry is collected between `size()` and `next()`). Here every access runs
 * under one lock, prunes cleared references first and never iterates a map whose keys can vanish
 * concurrently. Eviction snapshots the live pools under the lock and calls the caller's evict
 * action outside it; live references are retained so a later route change evicts them again.
 */
class WeakConnectionPoolRegistry internal constructor(
    private val referenceFactory: (ConnectionPool) -> PoolReference,
) {
    constructor() : this({ pool -> WeakPoolReference(WeakReference(pool)) })

    private val lock = Any()
    private val references = mutableListOf<PoolReference>()

    /** A weak-reference stand-in; internal so tests can inject already-cleared references. */
    fun interface PoolReference {
        fun get(): ConnectionPool?
    }

    /** Registers [pool] weakly (pruning cleared entries under the lock first). */
    fun register(pool: ConnectionPool) {
        synchronized(lock) {
            pruneLocked()
            references += referenceFactory(pool)
        }
    }

    /** Number of still-reachable registered pools (prunes cleared references under the lock). */
    fun liveCount(): Int = synchronized(lock) {
        pruneLocked()
        references.size
    }

    /**
     * Evicts every still-reachable registered pool via [evict], outside the lock. Cleared
     * references are pruned first and never passed to [evict]; [evict] failures are swallowed
     * here (callers may already wrap them). Live references stay registered.
     */
    fun evictAll(evict: (ConnectionPool) -> Unit) {
        val live = synchronized(lock) {
            val result = references.mapNotNull { it.get() }
            pruneLocked()
            result
        }
        live.forEach { pool -> runCatching { evict(pool) } }
    }

    private fun pruneLocked() {
        references.removeAll { it.get() == null }
    }

    private class WeakPoolReference(
        private val reference: WeakReference<ConnectionPool>,
    ) : PoolReference {
        override fun get(): ConnectionPool? = reference.get()
    }
}
