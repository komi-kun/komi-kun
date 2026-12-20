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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.fail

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

        override fun isSupported(): Boolean = supported

        override suspend fun setProxy(host: String, port: Int) {
            callOrder += "set:$host:$port"
            if (setDelayMillis > 0) delay(setDelayMillis)
            setGate?.await()
            setFailure?.let { throw it }
            setCalls += host to port
            callOrder += "set-done:$host:$port"
        }

        override suspend fun clearProxy() {
            clearAttempts++
            callOrder += "clear"
            if (clearDelayMillis > 0) delay(clearDelayMillis)
            clearGate?.await()
            clearFailure?.let { throw it }
            clearCalls++
            callOrder += "clear-done"
        }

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

        override fun route(sourceId: Long?): KunRouteInfo = route

        override fun endpoint(): ProxyEndpoint? = endpoint

        override fun isTunnelUpForActiveProfile(): Boolean = tunnelUp

        override suspend fun acquireLease(sourceId: Long?): KunLease {
            acquireCalls++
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

    private fun TestScope.manager(
        driver: FakeDriver,
        deps: FakeDeps,
        relay: FakeRelay = FakeRelay(),
        timeoutMillis: Long = 5_000L,
    ) = WebViewProxySessionManager(driver, deps, relay, this, timeoutMillis)

    @Test
    fun `direct route opens a proxy-free session without lease or driver calls`() = runTest {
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
    fun `proxy route starts the relay applies the relay endpoint and holds a lease until close`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps()
        val relay = FakeRelay()
        val manager = manager(driver, deps, relay)

        val session = manager.acquire(null)

        assertTrue(session.usesProxy)
        assertTrue(session.isValid)
        assertEquals(1, deps.acquireCalls)
        assertEquals(1, relay.startCalls)
        assertTrue(relay.running)
        assertEquals(listOf("127.0.0.1" to RELAY_PORT), driver.setCalls)
        assertEquals(1, deps.leases.size)
        session.close()
        assertEquals(1, deps.leases.single().closes.get())
        assertFalse(session.isValid)
        // The relay closes synchronously with the last session; the override clear follows.
        assertFalse(relay.running)
        assertEquals(1, relay.stops)
        assertEquals(0, driver.clearCalls)
        advanceUntilIdle()
        assertEquals(1, driver.clearCalls)
    }

    @Test
    fun `multiple proxy sessions share one override and clear it only after the last closes`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps()
        val relay = FakeRelay()
        val manager = manager(driver, deps, relay)

        val first = manager.acquire(1L)
        val second = manager.acquire(2L)
        assertEquals(1, driver.setCalls.size)
        assertEquals(1, relay.startCalls)
        assertEquals(2, deps.leases.size)

        first.close()
        advanceUntilIdle()
        assertEquals(0, driver.clearAttempts)
        assertTrue(relay.running)
        assertTrue(second.isValid)

        second.close()
        assertFalse(relay.running)
        assertEquals(1, relay.stops)
        advanceUntilIdle()
        assertEquals(1, driver.clearCalls)
        assertEquals(1, deps.leases[0].closes.get())
        assertEquals(1, deps.leases[1].closes.get())
    }

    @Test
    fun `direct conflicts with an active proxy session`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps()
        val manager = manager(driver, deps)
        val proxy = manager.acquire(null)

        deps.route = KunRouteInfo(KunRouteAction.DIRECT)
        val error = expectRouteFailure { manager.acquire(null) }
        assertEquals(VpnFailure.WEBVIEW_BUSY.name, error.code)
        assertEquals("Close the tunneled WebView before opening a direct one", error.message)

        proxy.close()
        val direct = manager.acquire(null)
        assertFalse(direct.usesProxy)
        assertEquals(1, driver.clearCalls)
        direct.close()
    }

    @Test
    fun `proxy conflicts with an active direct session`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps().apply { route = KunRouteInfo(KunRouteAction.DIRECT) }
        val manager = manager(driver, deps)
        val direct = manager.acquire(null)

        deps.route = KunRouteInfo(KunRouteAction.PROXY, profileId = "p")
        val error = expectRouteFailure { manager.acquire(null) }
        assertEquals(VpnFailure.WEBVIEW_BUSY.name, error.code)
        assertEquals("Close the direct WebView before opening a tunneled one", error.message)
        assertEquals(0, deps.acquireCalls)
        assertTrue(driver.setCalls.isEmpty())

        direct.close()
        val proxy = manager.acquire(null)
        assertTrue(proxy.usesProxy)
        proxy.close()
        advanceUntilIdle()
    }

    @Test
    fun `unsupported WebView proxy override fails closed without a lease`() = runTest {
        val driver = FakeDriver().apply { supported = false }
        val deps = FakeDeps()
        val manager = manager(driver, deps)

        val error = expectRouteFailure { manager.acquire(null) }

        assertEquals(VpnFailure.WEBVIEW_PROXY_UNAVAILABLE.name, error.code)
        assertEquals("WebView proxy override is not supported on this WebView version", error.message)
        assertEquals(0, deps.acquireCalls)
        assertTrue(driver.setCalls.isEmpty())
    }

    @Test
    fun `apply failure releases the lease and fails closed`() = runTest {
        val driver = FakeDriver().apply {
            setFailure = WebViewProxyDriverException("rejected override")
        }
        val deps = FakeDeps()
        val manager = manager(driver, deps)

        val error = expectRouteFailure { manager.acquire(null) }

        assertEquals(VpnFailure.WEBVIEW_PROXY_FAILED.name, error.code)
        assertEquals(1, deps.acquireCalls)
        assertEquals(1, deps.leases.single().closes.get())
        assertTrue(driver.setCalls.isEmpty())

        // The uncertain override state requires a confirmed clear before a direct session opens.
        deps.route = KunRouteInfo(KunRouteAction.DIRECT)
        val direct = manager.acquire(null)
        assertFalse(direct.usesProxy)
        assertEquals(1, driver.clearCalls)
        direct.close()
    }

    @Test
    fun `apply timeout releases the lease and fails closed`() = runTest {
        val driver = FakeDriver().apply {
            setGate = CompletableDeferred()
        }
        val deps = FakeDeps()
        val manager = manager(driver, deps, timeoutMillis = 100L)

        val error = expectRouteFailure { manager.acquire(null) }

        assertEquals(VpnFailure.WEBVIEW_PROXY_FAILED.name, error.code)
        assertEquals(1, deps.leases.single().closes.get())
        assertTrue(driver.setCalls.isEmpty())
    }

    @Test
    fun `cancellation during apply leaves conservative clear-required state`() = runTest {
        val driver = FakeDriver().apply { setGate = CompletableDeferred() }
        val deps = FakeDeps()
        val relay = FakeRelay()
        val manager = manager(driver, deps, relay)

        val job = launch {
            try {
                manager.acquire(null)
            } catch (_: CancellationException) {
            }
        }
        runCurrent()
        assertTrue(driver.callOrder.contains("set:127.0.0.1:$RELAY_PORT"))
        assertTrue(relay.running)
        job.cancelAndJoin()

        // The lease was released on the cancelled acquire; the relay is stopped fail-closed.
        assertEquals(1, deps.leases.single().closes.get())
        assertFalse(relay.running)

        // The uncertain override state requires a confirmed clear; a failing clear stays blocked.
        deps.route = KunRouteInfo(KunRouteAction.DIRECT)
        driver.clearFailure = WebViewProxyDriverException("clear failed")
        val error = expectRouteFailure { manager.acquire(null) }
        assertEquals(VpnFailure.WEBVIEW_PROXY_FAILED.name, error.code)
        assertEquals(1, driver.clearAttempts)
        assertFalse(relay.running)

        driver.clearFailure = null
        val direct = manager.acquire(null)
        assertFalse(direct.usesProxy)
        assertEquals(2, driver.clearAttempts)
        direct.close()
    }

    @Test
    fun `cancellation during clear keeps blocking state until a confirmed clear`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps()
        val relay = FakeRelay()
        val cleanupScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val manager = WebViewProxySessionManager(driver, deps, relay, cleanupScope, timeoutMillis = 5_000L)
        val proxy = manager.acquire(null)

        val clearGate = CompletableDeferred<Unit>()
        driver.clearGate = clearGate
        proxy.close()
        runCurrent()
        assertEquals(1, driver.clearAttempts)
        assertFalse(relay.running)

        // Cancel the cleanup job while clearProxy is suspended.
        cleanupScope.cancel()
        runCurrent()

        deps.route = KunRouteInfo(KunRouteAction.DIRECT)
        driver.clearFailure = WebViewProxyDriverException("clear failed")
        val error = expectRouteFailure { manager.acquire(null) }
        assertEquals(VpnFailure.WEBVIEW_PROXY_FAILED.name, error.code)
        assertEquals(2, driver.clearAttempts)

        driver.clearFailure = null
        driver.clearGate = null
        val direct = manager.acquire(null)
        assertFalse(direct.usesProxy)
        assertEquals(3, driver.clearAttempts)
        direct.close()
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
    fun `session validity follows route tunnel state and endpoint port generation`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps()
        val manager = manager(driver, deps)
        val proxy = manager.acquire(null)
        assertTrue(proxy.isValid)

        deps.tunnelUp = false
        assertFalse(proxy.isValid)
        deps.tunnelUp = true
        assertTrue(proxy.isValid)

        deps.route = KunRouteInfo(KunRouteAction.DIRECT)
        assertFalse(proxy.isValid)
        deps.route = KunRouteInfo(KunRouteAction.PROXY, profileId = "p")
        assertTrue(proxy.isValid)

        deps.endpoint = endpoint(2)
        assertFalse(proxy.isValid)
        proxy.close()
        advanceUntilIdle()
    }

    @Test
    fun `direct session validity follows the route`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps().apply { route = KunRouteInfo(KunRouteAction.DIRECT) }
        val manager = manager(driver, deps)
        val direct = manager.acquire(null)
        assertTrue(direct.isValid)

        deps.route = KunRouteInfo(KunRouteAction.PROXY, profileId = "p")
        assertFalse(direct.isValid)
        direct.close()
    }

    @Test
    fun `endpoint port generation rotation re-applies the override and invalidates old sessions`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps()
        val relay = FakeRelay()
        val manager = manager(driver, deps, relay)
        val old = manager.acquire(null)
        assertEquals(listOf("127.0.0.1" to RELAY_PORT), driver.setCalls)
        assertTrue(relay.running)

        deps.endpoint = endpoint(2)
        assertFalse(old.isValid)
        val fresh = manager.acquire(null)

        assertTrue(fresh.isValid)
        assertEquals(listOf("127.0.0.1" to RELAY_PORT, "127.0.0.1" to RELAY_PORT), driver.setCalls)
        assertEquals(1, relay.startCalls)
        assertEquals(2, deps.leases.size)
        old.close()
        assertTrue(relay.running)
        fresh.close()
        assertFalse(relay.running)
        assertEquals(1, relay.stops)
        advanceUntilIdle()
        assertEquals(1, driver.clearCalls)
        assertEquals(1, deps.leases[0].closes.get())
        assertEquals(1, deps.leases[1].closes.get())
    }

    @Test
    fun `clear failure blocks direct sessions until a clear succeeds`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps()
        val manager = manager(driver, deps)
        val proxy = manager.acquire(null)

        driver.clearFailure = WebViewProxyDriverException("clear failed")
        proxy.close()
        advanceUntilIdle()
        assertEquals(1, driver.clearAttempts)
        assertEquals(0, driver.clearCalls)

        deps.route = KunRouteInfo(KunRouteAction.DIRECT)
        val first = expectRouteFailure { manager.acquire(null) }
        assertEquals(VpnFailure.WEBVIEW_PROXY_FAILED.name, first.code)
        assertEquals(2, driver.clearAttempts)

        driver.clearFailure = null
        val direct = manager.acquire(null)
        assertFalse(direct.usesProxy)
        assertEquals(3, driver.clearAttempts)
        assertEquals(1, driver.clearCalls)
        direct.close()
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
        val error = failure as KunRouteException

        assertEquals(VpnFailure.ROUTE_CHANGED.name, error.code)
        assertEquals(1, deps.leases.single().closes.get())
        assertTrue(driver.setCalls.isEmpty())
    }

    @Test
    fun `invalid or missing loopback endpoint fails closed and releases the lease`() = runTest {
        val driver = FakeDriver()
        val relay = FakeRelay()
        val deps = FakeDeps().apply {
            endpoint = endpoint(1, host = "0.0.0.0")
        }
        val manager = manager(driver, deps, relay)

        val invalid = expectRouteFailure { manager.acquire(null) }
        assertEquals(VpnFailure.WEBVIEW_PROXY_UNAVAILABLE.name, invalid.code)
        assertEquals(1, deps.leases[0].closes.get())
        assertEquals(0, relay.startCalls)

        deps.endpoint = null
        val missing = expectRouteFailure { manager.acquire(null) }
        assertEquals(VpnFailure.WEBVIEW_PROXY_UNAVAILABLE.name, missing.code)
        assertEquals(1, deps.leases[1].closes.get())
        assertEquals(0, relay.startCalls)
        assertTrue(driver.setCalls.isEmpty())
    }

    @Test
    fun `tunnel not up at acquire fails closed without starting the relay`() = runTest {
        val driver = FakeDriver()
        val relay = FakeRelay()
        val deps = FakeDeps().apply { tunnelUp = false }
        val manager = manager(driver, deps, relay)

        val error = expectRouteFailure { manager.acquire(null) }

        assertEquals(VpnFailure.WEBVIEW_PROXY_UNAVAILABLE.name, error.code)
        assertEquals(1, deps.leases.single().closes.get())
        assertEquals(0, relay.startCalls)
        assertFalse(relay.running)
        assertTrue(driver.setCalls.isEmpty())
        assertEquals(0, driver.clearAttempts)
    }

    @Test
    fun `relay start failure fails closed without applying the override`() = runTest {
        val driver = FakeDriver()
        val relay = FakeRelay().apply { startFailure = IllegalStateException("bind failed") }
        val deps = FakeDeps()
        val manager = manager(driver, deps, relay)

        val error = expectRouteFailure { manager.acquire(null) }

        assertEquals(VpnFailure.WEBVIEW_PROXY_FAILED.name, error.code)
        assertEquals(1, deps.leases.single().closes.get())
        assertEquals(1, relay.startCalls)
        assertFalse(relay.running)
        assertTrue(driver.setCalls.isEmpty())
        // No driver apply was attempted and no prior override existed: direct stays usable
        // without a spurious clear.
        deps.route = KunRouteInfo(KunRouteAction.DIRECT)
        val direct = manager.acquire(null)
        assertFalse(direct.usesProxy)
        assertEquals(0, driver.clearAttempts)
        direct.close()
    }

    @Test
    fun `tunnel stop closes the relay immediately and invalidates open sessions`() = runTest {
        val driver = FakeDriver()
        val relay = FakeRelay()
        val deps = FakeDeps()
        val manager = manager(driver, deps, relay)
        val session = manager.acquire(null)
        assertTrue(relay.running)

        deps.tunnelUp = false
        manager.onTunnelStopped()

        assertFalse(relay.running)
        assertEquals(1, relay.stops)
        assertFalse(session.isValid)
        // Override state is cleared only after the session closes (cleanup).
        assertEquals(0, driver.clearAttempts)

        session.close()
        advanceUntilIdle()
        assertEquals(1, driver.clearCalls)
        assertFalse(relay.running)
    }

    @Test
    fun `stale tunnel stop hook does not stop a relay after the tunnel is up again`() = runTest {
        val driver = FakeDriver()
        val relay = FakeRelay()
        val deps = FakeDeps()
        val manager = manager(driver, deps, relay)
        val session = manager.acquire(null)
        assertTrue(relay.running)

        // Tunnel is UP again (deps reports up): a stale callback must not kill the relay.
        manager.onTunnelStopped()
        assertTrue(relay.running)
        assertEquals(0, relay.stops)

        session.close()
        advanceUntilIdle()
    }

    @Test
    fun `relay restarts and override re-applies after a tunnel stop and cleanup`() = runTest {
        val driver = FakeDriver()
        val relay = FakeRelay()
        val deps = FakeDeps()
        val manager = manager(driver, deps, relay)
        val first = manager.acquire(null)
        deps.tunnelUp = false
        manager.onTunnelStopped()
        assertFalse(relay.running)
        first.close()
        advanceUntilIdle()
        assertEquals(1, driver.clearCalls)

        deps.tunnelUp = true
        val second = manager.acquire(null)

        assertTrue(second.usesProxy)
        assertTrue(relay.running)
        assertEquals(2, relay.startCalls)
        assertEquals(2, driver.setCalls.size)
        second.close()
        advanceUntilIdle()
    }

    @Test
    fun `new acquire awaits a pending cleanup before applying the new override`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps()
        val relay = FakeRelay().apply { onStart = { driver.callOrder += "relay-start" } }
        val manager = manager(driver, deps, relay)
        val first = manager.acquire(null)
        val gate = CompletableDeferred<Unit>()
        driver.clearGate = gate

        first.close()
        runCurrent()
        assertTrue(driver.callOrder.contains("clear"))
        assertEquals(0, driver.clearCalls)
        assertFalse(relay.running)
        assertEquals(1, relay.startCalls)

        val secondDeferred = async { manager.acquire(null) }
        runCurrent()
        // The new acquire is parked behind the pending cleanup: no relay start, no new setProxy.
        assertEquals(1, driver.setCalls.size)
        assertEquals(0, driver.clearCalls)
        assertEquals(1, relay.startCalls)
        assertFalse(relay.running)

        gate.complete(Unit)
        advanceUntilIdle()
        val second = secondDeferred.await()

        assertTrue(second.usesProxy)
        assertEquals(1, driver.clearCalls)
        assertEquals(2, driver.setCalls.size)
        assertEquals(2, relay.startCalls)
        val clearDoneIndex = driver.callOrder.indexOf("clear-done")
        val secondRelayStartIndex = driver.callOrder.lastIndexOf("relay-start")
        val secondSetIndex = driver.callOrder.lastIndexOf("set:127.0.0.1:$RELAY_PORT")
        assertTrue(clearDoneIndex >= 0 && clearDoneIndex < secondRelayStartIndex)
        assertTrue(secondRelayStartIndex < secondSetIndex)
        second.close()
        advanceUntilIdle()
    }

    @Test
    fun `cancelling an acquire parked on a pending cleanup propagates cancellation without a driver call`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps()
        val manager = manager(driver, deps)
        val first = manager.acquire(null)
        val clearGate = CompletableDeferred<Unit>()
        driver.clearGate = clearGate

        first.close()
        runCurrent()
        assertEquals(1, driver.clearAttempts)
        assertEquals(0, driver.clearCalls)

        var cancellation: Throwable? = null
        val waiting = launch {
            try {
                manager.acquire(null)
            } catch (e: CancellationException) {
                cancellation = e
                throw e
            }
        }
        runCurrent()
        // Parked behind the in-flight cleanup: no second lease, no new setProxy yet.
        assertTrue(waiting.isActive)
        assertEquals(1, deps.acquireCalls)
        assertEquals(1, driver.setCalls.size)

        waiting.cancelAndJoin()

        assertTrue(cancellation is CancellationException, "cancellation must propagate, got $cancellation")
        assertTrue(waiting.isCancelled)
        // Cancellation must neither spin into the driver nor release/acquire session state.
        assertEquals(1, deps.acquireCalls)
        assertEquals(1, deps.leases.single().closes.get())
        assertEquals(1, driver.setCalls.size)
        assertEquals(1, driver.clearAttempts)

        // The pending cleanup is still intact and completes when the driver unblocks.
        clearGate.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, driver.clearCalls)

        val second = manager.acquire(null)
        assertTrue(second.usesProxy)
        assertEquals(2, driver.setCalls.size)
        second.close()
        advanceUntilIdle()
    }

    @Test
    fun `manager close closes active sessions, clears the override, stops the relay and is idempotent`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps()
        val relay = FakeRelay()
        val manager = manager(driver, deps, relay)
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
    fun `real loopback relay endpoint is what the driver receives and it closes with the last session`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps()
        val relay = komikun.vpn.relay.LoopbackHttpRelay(
            endpointProvider = { deps.endpoint },
            tunnelAvailable = { deps.tunnelUp },
        )
        val manager = WebViewProxySessionManager(driver, deps, relay, this)

        val session = manager.acquire(null)

        val relayEndpoint = relay.endpoint
        assertTrue(relayEndpoint != null)
        assertEquals("127.0.0.1", relayEndpoint!!.host)
        assertEquals(relayEndpoint.port, driver.setCalls.single().second)
        assertEquals(relayEndpoint.host, driver.setCalls.single().first)
        assertTrue(driver.setCalls.single().second in 1024..65535)
        java.net.Socket().use { socket ->
            socket.connect(java.net.InetSocketAddress("127.0.0.1", relayEndpoint.port), 1_000)
        }

        session.close()
        assertNull(relay.endpoint)
        org.junit.jupiter.api.assertThrows<java.io.IOException> {
            java.net.Socket().use { socket ->
                socket.connect(java.net.InetSocketAddress("127.0.0.1", relayEndpoint.port), 500)
            }
        }
        advanceUntilIdle()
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
        assertEquals(0, driver.clearAttempts)
        val after = expectRouteFailure { manager.acquire(null) }
        assertEquals(VpnFailure.WEBVIEW_PROXY_FAILED.name, after.code)
    }

    @Test
    fun `manager close racing an acquire suspended in apply fails and leaves no override or relay`() = runTest {
        val driver = FakeDriver().apply { setGate = CompletableDeferred() }
        val deps = FakeDeps()
        val relay = FakeRelay()
        val manager = manager(driver, deps, relay)

        val acquireDeferred = async { runCatching { manager.acquire(null) } }
        runCurrent()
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
        val after = expectRouteFailure { manager.acquire(null) }
        assertEquals(VpnFailure.WEBVIEW_PROXY_FAILED.name, after.code)
    }

    @Test
    fun `last session close during an acquire apply never stops the new session relay`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps()
        val relay = FakeRelay()
        val manager = manager(driver, deps, relay)
        val first = manager.acquire(null)
        assertEquals(1, driver.setCalls.size)

        deps.endpoint = endpoint(2)
        driver.setGate = CompletableDeferred()
        val secondDeferred = async { manager.acquire(null) }
        runCurrent()
        assertTrue(driver.callOrder.contains("set:127.0.0.1:$RELAY_PORT"))

        first.close()
        // The reserved second session keeps the relay alive: no stop and no cleanup scheduled.
        assertTrue(relay.running)
        assertEquals(0, relay.stops)
        assertFalse(first.isValid)

        driver.setGate!!.complete(Unit)
        advanceUntilIdle()
        val second = secondDeferred.await()

        assertTrue(second.usesProxy)
        assertTrue(second.isValid)
        assertTrue(relay.running)
        assertEquals(0, relay.stops)
        assertEquals(2, driver.setCalls.size)
        assertEquals(0, driver.clearAttempts)

        second.close()
        advanceUntilIdle()
        assertFalse(relay.running)
        assertEquals(1, relay.stops)
        assertEquals(1, driver.clearCalls)
    }

    @Test
    fun `cleanup scheduled while an acquire is in flight is a no-op once the new session exists`() = runTest {
        val driver = FakeDriver()
        val deps = FakeDeps()
        val relay = FakeRelay()
        val manager = manager(driver, deps, relay)
        val first = manager.acquire(null)
        assertEquals(1, relay.startCalls)

        deps.leaseGate = CompletableDeferred()
        val secondDeferred = async { manager.acquire(null) }
        runCurrent()
        assertEquals(2, deps.acquireCalls)
        assertEquals(1, relay.startCalls)

        // Close the last session while the second acquire is parked in lease acquisition: the
        // relay stops and a cleanup job is scheduled, but it cannot take operationLock yet.
        first.close()
        runCurrent()
        assertFalse(relay.running)
        assertEquals(1, relay.stops)

        deps.leaseGate!!.complete(Unit)
        advanceUntilIdle()
        val second = secondDeferred.await()

        assertTrue(second.usesProxy)
        assertTrue(second.isValid)
        assertTrue(relay.running)
        assertEquals(2, relay.startCalls)
        assertEquals(1, relay.stops)
        assertEquals(2, driver.setCalls.size)
        assertEquals(0, driver.clearAttempts)

        second.close()
        advanceUntilIdle()
        assertFalse(relay.running)
        assertEquals(1, driver.clearCalls)
    }
}
