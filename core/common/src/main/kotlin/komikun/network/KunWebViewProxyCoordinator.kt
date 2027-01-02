// SPDX-License-Identifier: Apache-2.0
// Shared, serialized owner/coordinator for AndroidX WebKit's process-wide PROXY_OVERRIDE.
//
// Two independent features use the process-wide WebView proxy override:
// - the upstream direct-flow address-alignment proxy (`eu.kanade.tachiyomi.network.WebViewProxy`,
//   HTTPS-only CONNECT to its TunnelServer), and
// - the in-app VPN WebView relay (`komikun.vpn.routing.WebViewProxySessionManager` through
//   `AndroidWebViewProxyDriver`, all-scheme override to the loopback HTTP relay).
//
// AndroidX WebKit's proxy override calls (`setProxyOverride`/`clearProxyOverride`) are
// asynchronous and process-wide, so calling them directly from both places lets a stale direct
// clear land after a VPN apply (leaving
// the relay running but the override cleared, i.e. tunneled WebViews going direct) or lets a
// direct apply replace an active VPN override. This coordinator is the single owner of the
// platform override:
// - Every set/clear goes through one serialized operation queue: at most one platform call is in
//   flight and the next one starts only after the previous callback (or timeout) completes, so a
//   pending direct clear is always finished before a VPN override can be applied.
// - Owners are prioritized: while the VPN owner has a desired override, a direct clear is dropped
//   (never issued) and a direct apply is deferred (recorded, applied only after the VPN releases),
//   so upstream `WebViewProxy.stop()` can never clear an active VPN override and no WebView can go
//   direct while a VPN proxy session is active.
// - Callbacks carry a per-operation token; a late callback from a timed-out/cancelled operation is
//   ignored (stale generation).
// - Platform failures/timeouts mark the applied state Unknown, fail all waiting requests and do
//   not auto-retry the same target; a new request (e.g. the manager's confirmed clear) retries.
//   A failed SET also drops that owner's desired state and falls back to issuing CLEAR, so a
//   failed direct apply can never leave a blocked desired override wedged: a subsequent clear
//   (e.g. from the VPN) issues CLEAR and a subsequent apply works again.
//
// This file is GPL-free (Apache-2.0) and pure Kotlin: the Android binding is in
// `KunWebViewProxyController.kt`; unit tests use a fake [KunWebViewProxyPlatform].
package komikun.network

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** The two independent owners of the process-wide WebView proxy override. */
enum class KunWebViewProxyOwner {
    /** Upstream direct-flow address alignment proxy (`WebViewProxy`). */
    DIRECT_ALIGNMENT,

    /** In-app VPN WebView relay override (`WebViewProxySessionManager`). */
    VPN_RELAY,
}

/**
 * Platform seam over AndroidX WebKit `ProxyController`. Implementations must issue the call and
 * deliver exactly one result (null on success, the failure otherwise) through [onResult]; they must
 * never block the caller and must never log credentials/configuration.
 */
interface KunWebViewProxyPlatform<C : Any> {
    fun isSupported(): Boolean

    fun setProxy(config: C, onResult: (Throwable?) -> Unit)

    fun clearProxy(onResult: (Throwable?) -> Unit)
}

/** Raised (and delivered to the request callback) when a platform operation times out or fails. */
class KunWebViewProxyException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * Serialized owner/coordinator for the process-wide WebView proxy override. See the file header for
 * the ordering, ownership and fail-closed rules.
 */
class KunWebViewProxyCoordinator<C : Any>(
    private val platform: KunWebViewProxyPlatform<C>,
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MS,
) {

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 5_000L

        private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "kun-webview-proxy-coordinator").apply { isDaemon = true }
        }
    }

    fun isSupported(): Boolean =
        try {
            platform.isSupported()
        } catch (_: Throwable) {
            false
        }

    /**
     * Request [config] be applied for [owner]. [onResult] is invoked once: with null once the
     * target is applied (or the request is superseded/preempted), or with the failure otherwise.
     */
    fun requestSet(
        owner: KunWebViewProxyOwner,
        config: C,
        onResult: (Throwable?) -> Unit,
    ) {
        synchronized(lock) {
            val state = stateFor(owner)
            state.active = true
            state.config = config
            state.seq += 1
            pendingRequests += KunProxyPendingSet(owner, state.seq, config, onResult)
        }
        scheduleDrain()
    }

    /**
     * Request [owner]'s override be removed. Completes once the platform no longer carries that
     * owner's override (or the request is superseded/preempted); never clears another active owner.
     */
    fun requestClear(
        owner: KunWebViewProxyOwner,
        onResult: (Throwable?) -> Unit,
    ) {
        synchronized(lock) {
            val state = stateFor(owner)
            state.active = false
            state.config = null
            state.seq += 1
            pendingRequests += KunProxyPendingClear(owner, state.seq, onResult)
        }
        scheduleDrain()
    }

    /**
     * Whether [owner]'s current desired override is what the platform currently has applied. Used
     * by the VPN driver to verify/re-apply instead of trusting a cached "override active" boolean.
     */
    fun isOwnerActive(owner: KunWebViewProxyOwner): Boolean = synchronized(lock) {
        val state = stateFor(owner)
        state.active &&
            appliedKind == AppliedKind.SET &&
            appliedOwner == owner &&
            appliedSeq == state.seq
    }

    // --- Internals ----------------------------------------------------------------------

    private enum class AppliedKind { NONE, SET, UNKNOWN }

    private class OwnerState<C> {
        var active: Boolean = false
        var config: C? = null
        var seq: Long = 0L
    }

    private data class TargetKey(
        val kind: TargetKind,
        val owner: KunWebViewProxyOwner?,
        val seq: Long,
        val otherSeq: Long,
    )

    private class CoordinatorTarget<C>(
        val kind: TargetKind,
        val owner: KunWebViewProxyOwner?,
        val seq: Long,
        val vpnSeq: Long,
        val directSeq: Long,
        val config: C?,
    ) {
        val key: TargetKey = when (kind) {
            TargetKind.SET -> TargetKey(TargetKind.SET, owner, seq, 0L)
            TargetKind.CLEAR -> TargetKey(TargetKind.CLEAR, null, vpnSeq, directSeq)
        }
    }

    private class PlatformOp<C>(
        val token: Long,
        val target: CoordinatorTarget<C>,
    ) {
        var timeout: ScheduledFuture<*>? = null
    }

    private class Completion(val callback: (Throwable?) -> Unit, val failure: Throwable?)

    private val lock = Any()
    private val vpnState = OwnerState<C>()
    private val directState = OwnerState<C>()
    private val nextToken = AtomicLong(0L)
    private val pendingRequests = mutableListOf<KunProxyPending<C>>()

    private var appliedKind: AppliedKind = AppliedKind.NONE
    private var appliedOwner: KunWebViewProxyOwner? = null
    private var appliedSeq: Long = 0L
    private var appliedConfig: C? = null
    private var inFlight: PlatformOp<C>? = null
    private var blockedFailureKey: TargetKey? = null
    private var draining: Boolean = false
    private var dirty: Boolean = false

    private fun stateFor(owner: KunWebViewProxyOwner): OwnerState<C> = when (owner) {
        KunWebViewProxyOwner.VPN_RELAY -> vpnState
        KunWebViewProxyOwner.DIRECT_ALIGNMENT -> directState
    }

    private fun scheduleDrain() {
        synchronized(lock) {
            if (draining) {
                dirty = true
                return
            }
            draining = true
            dirty = false
        }
        drainLoop()
    }

    private fun drainLoop() {
        try {
            while (true) {
                val ready = mutableListOf<Completion>()
                synchronized(lock) {
                    dirty = false
                    settlePendingLocked(ready)
                }
                runCompletions(ready)

                var toIssue: PlatformOp<C>? = null
                synchronized(lock) {
                    if (inFlight == null) {
                        val target = currentTargetLocked()
                        val blocked = blockedFailureKey != null && blockedFailureKey == target.key
                        // A desired SET whose own key is blocked (e.g. a failed apply) falls back
                        // to issuing CLEAR so the platform override is reset instead of wedging;
                        // the blocked SET itself is never auto-retried.
                        val chosen = if (blocked && target.kind == TargetKind.SET) {
                            clearTargetLocked().takeIf { blockedFailureKey != it.key }
                        } else {
                            target
                        }
                        if (chosen != null && !targetMatchesAppliedLocked(chosen)) {
                            val op = PlatformOp(nextToken.incrementAndGet(), chosen)
                            inFlight = op
                            scheduleTimeoutLocked(op)
                            toIssue = op
                        }
                    }
                }
                if (toIssue != null) {
                    issuePlatformOp(toIssue)
                }

                val finished = synchronized(lock) {
                    if (dirty) {
                        false
                    } else if (toIssue == null) {
                        draining = false
                        true
                    } else if (inFlight != null) {
                        // Waiting for the asynchronous platform callback/timeout.
                        draining = false
                        true
                    } else {
                        // The platform callback ran synchronously and cleared inFlight; loop
                        // again to settle pending requests and issue the next operation.
                        false
                    }
                }
                if (finished) return
            }
        } catch (t: Throwable) {
            synchronized(lock) { draining = false }
            throw t
        }
    }

    private fun settlePendingLocked(completions: MutableList<Completion>) {
        val iterator = pendingRequests.iterator()
        while (iterator.hasNext()) {
            val request = iterator.next()
            val settlement = pendingSettlementLocked(request)
            if (settlement is PendingSettlement.Done) {
                iterator.remove()
                completions += Completion(request.callback, settlement.failure)
            }
        }
    }

    private fun pendingSettlementLocked(request: KunProxyPending<C>): PendingSettlement {
        val owner = request.owner
        val state = stateFor(owner)
        return when (request) {
            is KunProxyPendingSet -> when {
                // A direct apply/clear is preempted while the VPN owns the override: the request
                // settles immediately without touching the platform, and the direct desired state
                // is applied only after the VPN releases (fail closed: never replace VPN).
                owner == KunWebViewProxyOwner.DIRECT_ALIGNMENT && vpnState.active ->
                    PendingSettlement.Done(null)
                appliedKind == AppliedKind.SET &&
                    appliedOwner == owner &&
                    appliedSeq >= request.seq -> PendingSettlement.Done(null)
                // Superseded by a later request for the same owner.
                state.seq > request.seq -> PendingSettlement.Done(null)
                else -> PendingSettlement.Wait
            }
            is KunProxyPendingClear -> when {
                // While the VPN owns the override a direct clear is dropped (never issued): the
                // upstream direct-flow stop completes without clearing the VPN relay. A clear
                // already in flight before the VPN claim is still awaited (sequenced) instead of
                // being settled early, so its callback always lands before the VPN apply starts.
                owner == KunWebViewProxyOwner.DIRECT_ALIGNMENT &&
                    vpnState.active &&
                    inFlight?.target?.kind != TargetKind.CLEAR ->
                    PendingSettlement.Done(null)
                state.seq > request.seq -> PendingSettlement.Done(null)
                appliedKind == AppliedKind.NONE -> PendingSettlement.Done(null)
                appliedKind == AppliedKind.SET && appliedOwner != owner -> PendingSettlement.Done(null)
                appliedKind == AppliedKind.SET && appliedOwner == owner && appliedSeq > request.seq ->
                    PendingSettlement.Done(null)
                else -> PendingSettlement.Wait
            }
        }
    }

    private fun failAllPendingLocked(failure: Throwable, completions: MutableList<Completion>) {
        val iterator = pendingRequests.iterator()
        while (iterator.hasNext()) {
            val request = iterator.next()
            iterator.remove()
            completions += Completion(request.callback, failure)
        }
    }

    private fun currentTargetLocked(): CoordinatorTarget<C> {
        if (vpnState.active) {
            return CoordinatorTarget(
                kind = TargetKind.SET,
                owner = KunWebViewProxyOwner.VPN_RELAY,
                seq = vpnState.seq,
                vpnSeq = vpnState.seq,
                directSeq = directState.seq,
                config = vpnState.config,
            )
        }
        if (directState.active) {
            return CoordinatorTarget(
                kind = TargetKind.SET,
                owner = KunWebViewProxyOwner.DIRECT_ALIGNMENT,
                seq = directState.seq,
                vpnSeq = vpnState.seq,
                directSeq = directState.seq,
                config = directState.config,
            )
        }
        return clearTargetLocked()
    }

    private fun clearTargetLocked(): CoordinatorTarget<C> = CoordinatorTarget(
        kind = TargetKind.CLEAR,
        owner = null,
        seq = 0L,
        vpnSeq = vpnState.seq,
        directSeq = directState.seq,
        config = null,
    )

    private fun targetMatchesAppliedLocked(target: CoordinatorTarget<C>): Boolean =
        when (target.kind) {
            TargetKind.SET ->
                appliedKind == AppliedKind.SET &&
                    appliedOwner == target.owner &&
                    appliedSeq == target.seq
            TargetKind.CLEAR -> appliedKind == AppliedKind.NONE
        }

    private fun issuePlatformOp(op: PlatformOp<C>) {
        val callback: (Throwable?) -> Unit = { failure -> onPlatformResult(op.token, failure) }
        try {
            when (op.target.kind) {
                TargetKind.SET -> {
                    val config = op.target.config
                    if (config == null) {
                        onPlatformResult(
                            op.token,
                            KunWebViewProxyException("Missing WebView proxy configuration"),
                        )
                    } else {
                        platform.setProxy(config, callback)
                    }
                }
                TargetKind.CLEAR -> platform.clearProxy(callback)
            }
        } catch (t: Throwable) {
            onPlatformResult(op.token, t)
        }
    }

    private fun scheduleTimeoutLocked(op: PlatformOp<C>) {
        if (timeoutMillis <= 0L) return
        op.timeout = scheduler.schedule(
            {
                onPlatformResult(
                    op.token,
                    KunWebViewProxyException("The WebView proxy override operation timed out"),
                )
            },
            timeoutMillis,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun onPlatformResult(token: Long, failure: Throwable?) {
        val completions = mutableListOf<Completion>()
        synchronized(lock) {
            val op = inFlight
            if (op == null || op.token != token) return
            inFlight = null
            op.timeout?.cancel(false)
            op.timeout = null
            if (failure == null) {
                when (op.target.kind) {
                    TargetKind.SET -> {
                        appliedKind = AppliedKind.SET
                        appliedOwner = op.target.owner
                        appliedSeq = op.target.seq
                        appliedConfig = op.target.config
                    }
                    TargetKind.CLEAR -> {
                        appliedKind = AppliedKind.NONE
                        appliedOwner = null
                        appliedSeq = 0L
                        appliedConfig = null
                    }
                }
                blockedFailureKey = null
            } else {
                // Unknown platform state: fail closed (callers must not assume direct is safe),
                // fail every waiting request, and do not auto-retry the same target.
                appliedKind = AppliedKind.UNKNOWN
                appliedOwner = null
                appliedSeq = 0L
                appliedConfig = null
                blockedFailureKey = op.target.key
                // Drop the failed SET owner's desired override: it is not achievable right now,
                // and keeping it active would make the desired target the still-blocked SET (so
                // a later clear would pick that SET instead of issuing CLEAR). Dropping it lets
                // the drain fall back to another active owner or CLEAR, and a later request can
                // set the owner again.
                val failedOwner = op.target.owner
                if (op.target.kind == TargetKind.SET && failedOwner != null) {
                    val ownerState = stateFor(failedOwner)
                    if (ownerState.active && ownerState.seq == op.target.seq) {
                        ownerState.active = false
                        ownerState.config = null
                        ownerState.seq += 1
                    }
                }
                failAllPendingLocked(failure, completions)
            }
        }
        runCompletions(completions)
        scheduleDrain()
    }

    private fun runCompletions(completions: List<Completion>) {
        for (completion in completions) {
            runCatching { completion.callback(completion.failure) }
        }
    }
}

private enum class TargetKind { SET, CLEAR }

private sealed class PendingSettlement {
    class Done(val failure: Throwable?) : PendingSettlement()

    data object Wait : PendingSettlement()
}

private sealed interface KunProxyPending<C> {
    val owner: KunWebViewProxyOwner
    val seq: Long
    val callback: (Throwable?) -> Unit
}

private class KunProxyPendingSet<C>(
    override val owner: KunWebViewProxyOwner,
    override val seq: Long,
    val config: C,
    override val callback: (Throwable?) -> Unit,
) : KunProxyPending<C>

private class KunProxyPendingClear<C>(
    override val owner: KunWebViewProxyOwner,
    override val seq: Long,
    override val callback: (Throwable?) -> Unit,
) : KunProxyPending<C>
