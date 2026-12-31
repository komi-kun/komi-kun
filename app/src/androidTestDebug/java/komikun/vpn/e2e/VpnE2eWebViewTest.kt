// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.e2e

import androidx.test.ext.junit.runners.AndroidJUnit4
import komikun.network.KunNetworkRouting
import komikun.vpn.prefs.SourceWebRtcMitigation
import komikun.vpn.tunnel.TunnelPhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Granted phase WebView suite: drives a real WebView hosted by the debug-only
 * [VpnE2eWebViewActivity] through the production WebView gate/seam (`KunNetworkRouting`,
 * relay, `PROXY_OVERRIDE` driver, document-start WebRTC mitigation). The Activity mirrors
 * `VpnWebViewGate` (session acquired off-main before any WebView is created) and
 * `WebViewScreenContent` (mitigation applied before the first `loadUrl` only when the session uses
 * the proxy and the resolved setting is on).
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
    fun relayShellAccessibleWhileSessionAliveAndClosedAfter() {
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
            assertNotNull("relay endpoint must be bound while a session is alive", endpoint)
            assertEquals("relay must bind loopback", "127.0.0.1", endpoint!!.host)
            assertTrue("relay port must be positive", endpoint.port > 0)

            // The host runner issues the request from the shell UID (2000) — a different local
            // UID, exactly the exposure the unauthenticated loopback relay has while a tunneled
            // WebView session is alive — and writes its combined output into an ack file in this
            // app's files dir (run-as). The test asserts on that real shell-UID result.
            emitE2eEvent("RELAY_READY", mapOf("vpn_e2e_relay_port" to endpoint.port.toString()))
            waitFor(60_000, "host shell-UID relay check while alive (ack ${readyAck.path})") {
                readyAck.exists()
            }
            val alive = readyAck.readText(Charsets.UTF_8)
            assertTrue(
                "shell UID must reach the tunnel through the live relay; " +
                    "output=${alive.take(600)}",
                alive.contains("remote=10.88.0.2"),
            )

            session.close()
            waitForRelayEndpoint(controller, present = false, timeoutMs = 10_000)
            emitE2eEvent("RELAY_CLOSED")
            waitFor(45_000, "host shell-UID relay check after close (ack ${closedAck.path})") {
                closedAck.exists()
            }
            val closed = closedAck.readText(Charsets.UTF_8)
            assertFalse(
                "a closed relay must never reach the tunnel; output=${closed.take(600)}",
                closed.contains("remote=10.88"),
            )
            val failed = closed.isBlank() ||
                closed.contains("refused", ignoreCase = true) ||
                closed.contains("Failed", ignoreCase = true) ||
                closed.contains("Empty reply", ignoreCase = true) ||
                closed.contains("timed out", ignoreCase = true)
            assertTrue(
                "a closed relay must fail the request; output=${closed.take(600)}",
                failed,
            )
            logStep("relay shell-UID exposure/lifecycle verified (alive reaches, closed fails)")
        } finally {
            runCatching { session.close() }
            runCatching { readyAck.delete() }
            runCatching { closedAck.delete() }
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
        controller.setWebViewTunneling(false)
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
            controller.setWebViewTunneling(true)
        }
    }

    @Test
    fun deadTunnelFailsClosedAndNoDirectLoad() {
        val session = runBlocking { withTimeout(30_000) { KunNetworkRouting.acquireWebViewSession(null) } }
        try {
            assertTrue("session must use the proxy", session.usesProxy)
            assertTrue("session must initially be valid", session.isValid)
            waitForRelayEndpoint(controller, present = true, timeoutMs = 10_000)

            runBlocking { withTimeout(20_000) { controller.disconnect() } }
            waitFor(10_000, "held WebView session invalid after tunnel stop") { !session.isValid }
            waitForRelayEndpoint(controller, present = false, timeoutMs = 10_000)

            val reacquireFailure = try {
                runBlocking { withTimeout(15_000) { KunNetworkRouting.acquireWebViewSession(null) } }
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                e
            }
            assertNotNull("acquireWebViewSession must fail closed after disconnect", reacquireFailure)
            assertFailureCode(reacquireFailure!!, "USER_DISCONNECTED", "WebView acquire after disconnect")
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
            logStep("dead tunnel fails WebView closed with no direct load")
        } finally {
            runCatching { session.close() }
        }
    }
}
