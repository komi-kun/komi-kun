// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.tunnel

import komikun.network.KunLease
import komikun.network.KunSessionLeaseType
import komikun.vpn.config.PreparedTunnelSpec
import komikun.vpn.model.VpnException
import komikun.vpn.model.VpnFailure
import komikun.vpn.model.VpnRouteException
import komikun.vpn.policy.LocalNetworkPermissionState
import komikun.vpn.policy.LocalNetworkPolicy
import komikun.vpn.policy.SystemVpnPolicy
import komikun.vpn.prefs.SourceVpnMode
import komikun.vpn.prefs.VpnPreferences
import komikun.vpn.profile.ProfileBlobStorage
import komikun.vpn.profile.ProfileCipher
import komikun.vpn.profile.VpnProfileRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The tunnel state machine against fakes: [TunnelRuntime] records calls, [VpnEnvironment] is
 * switch-driven and the repository is the real pure one over an identity cipher + map storage,
 * so the whole acquire path (sanitize -> decrypt -> prepare -> start) runs for real.
 */
class VpnTunnelManagerTest {

    private companion object {
        // Fixed 32-byte base64 keys: the WG Tunnel parser accepts any valid 32-byte base64.
        const val PRIVATE_KEY = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE="
        const val PEER_PUBLIC_KEY = "AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI="
    }

    private class FakeRuntime : TunnelRuntime {
        var startCalls = 0
        var startError: Exception? = null
        var startGate: CompletableDeferred<Unit>? = null

        /** When true, `startGate` is awaited inside NonCancellable (a non-cooperative start). */
        var startGateIgnoresCancellation = false
        var stopStarted: CompletableDeferred<Unit>? = null
        var stopGate: CompletableDeferred<Unit>? = null
        val startedSpecs = mutableListOf<PreparedTunnelSpec>()
        val startedGenerations = mutableListOf<Long>()
        val stops = mutableListOf<Long>()
        val events = mutableListOf<String>()
        val notifications = mutableListOf<VpnTunnelState>()

        /** Exact generations for which [requiresLocalNetwork] reports true. */
        val localNetworkRequiredGenerations = mutableSetOf<Long>()

        /** When true, the next [start] records its exact generation as local-required. */
        var localNetworkRequiredOnStart = false

        override val proxyEndpoint = kotlinx.coroutines.flow.MutableStateFlow<ProxyEndpoint?>(
            ProxyEndpoint(
                httpHost = ProxyEndpointStore.HOST,
                httpPort = 18080,
                username = "u".repeat(16),
                password = "p".repeat(16),
            ),
        )

        override suspend fun start(spec: PreparedTunnelSpec, generation: Long) {
            startCalls++
            events += "start:$generation"
            val gate = startGate
            if (gate != null) {
                if (startGateIgnoresCancellation) {
                    withContext(NonCancellable) { gate.await() }
                } else {
                    gate.await()
                }
            }
            startError?.let { throw it }
            startedSpecs += spec
            startedGenerations += generation
            if (localNetworkRequiredOnStart) localNetworkRequiredGenerations += generation
        }

        override suspend fun stop(generation: Long) {
            events += "stop:$generation"
            stops += generation
            stopStarted?.complete(Unit)
            stopGate?.await()
        }

        override suspend fun updateNotification(state: VpnTunnelState) {
            notifications += state
        }

        override fun requiresLocalNetwork(generation: Long): Boolean =
            generation > 0L && generation in localNetworkRequiredGenerations
    }

    private class FakeEnvironment : VpnEnvironment {
        var systemVpn = false
        var network = true
        var localNetworkPermission = LocalNetworkPermissionState(enforced = false, granted = false)
        override fun hasSystemVpnActive(): Boolean = systemVpn
        override fun isNetworkAvailable(): Boolean = network
        override fun localNetworkPermissionState(): LocalNetworkPermissionState = localNetworkPermission
    }

    private class Fixture {
        var now = 0L
        val prefs = VpnPreferences(tachiyomi.core.common.preference.InMemoryPreferenceStore())
        val blobs = mutableMapOf<String, ByteArray>()
        val storage = object : ProfileBlobStorage {
            override fun write(id: String, bytes: ByteArray) {
                blobs[id] = bytes
            }

            override fun read(id: String): ByteArray? = blobs[id]
            override fun delete(id: String) {
                blobs.remove(id)
            }

            override fun exists(id: String): Boolean = blobs.containsKey(id)
        }

        // Identity cipher: the manager only cares that blobs round-trip.
        val cipher = object : ProfileCipher {
            override fun encrypt(plaintext: ByteArray) = plaintext
            override fun decrypt(payload: ByteArray) = payload
        }
        val repository = VpnProfileRepository(prefs, cipher, storage, clock = { now })
        val runtime = FakeRuntime()
        val environment = FakeEnvironment()

        init {
            prefs.setEnabled(true)
            prefs.setOnDemand(true)
        }

        fun importProfile(
            name: String,
            endpoint: String = "198.51.100.1:51820",
        ): String {
            val config = """
                [Interface]
                PrivateKey = $PRIVATE_KEY
                Address = 10.13.0.2/32
                DNS = 1.1.1.1

                [Peer]
                PublicKey = $PEER_PUBLIC_KEY
                AllowedIPs = 0.0.0.0/0, ::/0
                Endpoint = $endpoint
            """.trimIndent()
            return repository.importConfig(config, displayName = name).profile.id
        }

        fun manager(
            scope: CoroutineScope,
            waitTimeoutMillis: Long = 30_000,
            dohProviderId: () -> Int = { -1 },
            loadPreparedConfig: suspend (
                profileId: String,
                dnsOverride: String,
                mtuOverride: Int,
                dohProviderId: Int,
            ) -> PreparedTunnelSpec = { profileId, dnsOverride, mtuOverride, providerId ->
                repository.loadPreparedConfig(profileId, dnsOverride, mtuOverride, providerId)
            },
        ) = VpnTunnelManager(
            scope = scope,
            prefs = prefs,
            repository = repository,
            runtime = runtime,
            environment = environment,
            clock = { now },
            waitTimeoutMillis = waitTimeoutMillis,
            dohProviderId = dohProviderId,
            loadPreparedConfig = loadPreparedConfig,
        )
    }

    private fun Fixture.armedProfile(
        name: String = "A",
        endpoint: String = "198.51.100.1:51820",
    ): String {
        val id = importProfile(name, endpoint)
        repository.setActive(id)
        return id
    }

    // --- Single tunnel, joins, generation counting ---------------------------------------------

    @Test
    fun `second acquire joins the single live tunnel`() = runTest {
        val f = Fixture().apply { armedProfile() }
        val manager = f.manager(backgroundScope)

        val first = manager.acquireTunnelLease()
        val second = manager.acquireTunnelLease()

        assertEquals(1, f.runtime.startCalls)
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        assertEquals(1L, manager.state.value.generation)
        assertEquals(listOf(1L), f.runtime.startedGenerations)
        first.close()
        second.close()
        // Double close is idempotent and does not disturb the pending idle timer.
        second.close()
        advanceTimeBy(89_000)
        runCurrent()
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)
        assertEquals(listOf(1L), f.runtime.stops)
    }

    @Test
    fun `concurrent acquire during STARTING waits and joins the same generation`() = runTest {
        val f = Fixture().apply { armedProfile() }
        val manager = f.manager(backgroundScope)
        f.runtime.startGate = CompletableDeferred()

        val first = async { manager.acquireTunnelLease() }
        runCurrent() // first start begins and suspends on the gate; phase STARTING
        assertEquals(TunnelPhase.STARTING, manager.state.value.phase)

        val second = async { manager.acquireTunnelLease() }
        runCurrent() // second blocks on the transition mutex

        f.runtime.startGate!!.complete(Unit)
        first.await()
        val secondLease = second.await()

        assertEquals(1, f.runtime.startCalls)
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        assertEquals(1L, manager.state.value.generation)
        secondLease.close()
    }

    @Test
    fun `idle close then a fresh acquire starts a NEW generation`() = runTest {
        val f = Fixture().apply { armedProfile() }
        val manager = f.manager(backgroundScope)

        val lease = manager.acquireTunnelLease()
        assertEquals(1L, manager.state.value.generation)
        lease.close()
        advanceTimeBy(90_000)
        runCurrent()
        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)
        assertEquals(listOf(1L), f.runtime.stops)

        val second = manager.acquireTunnelLease()
        assertEquals(2, f.runtime.startCalls)
        assertEquals(2L, manager.state.value.generation)
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        // Auto-reconnect after an idle close must NOT set the disconnect latch.
        assertFalse(f.prefs.isUserDisconnectedLatched())
        second.close()
    }

    // --- Idle timer ------------------------------------------------------------------------------

    @Test
    fun `idle close fires at max of idle timeout and min hold`() = runTest {
        val f = Fixture().apply {
            armedProfile()
            prefs.setIdleTimeoutSeconds(15) // minimum allowed
            prefs.setMinHoldSeconds(30)
        }
        val manager = f.manager(backgroundScope)

        manager.acquireTunnelLease().close()
        advanceTimeBy(20_000)
        runCurrent()
        assertEquals(TunnelPhase.UP, manager.state.value.phase, "min hold (30s) must extend the 15s idle timeout")
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)
    }

    @Test
    fun `a new lease cancels the pending idle close`() = runTest {
        val f = Fixture().apply { armedProfile() }
        val manager = f.manager(backgroundScope)

        val first = manager.acquireTunnelLease()
        first.close() // schedules the idle close
        val second = manager.acquireTunnelLease() // cancels it
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        assertEquals(1, f.runtime.startCalls)
        second.close()
        advanceTimeBy(90_000)
        runCurrent()
        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)
    }

    @Test
    fun `keep-alive lease holds the tunnel and never starts it`() = runTest {
        val f = Fixture().apply { armedProfile() }
        val manager = f.manager(backgroundScope)

        // Keep-alive alone never starts the tunnel, even with on-demand enabled.
        val alone = manager.acquireKeepAliveLease(KunSessionLeaseType.OTHER)
        assertEquals(0, f.runtime.startCalls)
        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)
        alone.close()

        val request = manager.acquireTunnelLease()
        val keepAlive = manager.acquireKeepAliveLease(KunSessionLeaseType.OTHER)
        request.close()
        // One lease (keep-alive) still held: no idle close.
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        keepAlive.close()
        advanceTimeBy(90_000)
        runCurrent()
        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)
    }

    // --- Failures, backoff, circuit ---------------------------------------------------------------

    private suspend inline fun <reified T : Throwable> expectThrow(block: suspend () -> Unit): T {
        try {
            block()
        } catch (e: Throwable) {
            if (e is T) return e
            throw e
        }
        throw AssertionError("expected ${T::class.simpleName} to be thrown")
    }

    private suspend fun acquireExpectingFailure(manager: VpnTunnelManager): VpnRouteException =
        expectThrow { manager.acquireTunnelLease() }

    @Test
    fun `start failure records ERROR, backs off, then opens the circuit and connect resets`() = runTest {
        val f = Fixture().apply { armedProfile() }
        val manager = f.manager(backgroundScope)
        f.runtime.startError = VpnRouteException(VpnFailure.TUNNEL_ERROR, "bind failed")

        val first = acquireExpectingFailure(manager)
        assertEquals(VpnFailure.TUNNEL_ERROR, first.failure)
        assertEquals(TunnelPhase.ERROR, manager.state.value.phase)
        assertEquals(VpnFailure.TUNNEL_ERROR.name, manager.state.value.lastFailureCode)

        // Immediate retry: backoff (2s) has not elapsed.
        val backoff = acquireExpectingFailure(manager)
        assertEquals(VpnFailure.BACKOFF, backoff.failure)
        assertEquals(1, f.runtime.startCalls)

        f.now += 2_000
        acquireExpectingFailure(manager) // 2nd failure
        assertEquals(2, f.runtime.startCalls)

        // 4s backoff now.
        val blocked = acquireExpectingFailure(manager)
        assertEquals(VpnFailure.BACKOFF, blocked.failure)

        f.now += 4_000
        acquireExpectingFailure(manager) // 3rd failure
        assertEquals(3, f.runtime.startCalls)

        // Circuit open: refused regardless of elapsed backoff.
        f.now += 60_000
        val circuit = acquireExpectingFailure(manager)
        assertEquals(VpnFailure.CIRCUIT_OPEN, circuit.failure)
        assertEquals(3, f.runtime.startCalls)

        // An explicit connect clears the circuit (and the failure) and starts again.
        f.runtime.startError = null
        manager.connect()
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        assertEquals(4, f.runtime.startCalls)
    }

    @Test
    fun `cancelling a suspended start returns to IDLE without a failure or backoff`() = runTest {
        val f = Fixture().apply { armedProfile() }
        val manager = f.manager(backgroundScope)
        f.runtime.startGate = CompletableDeferred()

        var cancellation: Throwable? = null
        val startJob = launch {
            try {
                manager.acquireTunnelLease()
            } catch (e: CancellationException) {
                cancellation = e
                throw e
            }
        }
        runCurrent()
        assertEquals(TunnelPhase.STARTING, manager.state.value.phase)
        assertEquals(1, f.runtime.startCalls)

        startJob.cancelAndJoin()

        assertTrue(cancellation is CancellationException, "cancellation must propagate, got $cancellation")
        // The abandoned start is stopped best-effort and reset to IDLE, not recorded as a failure.
        assertEquals(listOf(1L), f.runtime.stops)
        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)
        assertNull(manager.state.value.lastFailureCode)
        assertNull(manager.state.value.lastFailureMessage)
        assertNull(manager.state.value.connectedAtMillis)

        // No failure/backoff/circuit was recorded: the next acquire starts immediately on a fresh
        // (never-reused) generation.
        f.runtime.startGate = null
        val lease = manager.acquireTunnelLease()
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        assertEquals(2, f.runtime.startCalls)
        assertEquals(2L, manager.state.value.generation)
        lease.close()
    }

    // --- Latches: user disconnect / feature disabled ----------------------------------------------

    @Test
    fun `user disconnect latches DOWN until an explicit connect`() = runTest {
        val f = Fixture().apply { armedProfile() }
        val manager = f.manager(backgroundScope)

        manager.acquireTunnelLease()
        manager.disconnect()
        assertEquals(TunnelPhase.DOWN, manager.state.value.phase)
        assertTrue(f.prefs.isUserDisconnectedLatched())
        assertEquals(listOf(1L), f.runtime.stops)

        val e = acquireExpectingFailure(manager)
        assertEquals(VpnFailure.USER_DISCONNECTED, e.failure)
        assertEquals(1, f.runtime.startCalls)

        manager.connect()
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        assertEquals(2, f.runtime.startCalls)
        assertFalse(f.prefs.isUserDisconnectedLatched())
    }

    @Test
    fun `feature disabled retires the tunnel and re-enabling does not auto-start`() = runTest {
        val f = Fixture().apply { armedProfile() }
        val manager = f.manager(backgroundScope)

        manager.acquireTunnelLease()
        f.prefs.setEnabled(false)
        manager.onFeatureDisabled()
        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)
        assertEquals(listOf(1L), f.runtime.stops)

        // Off: every tunnel-bound acquisition fails closed.
        val e = acquireExpectingFailure(manager)
        assertEquals(VpnFailure.FEATURE_DISABLED, e.failure)

        // On again: no side effects, no auto-start.
        f.prefs.setEnabled(true)
        manager.onFeatureEnabled()
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)
        assertEquals(1, f.runtime.startCalls)

        // The next request starts a fresh generation.
        manager.acquireTunnelLease()
        assertEquals(2, f.runtime.startCalls)
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
    }

    // --- System VPN ------------------------------------------------------------------------------

    @Test
    fun `system vpn change is a no-op under the default allow policy`() = runTest {
        val f = Fixture().apply { armedProfile() }
        val manager = f.manager(backgroundScope)

        manager.acquireTunnelLease()
        manager.onSystemVpnChanged(systemVpnActive = true) // default: ALLOW_WITH_WARNING

        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        assertEquals(1, f.runtime.startCalls)
        assertTrue(f.runtime.stops.isEmpty())
        // Disconnected notifications are always a no-op.
        manager.onSystemVpnChanged(systemVpnActive = false)
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
    }

    @Test
    fun `block policy retires a live tunnel with SYSTEM_VPN_ACTIVE and never auto-restarts`() = runTest {
        val f = Fixture().apply { armedProfile() }
        val manager = f.manager(backgroundScope)

        val lease = manager.acquireTunnelLease()
        var handleCancelled = 0
        manager.registerTrackedHandle(1L) { handleCancelled++ }

        // Policy flips to BLOCK and a system VPN connects: the live tunnel retires.
        f.prefs.setSystemVpnPolicy(SystemVpnPolicy.BLOCK_WHEN_VPN_ACTIVE)
        f.environment.systemVpn = true
        manager.onSystemVpnChanged(systemVpnActive = true)
        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)
        assertEquals(VpnFailure.SYSTEM_VPN_ACTIVE.name, manager.state.value.lastFailureCode)
        assertEquals(listOf(1L), f.runtime.stops)
        assertEquals(1, handleCancelled)
        // The live lease was released: no idle timer runs against a dead tunnel.
        lease.close()
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)
        assertEquals(1, f.runtime.startCalls)

        // Fail closed while the system VPN is active; nothing restarts.
        val e = acquireExpectingFailure(manager)
        assertEquals(VpnFailure.SYSTEM_VPN_ACTIVE, e.failure)
        assertEquals(1, f.runtime.startCalls)

        // The system VPN going away does not restart anything either.
        f.environment.systemVpn = false
        manager.onSystemVpnChanged(systemVpnActive = false)
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)
        assertEquals(1, f.runtime.startCalls)
    }

    @Test
    fun `block policy blocks a system vpn that is already active at start`() = runTest {
        val f = Fixture().apply {
            armedProfile()
            prefs.setSystemVpnPolicy(SystemVpnPolicy.BLOCK_WHEN_VPN_ACTIVE)
            environment.systemVpn = true
        }
        val manager = f.manager(backgroundScope)

        val e = acquireExpectingFailure(manager)
        assertEquals(VpnFailure.SYSTEM_VPN_ACTIVE, e.failure)
        assertEquals(0, f.runtime.startCalls)
    }

    @Test
    fun `allow policy proceeds with a system vpn active`() = runTest {
        val f = Fixture().apply {
            armedProfile()
            environment.systemVpn = true
        }
        val manager = f.manager(backgroundScope)

        manager.acquireTunnelLease()
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
    }

    // --- Profile switching --------------------------------------------------------------------------

    @Test
    fun `profile switch stops the old generation, starts the new one and keeps session leases`() = runTest {
        val f = Fixture().apply {
            val a = armedProfile("A")
            importProfile("B")
            repository.setActive(a)
        }
        val manager = f.manager(backgroundScope)

        val requestLease = manager.acquireTunnelLease() // generation 1, profile A
        var handleCancelled = 0
        manager.registerTrackedHandle(1L) { handleCancelled++ }
        val keepAlive = manager.acquireKeepAliveLease(KunSessionLeaseType.OTHER)

        val profileB = f.repository.list().first { it.name == "B" }.id
        f.repository.setActive(profileB)
        manager.onActiveProfileChanged(oldProfileId = null, newProfileId = profileB)

        // Old generation stopped, its handle cancelled, its REQUEST lease invalidated...
        assertEquals(listOf(1L), f.runtime.stops)
        assertEquals(1, handleCancelled)
        // ...new generation started on profile B.
        assertEquals(2, f.runtime.startCalls)
        assertEquals(2L, manager.state.value.generation)
        assertEquals(profileB, manager.state.value.activeProfileId)
        assertEquals("B", manager.state.value.profileName)

        // Closing the stale REQUEST lease is a no-op; the KEEP_ALIVE lease still holds.
        requestLease.close()
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(TunnelPhase.UP, manager.state.value.phase)

        keepAlive.close()
        advanceTimeBy(90_000)
        runCurrent()
        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)
        assertEquals(listOf(1L, 2L), f.runtime.stops)
    }

    // --- In-place config / network changes (restart same profile once) -------------------------

    @Test
    fun `network change restarts the live tunnel once and keeps session leases`() = runTest {
        val f = Fixture().apply {
            armedProfile()
            prefs.setSourceMode(7L, SourceVpnMode.USE_VPN)
        }
        val manager = f.manager(backgroundScope)

        val requestLease = manager.acquireTunnelLease() // generation 1
        var handleCancelled = 0
        manager.registerTrackedHandle(1L) { handleCancelled++ }
        val keepAlive = manager.acquireKeepAliveLease(KunSessionLeaseType.OTHER)

        manager.onNetworkChanged()

        // Old generation stopped with its handle cancelled; the new generation is already UP
        // on the same profile (one-shot restart, not deferred to the next request).
        assertEquals(listOf(1L), f.runtime.stops)
        assertEquals(1, handleCancelled)
        assertEquals(2, f.runtime.startCalls)
        assertEquals(2L, manager.state.value.generation)
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        assertEquals(f.prefs.activeProfileId.get(), manager.state.value.activeProfileId)
        assertFalse(f.prefs.isUserDisconnectedLatched())

        // The stale REQUEST lease is invalidated; the KEEP_ALIVE lease survives the restart.
        requestLease.close()
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(TunnelPhase.UP, manager.state.value.phase)

        keepAlive.close()
        advanceTimeBy(90_000)
        runCurrent()
        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)
        assertEquals(listOf(1L, 2L), f.runtime.stops)
    }

    @Test
    fun `network change is a no-op while no tunnel is live`() = runTest {
        val f = Fixture().apply { armedProfile() }
        val manager = f.manager(backgroundScope)

        manager.onNetworkChanged()
        assertEquals(0, f.runtime.startCalls)
        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)
        assertTrue(f.runtime.stops.isEmpty())
    }

    @Test
    fun `profile config change restarts the live tunnel once on the same profile`() = runTest {
        val f = Fixture().apply { armedProfile() }
        val manager = f.manager(backgroundScope)
        val profileId = f.prefs.activeProfileId.get()

        val requestLease = manager.acquireTunnelLease()
        var handleCancelled = 0
        manager.registerTrackedHandle(1L) { handleCancelled++ }

        manager.onProfileConfigChanged()

        assertEquals(listOf(1L), f.runtime.stops)
        assertEquals(1, handleCancelled)
        assertEquals(2, f.runtime.startCalls)
        assertEquals(2L, manager.state.value.generation)
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        assertEquals(profileId, manager.state.value.activeProfileId)
        requestLease.close()
    }

    @Test
    fun `profile config change is a no-op while no tunnel is live`() = runTest {
        val f = Fixture().apply { armedProfile() }
        val manager = f.manager(backgroundScope)

        manager.onProfileConfigChanged()
        assertEquals(0, f.runtime.startCalls)
        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)
    }

    @Test
    fun `profile config change is a no-op after an explicit disconnect`() = runTest {
        val f = Fixture().apply { armedProfile() }
        val manager = f.manager(backgroundScope)

        manager.acquireTunnelLease()
        manager.disconnect() // retires to DOWN and latches
        manager.onProfileConfigChanged()
        assertEquals(1, f.runtime.startCalls)
        assertEquals(TunnelPhase.DOWN, manager.state.value.phase)
    }

    @Test
    fun `a failed restart after a config change stays failed with no auto-retry loop`() = runTest {
        val f = Fixture().apply { armedProfile() }
        val manager = f.manager(backgroundScope)

        manager.acquireTunnelLease() // generation 1
        f.runtime.startError = VpnRouteException(VpnFailure.TUNNEL_ERROR, "bind failed")
        val e = expectThrow<VpnRouteException> { manager.onNetworkChanged() }
        assertEquals(VpnFailure.TUNNEL_ERROR, e.failure)

        // Generation 1 was retired; the one restart attempt (gen 2) failed and recorded ERROR.
        assertEquals(listOf(1L), f.runtime.stops)
        assertEquals(2, f.runtime.startCalls)
        assertEquals(TunnelPhase.ERROR, manager.state.value.phase)
        assertEquals(VpnFailure.TUNNEL_ERROR.name, manager.state.value.lastFailureCode)

        // No auto-restart loop: time passing does not start anything else.
        advanceTimeBy(300_000)
        runCurrent()
        assertEquals(2, f.runtime.startCalls)
        assertEquals(TunnelPhase.ERROR, manager.state.value.phase)
    }

    @Test
    fun `the doh provider supplier reaches the prepared spec at start time`() = runTest {
        val f = Fixture().apply { armedProfile() }
        val manager = f.manager(backgroundScope, dohProviderId = { eu.kanade.tachiyomi.network.PREF_DOH_CLOUDFLARE })

        manager.acquireTunnelLease()

        val dns = f.runtime.startedSpecs.single().dns
        assertTrue(
            dns is komikun.vpn.config.TunnelDnsResolution.AppDoh,
            "expected AppDoh, got $dns",
        )
        assertEquals(
            eu.kanade.tachiyomi.network.PREF_DOH_CLOUDFLARE,
            (dns as komikun.vpn.config.TunnelDnsResolution.AppDoh).descriptor.id,
        )
    }

    // --- Refusals ------------------------------------------------------------------------------------

    @Test
    fun `profile load failure goes to ERROR without starting`() = runTest {
        val f = Fixture().apply { armedProfile() }
        val manager = f.manager(backgroundScope)
        // Corrupt the stored blob behind the (identity) cipher: decryption "succeeds" but the
        // content is no longer a config.
        val id = f.repository.list().single().id
        f.blobs[id] = "garbage-not-a-config".toByteArray()

        // The manager rethrows the load failure as-is: a corrupt blob is a config problem, so
        // the original VpnConfigException (INVALID_CONFIG) surfaces, recorded as ERROR.
        val e = expectThrow<VpnException> { manager.acquireTunnelLease() }
        assertEquals(VpnFailure.INVALID_CONFIG, e.failure)
        assertEquals(TunnelPhase.ERROR, manager.state.value.phase)
        assertEquals(0, f.runtime.startCalls)
    }

    @Test
    fun `no active profile fails closed`() = runTest {
        val f = Fixture()
        f.importProfile("A") // imported but NOT activated
        val manager = f.manager(backgroundScope)

        val e = acquireExpectingFailure(manager)
        assertEquals(VpnFailure.NO_ACTIVE_PROFILE, e.failure)
        assertEquals(0, f.runtime.startCalls)
    }

    @Test
    fun `on-demand off blocks on-demand acquire but not an explicit connect`() = runTest {
        val f = Fixture().apply {
            armedProfile()
            prefs.setOnDemand(false)
        }
        val manager = f.manager(backgroundScope)

        val e = acquireExpectingFailure(manager)
        assertEquals(VpnFailure.ON_DEMAND_DISABLED, e.failure)
        assertEquals(0, f.runtime.startCalls)

        manager.connect()
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        assertEquals(1, f.runtime.startCalls)
    }

    @Test
    fun `missing network fails closed`() = runTest {
        val f = Fixture().apply { armedProfile() }
        f.environment.network = false
        val manager = f.manager(backgroundScope)

        val e = acquireExpectingFailure(manager)
        assertEquals(VpnFailure.NETWORK_UNAVAILABLE, e.failure)
        assertEquals(0, f.runtime.startCalls)
    }

    // --- Profile hints ---------------------------------------------------------------------------------

    @Test
    fun `a profile hint that does not match the active profile fails closed`() = runTest {
        val f = Fixture().apply { armedProfile("A") }
        val manager = f.manager(backgroundScope)

        val e = expectThrow<VpnRouteException> { manager.acquireTunnelLease(profileId = "some-other-id") }
        assertEquals(VpnFailure.PROFILE_MISMATCH, e.failure)
        assertEquals(0, f.runtime.startCalls)
    }

    // --- Tracked handles -------------------------------------------------------------------------------

    @Test
    fun `tracked handle is cancelled on retire and closing after retire is a no-op`() = runTest {
        val f = Fixture().apply { armedProfile() }
        val manager = f.manager(backgroundScope)

        manager.acquireTunnelLease() // generation 1
        var cancels = 0
        val handle = manager.registerTrackedHandle(1L) { cancels++ }
        handle.close()
        assertEquals(1, cancels)
        handle.close() // idempotent
        assertEquals(1, cancels)

        manager.disconnect() // retires generation 1; the handle was already closed, not re-cancelled
        assertEquals(1, cancels)
    }

    @Test
    fun `retire cancels a still-open handle exactly once`() = runTest {
        val f = Fixture().apply { armedProfile() }
        val manager = f.manager(backgroundScope)

        manager.acquireTunnelLease()
        var cancels = 0
        manager.registerTrackedHandle(1L) { cancels++ }
        manager.disconnect()
        assertEquals(1, cancels)
        manager.disconnect() // second retire: the handle is already gone
        assertEquals(1, cancels)
    }

    @Test
    fun `registration for a dead generation cancels immediately`() = runTest {
        val f = Fixture().apply { armedProfile() }
        val manager = f.manager(backgroundScope)

        var immediate = 0
        val handle = manager.registerTrackedHandle(999L) { immediate++ }
        assertEquals(1, immediate)
        handle.close()
        assertEquals(1, immediate)
    }

    @Test
    fun `registration during a suspended retire is rejected and cancelled immediately`() = runTest {
        val f = Fixture().apply { armedProfile() }
        val manager = f.manager(backgroundScope)
        manager.acquireTunnelLease() // generation 1, UP

        val stopStarted = CompletableDeferred<Unit>()
        val stopGate = CompletableDeferred<Unit>()
        f.runtime.stopStarted = stopStarted
        f.runtime.stopGate = stopGate

        val retiring = async { manager.disconnect() }
        runCurrent()
        stopStarted.await()
        // DRAINING is published before runtime.stop suspends, so a late registration cannot enter
        // a fresh handle list that the retire has already cleared.
        assertEquals(TunnelPhase.DRAINING, manager.state.value.phase)

        var lateCancels = 0
        val lateHandle = manager.registerTrackedHandle(1L) { lateCancels++ }
        assertEquals(1, lateCancels)
        lateHandle.close()
        assertEquals(1, lateCancels)

        stopGate.complete(Unit)
        retiring.await()
        assertEquals(TunnelPhase.DOWN, manager.state.value.phase)
        assertEquals(listOf(1L), f.runtime.stops)
        f.runtime.stopStarted = null
        f.runtime.stopGate = null
    }

    @Test
    fun `runtime loss of the live generation retires to ERROR with backoff and never auto-restarts`() = runTest {
        val f = Fixture().apply { armedProfile() }
        val manager = f.manager(backgroundScope)
        val lease = manager.acquireTunnelLease() // generation 1
        var cancels = 0
        manager.registerTrackedHandle(1L) { cancels++ }

        manager.onRuntimeLost(1L)

        val state = manager.state.value
        assertEquals(TunnelPhase.ERROR, state.phase)
        assertEquals(VpnFailure.TUNNEL_ERROR.name, state.lastFailureCode)
        assertEquals(listOf(1L), f.runtime.stops)
        assertEquals(1, cancels)
        assertEquals(1, f.runtime.startCalls, "a runtime loss must not auto-restart")

        // Every lease was released and backoff blocks the next on-demand request.
        lease.close()
        val backoff = acquireExpectingFailure(manager)
        assertEquals(VpnFailure.BACKOFF, backoff.failure)
        assertEquals(1, f.runtime.startCalls)

        // Explicit connect resets the backoff/counters and starts a new generation.
        manager.connect()
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        assertEquals(2L, manager.state.value.generation)
        assertEquals(2, f.runtime.startCalls)

        // A stale generation is ignored: the new live tunnel stays UP.
        manager.onRuntimeLost(1L)
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        assertEquals(listOf(1L), f.runtime.stops)
    }

    @Test
    fun `runtime loss ignores stale generations and zero`() = runTest {
        val f = Fixture().apply { armedProfile() }
        val manager = f.manager(backgroundScope)
        manager.acquireTunnelLease() // generation 1

        manager.onRuntimeLost(0L)
        manager.onRuntimeLost(999L)

        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        assertEquals(1, f.runtime.startCalls)
        assertTrue(f.runtime.stops.isEmpty())
    }

    @Test
    fun `close cancels the idle timer, retires handles and leases and stops the runtime once`() = runTest {
        val f = Fixture().apply { armedProfile() }
        val manager = f.manager(backgroundScope)
        manager.acquireTunnelLease()
        var cancels = 0
        manager.registerTrackedHandle(1L) { cancels++ }

        manager.close()

        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)
        assertEquals(listOf(1L), f.runtime.stops)
        assertEquals(1, cancels)
        assertEquals(1, f.runtime.startCalls)

        // The idle timer was cancelled by close: no second stop fires later.
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(listOf(1L), f.runtime.stops)
    }

    // --- Session / keep-alive leases ---------------------------------------------------------------------

    @Test
    fun `session lease is noop for disabled feature and direct sources`() = runTest {
        val f = Fixture().apply {
            armedProfile()
            prefs.setSourceMode(7L, SourceVpnMode.DIRECT)
        }
        val manager = f.manager(backgroundScope)

        assertSame(KunLease.Noop, manager.acquireSessionLease(KunSessionLeaseType.WEBVIEW, sourceId = 7L))
        assertEquals(0, f.runtime.startCalls)

        // Feature disabled: every session lease is a no-op.
        f.prefs.setEnabled(false)
        assertSame(KunLease.Noop, manager.acquireSessionLease(KunSessionLeaseType.WEBVIEW, sourceId = null))
        assertSame(KunLease.Noop, manager.acquireKeepAliveLease(KunSessionLeaseType.WEBVIEW, sourceId = null))
    }

    @Test
    fun `session lease on a tunnel source ensures the tunnel`() = runTest {
        val f = Fixture().apply {
            armedProfile()
            prefs.setSourceMode(7L, SourceVpnMode.USE_VPN)
        }
        val manager = f.manager(backgroundScope)

        val lease = manager.acquireSessionLease(KunSessionLeaseType.WEBVIEW, sourceId = 7L)
        assertTrue(lease !== KunLease.Noop)
        assertEquals(1, f.runtime.startCalls)
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        lease.close()
    }

    @Test
    fun `session lease fails closed with no active profile`() = runTest {
        val f = Fixture() // feature enabled, nothing imported/active
        val manager = f.manager(backgroundScope)

        // A default (USE_VPN) source is tunnel-designated, so a missing profile fails closed.
        val source = expectThrow<VpnRouteException> {
            manager.acquireSessionLease(KunSessionLeaseType.WEBVIEW, sourceId = 7L)
        }
        assertEquals(VpnFailure.NO_ACTIVE_PROFILE, source.failure)
        // App-wide (no source) traffic is tunnel-designated too.
        val app = expectThrow<VpnRouteException> {
            manager.acquireSessionLease(KunSessionLeaseType.WEBVIEW, sourceId = null)
        }
        assertEquals(VpnFailure.NO_ACTIVE_PROFILE, app.failure)
        assertEquals(0, f.runtime.startCalls)
        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)

        // Direct sources stay direct without an active profile.
        f.prefs.setSourceMode(7L, SourceVpnMode.DIRECT)
        assertSame(KunLease.Noop, manager.acquireSessionLease(KunSessionLeaseType.WEBVIEW, sourceId = 7L))
    }

    @Test
    fun `keep-alive for a direct source is a no-op`() = runTest {
        val f = Fixture().apply {
            armedProfile()
            prefs.setSourceMode(7L, SourceVpnMode.DIRECT)
        }
        val manager = f.manager(backgroundScope)
        assertSame(KunLease.Noop, manager.acquireKeepAliveLease(KunSessionLeaseType.WEBVIEW, sourceId = 7L))
        assertEquals(0, f.runtime.startCalls)
    }

    @Test
    fun `app-wide keep-alive counts only with an active profile and never throws`() = runTest {
        // Feature enabled but no active profile: app-default traffic is tunnel-designated, yet
        // the cheap keep-alive probe must return Noop rather than fail closed here.
        val unarmed = Fixture()
        val unarmedManager = unarmed.manager(backgroundScope)
        assertSame(KunLease.Noop, unarmedManager.acquireKeepAliveLease(KunSessionLeaseType.OTHER, sourceId = null))
        assertSame(KunLease.Noop, unarmedManager.acquireKeepAliveLease(KunSessionLeaseType.OTHER, sourceId = 7L))
        assertEquals(0, unarmed.runtime.startCalls)

        // With an active profile, the app-wide keep-alive counts (holds a live tunnel open).
        val armed = Fixture().apply { armedProfile() }
        val manager = armed.manager(backgroundScope)
        manager.acquireTunnelLease().close()
        val keepAlive = manager.acquireKeepAliveLease(KunSessionLeaseType.OTHER, sourceId = null)
        assertTrue(keepAlive !== KunLease.Noop)
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        keepAlive.close()
        advanceTimeBy(90_000)
        runCurrent()
        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)
    }

    // --- Zero-lease idle scheduling (explicit connect / profile switch) ------------------------------

    @Test
    fun `explicit connect with zero leases idle-closes after the timeout`() = runTest {
        val f = Fixture().apply { armedProfile() }
        val manager = f.manager(backgroundScope)

        manager.connect() // leaseKind == null: no lease is held, the timer must still be scheduled
        assertEquals(TunnelPhase.UP, manager.state.value.phase)

        advanceTimeBy(89_000)
        runCurrent()
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)
        assertEquals(listOf(1L), f.runtime.stops)
    }

    @Test
    fun `profile switch onto zero live leases idle-closes the new generation`() = runTest {
        val f = Fixture().apply {
            val a = armedProfile("A")
            importProfile("B")
            repository.setActive(a)
        }
        val manager = f.manager(backgroundScope)

        manager.acquireTunnelLease() // generation 1, profile A
        val profileB = f.repository.list().first { it.name == "B" }.id
        f.repository.setActive(profileB)
        manager.onActiveProfileChanged(oldProfileId = null, newProfileId = profileB)

        // Generation 2 (profile B) is up with ZERO live leases: the stale gen-1 lease was
        // invalidated by the switch, so the idle timer must be scheduled from the switch.
        assertEquals(2L, manager.state.value.generation)
        advanceTimeBy(89_000)
        runCurrent()
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)
        assertEquals(listOf(1L, 2L), f.runtime.stops)
    }

    @Test
    fun `explicit connect onto a live tunnel reschedules a stale idle timer`() = runTest {
        val f = Fixture().apply { armedProfile() }
        val manager = f.manager(backgroundScope)

        val lease = manager.acquireTunnelLease() // generation 1
        lease.close() // schedules the idle close at t=90s
        advanceTimeBy(60_000)
        runCurrent()

        manager.connect() // join path with leaseKind == null: cancel the stale timer, reschedule fresh
        advanceTimeBy(60_000) // t=120s: the stale timer (fired at 90s) must NOT have fired
        runCurrent()
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        advanceTimeBy(30_000) // t=150s = connect + 90s: the fresh timer fires
        runCurrent()
        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)
        assertEquals(listOf(1L), f.runtime.stops)
    }

    @Test
    fun `lease join cancels a pending idle close through the count callback`() = runTest {
        val f = Fixture().apply {
            armedProfile()
            prefs.setSourceMode(7L, SourceVpnMode.USE_VPN)
        }
        val manager = f.manager(backgroundScope)

        manager.acquireTunnelLease().close() // schedules the idle close
        val session = manager.acquireSessionLease(KunSessionLeaseType.WEBVIEW, sourceId = 7L) // join: count 1
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(TunnelPhase.UP, manager.state.value.phase, "the live lease must cancel the pending idle close")

        session.close()
        advanceTimeBy(90_000)
        runCurrent()
        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)
    }

    // --- Generation-bound lease API ----------------------------------------------------------------

    @Test
    fun `acquireTunnelLeaseWithGeneration returns the exact generation`() = runTest {
        val f = Fixture().apply { armedProfile() }
        val manager = f.manager(backgroundScope)

        val first = manager.acquireTunnelLeaseWithGeneration()
        assertEquals(1L, first.generation)
        assertEquals(1L, manager.state.value.generation)
        first.lease.close()

        // Joining the live tunnel returns the SAME generation.
        val second = manager.acquireTunnelLeaseWithGeneration()
        assertEquals(1L, second.generation)
        second.lease.close()

        // After the idle close, a fresh acquire is a NEW generation.
        advanceTimeBy(90_000)
        runCurrent()
        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)
        val third = manager.acquireTunnelLeaseWithGeneration()
        assertEquals(2L, third.generation)
        third.lease.close()
    }

    @Test
    fun `acquireTunnelLeaseWithGeneration fails with the same codes as acquireTunnelLease`() = runTest {
        val f = Fixture() // no active profile
        val manager = f.manager(backgroundScope)

        val noProfile = expectThrow<VpnRouteException> { manager.acquireTunnelLeaseWithGeneration() }
        assertEquals(VpnFailure.NO_ACTIVE_PROFILE, noProfile.failure)

        f.armedProfile()
        f.prefs.setEnabled(false)
        val disabled = expectThrow<VpnRouteException> { manager.acquireTunnelLeaseWithGeneration() }
        assertEquals(VpnFailure.FEATURE_DISABLED, disabled.failure)

        f.prefs.setEnabled(true)
        val mismatch = expectThrow<VpnRouteException> { manager.acquireTunnelLeaseWithGeneration(profileId = "nope") }
        assertEquals(VpnFailure.PROFILE_MISMATCH, mismatch.failure)
    }

    @Test
    fun `connect with a mismatched profileIdOverride fails closed without starting`() = runTest {
        val f = Fixture().apply { armedProfile("A") }
        val manager = f.manager(backgroundScope)

        val e = expectThrow<VpnRouteException> { manager.connect(profileIdOverride = "some-other-id") }
        assertEquals(VpnFailure.PROFILE_MISMATCH, e.failure)
        assertEquals(0, f.runtime.startCalls)
        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)
    }

    @Test
    fun `a transition slower than the wait bound fails the waiter with TUNNEL_SWITCHING`() = runTest {
        val f = Fixture().apply { armedProfile() }
        f.runtime.startGate = CompletableDeferred() // first start suspends indefinitely
        val manager = f.manager(backgroundScope, waitTimeoutMillis = 5_000)

        val first = async { manager.acquireTunnelLease() }
        runCurrent() // first holds the transition mutex and suspends inside runtime.start
        assertEquals(TunnelPhase.STARTING, manager.state.value.phase)

        val second = async { runCatching { manager.acquireTunnelLease() } }
        runCurrent() // second blocks on the transition mutex

        advanceTimeBy(6_000) // virtual time passes the 5s wait bound
        val e = second.await().exceptionOrNull()
        assertTrue(e is VpnRouteException, "expected VpnRouteException, got $e")
        assertEquals(VpnFailure.TUNNEL_SWITCHING, (e as VpnRouteException).failure)

        // Let the first start finish so the test scope has no unfinished children.
        f.runtime.startGate!!.complete(Unit)
        first.await().close()
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
    }

    // --- Local Network Protection (API 37 + targetSdk 37) -------------------------------------

    private fun granted(enforced: Boolean = true, granted: Boolean = true) =
        LocalNetworkPermissionState(enforced = enforced, granted = granted)

    @Test
    fun `local numeric endpoint without permission fails closed before starting without backoff`() = runTest {
        val f = Fixture().apply {
            armedProfile(endpoint = "192.168.1.20:51820")
            environment.localNetworkPermission = granted(enforced = true, granted = false)
        }
        val manager = f.manager(backgroundScope)

        val e = acquireExpectingFailure(manager)
        assertEquals(VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED, e.failure)
        assertEquals(0, f.runtime.startCalls)
        assertEquals(TunnelPhase.ERROR, manager.state.value.phase)
        assertEquals(
            VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED.name,
            manager.state.value.lastFailureCode,
        )

        // Repeated attempts stay the typed permission failure: no backoff, no circuit, no clock advance.
        repeat(4) {
            val again = acquireExpectingFailure(manager)
            assertEquals(VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED, again.failure)
        }
        assertEquals(0, f.runtime.startCalls)

        // Granting the permission fixes it immediately.
        f.environment.localNetworkPermission = granted(enforced = true, granted = true)
        val lease = manager.acquireTunnelLease()
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        assertEquals(1, f.runtime.startCalls)
        lease.close()
    }

    @Test
    fun `local suffix hostname without permission fails closed before starting`() = runTest {
        val f = Fixture().apply {
            armedProfile(endpoint = "printer.local:51820")
            environment.localNetworkPermission = granted(enforced = true, granted = false)
        }
        val manager = f.manager(backgroundScope)

        val e = acquireExpectingFailure(manager)
        assertEquals(VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED, e.failure)
        assertEquals(0, f.runtime.startCalls)
        assertEquals(TunnelPhase.ERROR, manager.state.value.phase)
        assertEquals(
            VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED.name,
            manager.state.value.lastFailureCode,
        )
    }

    @Test
    fun `explicit connect to a local endpoint without permission fails closed typed`() = runTest {
        val f = Fixture().apply {
            armedProfile(endpoint = "10.0.0.5:51820")
            environment.localNetworkPermission = granted(enforced = true, granted = false)
        }
        val manager = f.manager(backgroundScope)

        val e = expectThrow<VpnRouteException> { manager.connect() }
        assertEquals(VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED, e.failure)
        assertEquals(0, f.runtime.startCalls)
        assertEquals(TunnelPhase.ERROR, manager.state.value.phase)
    }

    @Test
    fun `on-demand background start to a local endpoint fails closed typed without direct fallback`() = runTest {
        val f = Fixture().apply {
            armedProfile(endpoint = "192.168.1.30:51820")
            environment.localNetworkPermission = granted(enforced = true, granted = false)
        }
        val manager = f.manager(backgroundScope)

        // App-wide session lease (background activity): proxy-designated, so it must throw the
        // typed permission failure rather than return Noop/Direct.
        val e = expectThrow<VpnRouteException> {
            manager.acquireSessionLease(KunSessionLeaseType.WEBVIEW, sourceId = null)
        }
        assertEquals(VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED, e.failure)
        assertEquals(0, f.runtime.startCalls)
        assertEquals(TunnelPhase.ERROR, manager.state.value.phase)
        assertEquals(
            VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED.name,
            manager.state.value.lastFailureCode,
        )
    }

    @Test
    fun `public endpoint starts without local network permission`() = runTest {
        val f = Fixture().apply {
            armedProfile(endpoint = "198.51.100.1:51820")
            environment.localNetworkPermission = granted(enforced = true, granted = false)
        }
        val manager = f.manager(backgroundScope)

        val lease = manager.acquireTunnelLease()
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        assertEquals(1, f.runtime.startCalls)
        lease.close()
    }

    @Test
    fun `local endpoint is not gated when LNP is not enforced`() = runTest {
        val f = Fixture().apply {
            armedProfile(endpoint = "10.0.0.5:51820")
            environment.localNetworkPermission = granted(enforced = false, granted = false)
        }
        val manager = f.manager(backgroundScope)

        val lease = manager.acquireTunnelLease()
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        assertEquals(1, f.runtime.startCalls)
        lease.close()
    }

    @Test
    fun `local endpoint starts when LNP permission is granted`() = runTest {
        val f = Fixture().apply {
            armedProfile(endpoint = "10.0.0.5:51820")
            environment.localNetworkPermission = granted(enforced = true, granted = true)
        }
        val manager = f.manager(backgroundScope)

        val lease = manager.acquireTunnelLease()
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        assertEquals(1, f.runtime.startCalls)
        lease.close()
    }

    @Test
    fun `revoking permission while a local tunnel is up retires fail closed and regrant allows retry`() = runTest {
        val f = Fixture().apply {
            armedProfile(endpoint = "192.168.1.5:51820")
            environment.localNetworkPermission = granted(enforced = true, granted = true)
        }
        val manager = f.manager(backgroundScope)
        val lease = manager.acquireTunnelLease()
        var cancels = 0
        manager.registerTrackedHandle(1L) { cancels++ }
        assertEquals(TunnelPhase.UP, manager.state.value.phase)

        f.environment.localNetworkPermission = granted(enforced = true, granted = false)
        manager.refreshLocalNetworkPermission()

        assertEquals(TunnelPhase.ERROR, manager.state.value.phase)
        assertEquals(
            VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED.name,
            manager.state.value.lastFailureCode,
        )
        assertEquals(listOf(1L), f.runtime.stops)
        assertEquals(1, cancels)
        // Fail closed: no restart and no fallback while permission is missing.
        assertEquals(1, f.runtime.startCalls)
        val blocked = acquireExpectingFailure(manager)
        assertEquals(VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED, blocked.failure)

        // Regrant + refresh clears the permission failure; retry starts a new generation immediately.
        f.environment.localNetworkPermission = granted(enforced = true, granted = true)
        manager.refreshLocalNetworkPermission()
        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)
        assertNull(manager.state.value.lastFailureCode)
        assertNull(manager.state.value.lastFailureMessage)

        val retry = manager.acquireTunnelLease()
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        assertEquals(2L, manager.state.value.generation)
        assertEquals(2, f.runtime.startCalls)
        lease.close()
        retry.close()
    }

    @Test
    fun `revoking permission does not retire a public tunnel`() = runTest {
        val f = Fixture().apply {
            armedProfile(endpoint = "198.51.100.1:51820")
            environment.localNetworkPermission = granted(enforced = true, granted = true)
        }
        val manager = f.manager(backgroundScope)
        val lease = manager.acquireTunnelLease()

        f.environment.localNetworkPermission = granted(enforced = true, granted = false)
        manager.refreshLocalNetworkPermission()

        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        assertTrue(f.runtime.stops.isEmpty())
        lease.close()
    }

    @Test
    fun `revoking permission while a resolved hostname tunnel is up retires via the runtime flag`() = runTest {
        val f = Fixture().apply {
            armedProfile(endpoint = "vpn.example.com:51820")
            environment.localNetworkPermission = granted(enforced = true, granted = true)
            // The real runtime sets this after resolution found a local literal.
            runtime.localNetworkRequiredOnStart = true
        }
        val manager = f.manager(backgroundScope)
        val lease = manager.acquireTunnelLease()
        assertEquals(TunnelPhase.UP, manager.state.value.phase)

        f.environment.localNetworkPermission = granted(enforced = true, granted = false)
        manager.refreshLocalNetworkPermission()

        assertEquals(TunnelPhase.ERROR, manager.state.value.phase)
        assertEquals(
            VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED.name,
            manager.state.value.lastFailureCode,
        )
        assertEquals(listOf(1L), f.runtime.stops)
        lease.close()
    }

    @Test
    fun `runtime loss of a local tunnel without permission maps to permission failure without backoff`() = runTest {
        val f = Fixture().apply {
            armedProfile(endpoint = "192.168.1.5:51820")
            environment.localNetworkPermission = granted(enforced = true, granted = true)
        }
        val manager = f.manager(backgroundScope)
        manager.acquireTunnelLease() // generation 1

        f.environment.localNetworkPermission = granted(enforced = true, granted = false)
        manager.onRuntimeLost(1L)

        assertEquals(TunnelPhase.ERROR, manager.state.value.phase)
        assertEquals(
            VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED.name,
            manager.state.value.lastFailureCode,
        )

        // No backoff/circuit was charged: granting the permission allows an immediate retry.
        f.environment.localNetworkPermission = granted(enforced = true, granted = true)
        manager.refreshLocalNetworkPermission()
        val lease = manager.acquireTunnelLease()
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        assertEquals(2, f.runtime.startCalls)
        lease.close()
    }

    @Test
    fun `runtime local-network flag is exact per generation and does not leak to a restart`() = runTest {
        val f = Fixture().apply {
            armedProfile(endpoint = "198.51.100.1:51820")
            environment.localNetworkPermission = granted(enforced = true, granted = true)
            runtime.localNetworkRequiredOnStart = true
        }
        val manager = f.manager(backgroundScope)
        val lease = manager.acquireTunnelLease() // generation 1: runtime reported local
        assertTrue(f.runtime.requiresLocalNetwork(1L))
        assertEquals(TunnelPhase.UP, manager.state.value.phase)

        // Restart to a fresh public generation where the runtime does NOT require local network.
        f.runtime.localNetworkRequiredOnStart = false
        manager.onNetworkChanged()
        assertEquals(2L, manager.state.value.generation)
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        assertFalse(f.runtime.requiresLocalNetwork(2L))

        // Revoking permission must not retire generation 2: the generation-1 flag is not reused.
        f.environment.localNetworkPermission = granted(enforced = true, granted = false)
        manager.refreshLocalNetworkPermission()
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        assertFalse(f.runtime.stops.contains(2L))
        lease.close()
    }

    @Test
    fun `profile switch clears the local-network generation so the new public profile stays up`() = runTest {
        val f = Fixture().apply {
            val a = armedProfile("A", endpoint = "192.168.1.5:51820")
            importProfile("B", endpoint = "198.51.100.1:51820")
            repository.setActive(a)
            environment.localNetworkPermission = granted(enforced = true, granted = true)
        }
        val manager = f.manager(backgroundScope)
        val requestLease = manager.acquireTunnelLease() // generation 1: local profile A
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        val profileB = f.repository.list().first { it.name == "B" }.id
        f.repository.setActive(profileB)
        manager.onActiveProfileChanged(oldProfileId = null, newProfileId = profileB) // generation 2: public B
        assertEquals(2L, manager.state.value.generation)
        assertEquals(TunnelPhase.UP, manager.state.value.phase)

        // Revoking permission must not retire the public profile B generation.
        f.environment.localNetworkPermission = granted(enforced = true, granted = false)
        manager.refreshLocalNetworkPermission()
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        assertEquals(listOf(1L), f.runtime.stops)
        requestLease.close()
    }

    @Test
    fun `runtime loss of a local tunnel with permission granted stays TUNNEL_ERROR with backoff`() = runTest {
        val f = Fixture().apply {
            armedProfile(endpoint = "192.168.1.5:51820")
            environment.localNetworkPermission = granted(enforced = true, granted = true)
        }
        val manager = f.manager(backgroundScope)
        val lease = manager.acquireTunnelLease() // generation 1: local, permission granted
        assertEquals(TunnelPhase.UP, manager.state.value.phase)

        manager.onRuntimeLost(1L)

        val state = manager.state.value
        assertEquals(TunnelPhase.ERROR, state.phase)
        assertEquals(VpnFailure.TUNNEL_ERROR.name, state.lastFailureCode)
        assertEquals("Local tunnel stopped unexpectedly", state.lastFailureMessage)
        assertEquals(listOf(1L), f.runtime.stops)

        // Permission is granted, so the normal unexpected-stop backoff applies.
        lease.close()
        val backoff = acquireExpectingFailure(manager)
        assertEquals(VpnFailure.BACKOFF, backoff.failure)
        f.now += 2_000
        val retry = manager.acquireTunnelLease()
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        assertEquals(2L, manager.state.value.generation)
        retry.close()
    }

    @Test
    fun `refreshLocalNetworkPermission while still denied stays ERROR with permission code`() = runTest {
        val f = Fixture().apply {
            armedProfile(endpoint = "192.168.1.5:51820")
            environment.localNetworkPermission = granted(enforced = true, granted = true)
        }
        val manager = f.manager(backgroundScope)
        val lease = manager.acquireTunnelLease()

        f.environment.localNetworkPermission = granted(enforced = true, granted = false)
        manager.refreshLocalNetworkPermission()
        assertEquals(TunnelPhase.ERROR, manager.state.value.phase)
        assertEquals(
            VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED.name,
            manager.state.value.lastFailureCode,
        )
        assertEquals(
            LocalNetworkPolicy.PERMISSION_REQUIRED_MESSAGE,
            manager.state.value.lastFailureMessage,
        )
        val stopsAfterRetire = f.runtime.stops.toList()

        manager.refreshLocalNetworkPermission() // still denied

        assertEquals(TunnelPhase.ERROR, manager.state.value.phase)
        assertEquals(
            VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED.name,
            manager.state.value.lastFailureCode,
        )
        assertEquals(
            LocalNetworkPolicy.PERMISSION_REQUIRED_MESSAGE,
            manager.state.value.lastFailureMessage,
        )
        assertEquals(stopsAfterRetire, f.runtime.stops)
        assertEquals(1, f.runtime.startCalls)
        lease.close()
    }

    @Test
    fun `refreshLocalNetworkPermission while granted clears a permission error to IDLE`() = runTest {
        val f = Fixture().apply {
            armedProfile(endpoint = "192.168.1.5:51820")
            environment.localNetworkPermission = granted(enforced = true, granted = false)
        }
        val manager = f.manager(backgroundScope)

        val blocked = acquireExpectingFailure(manager)
        assertEquals(VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED, blocked.failure)
        assertEquals(TunnelPhase.ERROR, manager.state.value.phase)
        assertEquals(0, f.runtime.startCalls)

        // Still denied: refresh keeps the permission ERROR.
        manager.refreshLocalNetworkPermission()
        assertEquals(TunnelPhase.ERROR, manager.state.value.phase)
        assertEquals(
            VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED.name,
            manager.state.value.lastFailureCode,
        )

        // Granted: refresh clears the permission failure to IDLE without starting anything.
        f.environment.localNetworkPermission = granted(enforced = true, granted = true)
        manager.refreshLocalNetworkPermission()
        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)
        assertNull(manager.state.value.lastFailureCode)
        assertNull(manager.state.value.lastFailureMessage)
        assertEquals(0, f.runtime.startCalls)
    }

    // --- Supersede / control-intent invariants ------------------------------------------------

    /** Starts an acquire whose `runtime.start` is suspended on `startGate` (phase STARTING). */
    private suspend fun TestScope.suspendedStart(
        f: Fixture,
        manager: VpnTunnelManager,
    ): Deferred<Result<KunLease>> {
        f.runtime.startGate = CompletableDeferred()
        val start = async { runCatching { manager.acquireTunnelLease() } }
        runCurrent()
        assertEquals(TunnelPhase.STARTING, manager.state.value.phase)
        assertEquals(1, f.runtime.startCalls)
        return start
    }

    @Test
    fun `disconnect during a slow start cancels it, stops the engine and settles DOWN without publishing UP`() = runTest {
        val f = Fixture().apply { armedProfile() }
        val manager = f.manager(backgroundScope)
        val keepAlive = manager.acquireKeepAliveLease(KunSessionLeaseType.OTHER)
        assertTrue(keepAlive !== KunLease.Noop)
        val start = suspendedStart(f, manager)

        val disconnect = async { manager.disconnect() }
        runCurrent()
        disconnect.await()

        val error = start.await().exceptionOrNull()
        assertTrue(error is VpnRouteException, "expected VpnRouteException, got $error")
        assertEquals(VpnFailure.USER_DISCONNECTED, (error as VpnRouteException).failure)
        assertEquals(TunnelPhase.DOWN, manager.state.value.phase)
        assertTrue(f.prefs.isUserDisconnectedLatched())
        assertEquals(listOf(1L), f.runtime.stops)
        assertTrue(f.runtime.startedGenerations.isEmpty())
        assertTrue(
            f.runtime.notifications.none { it.phase == TunnelPhase.UP },
            "a superseded start must never publish UP: ${f.runtime.notifications.map { it.phase }}",
        )

        // The keep-alive lease was released by the settle: a fresh explicit connect starts a
        // new generation that idle-closes on its own (no leaked lease pinning it open).
        f.runtime.startGate = null
        manager.connect()
        assertEquals(2L, manager.state.value.generation)
        advanceTimeBy(90_000)
        runCurrent()
        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)
        assertEquals(listOf(1L, 2L), f.runtime.stops)
    }

    @Test
    fun `feature disable during a slow start cancels it and settles IDLE with the engine stopped`() = runTest {
        val f = Fixture().apply { armedProfile() }
        val manager = f.manager(backgroundScope)
        val start = suspendedStart(f, manager)

        f.prefs.setEnabled(false)
        val disable = async { manager.onFeatureDisabled() }
        runCurrent()
        disable.await()

        val error = start.await().exceptionOrNull() as VpnRouteException
        assertEquals(VpnFailure.FEATURE_DISABLED, error.failure)
        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)
        assertEquals(listOf(1L), f.runtime.stops)
        assertTrue(f.runtime.startedGenerations.isEmpty())
        assertTrue(f.runtime.notifications.none { it.phase == TunnelPhase.UP })
    }

    @Test
    fun `system vpn block during a slow start cancels it and settles IDLE SYSTEM_VPN_ACTIVE`() = runTest {
        val f = Fixture().apply { armedProfile() }
        val manager = f.manager(backgroundScope)
        val start = suspendedStart(f, manager)

        f.prefs.setSystemVpnPolicy(SystemVpnPolicy.BLOCK_WHEN_VPN_ACTIVE)
        f.environment.systemVpn = true
        val block = async { manager.onSystemVpnChanged(systemVpnActive = true) }
        runCurrent()
        block.await()

        val error = start.await().exceptionOrNull() as VpnRouteException
        assertEquals(VpnFailure.SYSTEM_VPN_ACTIVE, error.failure)
        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)
        assertEquals(VpnFailure.SYSTEM_VPN_ACTIVE.name, manager.state.value.lastFailureCode)
        assertEquals(listOf(1L), f.runtime.stops)
        assertTrue(f.runtime.startedGenerations.isEmpty())
        assertTrue(f.runtime.notifications.none { it.phase == TunnelPhase.UP })
    }

    @Test
    fun `LNP revocation during a slow start cancels it and settles ERROR permission required`() = runTest {
        val f = Fixture().apply {
            armedProfile(endpoint = "192.168.1.5:51820")
            environment.localNetworkPermission = granted(enforced = true, granted = true)
        }
        val manager = f.manager(backgroundScope)
        val start = suspendedStart(f, manager)

        f.environment.localNetworkPermission = granted(enforced = true, granted = false)
        val refresh = async { manager.refreshLocalNetworkPermission() }
        runCurrent()
        refresh.await()

        val error = start.await().exceptionOrNull() as VpnRouteException
        assertEquals(VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED, error.failure)
        assertEquals(TunnelPhase.ERROR, manager.state.value.phase)
        assertEquals(
            VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED.name,
            manager.state.value.lastFailureCode,
        )
        assertEquals(listOf(1L), f.runtime.stops)
        assertTrue(f.runtime.startedGenerations.isEmpty())
        assertTrue(f.runtime.notifications.none { it.phase == TunnelPhase.UP })
    }

    @Test
    fun `profile switch during a pre-STARTING config load still restarts the new profile once`() = runTest {
        val f = Fixture().apply {
            armedProfile("A")
            importProfile("B")
        }
        val oldA = f.prefs.activeProfileId.get()
        val profileB = f.repository.list().first { it.name == "B" }.id
        val loadStarted = CompletableDeferred<Unit>()
        val releaseLoad = CompletableDeferred<Unit>()
        val manager = f.manager(backgroundScope) { profileId, dnsOverride, mtuOverride, providerId ->
            if (profileId == oldA) {
                loadStarted.complete(Unit)
                releaseLoad.await()
            }
            f.repository.loadPreparedConfig(profileId, dnsOverride, mtuOverride, providerId)
        }

        val start = async { runCatching { manager.acquireTunnelLease() } }
        loadStarted.await()
        // The old start is inside the repository load: STARTING/inFlightStart do not exist yet.
        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)
        assertEquals(0, f.runtime.startCalls)

        f.repository.setActive(profileB)
        val switch = async { manager.onActiveProfileChanged(oldProfileId = oldA, newProfileId = profileB) }
        runCurrent()
        releaseLoad.complete(Unit)
        val error = start.await().exceptionOrNull() as VpnRouteException
        assertEquals(VpnFailure.ROUTE_CHANGED, error.failure)
        switch.await()

        // The old generation never published UP, and the new profile was started exactly once.
        assertEquals(listOf(1L, 2L), f.runtime.startedGenerations)
        assertEquals(listOf(1L), f.runtime.stops)
        assertEquals(2L, manager.state.value.generation)
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        assertEquals(profileB, manager.state.value.activeProfileId)
        assertTrue(f.runtime.notifications.none { it.phase == TunnelPhase.UP && it.activeProfileId == oldA })
        assertEquals(2, f.runtime.startCalls)
    }

    @Test
    fun `profile switch during a slow start aborts the old generation and starts the new profile after it stops`() = runTest {
        val f = Fixture().apply {
            armedProfile("A")
            importProfile("B")
        }
        val manager = f.manager(backgroundScope)
        val start = suspendedStart(f, manager) // generation 1, profile A
        val oldA = f.prefs.activeProfileId.get()
        val profileB = f.repository.list().first { it.name == "B" }.id
        f.runtime.startGate = null // the new profile's start runs immediately

        f.repository.setActive(profileB)
        val switch = async { manager.onActiveProfileChanged(oldProfileId = oldA, newProfileId = profileB) }
        runCurrent()
        switch.await()

        val error = start.await().exceptionOrNull() as VpnRouteException
        assertEquals(VpnFailure.ROUTE_CHANGED, error.failure)
        // Old generation never UP and stopped before the new generation started.
        assertEquals(listOf(1L), f.runtime.stops)
        assertEquals(listOf(2L), f.runtime.startedGenerations)
        assertTrue(
            f.runtime.events.indexOf("stop:1") < f.runtime.events.indexOf("start:2"),
            "new generation must start only after the old one stopped: ${f.runtime.events}",
        )
        assertEquals(2L, manager.state.value.generation)
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        assertEquals(profileB, manager.state.value.activeProfileId)
        assertTrue(f.runtime.notifications.none { it.generation == 1L && it.phase == TunnelPhase.UP })
    }

    @Test
    fun `network change during a slow start aborts the old generation and restarts once`() = runTest {
        val f = Fixture().apply { armedProfile() }
        val manager = f.manager(backgroundScope)
        val start = suspendedStart(f, manager)
        f.runtime.startGate = null

        val change = async { manager.onNetworkChanged() }
        runCurrent()
        change.await()

        val error = start.await().exceptionOrNull() as VpnRouteException
        assertEquals(VpnFailure.ROUTE_CHANGED, error.failure)
        assertEquals(listOf(1L), f.runtime.stops)
        assertEquals(listOf(2L), f.runtime.startedGenerations)
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        assertEquals(2L, manager.state.value.generation)
        assertTrue(f.runtime.notifications.none { it.generation == 1L && it.phase == TunnelPhase.UP })
    }

    @Test
    fun `a control op timing out on a non-cooperative start is not dropped and the start later settles DOWN`() = runTest {
        val f = Fixture().apply { armedProfile() }
        f.runtime.startGateIgnoresCancellation = true
        val manager = f.manager(backgroundScope, waitTimeoutMillis = 5_000)
        val start = suspendedStart(f, manager)

        val disconnect = async { manager.disconnect() }
        runCurrent()
        advanceTimeBy(6_000)
        // The control op does not fail with TUNNEL_SWITCHING: the latch/intent are already
        // recorded and will be applied when the start completes.
        disconnect.await()
        assertTrue(f.prefs.isUserDisconnectedLatched())
        assertEquals(TunnelPhase.STARTING, manager.state.value.phase)

        f.runtime.startGate!!.complete(Unit)
        val error = start.await().exceptionOrNull() as VpnRouteException
        assertEquals(VpnFailure.USER_DISCONNECTED, error.failure)
        assertEquals(TunnelPhase.DOWN, manager.state.value.phase)
        assertEquals(listOf(1L), f.runtime.stops)
        assertTrue(f.runtime.notifications.none { it.phase == TunnelPhase.UP })
    }

    @Test
    fun `profile switch timing out on a non-cooperative start never publishes UP and next acquire converges`() = runTest {
        val f = Fixture().apply {
            armedProfile("A")
            importProfile("B")
        }
        f.runtime.startGateIgnoresCancellation = true
        val manager = f.manager(backgroundScope, waitTimeoutMillis = 5_000)
        val start = suspendedStart(f, manager)
        val oldA = f.prefs.activeProfileId.get()
        val profileB = f.repository.list().first { it.name == "B" }.id
        f.repository.setActive(profileB)

        val switch = async { manager.onActiveProfileChanged(oldProfileId = oldA, newProfileId = profileB) }
        runCurrent()
        advanceTimeBy(6_000)
        switch.await() // no TUNNEL_SWITCHING; the switch intent is recorded on the attempt
        assertEquals(TunnelPhase.STARTING, manager.state.value.phase)

        f.runtime.startGate!!.complete(Unit)
        val error = start.await().exceptionOrNull() as VpnRouteException
        assertEquals(VpnFailure.ROUTE_CHANGED, error.failure)
        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)
        assertEquals(listOf(1L), f.runtime.stops)
        assertTrue(f.runtime.notifications.none { it.phase == TunnelPhase.UP })

        // Pref is on B and no old tunnel is live: the next acquire converges on B.
        f.runtime.startGate = null
        f.runtime.startGateIgnoresCancellation = false
        val lease = manager.acquireTunnelLease()
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        assertEquals(2L, manager.state.value.generation)
        assertEquals(profileB, manager.state.value.activeProfileId)
        lease.close()
    }

    @Test
    fun `a live tunnel of another profile is fully retired before a new generation starts`() = runTest {
        val f = Fixture().apply {
            armedProfile("A")
            importProfile("B")
        }
        val manager = f.manager(backgroundScope)
        val oldLease = manager.acquireTunnelLease() // generation 1, profile A
        var handleCancelled = 0
        manager.registerTrackedHandle(1L) { handleCancelled++ }
        val profileB = f.repository.list().first { it.name == "B" }.id

        // Simulate a profile switch that updated the stored active profile but whose manager
        // control call never ran (refused switch): the next request must retire the old live
        // generation, not replace it in place.
        f.repository.setActive(profileB)
        val newLease = manager.acquireTunnelLease()

        assertEquals(listOf(1L), f.runtime.stops)
        assertEquals(1, handleCancelled)
        assertEquals(listOf(1L, 2L), f.runtime.startedGenerations)
        assertTrue(
            f.runtime.events.indexOf("stop:1") < f.runtime.events.indexOf("start:2"),
            "new generation must start only after the old one stopped: ${f.runtime.events}",
        )
        assertEquals(2L, manager.state.value.generation)
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        assertEquals(profileB, manager.state.value.activeProfileId)

        // The stale REQUEST lease was invalidated by the retire: closing it changes nothing and
        // the new generation idle-closes once its own lease closes (no leaked old lease).
        oldLease.close()
        newLease.close()
        advanceTimeBy(90_000)
        runCurrent()
        assertEquals(TunnelPhase.IDLE, manager.state.value.phase)
        assertEquals(listOf(1L, 2L), f.runtime.stops)
    }

    @Test
    fun `a failed profile switch retires the old tunnel and the next acquire converges on the new profile`() = runTest {
        val f = Fixture().apply {
            armedProfile("A")
            importProfile("B")
        }
        val manager = f.manager(backgroundScope)
        val oldLease = manager.acquireTunnelLease() // generation 1, profile A
        var handleCancelled = 0
        manager.registerTrackedHandle(1L) { handleCancelled++ }
        val oldA = f.prefs.activeProfileId.get()
        val profileB = f.repository.list().first { it.name == "B" }.id
        f.repository.setActive(profileB)
        f.runtime.startError = VpnRouteException(VpnFailure.TUNNEL_ERROR, "bind failed")

        val e = expectThrow<VpnRouteException> {
            manager.onActiveProfileChanged(oldProfileId = oldA, newProfileId = profileB)
        }
        assertEquals(VpnFailure.TUNNEL_ERROR, e.failure)

        // The old generation was fully retired before the new start failed: no live tunnel is
        // left serving old A while the stored active profile is B.
        assertEquals(listOf(1L), f.runtime.stops)
        assertEquals(1, handleCancelled)
        assertEquals(TunnelPhase.ERROR, manager.state.value.phase)
        assertEquals(profileB, f.prefs.activeProfileId.get())
        assertEquals(profileB, manager.state.value.activeProfileId)
        assertEquals(2, f.runtime.startCalls)

        // After the failure backoff the next acquire converges on B.
        f.runtime.startError = null
        f.now += 2_000
        val retry = manager.acquireTunnelLease()
        assertEquals(TunnelPhase.UP, manager.state.value.phase)
        assertEquals(3L, manager.state.value.generation)
        assertEquals(profileB, manager.state.value.activeProfileId)
        oldLease.close()
        retry.close()
    }
}
