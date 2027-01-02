// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.tunnel

import komikun.network.KunLease

/**
 * Thread-safe lease registry. Every [acquire]d lease is idempotent on close; [invalidateGeneration]
 * force-closes all REQUEST leases of a retired generation (their later `close()` is a no-op), and
 * [releaseAll] force-closes everything (user disconnect / revoke / feature disable).
 *
 * [onCountChanged] fires after ANY change, strictly AFTER the registry lock has been released.
 * That ordering is load-bearing: the manager's listener re-enters the manager's own state lock,
 * so firing it under the registry lock would be an ABBA deadlock against any state-lock holder
 * calling into the registry (e.g. [VpnTunnelManager.ensureTunnelUpLocked]). The listener must
 * still be cheap and non-blocking — it runs on the caller's thread.
 */
class LeaseRegistry(
    private val onCountChanged: () -> Unit = {},
) {
    private val lock = Any()
    private val leases = mutableSetOf<TrackedLease>()

    val count: Int
        get() = synchronized(lock) { leases.size }

    fun acquire(kind: LeaseKind, generation: Long?): KunLease {
        val lease =
            synchronized(lock) {
                TrackedLease(kind, generation).also { leases += it }
            }
        // Outside the lock — see the class contract.
        onCountChanged()
        return lease
    }

    fun invalidateGeneration(generation: Long) {
        val doomed =
            synchronized(lock) {
                leases.filterTo(mutableSetOf()) { it.kind == LeaseKind.REQUEST && it.generation == generation }
                    .also { leases -= it }
            }
        doomed.forEach { it.markClosed() }
        // Outside the lock — see the class contract.
        if (doomed.isNotEmpty()) onCountChanged()
    }

    fun releaseAll() {
        val all = synchronized(lock) { leases.toSet().also { leases.clear() } }
        all.forEach { it.markClosed() }
        // Outside the lock — see the class contract.
        if (all.isNotEmpty()) onCountChanged()
    }

    private inner class TrackedLease(
        val kind: LeaseKind,
        val generation: Long?,
    ) : KunLease {
        @Volatile
        private var closed = false

        override fun close() {
            val removed =
                synchronized(lock) {
                    if (closed) {
                        false
                    } else {
                        closed = true
                        leases.remove(this)
                    }
                }
            // Outside the lock — see the class contract.
            if (removed) onCountChanged()
        }

        fun markClosed() {
            closed = true
        }
    }
}
