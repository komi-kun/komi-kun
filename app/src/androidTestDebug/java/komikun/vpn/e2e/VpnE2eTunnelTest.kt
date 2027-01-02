// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.e2e

import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import komikun.network.KunDefaultProxySelector
import komikun.network.KunNetworkRouting
import komikun.network.KunRouteAction
import komikun.network.KunRouteScope
import komikun.network.KunRouteTarget
import komikun.vpn.tunnel.TunnelPhase
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.app.di.appGraph
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Granted phase (runner has granted `ACCESS_LOCAL_NETWORK`): validates the live in-app VPN
 * tunnel against the real WireGuard lab through the REAL debug app graph (`context.appGraph.vpnController`)
 * and the GPL-free routing seam `KunNetworkRouting`.
 */
@RunWith(AndroidJUnit4::class)
class VpnE2eTunnelTest {

    private val context = VPN_E2E_CONTEXT
    private val controller get() = context.vpnE2eController
    private lateinit var args: E2eArgs
    private lateinit var labA: String
    private lateinit var labB: String

    @Before
    fun setUp() {
        args = E2eArgs.load()
        val state = controller.localNetworkPermissionState()
        if (!state.enforced || !state.granted) {
            throw AssertionError(
                "Granted phase requires API 37+ / targetSdk 37+ with ACCESS_LOCAL_NETWORK granted; " +
                    "got enforced=${state.enforced}, granted=${state.granted}",
            )
        }
        runBlocking {
            resetVpnState(controller)
            labA = importProfile(controller, "LabA", args.configA)
            labB = importProfile(controller, "LabB", args.configB)
        }
    }

    @After
    fun tearDown() {
        runBlocking { resetVpnState(controller) }
    }

    private fun connectProfile(profileId: String, timeoutMs: Long = 45_000) {
        runBlocking {
            controller.setEnabled(true)
            controller.selectActiveProfile(profileId)
            connectExpectSuccess(controller, timeoutMs)
            waitForState(controller, 15_000, "tunnel UP for profile $profileId") {
                it.phase == TunnelPhase.UP && it.activeProfileId == profileId && it.generation > 0
            }
        }
    }

    @Test
    fun connectReachesUpAndHandshakeObserved() {
        connectProfile(labA)
        val state = controller.state.value
        assertEquals(TunnelPhase.UP, state.phase)
        assertTrue("generation must be > 0: $state", state.generation > 0)
        val endpoint = controller.proxyEndpoint.value
        assertNotNull("proxy endpoint must be allocated after connect", endpoint)
        assertEquals("loopback proxy host", "127.0.0.1", endpoint!!.httpHost)

        val client = scopedClient(KunRouteScope.AppDefault)
        val hostBody = fetchOk(
            client,
            "${args.tunnelHttpBase}/tt/okhttp-host?cid=tunnel-okhttp-host",
        )
        assertSentinel(hostBody, "tunnel-http", "10.88.0.2", "tunnel hostname")
        val ipBody = fetchOk(
            client,
            "${args.tunnelHttpIpBase}/tt/okhttp-ip?cid=tunnel-okhttp-ip",
        )
        assertSentinel(ipBody, "tunnel-http", "10.88.0.2", "tunnel IP literal")

        val wg = controlGet(args, "/wg")
        val handshake = parseWgHandshakeForAllowedIp(wg, "10.88.0.2")
        // Never include raw `wg show` output in the failure message: `wg show wg0 dump`'s first
        // line carries the lab interface private key. Only the parsed handshake value is shown.
        assertTrue(
            "the 10.88.0.2 peer must have a nonzero latest-handshake; parsed handshake=$handshake",
            handshake > 0L,
        )
        logStep("tunnel UP, generation=${state.generation}, handshake=$handshake")
    }

    @Test
    fun routedHttpsHostnameAndIpLiteral() {
        requireHttps(args)
        connectProfile(labA)
        val client = scopedClient(KunRouteScope.AppDefault)
        val hostBody = fetchOk(
            client,
            "${args.tunnelHttpsBase}/tt/okhttp-https?cid=tunnel-https-host",
        )
        assertSentinel(hostBody, "tunnel-https", "10.88.0.2", "tunnel HTTPS hostname")
        val ipBody = fetchOk(
            client,
            "${args.tunnelHttpsIpBase}/tt/okhttp-https-ip?cid=tunnel-https-ip",
        )
        assertSentinel(ipBody, "tunnel-https", "10.88.0.2", "tunnel HTTPS IP literal")
        logStep("tunnel HTTPS hostname and IP literal loaded with strict TLS")
    }

    @Test
    fun directDefaultTrafficHitsDirectSentinel() {
        connectProfile(labA)
        val client = rawClient()
        val hostBody = fetchOk(
            client,
            "${args.directHostBase}/dt/direct-raw?cid=tunnel-direct-raw",
        )
        assertDirectSentinel(hostBody, "direct default (hostname)")
        val ipBody = fetchOk(
            client,
            "${args.directIpBase}/dt/direct-ip?cid=tunnel-direct-ip",
        )
        assertDirectSentinel(ipBody, "direct default (IP)")
        // Direct HTTPS: exercises the direct-https sentinel (TLS bind + cert SAN matching
        // direct.test / 10.0.2.2 on the shared HTTPS port) with the tunnel UP and a raw
        // (non-tunnel-routed) client.
        if (args.httpsEnabled) {
            val httpsHostBody = fetchOk(
                client,
                "${args.directHttpsHostBase}/dt/direct-https-host?cid=direct-https-host",
            )
            assertDirectHttpsSentinel(httpsHostBody, "direct default (HTTPS hostname)")
            val httpsIpBody = fetchOk(
                client,
                "${args.directHttpsIpBase}/dt/direct-https-ip?cid=direct-https-ip",
            )
            assertDirectHttpsSentinel(httpsIpBody, "direct default (HTTPS IP literal)")
        }
        logStep("direct HTTP/HTTPS traffic reached the direct sentinel while tunnel is UP")
    }

    /**
     * A client built while the feature is OFF binds the DIRECT transport and a fixed routing
     * token. After enabling the feature the SAME client must fail closed (ROUTE_CHANGED) — never
     * silently ride the system network and never route through the proxy with a stale binding —
     * and a freshly built client must route through the tunnel. (The design doc §16 item 9 states
     * this fail-closed "no cached direct client leaks after arming" contract; cached clients are
     * invalidated via the route generation.)
     */
    @Test
    fun clientBuiltBeforeEnablingRoutesAfterEnable() {
        // setUp left the feature disabled: build the scoped client now.
        val staleClient = scopedClient(KunRouteScope.AppDefault)
        connectProfile(labA)

        val failure = expectGetFailure(
            staleClient,
            "${args.tunnelHttpBase}/tt/prebuilt-client?cid=prebuilt-stale",
        )
        assertFailureCode(failure, "ROUTE_CHANGED", "pre-built client after enabling")

        val freshClient = scopedClient(KunRouteScope.AppDefault)
        val body = fetchOk(
            freshClient,
            "${args.tunnelHttpBase}/tt/prebuilt-client-new?cid=prebuilt-fresh",
        )
        assertSentinel(body, "tunnel-http", "10.88.0.2", "rebuilt client")
        logStep("pre-built direct client failed closed ROUTE_CHANGED; rebuilt client tunneled")
    }

    @Test
    fun proxyEndpointAuth407AndCredentialRotation() {
        connectProfile(labA)
        val first = controller.proxyEndpoint.value
        assertNotNull("proxy endpoint must exist", first)
        assertTrue("proxy port in range", first!!.httpPort in 1024..65535)

        val unauthRequest =
            "GET ${args.tunnelHttpBase}/tt/proxy-unauth?cid=proxy-unauth HTTP/1.1\r\n" +
                "Host: tunnel.test:${args.httpPort}\r\nConnection: close\r\n\r\n"
        val unauthResponse = rawProxyRequest(first.httpPort, unauthRequest)
        assertHttpStatus(unauthResponse, 407, "unauthenticated proxy request")
        val lowerUnauth = unauthResponse.lowercase()
        assertTrue(
            "407 must include Proxy-Authenticate: Basic; response=${unauthResponse.take(500)}",
            lowerUnauth.contains("proxy-authenticate:") && lowerUnauth.contains("basic"),
        )

        val token = Base64.encodeToString(
            "${first.username}:${first.password}".toByteArray(Charsets.UTF_8),
            Base64.NO_WRAP,
        )
        val authRequest =
            "GET ${args.tunnelHttpBase}/tt/proxy-auth?cid=proxy-auth HTTP/1.1\r\n" +
                "Host: tunnel.test:${args.httpPort}\r\nProxy-Authorization: Basic $token\r\n" +
                "Connection: close\r\n\r\n"
        val authResponse = rawProxyRequest(first.httpPort, authRequest)
        assertHttpStatus(authResponse, 200, "authenticated proxy request")
        assertTrue(
            "authenticated proxy response must reach tunnel remote=10.88.0.2: ${authResponse.take(500)}",
            authResponse.contains("remote=10.88.0.2"),
        )
        assertTrue(
            "authenticated proxy response must be server=tunnel-http",
            authResponse.contains("server=tunnel-http"),
        )

        // E3 header stripping: send the valid proxy credential as Proxy-Authorization plus
        // caller Proxy-Connection/hop-by-hop headers; the origin must not observe them. The
        // sentinel only records header-name booleans/lists, never values; the host phase-B
        // check asserts proxy_authorization_present=false and proxy_connection_present=false.
        val headerRequest =
            "GET ${args.tunnelHttpBase}/tt/proxy-headers?cid=proxy-headers HTTP/1.1\r\n" +
                "Host: tunnel.test:${args.httpPort}\r\n" +
                "Proxy-Authorization: Basic $token\r\n" +
                "Proxy-Connection: keep-alive\r\n" +
                "Keep-Alive: timeout=5\r\n" +
                "TE: trailers\r\n" +
                "Connection: close\r\n\r\n"
        val headerResponse = rawProxyRequest(first.httpPort, headerRequest)
        assertHttpStatus(headerResponse, 200, "proxy header-strip request")
        assertTrue(
            "header-strip response must reach tunnel remote=10.88.0.2: ${headerResponse.take(500)}",
            headerResponse.contains("remote=10.88.0.2"),
        )
        assertTrue(
            "header-strip response must be server=tunnel-http",
            headerResponse.contains("server=tunnel-http"),
        )

        runBlocking {
            withTimeout(20_000) { controller.disconnect() }
            assertEquals(TunnelPhase.DOWN, controller.state.value.phase)
            connectExpectSuccess(controller)
            waitForState(controller, 15_000, "tunnel UP after reconnect") {
                it.phase == TunnelPhase.UP && it.generation > 0
            }
        }
        val second = controller.proxyEndpoint.value
        assertNotNull("proxy endpoint must exist after reconnect", second)
        assertTrue(
            "credentials must rotate on every start; old=${first.credentialGeneration}, " +
                "new=${second!!.credentialGeneration}",
            second.credentialGeneration > first.credentialGeneration,
        )

        val oldAuthRequest =
            "GET ${args.tunnelHttpBase}/tt/proxy-old?cid=proxy-old HTTP/1.1\r\n" +
                "Host: tunnel.test:${args.httpPort}\r\nProxy-Authorization: Basic $token\r\n" +
                "Connection: close\r\n\r\n"
        val oldResponse = rawProxyRequest(second.httpPort, oldAuthRequest)
        assertHttpStatus(oldResponse, 407, "old credentials after rotation")
        assertFalse(
            "old credentials must not reach the sentinel",
            oldResponse.contains("remote=10.88."),
        )

        val newToken = Base64.encodeToString(
            "${second.username}:${second.password}".toByteArray(Charsets.UTF_8),
            Base64.NO_WRAP,
        )
        val newAuthRequest =
            "GET ${args.tunnelHttpBase}/tt/proxy-new?cid=proxy-new HTTP/1.1\r\n" +
                "Host: tunnel.test:${args.httpPort}\r\nProxy-Authorization: Basic $newToken\r\n" +
                "Connection: close\r\n\r\n"
        val newResponse = rawProxyRequest(second.httpPort, newAuthRequest)
        assertHttpStatus(newResponse, 200, "new credentials after rotation")
        assertTrue(
            "new credentials must reach remote=10.88.0.2: ${newResponse.take(500)}",
            newResponse.contains("remote=10.88.0.2"),
        )
        logStep(
            "proxy 407/Basic verified; credentials rotated " +
                "${first.credentialGeneration}->${second.credentialGeneration}",
        )
    }

    @Test
    fun sourceModeOverrideDirectAndUseVpn() {
        connectProfile(labA)
        val sourceId = 9001L
        assertEquals(
            "test source defaults to USE_VPN",
            komikun.vpn.prefs.SourceVpnMode.USE_VPN,
            controller.sourceMode(sourceId),
        )
        assertEquals(
            "USE_VPN source route must be PROXY",
            KunRouteAction.PROXY,
            KunNetworkRouting.sourceRoute(sourceId).action,
        )
        val sourceScope = KunRouteScope.Source { sourceId }
        val sourceClient = scopedClient(sourceScope)
        val vpnBody = fetchOk(
            sourceClient,
            "${args.tunnelHttpBase}/tt/source-vpn?cid=source-vpn",
        )
        assertSentinel(vpnBody, "tunnel-http", "10.88.0.2", "source USE_VPN")

        val sourceGenBefore = controller.sourceRouteGeneration.value
        controller.setSourceMode(sourceId, komikun.vpn.prefs.SourceVpnMode.DIRECT)
        assertTrue(
            "setSourceMode(DIRECT) must bump sourceRouteGeneration " +
                "($sourceGenBefore -> ${controller.sourceRouteGeneration.value})",
            controller.sourceRouteGeneration.value > sourceGenBefore,
        )
        assertEquals(
            "DIRECT source route must be DIRECT",
            KunRouteAction.DIRECT,
            KunNetworkRouting.sourceRoute(sourceId).action,
        )
        val directClient = scopedClient(sourceScope)
        val directBody = fetchOk(
            directClient,
            "${args.directHostBase}/dt/source-direct?cid=source-direct",
        )
        assertDirectSentinel(directBody, "source DIRECT hostname")
        // leak trap: system DNS maps tunnel.test -> 10.0.2.2, the direct sentinel; a DIRECT
        // source must not tunnel even for a tunnel hostname.
        val trapBody = fetchOk(
            directClient,
            "http://tunnel.test:${args.httpPort}/dt/source-direct-tunnelhost?cid=source-direct-trap",
        )
        assertDirectSentinel(trapBody, "source DIRECT tunnel hostname leak trap")

        val sourceGenAfterDirect = controller.sourceRouteGeneration.value
        controller.setSourceMode(sourceId, komikun.vpn.prefs.SourceVpnMode.USE_VPN)
        assertTrue(
            "setSourceMode(USE_VPN) must bump sourceRouteGeneration again",
            controller.sourceRouteGeneration.value > sourceGenAfterDirect,
        )
        val vpnClientAgain = scopedClient(sourceScope)
        val backBody = fetchOk(
            vpnClientAgain,
            "${args.tunnelHttpBase}/tt/source-vpn-back?cid=source-vpn-back",
        )
        assertSentinel(backBody, "tunnel-http", "10.88.0.2", "source back to USE_VPN")
        logStep("source mode DIRECT/USE_VPN routes and generations verified")
    }

    @Test
    fun masterSwitchOffAndOnRegeneratesClients() {
        connectProfile(labA)
        val routeGenBefore = controller.routeGeneration.value
        val sourceGenBefore = controller.sourceRouteGeneration.value

        runBlocking { withTimeout(20_000) { controller.setEnabled(false) } }
        waitForState(controller, 10_000, "tunnel retired after disabling") {
            it.phase != TunnelPhase.UP
        }
        assertEquals(
            "app route must be DIRECT while disabled",
            KunRouteAction.DIRECT,
            KunNetworkRouting.appRoute().action,
        )
        assertTrue(
            "routeGeneration must bump on master switch off",
            controller.routeGeneration.value > routeGenBefore,
        )
        assertTrue(
            "sourceRouteGeneration must bump on master switch off",
            controller.sourceRouteGeneration.value > sourceGenBefore,
        )
        val offClient = scopedClient(KunRouteScope.AppDefault)
        val offBody = fetchOk(
            offClient,
            "${args.directHostBase}/dt/switch-off?cid=switch-off",
        )
        assertDirectSentinel(offBody, "master switch off")

        val routeGenBeforeOn = controller.routeGeneration.value
        runBlocking { withTimeout(20_000) { controller.setEnabled(true) } }
        assertTrue(
            "routeGeneration must bump on master switch on",
            controller.routeGeneration.value > routeGenBeforeOn,
        )
        assertFalse(
            "enabling must not auto-start the tunnel; state=${controller.state.value}",
            controller.state.value.phase == TunnelPhase.UP,
        )
        assertEquals("active profile must remain selected", labA, controller.activeProfileId())

        runBlocking {
            connectExpectSuccess(controller)
            waitForState(controller, 15_000, "tunnel UP after explicit connect") {
                it.phase == TunnelPhase.UP && it.activeProfileId == labA
            }
        }
        val onClient = scopedClient(KunRouteScope.AppDefault)
        val onBody = fetchOk(
            onClient,
            "${args.tunnelHttpBase}/tt/switch-on?cid=switch-on",
        )
        assertSentinel(onBody, "tunnel-http", "10.88.0.2", "master switch back on")
        logStep("master switch off/on route generations and no-auto-start verified")
    }

    @Test
    fun perTargetOverrides() {
        connectProfile(labA)

        assertFalse("SYNC_YOMI defaults direct", controller.isTargetTunnelEnabled(KunRouteTarget.SYNC_YOMI))
        assertEquals(
            KunRouteAction.DIRECT,
            KunNetworkRouting.targetRoute(KunRouteTarget.SYNC_YOMI).action,
        )
        val yomiDefaultClient = scopedClient(KunRouteScope.Target(KunRouteTarget.SYNC_YOMI))
        val defaultBody = fetchOk(
            yomiDefaultClient,
            "${args.directHostBase}/dt/target-default?cid=target-default",
        )
        assertDirectSentinel(defaultBody, "SYNC_YOMI default direct")

        val routeGenBefore = controller.routeGeneration.value
        controller.setTargetTunnelEnabled(KunRouteTarget.SYNC_YOMI, true)
        assertTrue(
            "setTargetTunnelEnabled must bump routeGeneration",
            controller.routeGeneration.value > routeGenBefore,
        )
        assertEquals(
            KunRouteAction.PROXY,
            KunNetworkRouting.targetRoute(KunRouteTarget.SYNC_YOMI).action,
        )
        val yomiOnClient = scopedClient(KunRouteScope.Target(KunRouteTarget.SYNC_YOMI))
        val onBody = fetchOk(
            yomiOnClient,
            "${args.tunnelHttpBase}/tt/target-on?cid=target-on",
        )
        assertSentinel(onBody, "tunnel-http", "10.88.0.2", "SYNC_YOMI enabled")

        controller.setTargetTunnelEnabled(KunRouteTarget.SYNC_YOMI, false)
        assertEquals(
            KunRouteAction.DIRECT,
            KunNetworkRouting.targetRoute(KunRouteTarget.SYNC_YOMI).action,
        )
        val yomiOffClient = scopedClient(KunRouteScope.Target(KunRouteTarget.SYNC_YOMI))
        val offBody = fetchOk(
            yomiOffClient,
            "${args.directHostBase}/dt/target-off?cid=target-off",
        )
        assertDirectSentinel(offBody, "SYNC_YOMI disabled again")

        assertTrue(
            "EXTENSION_UPDATES defaults to tunnel",
            controller.isTargetTunnelEnabled(KunRouteTarget.EXTENSION_UPDATES),
        )
        assertEquals(
            KunRouteAction.PROXY,
            KunNetworkRouting.targetRoute(KunRouteTarget.EXTENSION_UPDATES).action,
        )
        val extClient = scopedClient(KunRouteScope.Target(KunRouteTarget.EXTENSION_UPDATES))
        val extBody = fetchOk(
            extClient,
            "${args.tunnelHttpBase}/tt/target-ext?cid=target-ext",
        )
        assertSentinel(extBody, "tunnel-http", "10.88.0.2", "EXTENSION_UPDATES default tunnel")

        assertFalse(
            "SYNC_GOOGLE_DRIVE is always direct/unavailable",
            controller.isTargetTunnelEnabled(KunRouteTarget.SYNC_GOOGLE_DRIVE),
        )
        assertEquals(
            KunRouteAction.DIRECT,
            KunNetworkRouting.targetRoute(KunRouteTarget.SYNC_GOOGLE_DRIVE).action,
        )
        controller.setTargetTunnelEnabled(KunRouteTarget.SYNC_GOOGLE_DRIVE, true)
        assertFalse(
            "SYNC_GOOGLE_DRIVE toggle must remain inert",
            controller.isTargetTunnelEnabled(KunRouteTarget.SYNC_GOOGLE_DRIVE),
        )
        assertEquals(
            KunRouteAction.DIRECT,
            KunNetworkRouting.targetRoute(KunRouteTarget.SYNC_GOOGLE_DRIVE).action,
        )
        logStep("per-target defaults, toggles and inert Google Drive verified")
    }

    @Test
    fun profileImportEncryptListSelectSwitchDelete() {
        val listed = controller.listProfiles()
        assertTrue(
            "list must contain LabA and LabB ids: ${listed.map { it.name to it.id }}",
            listed.any { it.id == labA } && listed.any { it.id == labB },
        )

        val blobDir = profilesBlobDir(context)
        val blobs: List<File> = blobDir.listFiles { file -> file.isFile && file.name.endsWith(".bin") }
            ?.toList()
            .orEmpty()
        assertTrue(
            "at least 2 encrypted .bin blobs expected under ${blobDir.path}, found ${blobs.size}",
            blobs.size >= 2,
        )
        val keyA = args.privateKeyOf(args.configA, "configA")
        val keyB = args.privateKeyOf(args.configB, "configB")
        for (blob in blobs) {
            val content = String(blob.readBytes(), Charsets.UTF_8)
            for ((label, needle) in listOf(
                "[Interface]" to "[Interface]",
                "PrivateKey" to "PrivateKey",
                "configA private key" to keyA,
                "configB private key" to keyB,
            )) {
                assertFalse(
                    "encrypted blob ${blob.name} must not contain $label in plaintext",
                    content.contains(needle),
                )
            }
        }

        connectProfile(labB)
        val bBody = fetchOk(
            scopedClient(KunRouteScope.AppDefault),
            "${args.tunnelHttpBase}/tt/profile-b?cid=profile-b",
        )
        assertSentinel(bBody, "tunnel-http", "10.88.0.3", "profile B")
        val genBeforeSwitch = controller.state.value.generation

        runBlocking {
            withTimeout(30_000) { controller.selectActiveProfile(labA) }
            waitForState(controller, 15_000, "tunnel UP for LabA after live switch") {
                it.phase == TunnelPhase.UP && it.activeProfileId == labA &&
                    it.generation > genBeforeSwitch
            }
        }
        val aBody = fetchOk(
            scopedClient(KunRouteScope.AppDefault),
            "${args.tunnelHttpBase}/tt/profile-a?cid=profile-a",
        )
        assertSentinel(aBody, "tunnel-http", "10.88.0.2", "profile A after switch")

        val countBeforeTemp = controller.listProfiles().size
        val tempId = importProfile(controller, "TempC", args.configA)
        assertEquals("TempC import adds one profile", countBeforeTemp + 1, controller.listProfiles().size)
        runBlocking { withTimeout(10_000) { assertTrue(controller.deleteProfile(tempId)) } }
        assertEquals("deleting TempC restores the count", countBeforeTemp, controller.listProfiles().size)

        val activeBeforeDelete = controller.activeProfileId()
        assertEquals("LabA must be active before deleting it", labA, activeBeforeDelete)
        runBlocking { withTimeout(20_000) { assertTrue(controller.deleteProfile(labA)) } }
        assertTrue(
            "deleting the active profile must clear activeProfileId",
            controller.activeProfileId().isBlank(),
        )
        waitForState(controller, 10_000, "tunnel retired after deleting active profile") {
            it.phase != TunnelPhase.UP
        }
        assertEquals(
            "route must FAIL with NO_ACTIVE_PROFILE",
            KunRouteAction.FAIL,
            KunNetworkRouting.appRoute().action,
        )
        assertEquals(
            "NO_ACTIVE_PROFILE",
            KunNetworkRouting.appRoute().failureCode,
        )
        val noActiveFailure = expectGetFailure(
            scopedClient(KunRouteScope.AppDefault),
            "${args.tunnelHttpBase}/tt/no-active?cid=no-active",
        )
        assertFailureCode(noActiveFailure, "NO_ACTIVE_PROFILE", "request with no active profile")
        logStep("profile import/encryption/switch/delete verified")
    }

    @Test
    fun profileSwitchAbortsInFlightRequest() {
        connectProfile(labA)
        val client = scopedClient(KunRouteScope.AppDefault)
        val url = "${args.tunnelHttpBase}/tt/slow?delay_ms=4000&cid=profile-switch-inflight"
        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit<Any> {
                try {
                    httpGet(client, url)
                } catch (t: Throwable) {
                    t
                }
            }
            // Wait long enough for the request to actually reach the lab sentinel (the host-side
            // phase-B check requires exactly one /tt/slow?cid=profile-switch-inflight entry), then
            // switch profiles while the slow response is still in flight.
            Thread.sleep(1200)
            val genBefore = controller.state.value.generation
            runBlocking { withTimeout(30_000) { controller.selectActiveProfile(labB) } }

            val outcome = try {
                future.get(10, TimeUnit.SECONDS)
            } catch (e: java.util.concurrent.TimeoutException) {
                throw AssertionError("in-flight request was not aborted by the profile switch within 10s")
            }
            if (outcome is HttpResult) {
                throw AssertionError(
                    "in-flight request must fail on profile switch, got HTTP ${outcome.code}: " +
                        outcome.body.take(200),
                )
            }
            assertTrue(
                "in-flight request must fail with an exception/cancel, got $outcome",
                outcome is Throwable,
            )

            runBlocking {
                waitForState(controller, 15_000, "tunnel UP for LabB after switch") {
                    it.phase == TunnelPhase.UP && it.activeProfileId == labB &&
                        it.generation > genBefore
                }
            }
            val afterBody = fetchOk(
                scopedClient(KunRouteScope.AppDefault),
                "${args.tunnelHttpBase}/tt/after-switch?cid=after-switch",
            )
            assertSentinel(afterBody, "tunnel-http", "10.88.0.3", "after profile switch")
            logStep("profile switch aborted the in-flight request and switched egress to 10.88.0.3")
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun noDnsFailsClosedAndOverrideAllows() {
        val noDnsId = importProfile(controller, "NoDns", args.configNoDns)
        runBlocking {
            controller.setEnabled(true)
            controller.selectActiveProfile(noDnsId)
            val noDnsFailure = connectExpectFailure(controller)
            assertFailureCode(noDnsFailure, "NO_DNS", "connect with no DNS")
            val state = controller.state.value
            assertEquals(TunnelPhase.ERROR, state.phase)
            assertEquals("NO_DNS", state.lastFailureCode)
            assertNotNull("NO_DNS must record a message", state.lastFailureMessage)
            assertMessageHasNoProfileMaterial(state.lastFailureMessage)

            withTimeout(20_000) { controller.setDnsOverride("10.88.0.53") }
            connectExpectSuccess(controller)
            waitForState(controller, 15_000, "tunnel UP for NoDns with override") {
                it.phase == TunnelPhase.UP && it.activeProfileId == noDnsId
            }
            val body = fetchOk(
                scopedClient(KunRouteScope.AppDefault),
                "${args.tunnelHttpBase}/tt/dns-override?cid=dns-override",
            )
            assertSentinel(body, "tunnel-http", "10.88.0.4", "NoDns with DNS override")

            val clearOutcome = runCatching {
                withTimeout(20_000) { controller.setDnsOverride("") }
            }
            val clearFailure = clearOutcome.exceptionOrNull()
            if (clearFailure != null && clearFailure !is TimeoutCancellationException) {
                assertFailureCode(clearFailure, "NO_DNS", "clearing DNS override on live NoDns")
            }
            assertEquals(
                "clearing the override must fail the live NoDns tunnel with NO_DNS",
                "NO_DNS",
                controller.state.value.lastFailureCode,
            )
            assertEquals(TunnelPhase.ERROR, controller.state.value.phase)

            withTimeout(20_000) { controller.disconnect() }
            assertEquals(TunnelPhase.DOWN, controller.state.value.phase)
            val noDnsAgain = connectExpectFailure(controller)
            assertFailureCode(noDnsAgain, "NO_DNS", "connect with no DNS again")
            assertEquals(TunnelPhase.ERROR, controller.state.value.phase)
            assertEquals("NO_DNS", controller.state.value.lastFailureCode)

            runCatching { withTimeout(10_000) { controller.setDnsOverride("") } }
            runCatching { withTimeout(10_000) { controller.selectActiveProfile(labA) } }
            logStep("NO_DNS fail-closed and DNS override verified")
        }
    }

    /**
     * E2 DoH-inside-tunnel proof: select the lab's app DoH provider (PREF_DOH_DNSPOD; literal
     * bootstrap IPs 1.12.12.12/120.53.53.53, TLS serverName doh.pub, no IPv6) while the profile
     * also declares a numeric DNS (app DoH wins precedence), connect, and request the test
     * hostname `appdoh.test` (absent from every lab DNS zone, answerable only by the lab's DoH
     * endpoint inside the tunnel) through the tunneled client.
     *
     * The test asserts only what it can prove here:
     *  - if the app DoH dial resolves through the tunnel (the Go backend trusts the lab user CA),
     *    the response is the tunnel sentinel page and it emits `APP_DOH_FULL_PATH`;
     *  - if the dial fails closed (TLS trust or resolution), it emits `APP_DOH_DIAL_ONLY`; the
     *    host then records `B-host-appdoh-full-path` as a limited SKIP (never a full-path PASS)
     *    and only PASSes the separate tunnel-side-dial/no-underlay-leak check when the lab
     *    `doh_conns.jsonl` shows the attempt from 10.88.x and nothing leaked to system/profile
     *    DNS or the underlay pcap.
     * Either way a response from the direct sentinel fails the test.
     */
    @Test
    fun appDohDialsAndResolvesThroughTunnel() {
        val networkPreferences = context.appGraph.networkPreferences
        val previousProvider = networkPreferences.dohProvider.get()
        try {
            networkPreferences.dohProvider.set(args.dohProviderId)
            // App DoH takes precedence over profile DNS; no override must be set.
            runBlocking { withTimeout(10_000) { controller.setDnsOverride("") } }
            connectProfile(labA)
            assertEquals(TunnelPhase.UP, controller.state.value.phase)

            val client = scopedClient(KunRouteScope.AppDefault)
            val url = "${args.appDohHttpBase}/tt/app-doh?cid=app-doh"
            val body = try {
                fetchOk(client, url)
            } catch (t: Throwable) {
                null
            }
            if (body != null) {
                // A 200 from the direct sentinel would fail here (server=direct-http).
                assertSentinel(body, "tunnel-http", "10.88.0.2", "app DoH tunnel resolution")
                emitE2eEvent("APP_DOH_FULL_PATH", mapOf("vpn_e2e_doh_outcome" to "resolved"))
                logStep("app DoH full path: appdoh.test resolved through the tunneled DoH endpoint")
            } else {
                // Dial-only outcome: the host requires a tunnel-side DoH connection attempt
                // (10.88.x), zero underlay packets/system/profile DNS, and will NOT claim a
                // full-path resolution.
                emitE2eEvent("APP_DOH_DIAL_ONLY", mapOf("vpn_e2e_doh_outcome" to "unresolved"))
                logStep("app DoH dial did not resolve (TLS trust or resolution); host verifies tunnel-side attempt only")
            }
        } finally {
            networkPreferences.dohProvider.set(previousProvider)
            runCatching { runBlocking { withTimeout(10_000) { controller.disconnect() } } }
        }
    }

    @Test
    fun directHostnamesUseSystemDns() {
        connectProfile(labA)
        val directBody = fetchOk(
            rawClient(),
            "${args.directHostBase}/dt/direct-dns?cid=direct-system-dns",
        )
        assertDirectSentinel(directBody, "direct hostname via system DNS")
        val tunnelBody = fetchOk(
            scopedClient(KunRouteScope.AppDefault),
            "${args.tunnelHttpBase}/tt/tunnel-dns?cid=tunnel-dns",
        )
        assertSentinel(tunnelBody, "tunnel-http", "10.88.0.2", "tunnel hostname via profile DNS")
        logStep("direct and tunnel DNS paths verified")
    }

    /**
     * Extension E2E coverage for the unmanaged-client path: an extension builds its own bare
     * `OkHttpClient()` (no explicit proxy, no proxy selector, no authenticator), which captures
     * the process-default `ProxySelector` wrapper installed by `App.onCreate`.
     *
     * (a) feature OFF → the selector delegates to the system path and the request reaches the
     * direct sentinel (normal/system path, no tunnel);
     * (b) feature ON + active profile but tunnel NOT UP (armed-not-ready) → the selector returns
     * the dead loopback proxy 127.0.0.1:1 and the request fails closed: no direct/tunnel sentinel
     * sees it and the request does not auto-start the tunnel;
     * (c) tunnel UP → the selector points at the feature's extension relay and fresh bare HTTP
     * and HTTPS clients reach `/tt/ext-bare-http` / `/tt/ext-bare-https` from remote 10.88.0.2
     * (caller `Proxy-Authorization`/`Proxy-Connection` stripped at the origin, asserted host-side);
     * (d) tunnel stopped while armed → fail closed again with the relay closed; feature disabled →
     * delegation resumes to the direct sentinel with no tunnel leak.
     *
     * Every request uses a fresh bare client (fresh connection pool), and none sets a proxy.
     */
    @Test
    fun bareOkHttpExtensionClientFollowsFeatureState() {
        assertTrue(
            "the process-default ProxySelector wrapper must be installed by App.onCreate",
            KunDefaultProxySelector.isInstalled(),
        )
        // (a) Feature OFF (setUp reset it): system/delegated path reaches the direct sentinel.
        assertFalse("setUp must leave the feature disabled", controller.preferences.isEnabled())
        val offBody = fetchOk(
            bareOkHttpClient(),
            "${args.directHostBase}/dt/ext-bare-off?cid=ext-bare-off",
        )
        assertDirectSentinel(offBody, "bare extension client feature off")
        assertDirectProxyDecision(
            "${args.directHostBase}/dt/ext-bare-off",
            "bare extension client feature off",
        )

        // (b) Armed-not-ready: feature ON + active profile, tunnel NOT started.
        runBlocking {
            controller.selectActiveProfile(labA)
            controller.setEnabled(true)
        }
        assertFalse(
            "enabling must not auto-start the tunnel; state=${controller.state.value}",
            controller.state.value.phase == TunnelPhase.UP,
        )
        val genBeforeArmed = controller.state.value.generation
        assertDeadLoopbackProxyDecision(
            "${args.directHostBase}/dt/ext-bare-armed",
            "armed-not-ready direct hostname",
        )
        assertDeadLoopbackProxyDecision(
            "${args.tunnelHttpBase}/tt/ext-bare-armed",
            "armed-not-ready tunnel hostname",
        )
        val armedDirectFailure = expectGetFailure(
            bareOkHttpClient(),
            "${args.directHostBase}/dt/ext-bare-armed?cid=ext-bare-armed",
        )
        assertTrue(
            "armed-not-ready request must fail with an IO failure, got $armedDirectFailure",
            armedDirectFailure is IOException,
        )
        val armedTunnelFailure = expectGetFailure(
            bareOkHttpClient(),
            "${args.tunnelHttpBase}/tt/ext-bare-armed?cid=ext-bare-armed",
        )
        assertTrue(
            "armed-not-ready tunnel request must fail with an IO failure, got $armedTunnelFailure",
            armedTunnelFailure is IOException,
        )
        assertNull(
            "the extension relay must not bind while armed-not-ready",
            extensionRelayEndpoint(controller),
        )
        assertEquals(
            "a fail-closed request must not start the tunnel",
            genBeforeArmed,
            controller.state.value.generation,
        )
        assertTrue(
            "the tunnel must remain idle after a fail-closed request; state=${controller.state.value}",
            controller.state.value.phase != TunnelPhase.UP &&
                controller.state.value.phase != TunnelPhase.STARTING,
        )

        // (c) Tunnel UP: bare HTTP and HTTPS clients ride the extension relay to 10.88.0.2.
        connectProfile(labA)
        val extEndpoint = waitForExtensionRelayEndpoint(controller, present = true, timeoutMs = 15_000)
        assertNotNull("extension relay endpoint must be bound once the tunnel is UP", extEndpoint)
        val extPort = extEndpoint!!.port
        assertTrue("extension relay port in range", extPort in 1024..65535)
        // The relay binds inside the observer's refresh; wait until the atomic selector snapshot
        // also names that port before sending traffic.
        waitFor(10_000, "extension selector snapshot to point at the relay port $extPort") {
            val proxies = selectDefaultProxies("${args.tunnelHttpBase}/tt/ext-bare-http")
            proxies.size == 1 &&
                proxies[0].type() == Proxy.Type.HTTP &&
                (proxies[0].address() as? InetSocketAddress)?.hostString == "127.0.0.1" &&
                (proxies[0].address() as? InetSocketAddress)?.port == extPort
        }
        assertRelayProxyDecision(
            "${args.tunnelHttpBase}/tt/ext-bare-http",
            extPort,
            "tunnel UP HTTP",
        )
        // Caller proxy headers must be stripped by the relay (asserted at the origin host-side);
        // the value is a placeholder, never a real credential.
        val httpRequest = Request.Builder()
            .url("${args.tunnelHttpBase}/tt/ext-bare-http?cid=ext-bare-http")
            .header("Proxy-Authorization", "Basic dGVzdDp0ZXN0")
            .header("Proxy-Connection", "keep-alive")
            .get()
            .build()
        val httpBody = bareOkHttpClient().newCall(httpRequest).execute().use { response ->
            assertEquals("bare extension HTTP status", 200, response.code)
            response.body.string()
        }
        assertSentinel(httpBody, "tunnel-http", "10.88.0.2", "bare extension HTTP")

        if (args.httpsEnabled) {
            assertRelayProxyDecision(
                "${args.tunnelHttpsBase}/tt/ext-bare-https",
                extPort,
                "tunnel UP HTTPS",
            )
            val httpsBody = fetchOk(
                bareOkHttpClient(),
                "${args.tunnelHttpsBase}/tt/ext-bare-https?cid=ext-bare-https",
            )
            assertSentinel(httpsBody, "tunnel-https", "10.88.0.2", "bare extension HTTPS")
        }

        // (d) Tunnel stopped while still armed: fail closed, relay closed.
        runBlocking { withTimeout(20_000) { controller.disconnect() } }
        waitForState(controller, 10_000, "tunnel not UP after disconnect") {
            it.phase != TunnelPhase.UP && it.phase != TunnelPhase.STARTING
        }
        waitForExtensionRelayEndpoint(controller, present = false, timeoutMs = 10_000)
        assertDeadLoopbackProxyDecision(
            "${args.directHostBase}/dt/ext-bare-stopped",
            "stopped direct hostname",
        )
        assertDeadLoopbackProxyDecision(
            "${args.tunnelHttpBase}/tt/ext-bare-stopped",
            "stopped tunnel hostname",
        )
        val stoppedDirectFailure = expectGetFailure(
            bareOkHttpClient(),
            "${args.directHostBase}/dt/ext-bare-stopped?cid=ext-bare-stopped",
        )
        assertTrue(
            "stopped request must fail closed with an IO failure, got $stoppedDirectFailure",
            stoppedDirectFailure is IOException,
        )
        val stoppedTunnelFailure = expectGetFailure(
            bareOkHttpClient(),
            "${args.tunnelHttpBase}/tt/ext-bare-stopped?cid=ext-bare-stopped",
        )
        assertTrue(
            "stopped tunnel request must fail closed with an IO failure, got $stoppedTunnelFailure",
            stoppedTunnelFailure is IOException,
        )

        // Feature disabled: delegation resumes, direct sentinel reachable, relay still closed.
        runBlocking { withTimeout(20_000) { controller.setEnabled(false) } }
        waitForExtensionRelayEndpoint(controller, present = false, timeoutMs = 10_000)
        assertDirectProxyDecision(
            "${args.directHostBase}/dt/ext-bare-disabled",
            "bare extension client feature disabled",
        )
        val disabledBody = fetchOk(
            bareOkHttpClient(),
            "${args.directHostBase}/dt/ext-bare-disabled?cid=ext-bare-disabled",
        )
        assertDirectSentinel(disabledBody, "bare extension client feature disabled")
        logStep(
            "bare OkHttp extension client: off=direct, armed=fail-closed(dead proxy), " +
                "UP=relay(10.88.0.2), stopped=fail-closed, disabled=direct",
        )
    }

    private fun selectDefaultProxies(uri: String): List<Proxy> {
        val selector = ProxySelector.getDefault()
        assertNotNull("process default ProxySelector must not be null", selector)
        return selector!!.select(URI(uri))
    }

    private fun assertDirectProxyDecision(uri: String, context: String) {
        val proxies = selectDefaultProxies(uri)
        assertEquals("$context: selector must return exactly one proxy", 1, proxies.size)
        assertEquals(
            "$context: expected a DIRECT (NO_PROXY) decision, got ${proxies[0]}",
            Proxy.Type.DIRECT,
            proxies[0].type(),
        )
    }

    private fun assertDeadLoopbackProxyDecision(uri: String, context: String) {
        val proxies = selectDefaultProxies(uri)
        assertEquals("$context: selector must return exactly one proxy", 1, proxies.size)
        val proxy = proxies[0]
        assertEquals("$context: expected an HTTP proxy, got $proxy", Proxy.Type.HTTP, proxy.type())
        val address = proxy.address() as InetSocketAddress
        assertEquals("$context: dead proxy host", "127.0.0.1", address.hostString)
        assertEquals("$context: dead proxy port", 1, address.port)
    }

    private fun assertRelayProxyDecision(uri: String, expectedPort: Int, context: String) {
        val proxies = selectDefaultProxies(uri)
        assertEquals("$context: selector must return exactly one proxy", 1, proxies.size)
        val proxy = proxies[0]
        assertEquals("$context: expected an HTTP proxy, got $proxy", Proxy.Type.HTTP, proxy.type())
        val address = proxy.address() as InetSocketAddress
        assertEquals("$context: relay proxy host", "127.0.0.1", address.hostString)
        assertEquals("$context: relay proxy port", expectedPort, address.port)
    }

    private fun assertHttpStatus(response: String, code: Int, context: String) {
        val statusLine = response.lineSequence().firstOrNull().orEmpty()
        val matches = Regex("^HTTP/1\\.[01] $code\\b").containsMatchIn(statusLine.trim())
        assertTrue(
            "$context: expected HTTP $code, got status line '$statusLine' " +
                "(response=${response.take(400)})",
            matches,
        )
    }
}
