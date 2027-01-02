// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.e2e

import androidx.test.ext.junit.runners.AndroidJUnit4
import eu.kanade.tachiyomi.network.WebViewProxy
import komikun.network.KunNetworkRouting
import komikun.network.KunRouteAction
import komikun.network.KunRouteScope
import komikun.network.KunWebViewProxyController
import komikun.network.KunWebViewProxyOwner
import komikun.vpn.prefs.SourceVpnMode
import komikun.vpn.prefs.SourceWebRtcMitigation
import komikun.vpn.tunnel.TunnelPhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.app.di.appGraph
import okhttp3.Authenticator
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.Closeable
import java.io.File
import java.io.IOException

/**
 * Granted phase WebView suite: drives real WebViews through the global-only WebView routing
 * architecture (process-wide `PROXY_OVERRIDE` + the app-owned loopback relay for the whole
 * feature-enabled + WebView-tunneling-enabled period, per-source DIRECT is OkHttp-only for
 * WebViews, extension-created raw WebViews are not gated and share the same global route).
 *
 * Most tests use the debug-only [VpnE2eWebViewActivity], which mirrors the production gate
 * (`rememberVpnWebViewGate` / `VpnWebViewGate` · session acquired off-main before any WebView is
 * created · document-start WebRTC mitigation applied before the first load only when the session
 * uses the proxy and the resolved setting is on). The raw-extension tests use
 * [VpnE2eRawWebViewActivity], a plain `WebView(context)` with no gate/session/lease/mitigation.
 */
@RunWith(AndroidJUnit4::class)
class VpnE2eWebViewTest {

    private val context = VPN_E2E_CONTEXT
    private val controller get() = context.vpnE2eController
    private lateinit var args: E2eArgs
    private lateinit var labA: String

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
            controller.setEnabled(true)
            controller.selectActiveProfile(labA)
            connectExpectSuccess(controller)
            waitForState(controller, 15_000, "tunnel UP for LabA") {
                it.phase == TunnelPhase.UP && it.activeProfileId == labA && it.generation > 0
            }
        }
    }

    @After
    fun tearDown() {
        runBlocking { resetVpnState(controller) }
    }

    private fun setTunneling(enabled: Boolean) {
        runBlocking { withTimeout(25_000) { controller.setWebViewTunneling(enabled) } }
    }

    private fun setFeatureEnabled(enabled: Boolean) {
        runBlocking { withTimeout(25_000) { controller.setEnabled(enabled) } }
    }

    private fun waitRawPageOk(raw: RawWebViewDriver, url: String, label: String) {
        val page = raw.waitForPage(url)
        assertNull(
            "$label: page load must not fail for $url (code=${page.loadErrorCode}, " +
                "description=${page.loadErrorDescription})",
            page.loadErrorDescription,
        )
        assertNull(
            "$label: page must not receive an HTTP error for $url " +
                "(code=${page.httpErrorCode}, reason=${page.httpErrorDescription})",
            page.httpErrorCode,
        )
        assertTrue(
            "$label: page must finish loading for $url (finished=${page.pageFinished}, " +
                "finishedUrl=${page.pageFinishedUrl})",
            page.pageFinished,
        )
    }

    private fun assertRawFailClosed(raw: RawWebViewDriver, label: String) {
        val page = raw.waitForPage()
        val body = raw.evalString("document.body.innerText").orEmpty()
        assertFalse(
            "$label: fail-closed load must not render a sentinel body; body=${body.take(300)}",
            body.contains("server="),
        )
        assertFalse(
            "$label: fail-closed load must not render a tunnel remote; body=${body.take(300)}",
            body.contains("remote=10.88"),
        )
        assertTrue(
            "$label: expected a fail-closed response/error (httpError=${page.httpErrorCode}/" +
                "${page.httpErrorDescription}, loadError=${page.loadErrorCode}/${page.loadErrorDescription})",
            page.httpErrorCode == 502 || page.loadErrorDescription != null,
        )
        logStep("$label failed closed (httpError=${page.httpErrorCode}, loadError=${page.loadErrorDescription})")
    }

    private fun assertRawMitigationNotApplied(raw: RawWebViewDriver, label: String) {
        val obj = raw.evalObject(MITIGATION_PROBE_JS)
        assertMitigationProbe(obj, expectedShadowed = false, context = "$label (raw extension WebView)")
    }

    private fun rawBodyText(raw: RawWebViewDriver): String =
        raw.evalString("document.body.innerText").orEmpty()

    private fun assertRelayReturns502(port: Int, pathAndQuery: String, label: String) {
        val response = rawProxyRequest(
            port,
            "GET http://tunnel.test:${args.httpPort}$pathAndQuery HTTP/1.1\r\n" +
                "Host: tunnel.test:${args.httpPort}\r\nConnection: close\r\n\r\n",
        )
        assertTrue(
            "$label: relay must fail closed with HTTP 502; got ${response.take(240)}",
            response.startsWith("HTTP/1.1 502"),
        )
    }

    private fun expectAcquireFailure(): Throwable {
        try {
            runBlocking { withTimeout(15_000) { KunNetworkRouting.acquireWebViewSession(null) } }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            return e
        }
        throw AssertionError("acquireWebViewSession was expected to fail closed but succeeded")
    }

    private fun waitPageOk(driver: WebViewSessionDriver, url: String) {
        val activity = driver.waitForPage(url)
        assertNull(
            "page load must not fail for $url (code=${activity.loadErrorCode}, " +
                "description=${activity.loadErrorDescription})",
            activity.loadErrorDescription,
        )
        assertTrue(
            "page must finish loading for $url (finished=${activity.pageFinished}, " +
                "finishedUrl=${activity.pageFinishedUrl})",
            activity.pageFinished,
        )
    }

    private fun bodyText(driver: WebViewSessionDriver): String =
        driver.evalString("document.body.innerText").orEmpty()

    private fun assertProbe(driver: WebViewSessionDriver, shadowed: Boolean, label: String) {
        val obj = driver.evalObject(MITIGATION_PROBE_JS)
        assertMitigationProbe(obj, shadowed, label)
    }

    private fun assertIframeProbe(driver: WebViewSessionDriver, shadowed: Boolean, cid: String) {
        val script = """(function(){
  window.__e2eIframeResult = '__pending__';
  var f=document.createElement('iframe');
  f.id='e2e-frame';
  f.src='/tt/iframe?cid=$cid';
  f.onload=function(){
    try{
      var w=f.contentWindow;
      var names=['RTCPeerConnection','webkitRTCPeerConnection','RTCDataChannel','WebTransport'];
      var out={};
      for(var i=0;i<names.length;i++){
        var n=names[i]; var d=null;
        try{ d=Object.getOwnPropertyDescriptor(w,n); }catch(e){}
        out[n]={type:typeof w[n], own:Object.prototype.hasOwnProperty.call(w,n), writable:d?d.writable:null, configurable:d?d.configurable:null};
      }
      out.fetch=typeof w.fetch;
      out.XMLHttpRequest=typeof w.XMLHttpRequest;
      out.WebSocket=typeof w.WebSocket;
      window.__e2eIframeResult=out;
    }catch(e){ window.__e2eIframeResult={error:String(e)}; }
  };
  document.body.appendChild(f);
  return 'created';
})()"""
        driver.eval(script)
        var raw: String? = null
        waitFor(20_000, "iframe mitigation probe result") {
            val current = driver.eval("window.__e2eIframeResult")
            raw = current
            current != null && current != "null" && current != "\"__pending__\""
        }
        val obj = try {
            JSONObject(raw!!)
        } catch (e: Exception) {
            fail("iframe probe result is not a JSON object: ${raw?.take(300)}")
            return
        }
        if (obj.has("error")) {
            fail("iframe probe failed in page: ${obj.optString("error")}")
        }
        assertMitigationProbe(obj, shadowed, "iframe ($cid)")
    }

    private fun assertFetchThroughTunnel(
        driver: WebViewSessionDriver,
        pathAndQuery: String,
        expectedServer: String = "tunnel-http",
    ) {
        val start = """(function(){
  window.__e2eFetchResult='__pending__';
  fetch('$pathAndQuery').then(function(r){return r.text();})
    .then(function(t){window.__e2eFetchResult=t;})
    .catch(function(e){window.__e2eFetchResult='ERR:'+e;});
  return 'started';
})()"""
        driver.eval(start)
        var result: String? = null
        waitFor(20_000, "fetch($pathAndQuery) through tunnel") {
            val value = driver.evalString("window.__e2eFetchResult")
            result = value
            value != null && value != "__pending__"
        }
        val text = result
        assertNotNull("fetch result must arrive", text)
        assertFalse("fetch failed: ${text?.take(300)}", text!!.startsWith("ERR:"))
        assertSentinel(text, expectedServer, "10.88.0.2", "JS fetch")
    }

    @Test
    fun webViewLoadsHttpHostnameAndIpLiteralThroughRelay() {
        val firstUrl = "${args.tunnelHttpBase}/tt/wv-http?cid=wv-http"
        WebViewSessionDriver(context, firstUrl).use { driver ->
            val acquired = driver.waitForAcquire()
            assertTrue(
                "WebView session acquire must succeed; code=${acquired.acquireFailureCode} " +
                    "message=${acquired.acquireFailureMessage}",
                acquired.acquireSucceeded,
            )
            assertTrue("tunneled WebView session must use the proxy", acquired.sessionUsesProxy)
            assertTrue("session must be valid", acquired.session?.isValid == true)
            waitPageOk(driver, firstUrl)
            val body = bodyText(driver)
            assertSentinel(body, "tunnel-http", "10.88.0.2", "WebView HTTP hostname")

            val ipUrl = "${args.tunnelHttpIpBase}/tt/wv-ip?cid=wv-ip"
            driver.loadUrlAndReset(ipUrl)
            waitPageOk(driver, ipUrl)
            val ipBody = bodyText(driver)
            assertSentinel(ipBody, "tunnel-http", "10.88.0.2", "WebView HTTP IP literal")
            assertTrue("session must remain valid", acquired.session?.isValid == true)
            logStep("WebView loaded HTTP hostname and IP literal through the relay")
        }
    }

    @Test
    fun webViewLoadsHttpsHostnameAndIpLiteralThroughRelay() {
        requireHttps(args)
        val firstUrl = "${args.tunnelHttpsBase}/tt/wv-https?cid=wv-https"
        WebViewSessionDriver(context, firstUrl).use { driver ->
            val acquired = driver.waitForAcquire()
            assertTrue(
                "WebView session acquire must succeed; code=${acquired.acquireFailureCode}",
                acquired.acquireSucceeded,
            )
            assertTrue(acquired.sessionUsesProxy)
            waitPageOk(driver, firstUrl)
            val body = bodyText(driver)
            assertSentinel(body, "tunnel-https", "10.88.0.2", "WebView HTTPS hostname")

            val ipUrl = "${args.tunnelHttpsIpBase}/tt/wv-https-ip?cid=wv-https-ip"
            driver.loadUrlAndReset(ipUrl)
            waitPageOk(driver, ipUrl)
            val ipBody = bodyText(driver)
            assertSentinel(ipBody, "tunnel-https", "10.88.0.2", "WebView HTTPS IP literal")
            logStep("WebView loaded HTTPS hostname and IP literal through the relay")
        }
    }

    @Test
    fun relayShellAccessibleWhileGlobalModeActiveAndClosedOnDeactivation() {
        val ackDir = context.filesDir
        val readyAck = File(ackDir, "e2e_relay_ready_ack")
        val closedAck = File(ackDir, "e2e_relay_closed_ack")
        readyAck.delete()
        closedAck.delete()
        val session = runBlocking { withTimeout(30_000) { KunNetworkRouting.acquireWebViewSession(null) } }
        try {
            assertTrue("session must use the proxy", session.usesProxy)
            assertTrue("session must be valid", session.isValid)
            val endpoint = waitForRelayEndpoint(controller, present = true, timeoutMs = 10_000)
                ?: throw AssertionError("relay endpoint must be bound in global mode")
            assertEquals("relay must bind loopback", "127.0.0.1", endpoint.host)
            assertTrue("relay port must be positive", endpoint.port > 0)

            // The host runner issues the request from the shell UID (2000) — a different local
            // UID, exactly the exposure the unauthenticated loopback relay has while global
            // WebView routing is active — and writes its combined output into an ack file in this
            // app's files dir (run-as). The test asserts on that real shell-UID result.
            emitE2eEvent("RELAY_READY", mapOf("vpn_e2e_relay_port" to endpoint.port.toString()))
            waitFor(60_000, "host shell-UID relay check while global mode active (ack ${readyAck.path})") {
                readyAck.exists()
            }
            val alive = readyAck.readText(Charsets.UTF_8)
            assertTrue(
                "shell UID must reach the tunnel through the live relay; " +
                    "output=${alive.take(600)}",
                alive.contains("remote=10.88.0.2"),
            )

            // Closing the last app session must NOT stop the global relay/override (extension
            // WebViews have no session and rely on the globally bound relay).
            session.close()
            waitFor(5_000, "global relay stays bound on the same port after the last app session close") {
                relayEndpoint(controller)?.port == endpoint.port
            }

            // Deactivating global WebView mode (tunneling off) clears the override and stops the
            // relay; the host then proves the closed port no longer reaches the tunnel.
            setTunneling(false)
            waitForRelayEndpoint(controller, present = false, timeoutMs = 10_000)
            emitE2eEvent("RELAY_CLOSED")
            waitFor(45_000, "host shell-UID relay check after deactivation (ack ${closedAck.path})") {
                closedAck.exists()
            }
            val closed = closedAck.readText(Charsets.UTF_8)
            assertFalse(
                "a stopped relay must never reach the tunnel; output=${closed.take(600)}",
                closed.contains("remote=10.88"),
            )
            val failed = closed.isBlank() ||
                closed.contains("refused", ignoreCase = true) ||
                closed.contains("Failed", ignoreCase = true) ||
                closed.contains("Empty reply", ignoreCase = true) ||
                closed.contains("timed out", ignoreCase = true)
            assertTrue(
                "a stopped relay must fail the request; output=${closed.take(600)}",
                failed,
            )
            logStep("global relay stays bound after last app session close; deactivation closes it")
        } finally {
            runCatching { session.close() }
            runCatching { readyAck.delete() }
            runCatching { closedAck.delete() }
            runCatching { setTunneling(true) }
        }
    }

    @Test
    fun mitigationOnShadowsWebRtcAndTransportWhileFetchWorks() {
        requireHttps(args)
        controller.setWebRtcMitigation(true)
        // HTTPS page: WebTransport is only exposed in secure contexts, so the shadowing of the
        // real WebTransport constructor (not just an already-undefined global) is exercised here.
        val url = "${args.tunnelHttpsBase}/tt/mitigation-page?cid=mitigation-on"
        WebViewSessionDriver(context, url).use { driver ->
            val acquired = driver.waitForAcquire()
            assertTrue("acquire must succeed", acquired.acquireSucceeded)
            assertTrue("mitigation must have been applied", acquired.mitigationApplied)
            waitPageOk(driver, url)
            assertSentinel(bodyText(driver), "tunnel-https", "10.88.0.2", "mitigation page")
            assertProbe(driver, shadowed = true, label = "main frame mitigation ON")
            assertIframeProbe(driver, shadowed = true, cid = "mitigation-on-iframe")
            assertFetchThroughTunnel(
                driver,
                "/tt/mitigation-fetch?cid=mitigation-on-fetch",
                expectedServer = "tunnel-https",
            )
            logStep("mitigation ON: WebRTC/WebTransport shadowed, fetch works (main + iframe)")
        }
    }

    @Test
    fun mitigationOffRestoresGlobalsWhileProxyingContinues() {
        requireHttps(args)
        controller.setWebRtcMitigation(false)
        // HTTPS page so WebTransport is a real constructor that must be restored (not shadowed).
        val url = "${args.tunnelHttpsBase}/tt/mitigation-off?cid=mitigation-off"
        WebViewSessionDriver(context, url).use { driver ->
            val acquired = driver.waitForAcquire()
            assertTrue("acquire must succeed", acquired.acquireSucceeded)
            assertTrue("session must still use the proxy", acquired.sessionUsesProxy)
            assertFalse("mitigation must not be applied when disabled", acquired.mitigationApplied)
            waitPageOk(driver, url)
            assertSentinel(bodyText(driver), "tunnel-https", "10.88.0.2", "mitigation off page")
            assertProbe(driver, shadowed = false, label = "mitigation OFF")
            logStep("mitigation OFF: globals restored, proxying continues")
        }
    }

    @Test
    fun perSourceMitigationOverrideBothDirections() {
        try {
            // Global ON + source DISABLED -> no mitigation, still proxied.
            controller.setWebRtcMitigation(true)
            controller.setSourceWebRtcMitigation(2001, SourceWebRtcMitigation.DISABLED)
            val url1 = "${args.tunnelHttpBase}/tt/src-2001?cid=src-2001"
            WebViewSessionDriver(context, url1, sourceId = 2001).use { driver ->
                val acquired = driver.waitForAcquire()
                assertTrue("acquire must succeed", acquired.acquireSucceeded)
                assertTrue("source 2001 must still proxy", acquired.sessionUsesProxy)
                assertFalse("DISABLED override must skip mitigation", acquired.mitigationApplied)
                waitPageOk(driver, url1)
                assertSentinel(bodyText(driver), "tunnel-http", "10.88.0.2", "source 2001 page")
                assertProbe(driver, shadowed = false, label = "global ON + source DISABLED")
            }

            // Global OFF + source ENABLED -> mitigation applied, still proxied.
            controller.setWebRtcMitigation(false)
            controller.setSourceWebRtcMitigation(2002, SourceWebRtcMitigation.ENABLED)
            val url2 = "${args.tunnelHttpBase}/tt/src-2002?cid=src-2002"
            WebViewSessionDriver(context, url2, sourceId = 2002).use { driver ->
                val acquired = driver.waitForAcquire()
                assertTrue("acquire must succeed", acquired.acquireSucceeded)
                assertTrue("source 2002 must still proxy", acquired.sessionUsesProxy)
                assertTrue("ENABLED override must apply mitigation", acquired.mitigationApplied)
                waitPageOk(driver, url2)
                assertSentinel(bodyText(driver), "tunnel-http", "10.88.0.2", "source 2002 page")
                assertProbe(driver, shadowed = true, label = "global OFF + source ENABLED")
            }

            // Global OFF + INHERIT -> no mitigation, still proxied.
            controller.setSourceWebRtcMitigation(2003, SourceWebRtcMitigation.INHERIT)
            val url3 = "${args.tunnelHttpBase}/tt/src-2003?cid=src-2003"
            WebViewSessionDriver(context, url3, sourceId = 2003).use { driver ->
                val acquired = driver.waitForAcquire()
                assertTrue("acquire must succeed", acquired.acquireSucceeded)
                assertTrue("source 2003 must still proxy", acquired.sessionUsesProxy)
                assertFalse("INHERIT must follow global OFF", acquired.mitigationApplied)
                waitPageOk(driver, url3)
                assertSentinel(bodyText(driver), "tunnel-http", "10.88.0.2", "source 2003 page")
                assertProbe(driver, shadowed = false, label = "global OFF + source INHERIT")
            }
            logStep("per-source mitigation override verified in both directions")
        } finally {
            controller.setWebRtcMitigation(true)
            controller.setSourceWebRtcMitigation(2001, SourceWebRtcMitigation.INHERIT)
            controller.setSourceWebRtcMitigation(2002, SourceWebRtcMitigation.INHERIT)
            controller.setSourceWebRtcMitigation(2003, SourceWebRtcMitigation.INHERIT)
        }
    }

    @Test
    fun directWebViewIsNeverInjected() {
        controller.setWebRtcMitigation(true)
        setTunneling(false)
        val url = "${args.directHostBase}/dt/wv-direct?cid=wv-direct"
        try {
            WebViewSessionDriver(context, url).use { driver ->
                val acquired = driver.waitForAcquire()
                assertTrue(
                    "direct WebView acquire must succeed; code=${acquired.acquireFailureCode}",
                    acquired.acquireSucceeded,
                )
                assertFalse("direct WebView session must not use proxy", acquired.sessionUsesProxy)
                assertFalse("mitigation must never be injected into a direct WebView", acquired.mitigationApplied)
                waitPageOk(driver, url)
                val body = bodyText(driver)
                assertDirectSentinel(body, "direct WebView")
                assertFalse("direct WebView body must not show tunnel remote", body.contains("remote=10.88"))
                assertProbe(driver, shadowed = false, label = "direct WebView")
                logStep("direct WebView: no mitigation injected, direct sentinel loaded")
            }
        } finally {
            setTunneling(true)
        }
    }

    @Test
    fun productionGateBlocksThenRetriesAfterReconnect() {
        runBlocking { withTimeout(20_000) { controller.disconnect() } }
        waitFor(10_000, "tunnel latched DOWN") { controller.state.value.phase == TunnelPhase.DOWN }
        val url = "${args.tunnelHttpBase}/tt/gate-retry?cid=gate-retry"
        WebViewSessionDriver(context, url).use { driver ->
            val blocked = driver.waitForAcquire()
            assertFalse("production gate must block while tunnel is latched down", blocked.acquireSucceeded)
            assertEquals("USER_DISCONNECTED", blocked.acquireFailureCode)
            assertNull("no WebView may be created while blocked", blocked.webView)
            assertFalse("no page may start loading while blocked", blocked.loadStarted)

            // Explicit reconnect; a tunnel-state change alone must not auto-reacquire the gate.
            runBlocking {
                connectExpectSuccess(controller)
                waitForState(controller, 15_000, "tunnel UP before gate retry") {
                    it.phase == TunnelPhase.UP
                }
            }
            Thread.sleep(500)
            val stillBlocked = driver.waitForAcquire()
            assertFalse(
                "blocked gate must stay blocked until Retry (no auto-restart loop)",
                stillBlocked.acquireSucceeded,
            )

            driver.retryGate()
            val recovered = driver.waitForAcquireSuccess()
            assertTrue("gate retry must acquire a proxy session", recovered.sessionUsesProxy)
            waitPageOk(driver, url)
            assertSentinel(bodyText(driver), "tunnel-http", "10.88.0.2", "gate retry page")
            logStep("production gate blocked, stayed blocked, retry acquired and loaded")
        }
    }

    @Test
    fun crossOriginSandboxedAndSrcdocIframesAreMitigated() {
        requireHttps(args)
        controller.setWebRtcMitigation(true)
        val url = "${args.tunnelHttpsBase}/tt/frames-page?cid=mitigation-frames"
        WebViewSessionDriver(context, url).use { driver ->
            val acquired = driver.waitForAcquire()
            assertTrue("acquire must succeed", acquired.acquireSucceeded)
            assertTrue("mitigation must have been applied", acquired.mitigationApplied)
            waitPageOk(driver, url)
            var results: JSONObject? = null
            waitFor(25_000, "cross-origin/sandboxed/srcdoc iframe probes") {
                val current = runCatching { driver.evalObject("window.__e2eFrameResults") }.getOrNull()
                if (current != null &&
                    current.has("cross-origin") &&
                    current.has("sandboxed") &&
                    current.has("srcdoc")
                ) {
                    results = current
                    true
                } else {
                    false
                }
            }
            val obj = results ?: throw AssertionError("frame probe results missing")
            for (cid in listOf("cross-origin", "sandboxed", "srcdoc")) {
                assertMitigationProbe(
                    obj.getJSONObject(cid),
                    expectedShadowed = true,
                    context = "iframe ($cid)",
                )
            }
            logStep("mitigation shadowed in cross-origin, sandboxed and srcdoc iframes")
        }
    }

    @Test
    fun globalModeTransitionsBetweenProxyAndDirectWithoutWebViewBusy() {
        // Global-only routing: activating global mode installs the process-wide override; its
        // deactivation confirms the clear and stops the relay, then direct sessions open without an
        // opposite-route conflict once the (now invalid) proxy session is closed. Re-enabling global
        // mode invalidates a held direct session; the direct/proxy bounded-wait conflict remains
        // pinned in the JVM WebViewProxySessionManager tests.
        val proxySession = runBlocking { withTimeout(30_000) { KunNetworkRouting.acquireWebViewSession(null) } }
        try {
            assertTrue("held session must use the proxy", proxySession.usesProxy)
            assertTrue("held session must be valid", proxySession.isValid)
            assertNotNull("relay must be bound in global mode", relayEndpoint(controller))

            setTunneling(false)
            waitForRelayEndpoint(controller, present = false, timeoutMs = 10_000)
            assertFalse("held proxy session must be invalid once global mode is inactive", proxySession.isValid)
            proxySession.close()

            val directSession = runBlocking { withTimeout(15_000) { KunNetworkRouting.acquireWebViewSession(null) } }
            try {
                assertFalse("direct session must not use the proxy", directSession.usesProxy)
                assertTrue("direct session must be valid with the override cleared", directSession.isValid)

                setTunneling(true)
                waitFor(10_000, "relay binds when global mode is re-enabled") {
                    relayEndpoint(controller) != null
                }
                assertFalse("direct session must be invalid once global mode is active", directSession.isValid)
            } finally {
                runCatching { directSession.close() }
            }

            val proxyAgain = runBlocking { withTimeout(15_000) { KunNetworkRouting.acquireWebViewSession(null) } }
            try {
                assertTrue("proxy session acquires after global mode is re-enabled", proxyAgain.usesProxy)
                assertTrue("re-acquired proxy session must be valid", proxyAgain.isValid)
            } finally {
                runCatching { proxyAgain.close() }
            }
            logStep("global mode transitions proxy<->direct with confirmed clear and no WEBVIEW_BUSY")
        } finally {
            runCatching { proxySession.close() }
            runCatching { setTunneling(true) }
        }
    }

    @Test
    fun liveMitigationChangeAppliesOnlyToNewWebView() {
        requireHttps(args)
        controller.setWebRtcMitigation(true)
        val oldUrl = "${args.tunnelHttpsBase}/tt/live-mitigation-old?cid=live-mitigation-old"
        WebViewSessionDriver(context, oldUrl).use { oldDriver ->
            val oldAcquired = oldDriver.waitForAcquire()
            assertTrue("old acquire must succeed", oldAcquired.acquireSucceeded)
            assertTrue("old WebView must get mitigation", oldAcquired.mitigationApplied)
            waitPageOk(oldDriver, oldUrl)
            assertProbe(oldDriver, shadowed = true, label = "live change before")

            controller.setWebRtcMitigation(false)
            // The already-created WebView is NOT retroactively updated.
            assertProbe(oldDriver, shadowed = true, label = "existing after live change")
        }

        val newUrl = "${args.tunnelHttpsBase}/tt/live-mitigation-new?cid=live-mitigation-new"
        WebViewSessionDriver(context, newUrl).use { newDriver ->
            val newAcquired = newDriver.waitForAcquire()
            assertTrue("new acquire must succeed", newAcquired.acquireSucceeded)
            assertTrue("new WebView must still proxy", newAcquired.sessionUsesProxy)
            assertFalse("new WebView must read the changed setting", newAcquired.mitigationApplied)
            waitPageOk(newDriver, newUrl)
            assertProbe(newDriver, shadowed = false, label = "new WebView after live change")
        }
        logStep("live mitigation change applied to new WebView only")
        controller.setWebRtcMitigation(true)
    }

    @Test
    fun deadTunnelFailsClosedAndNoDirectLoad() {
        val session = runBlocking { withTimeout(30_000) { KunNetworkRouting.acquireWebViewSession(null) } }
        try {
            assertTrue("session must use the proxy", session.usesProxy)
            assertTrue("session must initially be valid", session.isValid)
            val bound = waitForRelayEndpoint(controller, present = true, timeoutMs = 10_000)
            assertNotNull("relay must be bound while global mode is active", bound)

            runBlocking { withTimeout(20_000) { controller.disconnect() } }
            waitFor(10_000, "held WebView session invalid after tunnel stop") { !session.isValid }
            // Global mode survives the tunnel stop: the relay stays bound (fail-closed 502) and the
            // process-wide override stays installed instead of leaving WebViews direct.
            waitFor(5_000, "global relay stays bound while the tunnel is down") {
                relayEndpoint(controller) != null
            }
            val stillBound = relayEndpoint(controller)!!
            assertRelayReturns502(
                stillBound.port,
                "/tt/wv-dead-raw?cid=wv-dead-socket",
                "dead-tunnel relay probe",
            )

            val reacquireFailure = expectAcquireFailure()
            assertFailureCode(reacquireFailure, "USER_DISCONNECTED", "WebView acquire after disconnect")
            assertMessageHasNoProfileMaterial(reacquireFailure.message)

            val url = "${args.tunnelHttpBase}/tt/wv-dead?cid=wv-dead"
            WebViewSessionDriver(context, url).use { driver ->
                val failed = driver.waitForAcquire()
                assertFalse("Activity acquire must fail while tunnel is down/latched", failed.acquireSucceeded)
                assertEquals("USER_DISCONNECTED", failed.acquireFailureCode)
                assertNull("no WebView may be created on a failed acquire", failed.webView)
                assertFalse("no page may load on a failed acquire", failed.pageFinished)
                assertFalse("no load may start on a failed acquire", failed.loadStarted)
            }

            // A raw (extension-style) WebView has no gate/session: it follows the still-active
            // global override into the bound relay and fails closed with 502, never direct.
            RawWebViewDriver(context, "${args.tunnelHttpBase}/tt/wv-dead-raw?cid=wv-dead-raw").use { raw ->
                assertRawFailClosed(raw, "dead-tunnel raw extension WebView HTTP")
            }
            RawWebViewDriver(
                context,
                "${args.tunnelHttpsBase}/tt/wv-dead-raw-https?cid=wv-dead-raw-https",
            ).use { raw ->
                assertRawFailClosed(raw, "dead-tunnel raw extension WebView HTTPS")
            }

            assertTrue(
                "a fail-closed raw WebView must not auto-start the tunnel; state=${controller.state.value}",
                controller.state.value.phase != TunnelPhase.UP &&
                    controller.state.value.phase != TunnelPhase.STARTING,
            )
            logStep("dead tunnel: relay stays bound and fails closed (502); app gate and raw WebView never load direct")
        } finally {
            runCatching { session.close() }
        }
    }

    // --- Raw (extension-style) WebView coverage -------------------------------------------------

    @Test
    fun rawExtensionWebViewTunnelsWithoutAppSessionAndSurvivesAppSession() {
        val endpoint = waitForRelayEndpoint(controller, present = true, timeoutMs = 10_000)
            ?: throw AssertionError("global relay must be bound before any app WebView session")

        // No app WebView session/lease is held here: a plain WebView follows the global override.
        val httpUrl = "${args.tunnelHttpBase}/tt/raw-tunnel-http?cid=raw-tunnel-http"
        RawWebViewDriver(context, httpUrl).use { raw ->
            waitRawPageOk(raw, httpUrl, "raw extension WebView HTTP")
            assertSentinel(
                rawBodyText(raw),
                "tunnel-http",
                "10.88.0.2",
                "raw extension WebView HTTP",
            )
            // Raw WebViews are not gated and never receive the document-start mitigation.
            assertRawMitigationNotApplied(raw, "raw extension WebView HTTP")
        }

        requireHttps(args)
        val httpsUrl = "${args.tunnelHttpsBase}/tt/raw-tunnel-https?cid=raw-tunnel-https"
        RawWebViewDriver(context, httpsUrl).use { raw ->
            waitRawPageOk(raw, httpsUrl, "raw extension WebView HTTPS")
            assertSentinel(
                rawBodyText(raw),
                "tunnel-https",
                "10.88.0.2",
                "raw extension WebView HTTPS",
            )
            assertRawMitigationNotApplied(raw, "raw extension WebView HTTPS")
        }

        // Open and close an app-gated WebView session: the global relay/override must survive it.
        val appUrl = "${args.tunnelHttpBase}/tt/raw-app-session?cid=raw-app-session"
        WebViewSessionDriver(context, appUrl).use { driver ->
            val acquired = driver.waitForAcquire()
            assertTrue("app gate acquire must succeed", acquired.acquireSucceeded)
            assertTrue("app session must use the global proxy", acquired.sessionUsesProxy)
            waitPageOk(driver, appUrl)
            assertSentinel(bodyText(driver), "tunnel-http", "10.88.0.2", "app session page")
        }
        waitFor(5_000, "global relay stays bound on the same port after the app session closes") {
            relayEndpoint(controller)?.port == endpoint.port
        }
        val afterUrl = "${args.tunnelHttpBase}/tt/raw-after-session?cid=raw-after-session"
        RawWebViewDriver(context, afterUrl).use { raw ->
            waitRawPageOk(raw, afterUrl, "raw extension WebView after app session")
            assertSentinel(
                rawBodyText(raw),
                "tunnel-http",
                "10.88.0.2",
                "raw extension WebView after app session",
            )
        }
        logStep("raw extension WebView tunnels without an app session and survives app session open/close")
    }

    @Test
    fun rawExtensionWebViewFailsClosedWhileTunnelDownThenRecoversOnExplicitConnect() {
        val endpoint = waitForRelayEndpoint(controller, present = true, timeoutMs = 10_000)
            ?: throw AssertionError("global relay must be bound")

        runBlocking { withTimeout(20_000) { controller.disconnect() } }
        waitFor(10_000, "tunnel latched DOWN") { controller.state.value.phase == TunnelPhase.DOWN }
        val generationDown = controller.state.value.generation
        val bound = relayEndpoint(controller)
        assertNotNull("global relay must stay bound while the tunnel is down", bound)
        assertRelayReturns502(
            bound!!.port,
            "/tt/raw-dead?cid=raw-dead-socket",
            "raw down-tunnel relay probe",
        )

        RawWebViewDriver(context, "${args.tunnelHttpBase}/tt/raw-dead?cid=raw-dead").use { raw ->
            assertRawFailClosed(raw, "raw extension WebView HTTP while tunnel down")
        }
        RawWebViewDriver(
            context,
            "${args.tunnelHttpsBase}/tt/raw-https-dead?cid=raw-https-dead",
        ).use { raw ->
            assertRawFailClosed(raw, "raw extension WebView HTTPS while tunnel down")
        }
        assertTrue(
            "a fail-closed raw WebView must not auto-start the tunnel; state=${controller.state.value}",
            controller.state.value.phase != TunnelPhase.UP &&
                controller.state.value.phase != TunnelPhase.STARTING,
        )
        assertEquals(
            "a fail-closed raw WebView must not start a new tunnel generation",
            generationDown,
            controller.state.value.generation,
        )

        runBlocking {
            connectExpectSuccess(controller)
            waitForState(controller, 15_000, "tunnel UP after explicit reconnect") {
                it.phase == TunnelPhase.UP
            }
        }
        val httpUrl = "${args.tunnelHttpBase}/tt/raw-recovered?cid=raw-recovered"
        RawWebViewDriver(context, httpUrl).use { raw ->
            waitRawPageOk(raw, httpUrl, "raw extension WebView HTTP after reconnect")
            assertSentinel(
                rawBodyText(raw),
                "tunnel-http",
                "10.88.0.2",
                "raw extension WebView HTTP after reconnect",
            )
        }
        val httpsUrl = "${args.tunnelHttpsBase}/tt/raw-https-recovered?cid=raw-https-recovered"
        RawWebViewDriver(context, httpsUrl).use { raw ->
            waitRawPageOk(raw, httpsUrl, "raw extension WebView HTTPS after reconnect")
            assertSentinel(
                rawBodyText(raw),
                "tunnel-https",
                "10.88.0.2",
                "raw extension WebView HTTPS after reconnect",
            )
        }
        logStep("raw extension WebView fails closed while tunnel down and recovers only after explicit connect")
    }

    @Test
    fun rawExtensionWebViewFailsClosedWithNoActiveProfile() {
        runBlocking { withTimeout(25_000) { controller.selectActiveProfile(null) } }
        waitFor(10_000, "tunnel retired with no active profile") {
            controller.state.value.phase != TunnelPhase.UP &&
                controller.state.value.phase != TunnelPhase.STARTING &&
                controller.state.value.phase != TunnelPhase.DRAINING
        }
        val generationCleared = controller.state.value.generation
        val bound = relayEndpoint(controller)
        assertNotNull("global relay must stay bound (feature enabled + tunneling on) with no profile", bound)
        assertRelayReturns502(
            bound!!.port,
            "/tt/raw-no-profile?cid=raw-no-profile-socket",
            "no-active-profile relay probe",
        )

        RawWebViewDriver(context, "${args.tunnelHttpBase}/tt/raw-no-profile?cid=raw-no-profile").use { raw ->
            assertRawFailClosed(raw, "raw extension WebView HTTP with no active profile")
        }
        RawWebViewDriver(
            context,
            "${args.tunnelHttpsBase}/tt/raw-https-no-profile?cid=raw-https-no-profile",
        ).use { raw ->
            assertRawFailClosed(raw, "raw extension WebView HTTPS with no active profile")
        }

        // The gated path fails closed with the typed route failure and creates no WebView.
        val gatedUrl = "${args.tunnelHttpBase}/tt/wv-no-profile?cid=wv-no-profile"
        WebViewSessionDriver(context, gatedUrl).use { driver ->
            val failed = driver.waitForAcquire()
            assertFalse("gate must fail closed with no active profile", failed.acquireSucceeded)
            assertEquals("NO_ACTIVE_PROFILE", failed.acquireFailureCode)
            assertNull("no WebView may be created on a NO_ACTIVE_PROFILE route", failed.webView)
            assertFalse("no load may start on a NO_ACTIVE_PROFILE route", failed.loadStarted)
            assertFalse("no page may finish on a NO_ACTIVE_PROFILE route", failed.pageFinished)
        }
        assertTrue(
            "no raw/gated failure may auto-start the tunnel; state=${controller.state.value}",
            controller.state.value.phase != TunnelPhase.UP &&
                controller.state.value.phase != TunnelPhase.STARTING,
        )
        assertEquals(
            "no raw/gated failure may start a new tunnel generation",
            generationCleared,
            controller.state.value.generation,
        )
        logStep("raw extension WebView fails closed with no active profile; gated path is NO_ACTIVE_PROFILE")
    }

    @Test
    fun rawExtensionWebViewDirectWhenTunnelingOffAndFeatureOffThenReenabled() {
        assertNotNull(
            "global relay must be bound at test start",
            waitForRelayEndpoint(controller, present = true, timeoutMs = 10_000),
        )
        try {
            // (1) Global WebView tunneling off: override cleared, relay stopped, raw WebView direct.
            setTunneling(false)
            waitForRelayEndpoint(controller, present = false, timeoutMs = 10_000)
            assertEquals(
                "webViewTunneling off must resolve the global WebView route DIRECT",
                KunRouteAction.DIRECT,
                KunNetworkRouting.webViewRoute(null).action,
            )
            val tunnelOffUrl = "${args.directHostBase}/dt/raw-direct-tunnel-off?cid=raw-direct-tunnel-off"
            RawWebViewDriver(context, tunnelOffUrl).use { raw ->
                waitRawPageOk(raw, tunnelOffUrl, "raw extension WebView direct (tunneling off)")
                val body = rawBodyText(raw)
                assertDirectSentinel(body, "raw extension WebView direct (tunneling off)")
                assertFalse("direct raw WebView must not show tunnel remote", body.contains("remote=10.88"))
                assertRawMitigationNotApplied(raw, "raw extension WebView direct (tunneling off)")
            }

            // (2) Re-enable global tunneling: relay/override restored and raw WebView tunnels again.
            setTunneling(true)
            assertNotNull(
                "global relay must bind when tunneling is re-enabled",
                waitForRelayEndpoint(controller, present = true, timeoutMs = 10_000),
            )
            val reenabledUrl = "${args.tunnelHttpBase}/tt/raw-reenabled?cid=raw-reenabled"
            RawWebViewDriver(context, reenabledUrl).use { raw ->
                waitRawPageOk(raw, reenabledUrl, "raw extension WebView after tunneling re-enabled")
                assertSentinel(
                    rawBodyText(raw),
                    "tunnel-http",
                    "10.88.0.2",
                    "raw extension WebView after tunneling re-enabled",
                )
            }

            // (3) Feature off: global mode deactivates (clear + relay stop), raw WebView direct.
            setFeatureEnabled(false)
            waitForRelayEndpoint(controller, present = false, timeoutMs = 10_000)
            val featureOffUrl = "${args.directHostBase}/dt/raw-direct-feature-off?cid=raw-direct-feature-off"
            RawWebViewDriver(context, featureOffUrl).use { raw ->
                waitRawPageOk(raw, featureOffUrl, "raw extension WebView direct (feature off)")
                assertDirectSentinel(
                    rawBodyText(raw),
                    "raw extension WebView direct (feature off)",
                )
            }

            // (4) Feature on again restores global mode; an explicit connect makes raw WebView tunnel.
            setFeatureEnabled(true)
            assertNotNull(
                "global relay must bind when the feature is re-enabled",
                waitForRelayEndpoint(controller, present = true, timeoutMs = 10_000),
            )
            runBlocking {
                connectExpectSuccess(controller)
                waitForState(controller, 15_000, "tunnel UP after feature re-enable + connect") {
                    it.phase == TunnelPhase.UP
                }
            }
            val restoredUrl = "${args.tunnelHttpBase}/tt/raw-reenabled-after-feature?cid=raw-reenabled-after-feature"
            RawWebViewDriver(context, restoredUrl).use { raw ->
                waitRawPageOk(raw, restoredUrl, "raw extension WebView after feature re-enable")
                assertSentinel(
                    rawBodyText(raw),
                    "tunnel-http",
                    "10.88.0.2",
                    "raw extension WebView after feature re-enable",
                )
            }
            logStep("raw WebView direct when tunneling/feature off; global relay+override restored on re-enable")
        } finally {
            runCatching { setTunneling(true) }
        }
    }

    // --- Per-source DIRECT is OkHttp-only for WebViews ------------------------------------------

    @Test
    fun perSourceDirectOkHttpButWebViewStillTunnels() {
        try {
            controller.setSourceMode(2001, SourceVpnMode.DIRECT)
            assertEquals(
                "source mode DIRECT must make the source OkHttp route DIRECT",
                KunRouteAction.DIRECT,
                KunNetworkRouting.sourceRoute(2001).action,
            )
            assertEquals(
                "per-source DIRECT must NOT make WebViews direct (global-only WebView route)",
                KunRouteAction.PROXY,
                KunNetworkRouting.webViewRoute(2001).action,
            )

            val okClient = scopedClient(KunRouteScope.Source { 2001L })
            val directBody = fetchOk(
                okClient,
                "${args.directHostBase}/dt/src-direct-ok?cid=src-direct-ok",
            )
            assertDirectSentinel(directBody, "per-source DIRECT OkHttp")

            // An app WebView acquired "for" that source still uses the global (proxy) route.
            val wvUrl = "${args.tunnelHttpBase}/tt/src-direct-wv?cid=src-direct-wv"
            WebViewSessionDriver(context, wvUrl, sourceId = 2001).use { driver ->
                val acquired = driver.waitForAcquire()
                assertTrue(
                    "source-tagged WebView acquire must succeed; code=${acquired.acquireFailureCode}",
                    acquired.acquireSucceeded,
                )
                assertTrue("source-tagged WebView must still use the global proxy", acquired.sessionUsesProxy)
                waitPageOk(driver, wvUrl)
                assertSentinel(bodyText(driver), "tunnel-http", "10.88.0.2", "per-source DIRECT WebView")
            }
            logStep("per-source DIRECT: OkHttp direct, WebView still tunnels through the global route")
        } finally {
            controller.setSourceMode(2001, SourceVpnMode.USE_VPN)
        }
    }

    // --- Direct-flow upstream WebViewProxy + shared coordinator ---------------------------------

    @Test
    fun upstreamDirectAlignmentCoordinatorWithGlobalVpnOnAndOff() {
        requireHttps(args)
        var holderOn: Closeable? = null
        var holderOff: Closeable? = null
        try {
            // (1) VPN global mode active: upstream direct alignment must not replace the VPN
            // override (its apply is deferred/dropped while the VPN owner is active).
            holderOn = WebViewProxy.acquireBlocking()
            waitFor(10_000, "VPN override remains active while upstream direct holder is held") {
                KunWebViewProxyController.isOwnerActive(KunWebViewProxyOwner.VPN_RELAY)
            }
            assertFalse(
                "upstream direct alignment must not become the applied owner while the VPN holds the override",
                KunWebViewProxyController.isOwnerActive(KunWebViewProxyOwner.DIRECT_ALIGNMENT),
            )
            val vpnOnUrl = "${args.tunnelHttpsBase}/tt/direct-align-vpn-on?cid=direct-align-vpn-on"
            RawWebViewDriver(context, vpnOnUrl).use { raw ->
                waitRawPageOk(raw, vpnOnUrl, "raw WebView with upstream direct holder (VPN on)")
                assertSentinel(
                    rawBodyText(raw),
                    "tunnel-https",
                    "10.88.0.2",
                    "raw WebView with upstream direct holder (VPN on)",
                )
            }
            holderOn.close()
            holderOn = null
            waitFor(5_000, "releasing upstream direct holder leaves the VPN override active") {
                !KunWebViewProxyController.isOwnerActive(KunWebViewProxyOwner.DIRECT_ALIGNMENT) &&
                    KunWebViewProxyController.isOwnerActive(KunWebViewProxyOwner.VPN_RELAY)
            }
            val vpnAfterUrl = "${args.tunnelHttpsBase}/tt/direct-align-vpn-after?cid=direct-align-vpn-after"
            RawWebViewDriver(context, vpnAfterUrl).use { raw ->
                waitRawPageOk(raw, vpnAfterUrl, "raw WebView after upstream direct holder released (VPN on)")
                assertSentinel(
                    rawBodyText(raw),
                    "tunnel-https",
                    "10.88.0.2",
                    "raw WebView after upstream direct holder released (VPN on)",
                )
            }

            // (2) Global VPN mode off: the direct-flow alignment proxy works through the shared
            // coordinator and a raw WebView loads the direct HTTPS sentinel through it.
            setTunneling(false)
            waitForRelayEndpoint(controller, present = false, timeoutMs = 10_000)
            waitFor(5_000, "VPN override cleared after global mode deactivation") {
                !KunWebViewProxyController.isOwnerActive(KunWebViewProxyOwner.VPN_RELAY)
            }
            holderOff = WebViewProxy.acquireBlocking()
            waitFor(10_000, "upstream direct alignment override active with the VPN global mode off") {
                KunWebViewProxyController.isOwnerActive(KunWebViewProxyOwner.DIRECT_ALIGNMENT)
            }
            assertFalse(
                "VPN override must remain inactive while direct alignment owns the override",
                KunWebViewProxyController.isOwnerActive(KunWebViewProxyOwner.VPN_RELAY),
            )
            val directAlignUrl =
                "${args.directHttpsHostBase}/dt/direct-align-direct?cid=direct-align-direct"
            RawWebViewDriver(context, directAlignUrl).use { raw ->
                waitRawPageOk(raw, directAlignUrl, "raw WebView through upstream direct alignment (VPN off)")
                assertDirectHttpsSentinel(
                    rawBodyText(raw),
                    "raw WebView through upstream direct alignment (VPN off)",
                )
            }
            holderOff.close()
            holderOff = null
            waitFor(10_000, "upstream direct alignment override cleared after release") {
                !KunWebViewProxyController.isOwnerActive(KunWebViewProxyOwner.DIRECT_ALIGNMENT)
            }
            val directAfterUrl =
                "${args.directHttpsHostBase}/dt/direct-align-after?cid=direct-align-after"
            RawWebViewDriver(context, directAfterUrl).use { raw ->
                waitRawPageOk(raw, directAfterUrl, "raw WebView after direct alignment clear")
                assertDirectHttpsSentinel(
                    rawBodyText(raw),
                    "raw WebView after direct alignment clear",
                )
            }
            logStep("shared WebView proxy coordinator: VPN wins while active; direct alignment works when VPN off")
        } finally {
            runCatching { holderOn?.close() }
            runCatching { holderOff?.close() }
            runCatching {
                waitFor(5_000, "direct alignment override released in finally") {
                    !KunWebViewProxyController.isOwnerActive(KunWebViewProxyOwner.DIRECT_ALIGNMENT)
                }
            }
            runCatching { setTunneling(true) }
        }
    }

    // --- Cronet guard / unique selector identity on real routed clients -------------------------

    /**
     * Emulates the extension Cronet interceptor guard: Cronet is only used when the client still
     * matches the app-default client (no explicit proxy, same proxySelector identity and default
     * authenticators) and no unsupported Cronet setting forces fallback. Any difference means the
     * extension falls back to OkHttp, i.e. the app-routed client. Mirrors the JVM
     * `KunRoutedClientFactoryTest` guard; the real Cronet runtime cannot be loaded in the lab
     * (no extension APK), so this proves the guard condition plus the real OkHttp proxy path.
     */
    private fun cronetGuardRejects(
        client: OkHttpClient,
        appDefault: OkHttpClient,
        unsupportedSetting: Boolean = false,
    ): Boolean =
        unsupportedSetting ||
            client.proxy != appDefault.proxy ||
            client.proxySelector !== appDefault.proxySelector ||
            client.proxyAuthenticator !== Authenticator.NONE ||
            client.authenticator !== Authenticator.NONE

    @Test
    fun cronetGuardDerivedSourceClientTunnelsViaOkHttp() {
        val networkHelper = context.appGraph.networkHelper
        val sourceScope = KunRouteScope.Source { 2001L }

        val appDefault = networkHelper.client
        val sourceClient = networkHelper.scopedClient(sourceScope)
        val derived = sourceClient.newBuilder().build()

        assertNotSame(
            "source client selector must be a fresh identity distinct from app-default",
            appDefault.proxySelector,
            sourceClient.proxySelector,
        )
        assertNotSame(
            "newBuilder-derived extension client must differ from app-default selector identity",
            appDefault.proxySelector,
            derived.proxySelector,
        )
        assertSame(
            "newBuilder preserves the source client's selector identity",
            sourceClient.proxySelector,
            derived.proxySelector,
        )
        assertTrue(
            "Cronet guard must fall back to OkHttp for the proxy-route derived client",
            cronetGuardRejects(derived, appDefault),
        )
        assertTrue(
            "Cronet guard must fall back to OkHttp for the proxy-route source client",
            cronetGuardRejects(sourceClient, appDefault),
        )
        assertTrue(
            "an unsupported Cronet setting must force the OkHttp fallback",
            cronetGuardRejects(derived, appDefault, unsupportedSetting = true),
        )

        val tunnelBody = fetchOk(
            derived,
            "${args.tunnelHttpBase}/tt/cronet-derived?cid=cronet-derived",
        )
        assertSentinel(tunnelBody, "tunnel-http", "10.88.0.2", "Cronet-guard derived source client")

        // Tunnel down (explicit disconnect latches DOWN): the derived client fails closed and
        // never goes direct.
        runBlocking { withTimeout(20_000) { controller.disconnect() } }
        waitForState(controller, 10_000, "tunnel not UP after disconnect") {
            it.phase != TunnelPhase.UP && it.phase != TunnelPhase.STARTING
        }
        val downSource = networkHelper.scopedClient(sourceScope)
        val downDerived = downSource.newBuilder().build()
        assertTrue(
            "Cronet guard must reject the derived client while the tunnel is down",
            cronetGuardRejects(downDerived, networkHelper.client),
        )
        val downFailure = expectGetFailure(
            downDerived,
            "${args.tunnelHttpBase}/tt/cronet-down?cid=cronet-down",
        )
        assertTrue(
            "tunnel-down derived request must fail closed with an IO failure, got $downFailure",
            downFailure is IOException,
        )

        // Route FAIL (no active profile): guard still rejects and the request fails closed.
        runBlocking { withTimeout(25_000) { controller.selectActiveProfile(null) } }
        val failSource = networkHelper.scopedClient(sourceScope)
        val failDerived = failSource.newBuilder().build()
        assertTrue(
            "Cronet guard must reject the derived client on a FAIL route",
            cronetGuardRejects(failDerived, networkHelper.client),
        )
        val failFailure = expectGetFailure(
            failDerived,
            "${args.tunnelHttpBase}/tt/cronet-no-active?cid=cronet-no-active",
        )
        assertTrue(
            "FAIL-route derived request must fail closed with an IO failure, got $failFailure",
            failFailure is IOException,
        )

        // Feature off -> DIRECT: a freshly derived source client reaches the direct sentinel and
        // the guard still rejects Cronet (OkHttp handles the direct route).
        setFeatureEnabled(false)
        waitForRelayEndpoint(controller, present = false, timeoutMs = 10_000)
        val offSource = networkHelper.scopedClient(sourceScope)
        val offDerived = offSource.newBuilder().build()
        assertNotSame(
            "direct derived selector identity must also differ from app-default",
            networkHelper.client.proxySelector,
            offDerived.proxySelector,
        )
        assertTrue(
            "Cronet guard must reject the derived client on the DIRECT route",
            cronetGuardRejects(offDerived, networkHelper.client),
        )
        val directBody = fetchOk(
            offDerived,
            "${args.directHostBase}/dt/cronet-direct-off?cid=cronet-direct-off",
        )
        assertDirectSentinel(directBody, "Cronet-guard derived direct client")
        logStep(
            "unique selector identity forces OkHttp fallback; derived source client tunnels (10.88.0.2), " +
                "fails closed when down/FAIL, and loads direct when feature off",
        )
    }
}
