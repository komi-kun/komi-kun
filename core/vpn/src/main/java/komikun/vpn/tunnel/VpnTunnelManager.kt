// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.tunnel

import komikun.network.KunLease
import komikun.network.KunSessionLeaseType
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
        withTransitionLockAndNotify {
            val live = synchronized(stateLock) { RoutePolicy.isTunnelLive(_state.value.phase) }
            if (!live) return@withTransitionLockAndNotify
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
     * releases every lease, cancels handles and stops the runtime; phase becomes DOWN.
     */
    suspend fun disconnect() {
        withTransitionLockAndNotify {
            synchronized(stateLock) {
                prefs.setUserDisconnectedLatched(true)
            }
            retireCurrentLocked(targetPhase = TunnelPhase.DOWN, releaseAllLeases = true, clearFailure = true)
        }
    }

    /** Feature master switch flipped off: retire immediately (stop, release, cancel). */
    suspend fun onFeatureDisabled() {
        withTransitionLockAndNotify {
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
        withTransitionLockAndNotify {
            synchronized(stateLock) {
                consecutiveFailures = 0
                backoffNotBeforeMillis = 0L
            }
            val phase = currentPhase()
            if (phase == TunnelPhase.UP || phase == TunnelPhase.STARTING || phase == TunnelPhase.DRAINING) {
                retireCurrentLocked(targetPhase = TunnelPhase.IDLE, releaseAllLeases = false, clearFailure = false)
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
            // Any other phase (IDLE/DOWN/ERROR): nothing live to switch; the new profile
            // takes effect on the next request.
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
        withTransitionLockAndNotify {
            val phase = currentPhase()
            if (!RoutePolicy.isTunnelLive(phase)) return@withTransitionLockAndNotify
            synchronized(stateLock) {
                consecutiveFailures = 0
                backoffNotBeforeMillis = 0L
            }
            retireCurrentLocked(targetPhase = TunnelPhase.IDLE, releaseAllLeases = false, clearFailure = false)
            restartSameProfileOnceLocked()
        }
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
        withTransitionLockAndNotify {
            val phase = currentPhase()
            if (!RoutePolicy.isTunnelLive(phase)) return@withTransitionLockAndNotify
            synchronized(stateLock) {
                consecutiveFailures = 0
                backoffNotBeforeMillis = 0L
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
        withTransitionLockAndNotify {
            val snapshot = synchronized(stateLock) { _state.value }
            val permission = environment.localNetworkPermissionState()
            if (RoutePolicy.isTunnelLive(snapshot.phase)) {
                val requiresLocal = requiresLocalNetworkFor(snapshot.generation)
                if (LocalNetworkPolicy.isBlocked(requiresLocal, permission)) {
                    retireCurrentLocked(
                        targetPhase = TunnelPhase.ERROR,
                        releaseAllLeases = true,
                        clearFailure = false,
                        lastFailureCode = VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED.name,
                        lastErrorMessage = LocalNetworkPolicy.PERMISSION_REQUIRED_MESSAGE,
                    )
                    return@withTransitionLockAndNotify
                }
            }
            if (snapshot.phase == TunnelPhase.ERROR &&
                snapshot.lastFailureCode == VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED.name &&
                !LocalNetworkPolicy.isBlocked(requiresLocalNetwork = true, permission = permission)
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
        withTransitionLock {
            cancelIdleJobLocked()
            retireCurrentLocked(targetPhase = TunnelPhase.IDLE, releaseAllLeases = true, clearFailure = true)
        }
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
     * The whole acquire/connect path, assumed to run under [transitionMutex]. Returns the live
     * generation plus its lease ([KunLease.Noop] when [leaseKind] is null). Throws
     * [VpnRouteException] (fail closed) for every refused start.
     */
    private suspend fun ensureTunnelUpLocked(
        profileIdHint: String?,
        explicit: Boolean,
        leaseKind: LeaseKind?,
    ): TunnelUpResult {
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

        val activeId = prefs.activeProfileId.get()
        gatedStartChecks(explicit)
        val spec = try {
            repository.loadPreparedConfig(
                activeId,
                prefs.dnsOverride.get(),
                prefs.mtuOverride(),
                dohProviderId(),
            )
        } catch (e: Exception) {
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
        try {
            runtime.start(spec, newGeneration)
        } catch (e: CancellationException) {
            // Cancelling the caller while `runtime.start` is suspended is not a tunnel failure:
            // stop the engine best-effort, return to IDLE without touching the failure/backoff/
            // circuit counters (so the next acquire can start immediately) and release nothing
            // because no lease has been acquired yet. Cancellation itself is rethrown.
            withContext(NonCancellable) {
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
            throw e
        } catch (e: Exception) {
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
        val runtimeRequiresLocal = runtime.requiresLocalNetwork(newGeneration)
        synchronized(stateLock) {
            if (preStartRequiresLocalNetwork || runtimeRequiresLocal) {
                localNetworkRequiredGeneration = newGeneration
            }
            _state.value = _state.value.copy(
                phase = TunnelPhase.UP,
                connectedAtMillis = clock(),
            )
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

    /** Internal: the live generation plus its lease from [ensureTunnelUpLocked]. */
    private class TunnelUpResult(val lease: KunLease, val generation: Long)
}
