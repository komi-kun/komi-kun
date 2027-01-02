// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.tunnel

import komikun.network.KunLease
import komikun.network.KunSessionLeaseType
import komikun.vpn.config.PreparedTunnelSpec
import komikun.vpn.model.VpnException
import komikun.vpn.model.VpnFailure
import komikun.vpn.model.VpnRouteException
import komikun.vpn.policy.LocalNetworkPolicy
import komikun.vpn.policy.LocalNetworkRuntimePolicy
import komikun.vpn.policy.RouteDecision
import komikun.vpn.policy.RoutePolicy
import komikun.vpn.policy.SystemVpnStartDecision
import komikun.vpn.prefs.VpnPreferences
import komikun.vpn.profile.VpnProfileRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.min
import kotlin.math.pow

/**
 * The in-app proxy tunnel state machine: one tunnel at a time, generation-counted, with an
 * on-demand start path, an idle timer, backoff + circuit breaker, system-VPN gating and lease
 * tracking. There is no OS-level TUN slot and no system VPN slot involved: the "tunnel" is the
 * userspace proxy engine behind [TunnelRuntime], so the only latches are the user's own
 * disconnect.
 *
 * Concurrency model:
 * - [transitionMutex] serializes every start/stop flow (the single lock of the contract).
 *   Runtime calls suspend while it is held, so [TunnelRuntime] implementations must never call
 *   back into this manager from `start`/`stop`.
 * - [stateLock] guards the plain fields + [_state] for fast, non-suspending reads/writes
 *   (e.g. [registerTrackedHandle], lease accounting).
 * - Waiters for a settling tunnel (drain or start in flight) block on [transitionMutex] with a
 *   bounded [waitTimeoutMillis]; afterwards they observe the settled phase and either join the
 *   same generation (UP) or start a new one. On timeout the caller fails closed with
 *   TUNNEL_SWITCHING.
 */
class VpnTunnelManager(
    private val scope: CoroutineScope,
    private val prefs: VpnPreferences,
    private val repository: VpnProfileRepository,
    private val runtime: TunnelRuntime,
    private val environment: VpnEnvironment,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val waitTimeoutMillis: Long = 30_000,
    /**
     * The app's DoH provider selection (-1 = none): reaches the config processor's DNS
     * precedence at start time. Injected so the pure manager never reads the app-wide (non-`pref_vpn_`)
     * DoH setting itself; the Android layer wires the app's network preferences here.
     */
    private val dohProviderId: () -> Int = { -1 },
    /**
     * Loads the prepared spec for the active profile. Overridable so tests can suspend inside the
     * pre-STARTING window (before phase becomes STARTING) and exercise a concurrent profile switch.
     */
    private val loadPreparedConfig: suspend (
        profileId: String,
        dnsOverride: String,
        mtuOverride: Int,
        dohProviderId: Int,
    ) -> PreparedTunnelSpec = { profileId, dnsOverride, mtuOverride, dohProviderId ->
        repository.loadPreparedConfig(profileId, dnsOverride, mtuOverride, dohProviderId)
    },
) {

    companion object {
        const val BACKOFF_BASE_SECONDS = 2L
        const val BACKOFF_FACTOR = 2.0
        const val BACKOFF_CAP_SECONDS = 60L
        const val CIRCUIT_FAILURE_THRESHOLD = 3
    }

    private val stateLock = Any()
    private val transitionMutex = Mutex()

    private val _state = MutableStateFlow(VpnTunnelState())

    /** Observable tunnel state. */
    val state: StateFlow<VpnTunnelState> = _state.asStateFlow()

    /** The loopback proxy endpoints the runtime serves (passthrough; null until allocated). */
    val proxyEndpoint: StateFlow<ProxyEndpoint?> = runtime.proxyEndpoint

    /** Monotonic tunnel epoch; 0 until the first start. Never reused. */
    private var generation = 0L
    private var consecutiveFailures = 0
    private var backoffNotBeforeMillis = 0L
    private var idleJob: Job? = null
    /**
     * The live generation whose endpoint needs local-network access (either the prepared spec
     * already revealed it or the runtime reported it after resolution). Cleared on retire.
     */
    private var localNetworkRequiredGeneration = 0L
    private val trackedHandles = mutableMapOf<Long, MutableList<TrackedHandle>>()
    /**
     * The start attempt currently inside `runtime.start` (phase STARTING). Control operations
     * record their intent on it under [stateLock] and cancel its [Job] so the start path sees
     * the supersession before publishing UP, even while the transition mutex is still held.
     */
    private var inFlightStart: InFlightStart? = null
    /**
     * The profile being loaded by a start that has not published STARTING yet (the pre-STARTING
     * window). A profile switch arriving in this window has no [inFlightStart] to attach its
     * supersession intent to, so it reads this to know it must still restart the new profile once
     * after the old start self-supersedes.
     */
    private var preparingStart: PreparingStart? = null

    private val leaseRegistry = LeaseRegistry(onCountChanged = ::onLeaseCountChanged)

    // --- On-demand / explicit acquisition ----------------------------------------------

    /**
     * Interceptor-facing: ensures the tunnel is up for the active profile and returns a
     * REQUEST lease bound to that generation (invalidated when the generation retires).
     *
     * Throws [VpnRouteException] (fail closed) for latches, missing profile, on-demand off,
     * backoff/circuit, system-VPN policy and start failures.
     */
    suspend fun acquireTunnelLease(profileId: String? = null): KunLease =
        acquireTunnelLeaseWithGeneration(profileId).lease

    /**
     * Same as [acquireTunnelLease] but also returns the generation the lease was acquired under,
     * read under the SAME transition serialization as the lease itself. Callers that bind side
     * effects to a generation (the routing interceptor's tracked handle / proxy rebinding) MUST use
     * this instead of re-reading [state].generation after acquiring: the state can have moved on
     * by then (a retire + new start in between), and the re-read would bind to the wrong
     * generation.
     */
    suspend fun acquireTunnelLeaseWithGeneration(profileId: String? = null): BoundTunnelLease {
        if (!prefs.isEnabled()) {
            throw VpnRouteException(VpnFailure.FEATURE_DISABLED, "The in-app VPN feature is disabled")
        }
        val result = withTransitionLockAndNotify {
            ensureTunnelUpLocked(
                profileIdHint = profileId,
                explicit = false,
                leaseKind = LeaseKind.REQUEST,
            )
        }
        return BoundTunnelLease(result.lease, result.generation)
    }

    /**
     * Session lease for an app activity (WebView session, reader, ...): ensures the tunnel
     * when the source resolves to the proxy, then holds a generation-independent SESSION lease
     * (survives a profile-switch retire). Noop when the feature is off or the route is
     * direct; fails closed on a PROFILE_MISMATCH/NO_ACTIVE_PROFILE route.
     */
    suspend fun acquireSessionLease(type: KunSessionLeaseType, sourceId: Long? = null): KunLease {
        if (!prefs.isEnabled()) return KunLease.Noop
        return when (val decision = currentSourceRouteDecision(sourceId)) {
            is RouteDecision.Proxy ->
                withTransitionLockAndNotify {
                    ensureTunnelUpLocked(
                        profileIdHint = decision.profileId,
                        explicit = false,
                        leaseKind = LeaseKind.SESSION,
                    ).lease
                }

            is RouteDecision.Fail -> throw VpnRouteException(decision.failure, decision.message)
            RouteDecision.Direct -> KunLease.Noop
        }
    }

    /**
     * Cheap keep-alive: bumps the persistent session counter only when the feature is enabled
     * and the source (or the app as a whole, when [sourceId] is null) resolves to the proxy.
     * NEVER starts the tunnel and NEVER throws: with no [sourceId] it counts iff a profile is
     * active (app-default traffic is tunnel-designated); with one it defers to
     * [RoutePolicy.isTunnelRouteRequiredForSource]. The fail-closed route resolution happens on
     * the lease-acquire paths, not here.
     */
    suspend fun acquireKeepAliveLease(type: KunSessionLeaseType, sourceId: Long? = null): KunLease {
        if (!prefs.isEnabled()) return KunLease.Noop
        val counts = if (sourceId == null) {
            prefs.activeProfileId.get().isNotBlank()
        } else {
            RoutePolicy.isTunnelRouteRequiredForSource(
                featureEnabled = true,
                activeProfileId = prefs.activeProfileId.get(),
                sourceMode = prefs.sourceMode(sourceId),
            )
        }
        if (!counts) return KunLease.Noop
        return leaseRegistry.acquire(LeaseKind.KEEP_ALIVE, null)
    }

    /**
     * Explicit connect from the UI: clears the user-disconnect latch, resets the failure/backoff
     * state and brings the tunnel up.
     */
    suspend fun connect(profileIdOverride: String? = null) {
        withTransitionLockAndNotify {
            synchronized(stateLock) {
                prefs.clearConnectionLatches()
                consecutiveFailures = 0
                backoffNotBeforeMillis = 0L
            }
            ensureTunnelUpLocked(
                profileIdHint = profileIdOverride,
                explicit = true,
                leaseKind = null,
            )
        }
    }

    // --- System / lifecycle callbacks ---------------------------------------------------

    /**
     * A system (OS-level) VPN was connected or disconnected. Under
     * [komikun.vpn.policy.SystemVpnPolicy.BLOCK_WHEN_VPN_ACTIVE] a live tunnel while a system
     * VPN is active retires to IDLE (lastFailureCode SYSTEM_VPN_ACTIVE, every lease released,
     * no auto-restart); [komikun.vpn.policy.SystemVpnPolicy.ALLOW_WITH_WARNING] (the default)
     * is a no-op — the userspace proxy rides above the OS TUN.
     */
    suspend fun onSystemVpnChanged(systemVpnActive: Boolean) {
        if (!systemVpnActive) return
        if (prefs.systemVpnPolicy() != komikun.vpn.policy.SystemVpnPolicy.BLOCK_WHEN_VPN_ACTIVE) return
        val job = synchronized(stateLock) {
            recordControlIntentLocked(SupersedeKind.SYSTEM_VPN_BLOCKED)
        }
        job?.cancel()
        runControlTransition {
            val live = synchronized(stateLock) { RoutePolicy.isTunnelLive(_state.value.phase) }
            if (!live) return@runControlTransition
            retireCurrentLocked(
                targetPhase = TunnelPhase.IDLE,
                releaseAllLeases = true,
                clearFailure = false,
                lastFailureCode = VpnFailure.SYSTEM_VPN_ACTIVE.name,
                lastErrorMessage = "A system VPN is active and the policy refuses to run the proxy tunnel alongside it",
            )
        }
    }

    /**
     * Explicit user disconnect: latches USER_DISCONNECTED (until an explicit [connect]),
     * releases every lease, cancels handles and stops the runtime; phase becomes DOWN. The
     * latch is recorded before waiting on the transition mutex, so a slow start observes it
     * and never publishes UP.
     */
    suspend fun disconnect() {
        val job = synchronized(stateLock) {
            prefs.setUserDisconnectedLatched(true)
            recordControlIntentLocked(SupersedeKind.DISCONNECTED)
        }
        job?.cancel()
        runControlTransition {
            retireCurrentLocked(targetPhase = TunnelPhase.DOWN, releaseAllLeases = true, clearFailure = true)
        }
    }

    /** Feature master switch flipped off: retire immediately (stop, release, cancel). */
    suspend fun onFeatureDisabled() {
        val job = synchronized(stateLock) {
            recordControlIntentLocked(SupersedeKind.FEATURE_DISABLED)
        }
        job?.cancel()
        runControlTransition {
            retireCurrentLocked(targetPhase = TunnelPhase.IDLE, releaseAllLeases = true, clearFailure = true)
        }
    }

    /** Feature master switch flipped on again: deliberately does nothing (no auto-start). */
    fun onFeatureEnabled() {
        // The next on-demand request / explicit connect starts the tunnel. No side effects here.
    }

    /**
     * The active profile changed. While a tunnel is live (UP/STARTING/DRAINING): stop the old
     * generation, invalidate its REQUEST leases (SESSION/KEEP_ALIVE survive), then start the new
     * profile when the feature is enabled, a profile is set and the disconnect latch is clear.
     * A blank new profile just retires. A profile change also resets the circuit/backoff state.
     */
    suspend fun onActiveProfileChanged(oldProfileId: String?, newProfileId: String?) {
        var wasLive = false
        var preparingOldProfile = false
        val job = synchronized(stateLock) {
            consecutiveFailures = 0
            backoffNotBeforeMillis = 0L
            wasLive = RoutePolicy.isTunnelLive(_state.value.phase)
            // A start still loading its prepared config has not published STARTING/inFlightStart
            // yet: if it is loading a different profile, the switch must still restart the new
            // profile after that old start self-supersedes (it never publishes UP).
            preparingOldProfile = preparingStart?.let { it.profileId != newProfileId.orEmpty() } == true
            recordControlIntentLocked(SupersedeKind.PROFILE_CHANGED)
        }
        job?.cancel()
        runControlTransition {
            // wasLive covers a start that the control intent just cancelled: its settle lands
            // on IDLE before this block runs, but the switch must still start the new profile.
            val live = RoutePolicy.isTunnelLive(currentPhase())
            if (wasLive || preparingOldProfile || live) {
                if (wasLive || live) {
                    retireCurrentLocked(targetPhase = TunnelPhase.IDLE, releaseAllLeases = false, clearFailure = false)
                }
                val newId = newProfileId.orEmpty()
                val latched = synchronized(stateLock) { prefs.isUserDisconnectedLatched() }
                if (prefs.isEnabled() && newId.isNotBlank() && !latched) {
                    ensureTunnelUpLocked(
                        profileIdHint = newId,
                        explicit = true,
                        leaseKind = null,
                    )
                }
            }
            // Any other phase (IDLE/DOWN/ERROR) with no in-progress start: nothing live to
            // switch; the new profile takes effect on the next request.
        }
    }

    /**
     * The active profile's configuration changed in place (DNS/MTU override, DoH selection,
     * profile re-import). While a tunnel is live (UP/STARTING/DRAINING): cancel the tracked
     * handles, invalidate the generation's REQUEST leases (SESSION/KEEP_ALIVE leases survive —
     * they belong to live UI activity, not to one config generation), stop the runtime and
     * retire to IDLE, then restart the SAME active profile once when the feature is enabled, a
     * profile is set and the disconnect latch is clear. No auto-restart loop: a failed restart
     * stays failed (ERROR + backoff) until an explicit connect or the next on-demand request.
     * A profile change also resets the circuit/backoff state — the old profile's failures say
     * nothing about the new configuration. Not live → no-op (the change takes effect on the
     * next start).
     */
    suspend fun onProfileConfigChanged() {
        liveRestartOnce(SupersedeKind.CONFIG_CHANGED)
    }

    /**
     * The underlying network changed (Wi-Fi/cellular switch, loss) and the host observed it in
     * a debounced callback: peer endpoints that were bootstrapped through the OLD network's DNS
     * may now resolve elsewhere, so a live tunnel must rebuild. Same semantics as
     * [onProfileConfigChanged] — live-check, no-op when not live, otherwise retire
     * (REQUEST leases invalidated; SESSION/KEEP_ALIVE survive), reset the failure counters and
     * restart the same active profile once. No auto-restart loop.
     */
    suspend fun onNetworkChanged() {
        liveRestartOnce(SupersedeKind.CONFIG_CHANGED)
    }

    /**
     * Shared live-restart control path for [onProfileConfigChanged] / [onNetworkChanged]: the
     * intent is recorded (and a suspended start cancelled) before waiting for the transition
     * mutex, so a slow start never drops the config/network change on timeout. When the phase
     * was live at request time (including a start that the intent cancelled) the old generation
     * is retired and the same active profile is restarted once.
     */
    private suspend fun liveRestartOnce(reason: SupersedeKind) {
        var wasLive = false
        val job = synchronized(stateLock) {
            wasLive = RoutePolicy.isTunnelLive(_state.value.phase)
            if (wasLive) {
                consecutiveFailures = 0
                backoffNotBeforeMillis = 0L
            }
            recordControlIntentLocked(reason)
        }
        job?.cancel()
        runControlTransition {
            if (!wasLive && !RoutePolicy.isTunnelLive(currentPhase())) return@runControlTransition
            if (wasLive) {
                synchronized(stateLock) {
                    consecutiveFailures = 0
                    backoffNotBeforeMillis = 0L
                }
            }
            retireCurrentLocked(targetPhase = TunnelPhase.IDLE, releaseAllLeases = false, clearFailure = false)
            restartSameProfileOnceLocked()
        }
    }

    /**
     * The one-shot restart shared by [onProfileConfigChanged] / [onNetworkChanged]: start the
     * active profile when it is possible to do so (enabled, non-blank, latch clear), assuming
     * the caller already retired the live generation under [transitionMutex].
     */
    private suspend fun restartSameProfileOnceLocked() {
        val activeId = prefs.activeProfileId.get()
        val latched = synchronized(stateLock) { prefs.isUserDisconnectedLatched() }
        if (prefs.isEnabled() && activeId.isNotBlank() && !latched) {
            ensureTunnelUpLocked(
                profileIdHint = activeId,
                explicit = true,
                leaseKind = null,
            )
        }
    }

    /**
     * The runtime reported that the tunnel of [generation] died on its own (engine death, not
     * an explicit stop). Stale generations — anything older than the live one, or while no
     * tunnel is live — are ignored. A live generation retires to ERROR with TUNNEL_ERROR, or
     * with LOCAL_NETWORK_PERMISSION_REQUIRED when the retired tunnel needed local-network access
     * and LNP is now enforced without the permission (then no backoff/circuit is charged so a
     * grant allows an immediate retry): tracked handles cancel, every lease releases, the idle
     * timer cancels, the runtime stops best-effort (idempotent; it may already be dead). There
     * is NO auto-restart: the next on-demand request (or an explicit connect, which also clears
     * the counters) retries.
     */
    suspend fun onRuntimeLost(generation: Long) {
        withTransitionLockAndNotify {
            val live = synchronized(stateLock) {
                generation > 0 &&
                    generation == this.generation &&
                    RoutePolicy.isTunnelLive(_state.value.phase)
            }
            if (!live) return@withTransitionLockAndNotify
            val permissionBlocked = LocalNetworkRuntimePolicy.runtimeLossPermissionFailure(
                requiresLocalNetwork = requiresLocalNetworkFor(generation),
                permission = environment.localNetworkPermissionState(),
            )
            retireCurrentLocked(
                targetPhase = TunnelPhase.ERROR,
                releaseAllLeases = true,
                clearFailure = false,
                lastFailureCode = if (permissionBlocked) {
                    VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED.name
                } else {
                    VpnFailure.TUNNEL_ERROR.name
                },
                lastErrorMessage = if (permissionBlocked) {
                    LocalNetworkPolicy.PERMISSION_REQUIRED_MESSAGE
                } else {
                    "Local tunnel stopped unexpectedly"
                },
            )
            if (!permissionBlocked) recordUnexpectedStop()
        }
    }

    /**
     * Re-evaluates Android Local Network Protection for the live tunnel (e.g. on app resume or
     * after returning from OS settings). When the live tunnel needs local-network access and the
     * permission is now missing/revoked, the tunnel is retired fail-closed to ERROR with
     * LOCAL_NETWORK_PERMISSION_REQUIRED (handles cancelled, leases released, runtime stopped, no
     * direct fallback, no auto-restart). When the permission is granted (or no longer enforced)
     * and the last failure was this permission failure, that failure state is cleared so the
     * next connect/request can retry immediately. Loopback/public tunnels and non-enforced
     * API/target combinations are unaffected.
     */
    suspend fun refreshLocalNetworkPermission() {
        val permission = environment.localNetworkPermissionState()
        val job = synchronized(stateLock) {
            val start = inFlightStart
            val blocked = start != null &&
                (start.preStartRequiresLocalNetwork || localNetworkRequiredGeneration == start.generation) &&
                LocalNetworkPolicy.isBlocked(
                    requiresLocalNetwork = true,
                    permission = permission,
                )
            if (blocked) recordControlIntentLocked(SupersedeKind.LOCAL_NETWORK_BLOCKED) else null
        }
        job?.cancel()
        runControlTransition {
            val snapshot = synchronized(stateLock) { _state.value }
            val permissionNow = environment.localNetworkPermissionState()
            if (RoutePolicy.isTunnelLive(snapshot.phase)) {
                val requiresLocal = requiresLocalNetworkFor(snapshot.generation)
                if (LocalNetworkPolicy.isBlocked(requiresLocal, permissionNow)) {
                    retireCurrentLocked(
                        targetPhase = TunnelPhase.ERROR,
                        releaseAllLeases = true,
                        clearFailure = false,
                        lastFailureCode = VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED.name,
                        lastErrorMessage = LocalNetworkPolicy.PERMISSION_REQUIRED_MESSAGE,
                    )
                    return@runControlTransition
                }
            }
            if (snapshot.phase == TunnelPhase.ERROR &&
                snapshot.lastFailureCode == VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED.name &&
                !LocalNetworkPolicy.isBlocked(requiresLocalNetwork = true, permission = permissionNow)
            ) {
                synchronized(stateLock) {
                    val current = _state.value
                    if (current.phase == TunnelPhase.ERROR &&
                        current.lastFailureCode == VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED.name
                    ) {
                        _state.value = current.copy(
                            phase = TunnelPhase.IDLE,
                            lastFailureCode = null,
                            lastFailureMessage = null,
                            connectedAtMillis = null,
                        )
                    }
                }
            }
        }
    }

    /** Teardown: cancel timers, handles and leases; stop the runtime if it was live. */
    suspend fun close() {
        val job = synchronized(stateLock) {
            recordControlIntentLocked(SupersedeKind.SHUTDOWN)
        }
        job?.cancel()
        val acquired = withTimeoutOrNull(waitTimeoutMillis) {
            transitionMutex.lock()
            true
        }
        if (acquired == true) {
            try {
                cancelIdleJobLocked()
                retireCurrentLocked(targetPhase = TunnelPhase.IDLE, releaseAllLeases = true, clearFailure = true)
            } finally {
                transitionMutex.unlock()
            }
        }
        // If the mutex is still held by a non-cooperative start, the recorded SHUTDOWN intent
        // makes that start stop the engine and settle to IDLE when runtime.start returns.
    }

    /**
     * Registers a side-effect handle (Android: the proxy engine callback, an interceptor
     * job, ...) bound to [generation]. When that generation retires, the handle is cancelled
     * exactly once; closing it after retirement is a no-op. Registration for a generation that
     * is not live (already retired / never started) cancels [cancel] immediately.
     */
    fun registerTrackedHandle(generation: Long, cancel: () -> Unit): AutoCloseable {
        val accepted = synchronized(stateLock) {
            // Only a fully UP generation accepts handles: a retiring (DRAINING) generation must
            // never receive a new handle that the retire has already cancelled/cleared.
            val live = generation > 0 &&
                generation == this.generation &&
                _state.value.phase == TunnelPhase.UP
            if (live) {
                TrackedHandle(cancel).also { handle ->
                    trackedHandles.getOrPut(generation) { mutableListOf() } += handle
                }
            } else {
                null
            }
        }
        if (accepted == null) {
            runCatching { cancel() }
            return AutoCloseable {}
        }
        return AutoCloseable {
            val removed = synchronized(stateLock) {
                trackedHandles[generation]?.remove(accepted) == true
            }
            if (removed) runCatching { cancel() }
        }
    }

    // --- Internals ----------------------------------------------------------------------

    /** [withTransitionLock] plus a best-effort state notification AFTER the lock is released. */
    private suspend fun <T> withTransitionLockAndNotify(block: suspend () -> T): T {
        try {
            return withTransitionLock(block)
        } finally {
            notifyState()
        }
    }

    /**
     * Runs [block] under [transitionMutex], bounded by [waitTimeoutMillis]. The bound is what
     * makes "DRAINING -> bounded wait, then a NEW generation" and "STARTING -> join" resolve:
     * the waiter blocks here, then observes the settled phase. A timeout fails closed with
     * TUNNEL_SWITCHING (the switch is still in flight somewhere; never queue unbounded).
     */
    private suspend fun <T> withTransitionLock(block: suspend () -> T): T {
        val acquired = withTimeoutOrNull(waitTimeoutMillis) {
            transitionMutex.lock()
            true
        }
        if (acquired != true) {
            throw VpnRouteException(
                VpnFailure.TUNNEL_SWITCHING,
                "The tunnel is switching; timed out after ${waitTimeoutMillis}ms waiting for it to settle",
            )
        }
        try {
            return block()
        } finally {
            transitionMutex.unlock()
        }
    }

    /**
     * Runs a control transition under [transitionMutex] with the bounded wait, but never fails
     * with TUNNEL_SWITCHING: the caller has already recorded its intent ([recordControlIntentLocked],
     * plus the latch/preference/active-profile write) and cancelled any in-flight start, so a
     * still-held mutex means that start will observe the intent before publishing UP and settle
     * to the intended state when `runtime.start` returns.
     */
    private suspend fun runControlTransition(block: suspend () -> Unit) {
        try {
            val acquired = withTimeoutOrNull(waitTimeoutMillis) {
                transitionMutex.lock()
                true
            }
            if (acquired == true) {
                try {
                    block()
                } finally {
                    transitionMutex.unlock()
                }
            }
        } finally {
            notifyState()
        }
    }

    /**
     * Records a control intent against the in-flight start (if one is inside `runtime.start`)
     * and returns its job so the caller can cancel it OUTSIDE [stateLock]. The start path never
     * publishes UP after a recorded control intent; it stops the engine and settles to the
     * intent's target state.
     */
    private fun recordControlIntentLocked(reason: SupersedeKind): Job? {
        val start = inFlightStart ?: return null
        val current = start.cancelReason
        start.cancelReason = if (current == null) reason else current.atLeast(reason)
        return start.job
    }

    /**
     * Re-evaluates every control intent after `runtime.start` returns (or fails/cancels) and
     * before publishing UP. Authoritative sources (latch, enabled, active profile, system VPN
     * policy/environment, LNP permission) are re-read here, combined with any intent recorded
     * on the start attempt; the highest-priority kind wins.
     */
    private fun evaluateSupersedeLocked(
        activeId: String,
        requiresLocalNetwork: Boolean,
        recorded: SupersedeKind? = null,
    ): SupersedeKind {
        var kind = recorded ?: SupersedeKind.NONE
        if (prefs.isUserDisconnectedLatched()) kind = kind.atLeast(SupersedeKind.DISCONNECTED)
        if (!prefs.isEnabled()) kind = kind.atLeast(SupersedeKind.FEATURE_DISABLED)
        if (prefs.systemVpnPolicy() == komikun.vpn.policy.SystemVpnPolicy.BLOCK_WHEN_VPN_ACTIVE &&
            environment.hasSystemVpnActive()
        ) {
            kind = kind.atLeast(SupersedeKind.SYSTEM_VPN_BLOCKED)
        }
        if (LocalNetworkPolicy.isBlocked(requiresLocalNetwork, environment.localNetworkPermissionState())) {
            kind = kind.atLeast(SupersedeKind.LOCAL_NETWORK_BLOCKED)
        }
        if (prefs.activeProfileId.get() != activeId) kind = kind.atLeast(SupersedeKind.PROFILE_CHANGED)
        return kind
    }

    /**
     * Settles a start that a control intent superseded: cancels handles bound to the never-UP
     * generation, applies the intent's lease action (release all for disconnect / feature-off /
     * system-VPN / LNP; invalidate the generation for profile/config switch), stops the engine
     * best-effort and publishes the intended final state. Returns the fail-closed exception the
     * acquire/connect caller receives (unless the caller was itself cancelled).
     */
    private suspend fun settleSupersededStartLocked(
        generation: Long,
        kind: SupersedeKind,
    ): VpnRouteException {
        cancelHandlesLocked(generation)
        cancelIdleJobLocked()
        when (kind) {
            SupersedeKind.CONFIG_CHANGED,
            SupersedeKind.PROFILE_CHANGED,
            -> leaseRegistry.invalidateGeneration(generation)

            SupersedeKind.LOCAL_NETWORK_BLOCKED,
            SupersedeKind.SYSTEM_VPN_BLOCKED,
            SupersedeKind.FEATURE_DISABLED,
            SupersedeKind.SHUTDOWN,
            SupersedeKind.DISCONNECTED,
            -> leaseRegistry.releaseAll()

            SupersedeKind.NONE -> {}
        }
        withContext(NonCancellable) {
            runCatching { runtime.stop(generation) }
            synchronized(stateLock) {
                if (localNetworkRequiredGeneration == generation) localNetworkRequiredGeneration = 0L
                _state.value = when (kind) {
                    SupersedeKind.DISCONNECTED -> _state.value.copy(
                        phase = TunnelPhase.DOWN,
                        connectedAtMillis = null,
                        lastFailureCode = null,
                        lastFailureMessage = null,
                    )

                    SupersedeKind.FEATURE_DISABLED,
                    SupersedeKind.SHUTDOWN,
                    -> _state.value.copy(
                        phase = TunnelPhase.IDLE,
                        connectedAtMillis = null,
                        lastFailureCode = null,
                        lastFailureMessage = null,
                    )

                    SupersedeKind.SYSTEM_VPN_BLOCKED -> _state.value.copy(
                        phase = TunnelPhase.IDLE,
                        connectedAtMillis = null,
                        lastFailureCode = VpnFailure.SYSTEM_VPN_ACTIVE.name,
                        lastFailureMessage = "A system VPN is active and the policy refuses to run the proxy tunnel alongside it",
                    )

                    SupersedeKind.LOCAL_NETWORK_BLOCKED -> _state.value.copy(
                        phase = TunnelPhase.ERROR,
                        connectedAtMillis = null,
                        lastFailureCode = VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED.name,
                        lastFailureMessage = LocalNetworkPolicy.PERMISSION_REQUIRED_MESSAGE,
                    )

                    SupersedeKind.CONFIG_CHANGED,
                    SupersedeKind.PROFILE_CHANGED,
                    -> _state.value.copy(phase = TunnelPhase.IDLE, connectedAtMillis = null)

                    SupersedeKind.NONE -> _state.value
                }
            }
        }
        return when (kind) {
            SupersedeKind.DISCONNECTED -> VpnRouteException(
                VpnFailure.USER_DISCONNECTED,
                "Disconnected by user; connect again to use the VPN",
            )

            SupersedeKind.FEATURE_DISABLED,
            SupersedeKind.SHUTDOWN,
            -> VpnRouteException(VpnFailure.FEATURE_DISABLED, "The in-app VPN feature is disabled")

            SupersedeKind.SYSTEM_VPN_BLOCKED -> VpnRouteException(
                VpnFailure.SYSTEM_VPN_ACTIVE,
                "A system VPN is active and the policy refuses to run the proxy tunnel alongside it",
            )

            SupersedeKind.LOCAL_NETWORK_BLOCKED -> VpnRouteException(
                VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED,
                LocalNetworkPolicy.PERMISSION_REQUIRED_MESSAGE,
            )

            SupersedeKind.CONFIG_CHANGED,
            SupersedeKind.PROFILE_CHANGED,
            -> VpnRouteException(
                VpnFailure.ROUTE_CHANGED,
                "The tunnel route changed while the tunnel was starting",
            )

            SupersedeKind.NONE -> VpnRouteException(VpnFailure.TUNNEL_ERROR, "Tunnel start was superseded")
        }
    }

    /**
     * The whole acquire/connect path, assumed to run under [transitionMutex]. Returns the live
     * generation plus its lease ([KunLease.Noop] when [leaseKind] is null). Throws
     * [VpnRouteException] (fail closed) for every refused start.
     */
    private suspend fun ensureTunnelUpLocked(
        profileIdHint: String?,
        explicit: Boolean,
        leaseKind: LeaseKind?,
    ): TunnelUpResult {
        // Invariant: never start a new generation while another tunnel is live. A live tunnel
        // whose generation belongs to a different (or cleared) active profile is stale — e.g. a
        // profile switch whose control call could not run — so retire it fully (handles,
        // REQUEST leases, idle timer, runtime) before any join/start decision.
        val precheckActiveId = prefs.activeProfileId.get()
        val staleLive = synchronized(stateLock) {
            val snapshot = _state.value
            RoutePolicy.isTunnelLive(snapshot.phase) &&
                (precheckActiveId.isBlank() || snapshot.activeProfileId != precheckActiveId)
        }
        if (staleLive) {
            val latched = synchronized(stateLock) { prefs.isUserDisconnectedLatched() }
            retireCurrentLocked(
                targetPhase = if (latched) TunnelPhase.DOWN else TunnelPhase.IDLE,
                releaseAllLeases = false,
                clearFailure = false,
            )
        }
        // Latches + profile resolution + already-up join decision: plain state reads, no
        // suspension, no registry access. The lease acquire itself runs AFTER this block so the
        // registry's count callback never runs under stateLock (lock-ordering contract).
        val joinSnapshot =
            synchronized(stateLock) {
                if (prefs.isUserDisconnectedLatched()) {
                    throw VpnRouteException(VpnFailure.USER_DISCONNECTED, "Disconnected by user; connect again to use the VPN")
                }
                val activeId = prefs.activeProfileId.get()
                if (activeId.isBlank()) {
                    throw VpnRouteException(VpnFailure.NO_ACTIVE_PROFILE, "No VPN profile is active")
                }
                val hint = profileIdHint?.trim().orEmpty()
                if (hint.isNotBlank() && hint != activeId) {
                    throw VpnRouteException(
                        VpnFailure.PROFILE_MISMATCH,
                        "The requested profile does not match the active profile",
                    )
                }
                val snapshot = _state.value
                if (snapshot.phase == TunnelPhase.UP && snapshot.activeProfileId == activeId) snapshot else null
            }
        if (joinSnapshot != null) {
            // Join the live tunnel on this generation.
            val lease =
                if (leaseKind != null) {
                    leaseRegistry.acquire(leaseKind, joinSnapshot.generation)
                } else {
                    KunLease.Noop
                }
            if (leaseKind == null) {
                // Explicit connect / profile switch onto an already-live tunnel with no lease:
                // any idle timer pending from BEFORE this action is stale (it was scheduled for
                // the previous zero-lease window). Reschedule from now, or cancel it when a
                // lease is live. With a lease, the acquire's count callback already cancelled
                // any pending timer.
                cancelIdleJobLocked()
                if (leaseRegistry.count == 0) scheduleIdleClose()
            }
            return TunnelUpResult(lease, joinSnapshot.generation)
        }

        gatedStartChecks(explicit)
        // Record the profile being loaded while it is still too early to publish STARTING: a
        // concurrent profile switch in this window has no InFlightStart to attach its intent to,
        // so it must detect this start and still restart the new profile once.
        val activeId = synchronized(stateLock) {
            val id = prefs.activeProfileId.get()
            preparingStart = PreparingStart(id)
            id
        }
        val spec = try {
            loadPreparedConfig(
                activeId,
                prefs.dnsOverride.get(),
                prefs.mtuOverride(),
                dohProviderId(),
            )
        } catch (e: CancellationException) {
            clearPreparingStart(activeId)
            throw e
        } catch (e: Exception) {
            clearPreparingStart(activeId)
            // A profile/config problem is not a tunnel failure: record ERROR without touching
            // the backoff/circuit counters (retrying the same broken profile must not open it).
            synchronized(stateLock) {
                _state.value = _state.value.copy(
                    phase = TunnelPhase.ERROR,
                    lastFailureCode = failureCodeOf(e),
                    lastFailureMessage = e.message ?: failureCodeOf(e),
                    connectedAtMillis = null,
                )
            }
            throw e
        }

        // Fail closed before STARTING/runtime.start when the prepared peer endpoint already
        // needs local-network access (local literal or `.local` hostname; normal hostnames are
        // deferred to runtime resolution). A permission failure charges no backoff/circuit
        // counters, so granting the permission allows an immediate retry.
        val preStartRequiresLocalNetwork = LocalNetworkPolicy.endpointRequiresLocalNetwork(spec)
        if (LocalNetworkPolicy.isBlocked(
                requiresLocalNetwork = preStartRequiresLocalNetwork,
                permission = environment.localNetworkPermissionState(),
            )
        ) {
            clearPreparingStart(activeId)
            val message = LocalNetworkPolicy.PERMISSION_REQUIRED_MESSAGE
            synchronized(stateLock) {
                _state.value = _state.value.copy(
                    phase = TunnelPhase.ERROR,
                    lastFailureCode = VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED.name,
                    lastFailureMessage = message,
                    connectedAtMillis = null,
                )
            }
            throw VpnRouteException(VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED, message)
        }

        val newGeneration = synchronized(stateLock) {
            if (preparingStart?.profileId == activeId) preparingStart = null
            generation += 1
            localNetworkRequiredGeneration = 0L
            _state.value = _state.value.copy(
                phase = TunnelPhase.STARTING,
                activeProfileId = activeId,
                profileName = spec.profileName,
                generation = generation,
                connectedAtMillis = null,
                lastFailureCode = null,
                lastFailureMessage = null,
            )
            generation
        }
        // Track this attempt so control operations can record an intent against it and cancel
        // `runtime.start` even while they cannot take the transition mutex.
        val attempt = InFlightStart(newGeneration, activeId, preStartRequiresLocalNetwork)
        synchronized(stateLock) { inFlightStart = attempt }
        var cancelledByControl = false
        try {
            coroutineScope {
                val startJob = async { runtime.start(spec, newGeneration) }
                val cancelNow = synchronized(stateLock) {
                    attempt.job = startJob
                    attempt.cancelReason != null
                }
                if (cancelNow) startJob.cancel()
                try {
                    startJob.await()
                } catch (e: CancellationException) {
                    val reason = synchronized(stateLock) { attempt.cancelReason }
                    if (reason != null && currentCoroutineContext().isActive) {
                        cancelledByControl = true
                    } else {
                        throw e
                    }
                }
            }
        } catch (e: CancellationException) {
            // Caller cancelled while `runtime.start` was suspended: not a tunnel failure. Stop
            // the engine best-effort and release nothing (no lease acquired yet); if a control
            // intent was recorded meanwhile, settle to its state instead of IDLE. Cancellation
            // itself is rethrown.
            withContext(NonCancellable) {
                synchronized(stateLock) {
                    if (inFlightStart === attempt) inFlightStart = null
                }
                val kind = synchronized(stateLock) {
                    evaluateSupersedeLocked(
                        activeId = activeId,
                        requiresLocalNetwork = preStartRequiresLocalNetwork,
                        recorded = attempt.cancelReason,
                    )
                }
                if (kind != SupersedeKind.NONE) {
                    settleSupersededStartLocked(newGeneration, kind)
                } else {
                    runCatching { runtime.stop(newGeneration) }
                    synchronized(stateLock) {
                        _state.value = _state.value.copy(
                            phase = TunnelPhase.IDLE,
                            connectedAtMillis = null,
                            lastFailureCode = null,
                            lastFailureMessage = null,
                        )
                    }
                }
            }
            throw e
        } catch (e: Exception) {
            synchronized(stateLock) {
                if (inFlightStart === attempt) inFlightStart = null
            }
            val runtimeRequiresLocal = runCatching { runtime.requiresLocalNetwork(newGeneration) }.getOrDefault(false)
            val kind = synchronized(stateLock) {
                evaluateSupersedeLocked(
                    activeId = activeId,
                    requiresLocalNetwork = preStartRequiresLocalNetwork || runtimeRequiresLocal,
                    recorded = attempt.cancelReason,
                )
            }
            if (kind != SupersedeKind.NONE) {
                throw settleSupersededStartLocked(newGeneration, kind)
            }
            recordStartFailure(e)
            throw when (e) {
                is VpnRouteException -> e
                is VpnException -> VpnRouteException(e.failure, e.message ?: failureCodeOf(e), e)
                else -> VpnRouteException(
                    VpnFailure.TUNNEL_ERROR,
                    "Tunnel start failed: ${e.message}",
                    e,
                )
            }
        }
        if (cancelledByControl) {
            synchronized(stateLock) {
                if (inFlightStart === attempt) inFlightStart = null
            }
            val kind = synchronized(stateLock) {
                evaluateSupersedeLocked(
                    activeId = activeId,
                    requiresLocalNetwork = preStartRequiresLocalNetwork,
                    recorded = attempt.cancelReason,
                )
            }
            throw settleSupersededStartLocked(newGeneration, kind)
        }
        val runtimeRequiresLocal = runtime.requiresLocalNetwork(newGeneration)
        var supersededKind: SupersedeKind? = null
        synchronized(stateLock) {
            // Atomic re-check + publish: a control intent recorded before this block wins and
            // UP is never published; one recorded after it sees a live generation and retires it.
            val requiresLocal = preStartRequiresLocalNetwork || runtimeRequiresLocal
            val kind = evaluateSupersedeLocked(
                activeId = activeId,
                requiresLocalNetwork = requiresLocal,
                recorded = attempt.cancelReason,
            )
            if (inFlightStart === attempt) inFlightStart = null
            if (kind == SupersedeKind.NONE) {
                if (requiresLocal) localNetworkRequiredGeneration = newGeneration
                _state.value = _state.value.copy(
                    phase = TunnelPhase.UP,
                    connectedAtMillis = clock(),
                )
            } else {
                supersededKind = kind
            }
        }
        val superseded = supersededKind
        if (superseded != null) {
            throw settleSupersededStartLocked(newGeneration, superseded)
        }
        cancelIdleJobLocked()
        val lease =
            if (leaseKind != null) {
                leaseRegistry.acquire(leaseKind, newGeneration)
            } else {
                KunLease.Noop
            }
        // A fresh start with ZERO live leases (explicit connect, profile switch) must still
        // idle-close: the acquire's count callback covers the lease path (count >= 1 -> it
        // cancels), this explicit check covers the leaseKind == null path. A live lease leaves
        // no timer behind.
        if (leaseRegistry.count == 0) scheduleIdleClose()
        return TunnelUpResult(lease, newGeneration)
    }

    /**
     * Every gate a NON-explicit (on-demand) start must pass, in contract order. Throws
     * [VpnRouteException] on refusal.
     */
    private fun gatedStartChecks(explicit: Boolean) {
        if (!explicit && !prefs.isOnDemand()) {
            throw VpnRouteException(
                VpnFailure.ON_DEMAND_DISABLED,
                "On-demand VPN is disabled; connect manually to use it",
            )
        }
        if (synchronized(stateLock) { consecutiveFailures } >= CIRCUIT_FAILURE_THRESHOLD) {
            throw VpnRouteException(
                VpnFailure.CIRCUIT_OPEN,
                "Too many consecutive tunnel failures; connect manually to retry",
            )
        }
        if (clock() < synchronized(stateLock) { backoffNotBeforeMillis }) {
            throw VpnRouteException(VpnFailure.BACKOFF, "Waiting for the tunnel retry backoff to elapse")
        }
        val systemVpnDecision = RoutePolicy.resolveSystemVpnStart(
            policy = prefs.systemVpnPolicy(),
            systemVpnActive = environment.hasSystemVpnActive(),
        )
        if (systemVpnDecision == SystemVpnStartDecision.BLOCKED) {
            throw VpnRouteException(
                VpnFailure.SYSTEM_VPN_ACTIVE,
                "A system VPN is active and the policy refuses to run the proxy tunnel alongside it",
            )
        }
        if (!environment.isNetworkAvailable()) {
            throw VpnRouteException(VpnFailure.NETWORK_UNAVAILABLE, "No network is available")
        }
    }

    /** Stops + clears everything for the current generation; [releaseAllLeases] vs generation-scoped. */
    private suspend fun retireCurrentLocked(
        targetPhase: TunnelPhase,
        releaseAllLeases: Boolean,
        clearFailure: Boolean,
        lastFailureCode: String? = null,
        lastErrorMessage: String? = null,
    ) {
        val gen = currentGeneration()
        // Mark the generation as retiring BEFORE cancelling handles / suspending in runtime.stop:
        // a handle registered while the stop is in flight must see DRAINING and cancel immediately
        // instead of entering a fresh tracked list that the retire has already cleared.
        synchronized(stateLock) {
            if (RoutePolicy.isTunnelLive(_state.value.phase)) {
                _state.value = _state.value.copy(phase = TunnelPhase.DRAINING, connectedAtMillis = null)
            }
        }
        cancelHandlesLocked(gen)
        if (releaseAllLeases) {
            leaseRegistry.releaseAll()
        } else {
            leaseRegistry.invalidateGeneration(gen)
        }
        cancelIdleJobLocked()
        stopRuntimeIfNeededLocked(gen)
        synchronized(stateLock) {
            if (localNetworkRequiredGeneration == gen) localNetworkRequiredGeneration = 0L
            _state.value = _state.value.copy(
                phase = targetPhase,
                connectedAtMillis = null,
                lastFailureCode = lastFailureCode
                    ?: if (clearFailure) null else _state.value.lastFailureCode,
                lastFailureMessage = lastErrorMessage
                    ?: if (clearFailure) null else _state.value.lastFailureMessage,
            )
        }
    }

    private suspend fun stopRuntimeIfNeededLocked(gen: Long) {
        val phase = synchronized(stateLock) { _state.value.phase }
        if (phase == TunnelPhase.STARTING || phase == TunnelPhase.UP || phase == TunnelPhase.DRAINING) {
            runCatching { runtime.stop(gen) }
        }
    }

    private fun cancelHandlesLocked(gen: Long) {
        val handles = synchronized(stateLock) { trackedHandles.remove(gen) }
        handles?.forEach { runCatching { it.cancel() } }
    }

    private fun clearPreparingStart(profileId: String) {
        synchronized(stateLock) {
            if (preparingStart?.profileId == profileId) preparingStart = null
        }
    }

    private fun recordStartFailure(e: Throwable) {
        val code = failureCodeOf(e)
        val message = e.message ?: code
        if (code == VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED.name) {
            // Permission failure is not a tunnel failure: granting the permission fixes it, so
            // do not charge backoff/circuit counters (and never open the circuit against a retry).
            synchronized(stateLock) {
                _state.value = _state.value.copy(
                    phase = TunnelPhase.ERROR,
                    lastFailureCode = code,
                    lastFailureMessage = message,
                    connectedAtMillis = null,
                )
            }
            return
        }
        synchronized(stateLock) {
            consecutiveFailures += 1
            val delaySeconds = min(
                BACKOFF_BASE_SECONDS * BACKOFF_FACTOR.pow((consecutiveFailures - 1).toDouble()),
                BACKOFF_CAP_SECONDS.toDouble(),
            )
            backoffNotBeforeMillis = clock() + (delaySeconds * 1000).toLong()
            _state.value = _state.value.copy(
                phase = TunnelPhase.ERROR,
                lastFailureCode = code,
                lastFailureMessage = message,
                connectedAtMillis = null,
            )
        }
    }

    /**
     * Backoff/circuit accounting for a tunnel that died on its own ([onRuntimeLost]). The
     * phase/failure fields are already set by the retire that precedes this call; this only
     * bumps the counters — and deliberately never starts a new tunnel.
     */
    private fun recordUnexpectedStop() {
        synchronized(stateLock) {
            consecutiveFailures += 1
            val delaySeconds = min(
                BACKOFF_BASE_SECONDS * BACKOFF_FACTOR.pow((consecutiveFailures - 1).toDouble()),
                BACKOFF_CAP_SECONDS.toDouble(),
            )
            backoffNotBeforeMillis = clock() + (delaySeconds * 1000).toLong()
        }
    }

    private fun failureCodeOf(e: Throwable): String = when (e) {
        is VpnRouteException -> e.failure.name
        is komikun.vpn.model.VpnProfileException -> e.failure.name
        is komikun.vpn.model.VpnConfigException -> e.failure.name
        else -> VpnFailure.TUNNEL_ERROR.name
    }

    // --- Idle timer -----------------------------------------------------------------------

    private fun onLeaseCountChanged() {
        val shouldSchedule = synchronized(stateLock) {
            _state.value.phase == TunnelPhase.UP && leaseRegistry.count == 0
        }
        if (shouldSchedule) {
            scheduleIdleClose()
        } else {
            cancelIdleJobLocked()
        }
    }

    private fun scheduleIdleClose() {
        synchronized(stateLock) {
            val existing = idleJob
            if (existing != null && existing.isActive) return
            val gen = generation
            // Contract: close after max(idleTimeout, minHoldRemaining); a fresh zero-lease
            // transition has the full min-hold left, so the max of both settings.
            val delayMillis = maxOf(prefs.idleTimeoutSeconds(), prefs.minHoldSeconds()) * 1000L
            idleJob = scope.launch {
                delay(delayMillis)
                idleClose(gen)
            }
        }
    }

    private suspend fun idleClose(expectedGeneration: Long) {
        withTransitionLock {
            val shouldClose = synchronized(stateLock) {
                idleJob = null
                _state.value.phase == TunnelPhase.UP &&
                    _state.value.generation == expectedGeneration &&
                    leaseRegistry.count == 0
            }
            if (!shouldClose) return@withTransitionLock
            // DRAINING -> stop -> IDLE: auto-reconnect stays allowed, no latch is set.
            synchronized(stateLock) {
                _state.value = _state.value.copy(phase = TunnelPhase.DRAINING)
            }
            cancelHandlesLocked(expectedGeneration)
            runCatching { runtime.stop(expectedGeneration) }
            synchronized(stateLock) {
                if (localNetworkRequiredGeneration == expectedGeneration) {
                    localNetworkRequiredGeneration = 0L
                }
                _state.value = _state.value.copy(phase = TunnelPhase.IDLE, connectedAtMillis = null)
            }
        }
        notifyState()
    }

    private fun cancelIdleJobLocked() {
        synchronized(stateLock) {
            idleJob?.cancel()
            idleJob = null
        }
    }

    // --- Small helpers --------------------------------------------------------------------

    private suspend fun notifyState() {
        // Best effort, outside every lock: a broken notification must never break the machine.
        runCatching { runtime.updateNotification(_state.value) }
    }

    private fun currentGeneration(): Long = synchronized(stateLock) { generation }

    private fun requiresLocalNetworkFor(generation: Long): Boolean {
        if (generation <= 0L) return false
        val tracked = synchronized(stateLock) { localNetworkRequiredGeneration == generation }
        return tracked || runtime.requiresLocalNetwork(generation)
    }

    private fun currentPhase(): TunnelPhase = synchronized(stateLock) { _state.value.phase }

    private fun currentSourceRouteDecision(sourceId: Long?): RouteDecision {
        val activeId = prefs.activeProfileId.get()
        return if (sourceId == null) {
            // App-wide traffic: the app-default route (no source mode).
            RoutePolicy.resolveAppRoute(
                featureEnabled = prefs.isEnabled(),
                activeProfileId = activeId,
            )
        } else {
            RoutePolicy.resolveSourceRoute(
                featureEnabled = prefs.isEnabled(),
                activeProfileId = activeId,
                sourceMode = prefs.sourceMode(sourceId),
            )
        }
    }

    private class TrackedHandle(val cancel: () -> Unit)

    /**
     * The control intent a start attempt was superseded by, in priority order (higher ordinal
     * wins when several intents land on the same attempt).
     */
    private enum class SupersedeKind(val priority: Int) {
        NONE(0),
        CONFIG_CHANGED(1),
        PROFILE_CHANGED(2),
        LOCAL_NETWORK_BLOCKED(3),
        SYSTEM_VPN_BLOCKED(4),
        FEATURE_DISABLED(5),
        SHUTDOWN(6),
        DISCONNECTED(7),
        ;

        fun atLeast(other: SupersedeKind): SupersedeKind = if (priority >= other.priority) this else other
    }

    /** The attempt currently inside `runtime.start`, tracked for control-intent cancellation. */
    private class InFlightStart(
        val generation: Long,
        val profileId: String,
        val preStartRequiresLocalNetwork: Boolean,
    ) {
        var job: Job? = null
        var cancelReason: SupersedeKind? = null
    }

    /** The profile a start is loading before it publishes STARTING. */
    private class PreparingStart(val profileId: String)

    /** Internal: the live generation plus its lease from [ensureTunnelUpLocked]. */
    private class TunnelUpResult(val lease: KunLease, val generation: Long)
}
