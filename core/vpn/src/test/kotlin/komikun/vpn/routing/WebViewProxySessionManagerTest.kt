// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.routing

import komikun.network.KunLease
import komikun.network.KunRouteAction
import komikun.network.KunRouteException
import komikun.network.KunRouteInfo
import komikun.vpn.model.VpnFailure
import komikun.vpn.model.VpnRouteException
import komikun.vpn.tunnel.ProxyEndpoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.fail
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Global-only WebView routing: the process-wide proxy override + loopback relay are installed for
 * the whole feature/global-tunneling enabled period, stay bound and fail closed while the tunnel
 * is down (including no profile), and app WebView sessions only hold a lease. Per-session
 * start/stop of the relay/override is gone; only deactivation clears the override and stops the
 * relay. Direct mode is only for global inactive with a confirmed clear.
 */
class WebViewProxySessionManagerTest {

    private class FakeDriver : WebViewProxyDriver {
        var supported: Boolean = true
        var setFailure: Throwable? = null
        var setGate: CompletableDeferred<Unit>? = null
        var setDelayMillis: Long = 0L
        var clearFailure: Throwable? = null
        var clearGate: CompletableDeferred<Unit>? = null
        var clearDelayMillis: Long = 0L
        val setCalls = mutableListOf<Pair<String, Int>>()
        val callOrder = mutableListOf<String>()
        var clearAttempts: Int = 0
        var clearCalls: Int = 0
        var closed: Int = 0
        var activeEndpoint: Pair<String, Int>? = null
        var simulateOverrideLost: Boolean = false

        override fun isSupported(): Boolean = supported

        override suspend fun setProxy(host: String, port: Int) {
            callOrder += "set:$host:$port"
            if (setDelayMillis > 0) delay(setDelayMillis)
            setGate?.await()
            setFailure?.let { throw it }
            setCalls += host to port
            activeEndpoint = host to port
            simulateOverrideLost = false
            callOrder += "set-done:$host:$port"
        }

        override suspend fun clearProxy() {
            clearAttempts++
            callOrder += "clear"
            if (clearDelayMillis > 0) delay(clearDelayMillis)
            clearGate?.await()
            clearFailure?.let { throw it }
            clearCalls++
            activeEndpoint = null
            simulateOverrideLost = false
            callOrder += "clear-done"
        }

        override fun isProxyActive(host: String, port: Int): Boolean =
            activeEndpoint == (host to port) && !simulateOverrideLost

        override fun close() {
            closed++
        }
    }

    private class FakeRelay : WebViewProxyRelay {
        var startFailure: Throwable? = null
        var endpointValue: WebViewRelayEndpoint? = null
        var running: Boolean = false
            private set
        var startCalls: Int = 0
        var stops: Int = 0
        var onStart: (() -> Unit)? = null
        val callOrder = mutableListOf<String>()

        override val endpoint: WebViewRelayEndpoint?
            get() = endpointValue

        override fun start(): WebViewRelayEndpoint {
            startCalls++
            callOrder += "relay-start"
            startFailure?.let { throw it }
            endpointValue?.let { return it }
            val bound = WebViewRelayEndpoint("127.0.0.1", RELAY_PORT)
            endpointValue = bound
            running = true
            onStart?.invoke()
            return bound
        }

        override fun stop() {
            callOrder += "relay-stop"
            if (running || endpointValue != null) {
                stops++
                running = false
                endpointValue = null
            }
        }
    }

    private class FakeDeps : WebViewTunnelDeps {
        var route: KunRouteInfo = KunRouteInfo(KunRouteAction.PROXY, profileId = "p")
        var endpoint: ProxyEndpoint? = endpoint(1)
        var tunnelUp: Boolean = true
        var leaseError: Throwable? = null
        var leaseGate: CompletableDeferred<Unit>? = null
        val leases = mutableListOf<CountingLease>()
        var acquireCalls: Int = 0
        val leaseSourceIds = mutableListOf<Long?>()

        override fun route(sourceId: Long?): KunRouteInfo = route

        override fun endpoint(): ProxyEndpoint? = endpoint

        override fun isTunnelUpForActiveProfile(): Boolean = tunnelUp

        override suspend fun acquireLease(sourceId: Long?): KunLease {
            acquireCalls++
            leaseSourceIds += sourceId
            leaseGate?.await()
            leaseError?.let { throw it }
            return CountingLease().also { leases += it }
        }
    }

    private companion object {
        const val RELAY_PORT = 21000

        fun endpoint(
            portGeneration: Long,
            host: String = "127.0.0.1",
        ) = ProxyEndpoint(
            httpHost = host,
            httpPort = 20000,
            username = "u".repeat(16),
            password = "p".repeat(16),
            portGeneration = portGeneration,
            credentialGeneration = portGeneration,
        )

        suspend fun expectRouteFailure(block: suspend () -> Unit): KunRouteException {
            try {
                block()
            } catch (e: KunRouteException) {
                return e
            }
            fail("expected KunRouteException")
        }
    }

    private fun kotlinx.coroutines.test.TestScope.manager(
        driver: FakeDriver,
        deps: FakeDeps,
        relay: FakeRelay = FakeRelay(),
        timeoutMillis: Long = 5_000L,
        busyWaitMillis: Long = 0L,
    ) = WebViewProxySessionManager(driver, deps, relay, this, timeoutMillis, busyWaitMillis)

    // --- Global mode lifecycle ---------------------------------------------------------

    @Test
    fun `global mode applies the override and binds the relay without any app session or tunnel`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps().apply {
            tunnelUp = false
            route = KunRouteInfo(KunRouteAction.FAIL, failureCode = VpnFailure.NO_ACTIVE_PROFILE.name)
        }
        val relay = FakeRelay()
        val manager = manager(driver, deps, relay)

        manager.setGlobalMode(true)

        assertEquals(1, relay.startCalls)
        assertTrue(relay.running)
        assertEquals(listOf("127.0.0.1" to RELAY_PORT), driver.setCalls)
        assertEquals(0, deps.acquireCalls)
        assertTrue(deps.leases.isEmpty())
        // A second activation re-verifies instead of re-applying/restarting.
        manager.setGlobalMode(true)
        assertEquals(1, relay.startCalls)
        assertEquals(1, driver.setCalls.size)
    }

    @Test
    fun `global override and relay survive tunnel stop, no profile and last app session close`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps()
        val relay = FakeRelay()
        val manager = manager(driver, deps, relay)
        manager.setGlobalMode(true)

        val session = manager.acquire(null)
        assertTrue(session.usesProxy)
        assertTrue(session.isValid)
        assertEquals(1, deps.acquireCalls)
        assertEquals(listOf<Long?>(null), deps.leaseSourceIds)

        session.close()
        assertEquals(1, deps.leases.single().closes.get())
        assertFalse(session.isValid)
        // Closing the last app session releases only the lease; global relay/override persist.
        assertTrue(relay.running)
        assertEquals(0, driver.clearCalls)
        assertEquals(0, relay.stops)
        advanceUntilIdle()
        assertEquals(0, driver.clearAttempts)

        // Tunnel down / no active profile does not clear or stop global mode either.
        deps.tunnelUp = false
        deps.route = KunRouteInfo(KunRouteAction.FAIL, failureCode = VpnFailure.NO_ACTIVE_PROFILE.name)
        assertTrue(relay.running)
        assertEquals(0, driver.clearAttempts)
        assertEquals(0, relay.stops)
    }

    @Test
    fun `relay fails closed with 502 while the tunnel is down for both app and extension WebViews`() = runTest {
        val driver = FakeDriver()
        val relay = komikun.vpn.relay.LoopbackHttpRelay(
            endpointProvider = { endpoint(1) },
            tunnelAvailable = { false },
        )
        val deps = FakeDeps()
        val manager = WebViewProxySessionManager(driver, deps, relay, this)
        manager.setGlobalMode(true)

        val bound = relay.endpoint
        assertTrue(bound != null)
        // No app session/lease was acquired: an unmanaged (extension-created) WebView reaches the
        // globally bound relay directly and gets a fail-closed 502, never a direct fallback.
        assertEquals(0, deps.acquireCalls)
        val response = Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", bound!!.port), 1_000)
            socket.soTimeout = 2_000
            socket.getOutputStream().write(
                "CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\n".toByteArray(),
            )
            socket.getOutputStream().flush()
            val buffer = ByteArray(64)
            val read = socket.getInputStream().read(buffer)
            String(buffer, 0, read.coerceAtLeast(0))
        }
        assertTrue(response.startsWith("HTTP/1.1 502"), "expected fail-closed 502, got: $response")

        manager.close()
        assertNull(relay.endpoint)
    }

    @Test
    fun `disabling global mode confirms the clear and stops the relay before returning`() = runTest {
        val driver = FakeDriver()
        val relay = FakeRelay()
        val manager = manager(driver, FakeDeps(), relay)
        manager.setGlobalMode(true)
        assertTrue(relay.running)

        val clearGate = CompletableDeferred<Unit>()
        driver.clearGate = clearGate
        val disable = async { manager.setGlobalMode(false) }
        runCurrent()
        // The disable waits for the confirmed clear instead of returning early.
        assertTrue(disable.isActive)
        assertEquals(1, driver.clearAttempts)
        assertTrue(relay.running)

        driver.clearGate = null
        clearGate.complete(Unit)
        advanceUntilIdle()
        disable.await()
        assertEquals(1, driver.clearCalls)
        assertFalse(relay.running)
        assertEquals(1, relay.stops)
    }

    @Test
    fun `disable with an unconfirmed clear blocks direct WebViews until a later clear succeeds`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps()
        val relay = FakeRelay()
        val manager = manager(driver, deps, relay)
        manager.setGlobalMode(true)

        driver.clearFailure = WebViewProxyDriverException("clear failed")
        manager.setGlobalMode(false)
        assertFalse(relay.running)
        assertEquals(1, driver.clearAttempts)

        deps.route = KunRouteInfo(KunRouteAction.DIRECT)
        val blocked = expectRouteFailure { manager.acquire(null) }
        assertEquals(VpnFailure.WEBVIEW_PROXY_FAILED.name, blocked.code)
        assertEquals(2, driver.clearAttempts)

        driver.clearFailure = null
        val direct = manager.acquire(null)
        assertFalse(direct.usesProxy)
        assertTrue(direct.isValid)
        assertEquals(3, driver.clearAttempts)
        assertEquals(1, driver.clearCalls)
        direct.close()
    }

    @Test
    fun `apply failure stays fail-closed and does not allow direct until a confirmed clear`() = runTest {
        val driver = FakeDriver().apply {
            setFailure = WebViewProxyDriverException("rejected override")
        }
        val deps = FakeDeps()
        val relay = FakeRelay()
        val manager = manager(driver, deps, relay)

        manager.setGlobalMode(true)
        assertFalse(relay.running)
        assertTrue(driver.setCalls.isEmpty())

        val blocked = expectRouteFailure { manager.acquire(null) }
        assertEquals(VpnFailure.WEBVIEW_PROXY_FAILED.name, blocked.code)
        assertEquals(1, deps.leases.single().closes.get())

        // Even if the route says direct while the override state is uncertain, acquire drives a
        // confirmed clear first; a failing clear keeps it blocked.
        deps.route = KunRouteInfo(KunRouteAction.DIRECT)
        driver.clearFailure = WebViewProxyDriverException("clear failed")
        val clearBlocked = expectRouteFailure { manager.acquire(null) }
        assertEquals(VpnFailure.WEBVIEW_PROXY_FAILED.name, clearBlocked.code)

        driver.clearFailure = null
        driver.setFailure = null
        val direct = manager.acquire(null)
        assertFalse(direct.usesProxy)
        direct.close()
    }

    @Test
    fun `unsupported WebView proxy override fails closed without a lease`() = runTest {
        val driver = FakeDriver().apply { supported = false }
        val deps = FakeDeps()
        val relay = FakeRelay()
        val manager = manager(driver, deps, relay)

        manager.setGlobalMode(true)
        assertFalse(relay.running)

        val error = expectRouteFailure { manager.acquire(null) }
        assertEquals(VpnFailure.WEBVIEW_PROXY_UNAVAILABLE.name, error.code)
        assertEquals("WebView proxy override is not supported on this WebView version", error.message)
        assertEquals(0, deps.acquireCalls)
        assertTrue(driver.setCalls.isEmpty())
    }

    @Test
    fun `clear failure then relay start failure preserves clear-required so disable confirms the clear`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps()
        val relay = FakeRelay()
        val manager = manager(driver, deps, relay)
        manager.setGlobalMode(true)
        assertEquals(WebViewGlobalModeStatus.ACTIVE, manager.globalModeStatus)
        assertTrue(relay.running)

        // A failing disable clear keeps the override uncertain (fail-closed).
        driver.clearFailure = WebViewProxyDriverException("clear failed")
        manager.setGlobalMode(false)
        assertEquals(WebViewGlobalModeStatus.FAILED, manager.globalModeStatus)
        assertEquals(1, driver.clearAttempts)
        assertFalse(relay.running)
        assertTrue(driver.activeEndpoint != null, "the platform override may still be installed")

        // Re-enabling while the relay cannot start must not erase the clear-required state.
        relay.startFailure = IllegalStateException("bind failed")
        manager.setGlobalMode(true)
        assertEquals(WebViewGlobalModeStatus.FAILED, manager.globalModeStatus)
        assertFalse(relay.running)
        assertTrue(driver.activeEndpoint != null)

        // A later disable must attempt and confirm the clear before direct can open.
        relay.startFailure = null
        driver.clearFailure = null
        manager.setGlobalMode(false)
        assertEquals(WebViewGlobalModeStatus.INACTIVE, manager.globalModeStatus)
        assertEquals(2, driver.clearAttempts)
        assertEquals(1, driver.clearCalls)
        assertNull(driver.activeEndpoint)

        deps.route = KunRouteInfo(KunRouteAction.DIRECT)
        val direct = manager.acquire(null)
        assertFalse(direct.usesProxy)
        assertTrue(direct.isValid)
        direct.close()
    }

    @Test
    fun `unsupported flip while active preserves clear-required so disable clears before direct`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps()
        val relay = FakeRelay()
        val manager = manager(driver, deps, relay)
        manager.setGlobalMode(true)
        assertEquals(WebViewGlobalModeStatus.ACTIVE, manager.globalModeStatus)
        assertTrue(driver.activeEndpoint != null)

        // The engine loses PROXY_OVERRIDE support while an override is active: the clear-required
        // state must survive (a stale platform override may remain installed).
        driver.supported = false
        manager.setGlobalMode(true)
        assertEquals(WebViewGlobalModeStatus.FAILED, manager.globalModeStatus)
        assertFalse(relay.running)

        // Once supported again, disable must still perform a confirmed clear (not skip it).
        driver.supported = true
        manager.setGlobalMode(false)
        assertEquals(WebViewGlobalModeStatus.INACTIVE, manager.globalModeStatus)
        assertEquals(1, driver.clearAttempts)
        assertEquals(1, driver.clearCalls)
        assertNull(driver.activeEndpoint)

        deps.route = KunRouteInfo(KunRouteAction.DIRECT)
        val direct = manager.acquire(null)
        assertTrue(direct.isValid)
        direct.close()

        // While the engine is unsupported and the global state is failed, direct is refused
        // (a clear cannot be confirmed).
        manager.setGlobalMode(true)
        driver.supported = false
        manager.setGlobalMode(true)
        val blocked = expectRouteFailure { manager.acquire(null) }
        assertEquals(VpnFailure.WEBVIEW_PROXY_FAILED.name, blocked.code)
    }

    @Test
    fun `relay start failure fails closed and releases the lease`() = runTest {
        val driver = FakeDriver()
        val relay = FakeRelay().apply { startFailure = IllegalStateException("bind failed") }
        val deps = FakeDeps()
        val manager = manager(driver, deps, relay)

        manager.setGlobalMode(true)
        assertFalse(relay.running)

        val error = expectRouteFailure { manager.acquire(null) }
        assertEquals(VpnFailure.WEBVIEW_PROXY_FAILED.name, error.code)
        assertEquals(1, deps.leases.single().closes.get())
        assertTrue(driver.setCalls.isEmpty())
    }

    @Test
    fun `apply timeout fails closed and releases the lease`() = runTest {
        val driver = FakeDriver().apply { setGate = CompletableDeferred() }
        val deps = FakeDeps()
        val manager = manager(driver, deps, timeoutMillis = 100L)

        val activation = async { manager.setGlobalMode(true) }
        advanceTimeBy(150L)
        activation.await()
        assertEquals(0, driver.setCalls.size)

        val error = expectRouteFailure { manager.acquire(null) }
        assertEquals(VpnFailure.WEBVIEW_PROXY_FAILED.name, error.code)
        assertEquals(1, deps.leases.single().closes.get())
    }

    @Test
    fun `stale override is detected and re-applied by global mode or the next acquire`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps()
        val relay = FakeRelay()
        val manager = manager(driver, deps, relay)
        manager.setGlobalMode(true)
        assertEquals(1, driver.setCalls.size)

        driver.simulateOverrideLost = true
        manager.setGlobalMode(true)
        assertEquals(2, driver.setCalls.size)
        assertTrue(relay.running)

        driver.simulateOverrideLost = true
        val session = manager.acquire(null)
        assertTrue(session.usesProxy)
        assertEquals(3, driver.setCalls.size)
        session.close()
    }

    // --- App WebView sessions under global mode ---------------------------------------

    @Test
    fun `proxy session holds a lease until close and validates against route tunnel endpoint and global readiness`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps()
        val manager = manager(driver, deps, FakeRelay())
        manager.setGlobalMode(true)
        val session = manager.acquire(null)
        assertTrue(session.isValid)

        deps.tunnelUp = false
        assertFalse(session.isValid)
        deps.tunnelUp = true
        assertTrue(session.isValid)

        deps.endpoint = endpoint(2)
        assertFalse(session.isValid)
        deps.endpoint = endpoint(1)
        assertTrue(session.isValid)

        deps.route = KunRouteInfo(KunRouteAction.DIRECT)
        assertFalse(session.isValid)
        deps.route = KunRouteInfo(KunRouteAction.PROXY, profileId = "p")
        assertTrue(session.isValid)

        // Losing the platform override invalidates the session (fail closed).
        driver.simulateOverrideLost = true
        assertFalse(session.isValid)
        driver.simulateOverrideLost = false

        session.close()
        assertFalse(session.isValid)
        assertEquals(1, deps.leases.single().closes.get())
    }

    @Test
    fun `multiple app proxy sessions share the global override and each releases only its own lease`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps()
        val relay = FakeRelay()
        val manager = manager(driver, deps, relay)
        manager.setGlobalMode(true)

        val first = manager.acquire(1L)
        val second = manager.acquire(2L)
        assertEquals(1, driver.setCalls.size)
        assertEquals(1, relay.startCalls)
        assertEquals(2, deps.leases.size)

        first.close()
        advanceUntilIdle()
        assertTrue(relay.running)
        assertEquals(0, driver.clearAttempts)
        assertTrue(second.isValid)

        second.close()
        advanceUntilIdle()
        assertTrue(relay.running)
        assertEquals(0, driver.clearAttempts)
        assertEquals(1, deps.leases[0].closes.get())
        assertEquals(1, deps.leases[1].closes.get())
    }

    @Test
    fun `FAIL route throws its own failure without lease or driver calls`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps().apply {
            route = KunRouteInfo(
                action = KunRouteAction.FAIL,
                failureCode = VpnFailure.NO_ACTIVE_PROFILE.name,
                failureMessage = "no profile",
            )
        }
        val manager = manager(driver, deps)

        val error = expectRouteFailure { manager.acquire(null) }
        assertEquals(VpnFailure.NO_ACTIVE_PROFILE.name, error.code)
        assertEquals("no profile", error.message)
        assertEquals(0, deps.acquireCalls)
        assertTrue(driver.setCalls.isEmpty())
    }

    @Test
    fun `lease acquisition failure leaves no proxy state`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps().apply {
            leaseError = VpnRouteException(VpnFailure.NO_ACTIVE_PROFILE, "no profile")
        }
        val manager = manager(driver, deps)

        val error = expectRouteFailure { manager.acquire(null) }
        assertEquals(VpnFailure.NO_ACTIVE_PROFILE.name, error.code)
        assertEquals("no profile", error.message)
        assertEquals(1, deps.acquireCalls)
        assertTrue(driver.setCalls.isEmpty())
        assertTrue(deps.leases.isEmpty())
    }

    @Test
    fun `lease acquisition preserving KunRouteException keeps its typed failure code`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps().apply {
            leaseError = KunRouteException("Tunnel is backing off", VpnFailure.BACKOFF.name)
        }
        val manager = manager(driver, deps)

        val error = expectRouteFailure { manager.acquire(null) }
        assertEquals(VpnFailure.BACKOFF.name, error.code)
        assertEquals("Tunnel is backing off", error.message)
        assertEquals(1, deps.acquireCalls)
        assertTrue(driver.setCalls.isEmpty())
        assertTrue(deps.leases.isEmpty())
    }

    @Test
    fun `route flipping during lease acquisition releases the lease and fails closed`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps().apply { leaseGate = CompletableDeferred() }
        val manager = manager(driver, deps)

        val deferred = async {
            try {
                Result.success(manager.acquire(null))
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }
        runCurrent()
        deps.route = KunRouteInfo(KunRouteAction.DIRECT)
        deps.leaseGate!!.complete(Unit)

        val failure = deferred.await().exceptionOrNull()
        assertTrue(failure is KunRouteException)
        assertEquals(VpnFailure.ROUTE_CHANGED.name, (failure as KunRouteException).code)
        assertEquals(1, deps.leases.single().closes.get())
        assertTrue(driver.setCalls.isEmpty())
    }

    @Test
    fun `invalid or missing loopback endpoint fails closed and releases the lease`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps().apply { endpoint = endpoint(1, host = "0.0.0.0") }
        val manager = manager(driver, deps, FakeRelay())
        manager.setGlobalMode(true)

        val invalid = expectRouteFailure { manager.acquire(null) }
        assertEquals(VpnFailure.WEBVIEW_PROXY_UNAVAILABLE.name, invalid.code)
        assertEquals(1, deps.leases[0].closes.get())

        deps.endpoint = null
        val missing = expectRouteFailure { manager.acquire(null) }
        assertEquals(VpnFailure.WEBVIEW_PROXY_UNAVAILABLE.name, missing.code)
        assertEquals(1, deps.leases[1].closes.get())
    }

    @Test
    fun `tunnel not up at acquire fails closed without leaking a lease`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps().apply { tunnelUp = false }
        val manager = manager(driver, deps, FakeRelay())
        manager.setGlobalMode(true)

        val error = expectRouteFailure { manager.acquire(null) }
        assertEquals(VpnFailure.WEBVIEW_PROXY_UNAVAILABLE.name, error.code)
        assertEquals(1, deps.leases.single().closes.get())
    }

    @Test
    fun `cancellation during global apply records the conservative clear-required state`() = runTest {
        val driver = FakeDriver().apply { setGate = CompletableDeferred() }
        val deps = FakeDeps()
        val relay = FakeRelay()
        val manager = manager(driver, deps, relay)

        val job = launch {
            try {
                manager.setGlobalMode(true)
            } catch (_: CancellationException) {
            }
        }
        runCurrent()
        assertTrue(relay.running)
        job.cancelAndJoin()
        assertFalse(relay.running)

        // The uncertain override state requires a confirmed clear before direct opens: a failing
        // clear stays blocked, then a successful clear allows direct.
        deps.route = KunRouteInfo(KunRouteAction.DIRECT)
        driver.clearFailure = WebViewProxyDriverException("clear failed")
        val blocked = expectRouteFailure { manager.acquire(null) }
        assertEquals(VpnFailure.WEBVIEW_PROXY_FAILED.name, blocked.code)
        assertEquals(1, driver.clearAttempts)

        driver.clearFailure = null
        val direct = manager.acquire(null)
        assertFalse(direct.usesProxy)
        assertEquals(2, driver.clearAttempts)
        assertEquals(1, driver.clearCalls)
        direct.close()
    }

    // --- Direct mode (global inactive) and transition conflicts ------------------------

    @Test
    fun `direct route opens a proxy-free session without lease or driver calls when global mode is inactive`() = runTest {
        val driver = FakeDriver().apply { supported = false }
        val deps = FakeDeps().apply { route = KunRouteInfo(KunRouteAction.DIRECT) }
        val manager = manager(driver, deps)

        val session = manager.acquire(null)
        assertFalse(session.usesProxy)
        assertTrue(session.isValid)
        assertEquals(0, deps.acquireCalls)
        assertTrue(driver.setCalls.isEmpty())
        session.close()
        session.close()
        assertFalse(session.isValid)
        advanceUntilIdle()
        assertEquals(0, driver.clearAttempts)
    }

    @Test
    fun `direct acquire drives a confirmed clear when the override is active or uncertain`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps()
        val relay = FakeRelay()
        val manager = manager(driver, deps, relay)
        manager.setGlobalMode(true)
        assertTrue(relay.running)

        // The route now resolves direct (global mode off) while the manager still has the
        // override active: opening a direct session requires a confirmed clear first.
        deps.route = KunRouteInfo(KunRouteAction.DIRECT)
        driver.clearFailure = WebViewProxyDriverException("clear failed")
        val blocked = expectRouteFailure { manager.acquire(null) }
        assertEquals(VpnFailure.WEBVIEW_PROXY_FAILED.name, blocked.code)
        assertEquals(1, driver.clearAttempts)

        driver.clearFailure = null
        val direct = manager.acquire(null)
        assertFalse(direct.usesProxy)
        assertTrue(direct.isValid)
        assertEquals(1, driver.clearCalls)
        assertFalse(relay.running)
        // A direct session is invalid if global mode becomes active again.
        manager.setGlobalMode(true)
        assertFalse(direct.isValid)
        direct.close()
    }

    @Test
    fun `proxy session conflicts with an active direct session and vice versa with typed WEBVIEW_BUSY`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps().apply { route = KunRouteInfo(KunRouteAction.DIRECT) }
        val manager = manager(driver, deps)
        val direct = manager.acquire(null)

        deps.route = KunRouteInfo(KunRouteAction.PROXY, profileId = "p")
        val proxyWhileDirect = expectRouteFailure { manager.acquire(null) }
        assertEquals(VpnFailure.WEBVIEW_BUSY.name, proxyWhileDirect.code)
        assertEquals("Close the direct WebView before opening a tunneled one", proxyWhileDirect.message)
        assertEquals(0, deps.acquireCalls)

        direct.close()
        val proxy = manager.acquire(null)
        assertTrue(proxy.usesProxy)

        deps.route = KunRouteInfo(KunRouteAction.DIRECT)
        val directWhileProxy = expectRouteFailure { manager.acquire(null) }
        assertEquals(VpnFailure.WEBVIEW_BUSY.name, directWhileProxy.code)
        assertEquals("Close the tunneled WebView before opening a direct one", directWhileProxy.message)
        proxy.close()
    }

    @Test
    fun `hidden direct challenge waits for a short-lived proxy session to close then acquires`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps()
        val relay = FakeRelay()
        val manager = manager(driver, deps, relay, busyWaitMillis = 1_000L)
        manager.setGlobalMode(true)
        val proxy = manager.acquire(1L)
        assertTrue(proxy.usesProxy)

        deps.route = KunRouteInfo(KunRouteAction.DIRECT)
        val waiting = async { runCatching { manager.acquire(null) } }
        runCurrent()
        assertTrue(waiting.isActive)
        assertEquals(0, driver.clearAttempts)

        proxy.close()
        advanceUntilIdle()
        val direct = waiting.await().getOrThrow()
        assertFalse(direct.usesProxy)
        assertFalse(relay.running)
        assertEquals(1, driver.clearCalls)
        direct.close()
    }

    // --- Close / teardown --------------------------------------------------------------

    @Test
    fun `manager close closes active sessions, clears the override, stops the relay and is idempotent`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps()
        val relay = FakeRelay()
        val manager = manager(driver, deps, relay)
        manager.setGlobalMode(true)
        val first = manager.acquire(null)
        val second = manager.acquire(null)
        assertTrue(first.isValid)
        assertTrue(relay.running)

        manager.close()
        manager.close()

        assertEquals(1, deps.leases[0].closes.get())
        assertEquals(1, deps.leases[1].closes.get())
        assertFalse(first.isValid)
        assertFalse(second.isValid)
        assertFalse(relay.running)
        assertEquals(1, relay.stops)
        assertEquals(1, driver.clearCalls)

        val error = expectRouteFailure { manager.acquire(null) }
        assertEquals(VpnFailure.WEBVIEW_PROXY_FAILED.name, error.code)
    }

    @Test
    fun `real loopback relay endpoint is what the driver receives and stays bound until deactivation`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps()
        val relay = komikun.vpn.relay.LoopbackHttpRelay(
            endpointProvider = { deps.endpoint },
            tunnelAvailable = { deps.tunnelUp },
        )
        val manager = WebViewProxySessionManager(driver, deps, relay, this)
        manager.setGlobalMode(true)

        val relayEndpoint = relay.endpoint
        assertTrue(relayEndpoint != null)
        assertEquals("127.0.0.1", relayEndpoint!!.host)
        assertEquals(relayEndpoint.port, driver.setCalls.single().second)
        assertEquals(relayEndpoint.host, driver.setCalls.single().first)
        assertTrue(driver.setCalls.single().second in 1024..65535)

        val session = manager.acquire(null)
        session.close()
        // The relay stays bound after the last app session closes.
        assertEquals(relayEndpoint, relay.endpoint)
        // Deactivation stops it.
        manager.setGlobalMode(false)
        assertNull(relay.endpoint)
        org.junit.jupiter.api.assertThrows<java.io.IOException> {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", relayEndpoint.port), 500)
            }
        }
        assertEquals(1, driver.clearCalls)
    }

    @Test
    fun `manager close racing an acquire suspended in lease acquisition fails and cleans up`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps().apply { leaseGate = CompletableDeferred() }
        val relay = FakeRelay()
        val manager = manager(driver, deps, relay)

        val acquireDeferred = async { runCatching { manager.acquire(null) } }
        runCurrent()
        assertEquals(1, deps.acquireCalls)
        assertEquals(0, relay.startCalls)

        val closeDeferred = async { manager.close() }
        runCurrent()

        deps.leaseGate!!.complete(Unit)
        advanceUntilIdle()

        val failure = acquireDeferred.await().exceptionOrNull()
        assertTrue(failure is KunRouteException)
        assertEquals(VpnFailure.WEBVIEW_PROXY_FAILED.name, (failure as KunRouteException).code)
        closeDeferred.await()

        assertEquals(1, deps.leases.size)
        assertEquals(1, deps.leases.single().closes.get())
        assertEquals(0, relay.startCalls)
        assertFalse(relay.running)
        assertTrue(driver.setCalls.isEmpty())
    }

    @Test
    fun `manager close racing an acquire suspended in apply fails and leaves no override or relay`() = runTest {
        val driver = FakeDriver().apply { setGate = CompletableDeferred() }
        val deps = FakeDeps()
        val relay = FakeRelay()
        val manager = manager(driver, deps, relay)

        val acquireDeferred = async { runCatching { manager.acquire(null) } }
        runCurrent()
        // Ensure global mode was requested so the first acquire is suspended in apply.
        assertTrue(relay.running)
        assertEquals(1, deps.leases.size)

        val closeDeferred = async { manager.close() }
        runCurrent()

        driver.setGate!!.complete(Unit)
        advanceUntilIdle()

        val failure = acquireDeferred.await().exceptionOrNull()
        assertTrue(failure is KunRouteException)
        assertEquals(VpnFailure.WEBVIEW_PROXY_FAILED.name, (failure as KunRouteException).code)
        closeDeferred.await()

        assertEquals(1, deps.leases.single().closes.get())
        assertFalse(relay.running)
        assertEquals(1, driver.setCalls.size)
        assertEquals(1, driver.clearCalls)
    }

    @Test
    fun `manager close transfers nothing on app session close and does not stop global relay`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps()
        val relay = FakeRelay()
        val manager = manager(driver, deps, relay)
        manager.setGlobalMode(true)
        val session = manager.acquire(null)
        session.close()
        advanceUntilIdle()
        assertTrue(relay.running)
        assertEquals(0, relay.stops)
        assertEquals(0, driver.clearCalls)
        manager.close()
        assertFalse(relay.running)
        assertEquals(1, relay.stops)
        assertEquals(1, driver.clearCalls)
    }
}
