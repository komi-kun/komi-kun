// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.e2e

import androidx.test.ext.junit.runners.AndroidJUnit4
import komikun.network.KunNetworkRouting
import komikun.network.KunRouteException
import komikun.network.KunRouteScope
import komikun.network.KunSessionLeaseType
import komikun.vpn.model.VpnException
import komikun.vpn.model.VpnFailure
import komikun.vpn.policy.LocalNetworkPolicy
import komikun.vpn.tunnel.TunnelPhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * Runs BEFORE `pm grant` on an API 37 + targetSdk 37 device: Android Local Network Protection is
 * enforced and `ACCESS_LOCAL_NETWORK` is not granted. Every tunnel start to a local endpoint (the
 * lab peer in 10/8) must fail closed with the typed permission failure and never fall back to the
 * direct network; loopback and public endpoints are not permission-gated. The OS also gates the
 * app's own direct connections to local-network literals (the lab's 10.0.2.2 host-loopback
 * sentinel) until the permission is granted: system DNS still resolves, the TCP connect is
 * blocked by LNP, and no direct request reaches the sentinel (so direct traffic can never leak a
 * tunnel hostname while ungranted).
 */
@RunWith(AndroidJUnit4::class)
class VpnE2eUngrantedTest {

    private val context = VPN_E2E_CONTEXT
    private val controller get() = context.vpnE2eController
    private lateinit var args: E2eArgs

    @Before
    fun setUp() {
        args = E2eArgs.load()
        val state = controller.localNetworkPermissionState()
        if (!state.enforced) {
            throw AssertionError(
                "Local Network Protection must be enforced for the ungranted phase " +
                    "(requires API 37+ AND targetSdk 37+); got enforced=${state.enforced}, " +
                    "granted=${state.granted}",
            )
        }
        if (state.granted) {
            throw AssertionError(
                "ACCESS_LOCAL_NETWORK must be UNGRANTED for the ungranted phase; " +
                    "revoke it (adb shell pm revoke app.komikun.dev android.permission.ACCESS_LOCAL_NETWORK) " +
                    "before running this class",
            )
        }
        runBlocking { resetVpnState(controller) }
    }

    @After
    fun tearDown() {
        runBlocking { resetVpnState(controller) }
    }

    @Test
    fun manualConnectFailsClosedPermissionRequired() {
        val profileId = importProfile(controller, "LabA", args.configA)
        runBlocking {
            controller.setEnabled(true)
            controller.selectActiveProfile(profileId)
            val failure = connectExpectFailure(controller)
            assertPermissionRequiredFailure(controller, failure)
            // The config's endpoint (10.0.2.2, a 10/8 local literal) must never have reached the
            // engine: generation stays at whatever it was, and state is ERROR with the static code.
            val state = controller.state.value
            assertEquals(TunnelPhase.ERROR, state.phase)
            assertEquals("LOCAL_NETWORK_PERMISSION_REQUIRED", state.lastFailureCode)
            logStep("manual connect ungranted failed closed: ${state.lastFailureCode}")
        }
    }

    @Test
    fun onDemandSessionLeaseFailsClosed() {
        val profileId = importProfile(controller, "LabA", args.configA)
        runBlocking {
            controller.setEnabled(true)
            controller.selectActiveProfile(profileId)
            val failure = captureFailure {
                withTimeout(30_000) {
                    KunNetworkRouting.acquireSessionLease(KunSessionLeaseType.OTHER)
                }
            }
            assertNotNull("acquireSessionLease must fail while ungranted", failure)
            assertTrue(
                "on-demand lease must fail as KunRouteException (got ${failure!!.javaClass.name})",
                failure is KunRouteException || failure is VpnException,
            )
            assertFailureCode(failure, "LOCAL_NETWORK_PERMISSION_REQUIRED", "on-demand lease")
            assertEquals(
                LocalNetworkPolicy.PERMISSION_REQUIRED_MESSAGE,
                failure.message,
            )
            assertMessageHasNoProfileMaterial(failure.message)
            val state = controller.state.value
            assertEquals(TunnelPhase.ERROR, state.phase)
            assertEquals("LOCAL_NETWORK_PERMISSION_REQUIRED", state.lastFailureCode)
            logStep("on-demand session lease ungranted failed closed")
        }
    }

    @Test
    fun routedOkHttpFailsClosedNoDirectFallback() {
        val profileId = importProfile(controller, "LabA", args.configA)
        runBlocking {
            controller.setEnabled(true)
            controller.selectActiveProfile(profileId)
            val client = scopedClient(KunRouteScope.AppDefault)
            val failure = expectGetFailure(
                client,
                "${args.tunnelHttpBase}/tt/ungranted-okhttp?cid=ungranted-okhttp",
            )
            assertFailureCode(failure, "LOCAL_NETWORK_PERMISSION_REQUIRED", "routed OkHttp")
            assertMessageHasNoProfileMaterial(failure.message)
            val state = controller.state.value
            assertEquals(TunnelPhase.ERROR, state.phase)
            assertEquals("LOCAL_NETWORK_PERMISSION_REQUIRED", state.lastFailureCode)
            logStep("routed OkHttp ungranted failed closed: ${failure.javaClass.simpleName}")
        }
    }

    @Test
    fun webViewAcquireFailsClosed() {
        val profileId = importProfile(controller, "LabA", args.configA)
        runBlocking {
            controller.setEnabled(true)
            controller.selectActiveProfile(profileId)
            val failure = captureFailure {
                withTimeout(30_000) { KunNetworkRouting.acquireWebViewSession(null) }
            }
            assertNotNull("acquireWebViewSession must fail while ungranted", failure)
            assertFailureCode(failure!!, "LOCAL_NETWORK_PERMISSION_REQUIRED", "WebView session")
            assertEquals(LocalNetworkPolicy.PERMISSION_REQUIRED_MESSAGE, failure.message)
            assertMessageHasNoProfileMaterial(failure.message)
            val state = controller.state.value
            assertEquals(TunnelPhase.ERROR, state.phase)
            assertEquals("LOCAL_NETWORK_PERMISSION_REQUIRED", state.lastFailureCode)
            logStep("WebView session acquire ungranted failed closed")
        }
    }

    @Test
    fun localEndpointFailsBeforeResolution() {
        val profileId = importProfile(controller, "LabLocal", args.configLocalEndpoint)
        runBlocking {
            controller.setEnabled(true)
            controller.selectActiveProfile(profileId)
            val failure = connectExpectFailure(controller)
            assertPermissionRequiredFailure(controller, failure)
            // The `.local` endpoint must fail pre-DNS: the host asserts no `peer.local` query.
            logStep("local (.local) endpoint failed closed pre-resolution")
        }
    }

    @Test
    fun loopbackWorksUngranted() {
        assertLoopbackEcho("127.0.0.1")
        val ipv6Available = try {
            val address = InetAddress.getByName("::1")
            ServerSocket(0, 50, address).use { _ -> true }
        } catch (_: IOException) {
            false
        }
        if (ipv6Available) {
            assertLoopbackEcho("::1")
        } else {
            logStep("IPv6 loopback ::1 is not available on this device; IPv4 loopback verified")
        }
    }

    private fun assertLoopbackEcho(host: String) {
        val server = ServerSocket(0, 50, InetAddress.getByName(host))
        val port = server.localPort
        val echoThread = Thread {
            try {
                server.accept().use { accepted ->
                    val bytes = ByteArray(64)
                    val read = accepted.getInputStream().read(bytes)
                    if (read > 0) {
                        accepted.getOutputStream().write(bytes, 0, read)
                        accepted.getOutputStream().flush()
                    }
                }
            } catch (_: IOException) {
            } finally {
                runCatching { server.close() }
            }
        }.also {
            it.isDaemon = true
            it.start()
        }
        try {
            Socket().use { client ->
                client.connect(InetSocketAddress(host, port), 5_000)
                client.soTimeout = 5_000
                val payload = "loopback-echo-$host".toByteArray()
                client.getOutputStream().write(payload)
                client.getOutputStream().flush()
                val received = ByteArray(payload.size)
                var offset = 0
                while (offset < received.size) {
                    val read = client.getInputStream().read(received, offset, received.size - offset)
                    if (read < 0) break
                    offset += read
                }
                assertEquals(
                    "loopback ($host) echo must work while LNP is ungranted",
                    String(payload),
                    String(received, 0, offset),
                )
            }
        } finally {
            runCatching { server.close() }
            echoThread.join(5_000)
        }
        logStep("loopback echo worked ungranted on $host")
    }

    @Test
    fun publicEndpointNotPermissionGated() {
        val profileId = importProfile(controller, "LabPublic", args.configPublicEndpoint)
        runBlocking {
            controller.setEnabled(true)
            controller.selectActiveProfile(profileId)
            val failure = connectExpectFailure(controller, timeoutMs = 45_000)
            val code = failureCodeOf(failure)
            assertNotNull(
                "public endpoint failure must be typed (got ${failure.javaClass.name}: ${failure.message})",
                code,
            )
            assertTrue(
                "public endpoint failure must be TUNNEL_ERROR or ENGINE_START_TIMEOUT, got $code: " +
                    "${failure.message}",
                code == VpnFailure.TUNNEL_ERROR.name || code == VpnFailure.ENGINE_START_TIMEOUT.name,
            )
            assertFalse(
                "public endpoint must NOT be permission-gated, got $code",
                code == VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED.name,
            )
            val state = controller.state.value
            assertEquals(TunnelPhase.ERROR, state.phase)
            assertTrue(
                "state.lastFailureCode must be TUNNEL_ERROR/ENGINE_START_TIMEOUT, got ${state.lastFailureCode}",
                state.lastFailureCode == VpnFailure.TUNNEL_ERROR.name ||
                    state.lastFailureCode == VpnFailure.ENGINE_START_TIMEOUT.name,
            )
            assertFalse(
                "state must not be the permission failure",
                state.lastFailureCode == VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED.name,
            )
            assertMessageHasNoProfileMaterial(state.lastFailureMessage)
            logStep("public endpoint ungranted failed as $code (not permission-gated)")
        }
    }

    @Test
    fun directLocalTrafficBlockedUngranted() {
        // Feature state after @Before: disabled; the direct path is the system default network.
        // System DNS still works (direct.test is the lab's system-zone record) ...
        assertEquals(
            "system DNS must resolve direct.test to the lab host alias while ungranted",
            "10.0.2.2",
            InetAddress.getByName("direct.test").hostAddress,
        )
        // ... but LNP gates the app's own connections to the local-network literal 10.0.2.2, so
        // both the hostname and the IP-literal direct request fail at the socket layer and never
        // reach the direct sentinel.
        val client = OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
        val hostFailure = expectGetFailure(
            client,
            "${args.directHostBase}/dt/ungranted-direct?cid=ungranted-direct",
        )
        val ipFailure = expectGetFailure(
            client,
            "${args.directIpBase}/dt/ungranted-direct-ip?cid=ungranted-direct-ip",
        )
        logStep(
            "direct local-network traffic blocked ungranted: " +
                "${hostFailure.javaClass.simpleName}, ${ipFailure.javaClass.simpleName}",
        )
    }

    private suspend fun captureFailure(block: suspend () -> Unit): Throwable? {
        return try {
            block()
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            e
        }
    }
}
