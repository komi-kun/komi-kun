// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.e2e

import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import komikun.network.KunNetworkRouting
import komikun.network.KunRouteAction
import komikun.network.KunRouteScope
import komikun.network.KunRouteTarget
import komikun.vpn.tunnel.TunnelPhase
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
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
        logStep("direct traffic reached the direct sentinel while tunnel is UP")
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
                "Host: tunnel.test\r\nConnection: close\r\n\r\n"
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
                "Host: tunnel.test\r\nProxy-Authorization: Basic $token\r\n" +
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
                "Host: tunnel.test\r\nProxy-Authorization: Basic $token\r\n" +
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
                "Host: tunnel.test\r\nProxy-Authorization: Basic $newToken\r\n" +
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
            "http://tunnel.test:${args.directPort}/dt/source-direct-tunnelhost?cid=source-direct-trap",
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
