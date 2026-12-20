// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.routing

import komikun.network.KunRequestRouteTag
import komikun.network.KunRouteAction
import komikun.network.KunRouteException
import komikun.network.KunRouteInfo
import komikun.network.KunRouteScope
import komikun.network.KunRouteTarget
import komikun.vpn.model.VpnFailure
import komikun.vpn.model.VpnRouteException
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.fail
import java.io.IOException

class KunTunnelLeaseInterceptorTest {

    private val scope = KunRouteScope.AppDefault

    private fun expectRouteFailure(block: () -> Unit): KunRouteException {
        try {
            block()
        } catch (e: KunRouteException) {
            return e
        }
        fail("expected KunRouteException")
    }

    private fun proxyGateway(
        token: Long = 5L,
        profileId: String = "p",
    ) = TestRoutingGateway().apply {
        route = KunRouteInfo(KunRouteAction.PROXY, profileId = profileId)
        this.token = token
        acquireLeaseDelayMillis = 0L
    }

    private fun request() = Request.Builder().url("http://probe.invalid/").build()

    @Test
    fun `token mismatch throws ROUTE_CHANGED before anything else`() {
        val gateway = proxyGateway(token = 9L)
        val interceptor = KunTunnelLeaseInterceptor(scope, gateway, tokenAtConfig = 5L)
        val chain = TestChain(request())

        val error = expectRouteFailure { interceptor.intercept(chain) }

        assertEquals(VpnFailure.ROUTE_CHANGED.name, error.code)
        assertEquals(0, gateway.leaseAcquisitions)
        assertEquals(0, chain.proceedCount)
    }

    @Test
    fun `FAIL route throws its own code and message without acquiring a lease`() {
        val gateway = TestRoutingGateway().apply {
            route = KunRouteInfo(
                action = KunRouteAction.FAIL,
                failureCode = VpnFailure.NO_ACTIVE_PROFILE.name,
                failureMessage = "no profile",
            )
            token = 5L
        }
        val interceptor = KunTunnelLeaseInterceptor(scope, gateway, tokenAtConfig = 5L)
        val chain = TestChain(request())

        val error = expectRouteFailure { interceptor.intercept(chain) }

        assertEquals(VpnFailure.NO_ACTIVE_PROFILE.name, error.code)
        assertEquals("no profile", error.message)
        assertEquals(0, gateway.leaseAcquisitions)
        assertEquals(0, chain.proceedCount)
    }

    @Test
    fun `forced failure from a PROXY route with missing endpoint fails closed`() {
        val gateway = proxyGateway()
        val interceptor = KunTunnelLeaseInterceptor(
            scope = scope,
            gateway = gateway,
            tokenAtConfig = 5L,
            forcedFailure = KunRouteInfo(
                action = KunRouteAction.FAIL,
                failureCode = VpnFailure.PROXY_PORT_UNAVAILABLE.name,
                failureMessage = "no port",
            ),
        )
        val chain = TestChain(request())

        val error = expectRouteFailure { interceptor.intercept(chain) }

        assertEquals(VpnFailure.PROXY_PORT_UNAVAILABLE.name, error.code)
        assertEquals("no port", error.message)
        assertEquals(0, gateway.leaseAcquisitions)
        assertEquals(0, chain.proceedCount)
    }

    @Test
    fun `non-proxy route on a proxy-bound client throws ROUTE_CHANGED`() {
        val gateway = TestRoutingGateway().apply {
            route = KunRouteInfo(KunRouteAction.DIRECT)
            token = 0L
        }
        val interceptor = KunTunnelLeaseInterceptor(scope, gateway, tokenAtConfig = 0L)
        val chain = TestChain(request())

        val error = expectRouteFailure { interceptor.intercept(chain) }

        assertEquals(VpnFailure.ROUTE_CHANGED.name, error.code)
        assertEquals(0, gateway.leaseAcquisitions)
        assertEquals(0, chain.proceedCount)
    }

    @Test
    fun `main thread is blocked before lease acquisition`() {
        val gateway = proxyGateway().apply { mainThread = true }
        val interceptor = KunTunnelLeaseInterceptor(scope, gateway, tokenAtConfig = 5L)
        val chain = TestChain(request())

        val error = expectRouteFailure { interceptor.intercept(chain) }

        assertEquals(VpnFailure.MAIN_THREAD_BLOCKED.name, error.code)
        assertEquals(0, gateway.leaseAcquisitions)
        assertEquals(0, chain.proceedCount)
    }

    @Test
    fun `lease failure is mapped to a KunRouteException with the failure code`() {
        val gateway = proxyGateway().apply {
            acquireLeaseError = VpnRouteException(VpnFailure.PROFILE_MISMATCH, "profile mismatch")
        }
        val interceptor = KunTunnelLeaseInterceptor(scope, gateway, tokenAtConfig = 5L)
        val chain = TestChain(request())

        val error = expectRouteFailure { interceptor.intercept(chain) }

        assertEquals(VpnFailure.PROFILE_MISMATCH.name, error.code)
        assertEquals("profile mismatch", error.message)
        assertEquals(1, gateway.leaseAcquisitions)
        assertEquals(listOf("p"), gateway.leaseProfileIds)
        assertEquals(0, chain.proceedCount)
    }

    @Test
    fun `lease acquisition timeout fails with ENGINE_START_TIMEOUT`() {
        val gateway = proxyGateway().apply { acquireLeaseDelayMillis = 5_000L }
        val interceptor = KunTunnelLeaseInterceptor(
            scope = scope,
            gateway = gateway,
            tokenAtConfig = 5L,
            leaseTimeoutMillis = 50L,
        )
        val chain = TestChain(request())

        val error = expectRouteFailure { interceptor.intercept(chain) }

        assertEquals(VpnFailure.ENGINE_START_TIMEOUT.name, error.code)
        assertEquals(0, chain.proceedCount)
    }

    @Test
    fun `generation retired while registering releases lease and fails closed`() {
        val gateway = proxyGateway()
        gateway.trackedHandleFactory = { generation, cancel ->
            val handle = TrackedTestHandle(generation, cancel)
            gateway.trackedHandles += handle
            cancel()
            handle
        }
        val interceptor = KunTunnelLeaseInterceptor(scope, gateway, tokenAtConfig = 5L)
        val chain = TestChain(request())

        val error = expectRouteFailure { interceptor.intercept(chain) }

        assertEquals(VpnFailure.TUNNEL_ERROR.name, error.code)
        assertEquals(1, gateway.lastLease!!.closes.get())
        val handle = gateway.trackedHandles.single()
        assertEquals(1, handle.closeCount)
        assertTrue(chain.call.isCanceled())
        assertEquals(0, chain.proceedCount)
    }

    @Test
    fun `tracked handle registration failure releases the lease and fails TUNNEL_ERROR`() {
        val gateway = proxyGateway()
        gateway.trackedHandleFactory = { _, _ -> throw IllegalStateException("register failed") }
        val interceptor = KunTunnelLeaseInterceptor(scope, gateway, tokenAtConfig = 5L)
        val chain = TestChain(request())

        val error = expectRouteFailure { interceptor.intercept(chain) }

        assertEquals(VpnFailure.TUNNEL_ERROR.name, error.code)
        assertEquals(1, gateway.lastLease!!.closes.get())
        assertTrue(gateway.trackedHandles.isEmpty())
        assertEquals(0, chain.proceedCount)
    }

    @Test
    fun `101 upgrade releases the lease once and keeps the tracked handle`() {
        val gateway = proxyGateway()
        val chain = TestChain(
            initialRequest = request(),
            onProceed = { req -> okResponse(req, code = 101, body = "upgraded") },
        )
        val interceptor = KunTunnelLeaseInterceptor(scope, gateway, tokenAtConfig = 5L)

        val response = interceptor.intercept(chain)

        assertEquals(101, response.code)
        assertEquals(1, gateway.lastLease!!.closes.get())
        val handle = gateway.trackedHandles.single()
        assertEquals(0, handle.closeCount)
        assertFalse(handle.closed)
        assertEquals(1, chain.proceedCount)
        assertEquals(
            KunRequestRouteTag(KunRouteAction.PROXY),
            chain.lastRequest!!.tag(KunRequestRouteTag::class.java),
        )
    }

    @Test
    fun `zero length body releases the lease and handle exactly once`() {
        val gateway = proxyGateway()
        val chain = TestChain(
            initialRequest = request(),
            onProceed = { req -> okResponse(req, code = 204, body = "") },
        )
        val interceptor = KunTunnelLeaseInterceptor(scope, gateway, tokenAtConfig = 5L)

        interceptor.intercept(chain)

        assertEquals(1, gateway.lastLease!!.closes.get())
        val handle = gateway.trackedHandles.single()
        assertEquals(1, handle.closeCount)
        assertTrue(handle.closed)
        assertEquals(1, chain.proceedCount)
    }

    @Test
    fun `reading the body to EOF releases the lease and handle once`() {
        val gateway = proxyGateway()
        val chain = TestChain(
            initialRequest = request(),
            onProceed = { req -> okResponse(req, code = 200, body = "hello") },
        )
        val interceptor = KunTunnelLeaseInterceptor(scope, gateway, tokenAtConfig = 5L)

        val response = interceptor.intercept(chain)
        assertEquals(0, gateway.lastLease!!.closes.get())
        val body = response.body!!
        assertEquals("hello", body.string())
        body.close()

        assertEquals(1, gateway.lastLease!!.closes.get())
        assertEquals(1, gateway.trackedHandles.single().closeCount)
    }

    @Test
    fun `closing the body before reading releases the lease and handle once`() {
        val gateway = proxyGateway()
        val chain = TestChain(
            initialRequest = request(),
            onProceed = { req -> okResponse(req, code = 200, body = "hello") },
        )
        val interceptor = KunTunnelLeaseInterceptor(scope, gateway, tokenAtConfig = 5L)

        val response = interceptor.intercept(chain)
        response.body!!.close()
        response.body!!.close()

        assertEquals(1, gateway.lastLease!!.closes.get())
        assertEquals(1, gateway.trackedHandles.single().closeCount)
    }

    @Test
    fun `body read error releases the lease and handle once`() {
        val gateway = proxyGateway()
        val chain = TestChain(
            initialRequest = request(),
            onProceed = { req ->
                okResponse(req, code = 200, body = "").newBuilder()
                    .body(FailingResponseBody(IOException("boom")))
                    .build()
            },
        )
        val interceptor = KunTunnelLeaseInterceptor(scope, gateway, tokenAtConfig = 5L)

        val response = interceptor.intercept(chain)
        try {
            response.body!!.string()
            fail("expected IOException")
        } catch (_: IOException) {
        }
        runCatching { response.body!!.close() }

        assertEquals(1, gateway.lastLease!!.closes.get())
        assertEquals(1, gateway.trackedHandles.single().closeCount)
    }

    @Test
    fun `proceed exception releases the lease and handle before rethrowing`() {
        val gateway = proxyGateway()
        val boom = IOException("proceed failed")
        val chain = TestChain(initialRequest = request()).apply { proceedError = boom }
        val interceptor = KunTunnelLeaseInterceptor(scope, gateway, tokenAtConfig = 5L)

        try {
            interceptor.intercept(chain)
            fail("expected IOException")
        } catch (e: IOException) {
            assertEquals(boom, e)
        }

        assertEquals(1, gateway.lastLease!!.closes.get())
        assertEquals(1, gateway.trackedHandles.single().closeCount)
        assertEquals(1, chain.proceedCount)
    }

    @Test
    fun `request route tag carries source and target scope context`() {
        val gateway = proxyGateway()
        val sourceScope = KunRouteScope.Source { 42L }
        val sourceChain = TestChain(
            request(),
            onProceed = { req -> okResponse(req, code = 204, body = "") },
        )
        KunTunnelLeaseInterceptor(sourceScope, gateway, tokenAtConfig = 5L).intercept(sourceChain)
        assertEquals(
            KunRequestRouteTag(KunRouteAction.PROXY, sourceId = 42L),
            sourceChain.lastRequest!!.tag(KunRequestRouteTag::class.java),
        )

        val targetScope = KunRouteScope.Target(KunRouteTarget.DISCORD_RPC)
        val targetChain = TestChain(
            request(),
            onProceed = { req -> okResponse(req, code = 204, body = "") },
        )
        KunTunnelLeaseInterceptor(targetScope, gateway, tokenAtConfig = 5L).intercept(targetChain)
        assertEquals(
            KunRequestRouteTag(KunRouteAction.PROXY, target = KunRouteTarget.DISCORD_RPC),
            targetChain.lastRequest!!.tag(KunRequestRouteTag::class.java),
        )

        val appChain = TestChain(
            request(),
            onProceed = { req -> okResponse(req, code = 204, body = "") },
        )
        KunTunnelLeaseInterceptor(KunRouteScope.AppDefault, gateway, tokenAtConfig = 5L).intercept(appChain)
        val appTag = appChain.lastRequest!!.tag(KunRequestRouteTag::class.java)
        assertEquals(KunRequestRouteTag(KunRouteAction.PROXY), appTag)
        assertNull(appTag?.sourceId)
        assertNull(appTag?.target)
    }

    @Test
    fun `throwing source id resolver fails closed before lease or proceed`() {
        val gateway = proxyGateway()
        val brokenScope = KunRouteScope.Source { throw IllegalStateException("no id") }
        val interceptor = KunTunnelLeaseInterceptor(brokenScope, gateway, tokenAtConfig = 5L)
        val chain = TestChain(request())

        val error = expectRouteFailure { interceptor.intercept(chain) }

        assertEquals(VpnFailure.ROUTE_CHANGED.name, error.code)
        assertEquals(0, gateway.leaseAcquisitions)
        assertEquals(0, chain.proceedCount)
    }
}
