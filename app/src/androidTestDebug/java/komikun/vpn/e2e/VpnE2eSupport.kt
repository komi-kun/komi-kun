// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.e2e

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Base64
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import komikun.network.KunNetworkRouting
import komikun.network.KunRouteException
import komikun.network.KunRouteScope
import komikun.vpn.VpnController
import komikun.vpn.android.VpnHost
import komikun.vpn.model.VpnException
import komikun.vpn.policy.LocalNetworkPolicy
import komikun.vpn.prefs.SourceVpnMode
import komikun.vpn.prefs.SourceWebRtcMitigation
import komikun.vpn.prefs.VpnPreferences
import komikun.vpn.routing.WebViewProxyRelay
import komikun.vpn.routing.WebViewRelayEndpoint
import komikun.vpn.tunnel.TunnelPhase
import komikun.vpn.tunnel.VpnTunnelState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import mihon.app.di.appGraph
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.io.File
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Shared plumbing for the in-app VPN device E2E suite.
 *
 * The suite is driven by the external runner through `am instrument -e ...` arguments (lab
 * WireGuard configs, host sentinel/control ports, HTTPS capability). The runner passes them as
 * base64 config text and integer ports; nothing here is assumed or silently skipped: a missing
 * required argument fails the test with an explicit assertion.
 *
 * SECRETS: config text/base64, WireGuard private keys and proxy credentials are never logged or
 * included in assertion messages.
 */

const val VPN_E2E_TAG = "VpnE2e"

val Context.vpnE2eController: VpnController get() = appGraph.vpnController

val VPN_E2E_CONTEXT: Context get() = ApplicationProvider.getApplicationContext()

val E2E_SOURCE_IDS: List<Long> = listOf(2001L, 2002L, 2003L, 2004L, 9001L)

val E2E_TARGET_DEFAULTS: List<Pair<komikun.network.KunRouteTarget, Boolean>> = listOf(
    komikun.network.KunRouteTarget.SYNC_YOMI to false,
    komikun.network.KunRouteTarget.SYNC_WEBDAV to false,
    komikun.network.KunRouteTarget.SYNC_GOOGLE_DRIVE to false,
    komikun.network.KunRouteTarget.OCR_MODELS to false,
    komikun.network.KunRouteTarget.DICTIONARY_AUDIO to false,
    komikun.network.KunRouteTarget.EXTENSION_UPDATES to true,
    komikun.network.KunRouteTarget.APP_UPDATES to true,
    komikun.network.KunRouteTarget.DISCORD_RPC to true,
)

/** Parsed instrumentation arguments. Never prints config text or secrets. */
class E2eArgs private constructor(
    val configA: String,
    val configB: String,
    val configNoDns: String,
    val configLocalEndpoint: String,
    val configPublicEndpoint: String,
    val httpPort: Int,
    val httpsPort: Int,
    val controlPort: Int,
    val httpsEnabled: Boolean,
    val dohProviderId: Int,
    val appDohHost: String,
) {
    // The lab uses the SAME numeric port for the tunnel and direct sentinels on
    // each protocol, so a leaked direct request for a tunnel hostname reaches
    // the direct sentinel at httpPort/httpsPort and a tunnel-routed direct.test
    // request reaches the tunnel sentinel at httpPort/httpsPort.
    val directHostBase: String get() = "http://direct.test:$httpPort"
    val directIpBase: String get() = "http://10.0.2.2:$httpPort"
    val directHttpsHostBase: String get() = "https://direct.test:$httpsPort"
    val directHttpsIpBase: String get() = "https://10.0.2.2:$httpsPort"
    val tunnelHttpBase: String get() = "http://tunnel.test:$httpPort"
    val tunnelHttpIpBase: String get() = "http://10.88.0.81:$httpPort"
    val tunnelHttpsBase: String get() = "https://tunnel.test:$httpsPort"
    val tunnelHttpsIpBase: String get() = "https://10.88.0.81:$httpsPort"

    /** App-DoH test hostname: only resolvable through the selected app DoH provider endpoint. */
    val appDohHttpBase: String get() = "http://$appDohHost:$httpPort"

    /** Extracts a config's `PrivateKey = ...` value without logging it. */
    fun privateKeyOf(config: String, label: String): String {
        val line = config.lines().firstOrNull { line ->
            val t = line.trim()
            t.startsWith("PrivateKey", ignoreCase = true) && t.contains('=')
        } ?: throw AssertionError("$label config has no PrivateKey line")
        val value = line.substringAfter('=').trim()
        if (value.isEmpty()) throw AssertionError("$label config has an empty PrivateKey line")
        return value
    }

    override fun toString(): String =
        "E2eArgs(httpPort=$httpPort, httpsPort=$httpsPort, controlPort=$controlPort, " +
            "httpsEnabled=$httpsEnabled, configs=<redacted>)"

    companion object {
        fun load(): E2eArgs {
            val raw = InstrumentationRegistry.getArguments()
            val missing = mutableListOf<String>()
            fun required(name: String): String {
                val value = raw.getString(name)
                if (value.isNullOrBlank()) {
                    missing += name
                    return ""
                }
                return value
            }

            val a = required("configA")
            val b = required("configB")
            val noDns = required("configNoDns")
            val local = required("configLocalEndpoint")
            val public = required("configPublicEndpoint")
            val http = required("httpPort")
            val https = required("httpsPort")
            val control = required("controlPort")
            val dohProvider = required("dohProviderId")
            val appDohHost = required("appDohHost")
            if (missing.isNotEmpty()) {
                throw AssertionError(
                    "Missing required instrumentation argument(s): ${missing.joinToString(", ")}",
                )
            }

            fun decode(name: String, value: String): String = try {
                String(Base64.decode(value, Base64.DEFAULT), Charsets.UTF_8)
            } catch (_: Exception) {
                throw AssertionError("Instrumentation argument $name is not valid base64")
            }

            fun port(name: String, value: String): Int {
                val parsed = value.trim().toIntOrNull()
                if (parsed == null || parsed !in 1..65535) {
                    throw AssertionError("Instrumentation argument $name must be a TCP port, got '$value'")
                }
                return parsed
            }

            val parsedDohProvider = dohProvider.trim().toIntOrNull()
                ?: throw AssertionError(
                    "Instrumentation argument dohProviderId must be an integer, got '$dohProvider'",
                )

            return E2eArgs(
                configA = decode("configA", a),
                configB = decode("configB", b),
                configNoDns = decode("configNoDns", noDns),
                configLocalEndpoint = decode("configLocalEndpoint", local),
                configPublicEndpoint = decode("configPublicEndpoint", public),
                httpPort = port("httpPort", http),
                httpsPort = port("httpsPort", https),
                controlPort = port("controlPort", control),
                httpsEnabled = raw.getString("httpsEnabled")?.trim()?.equals("true", ignoreCase = true) == true,
                dohProviderId = parsedDohProvider,
                appDohHost = appDohHost.trim(),
            )
        }
    }
}

fun requireHttps(args: E2eArgs) {
    if (!args.httpsEnabled) {
        throw AssertionError(
            "HTTPS tests require -e httpsEnabled true and the lab CA installed as a user CA",
        )
    }
}

fun logStep(message: String) {
    Log.i(VPN_E2E_TAG, message)
    println("VPN_E2E: $message")
}

/**
 * Emits a machine-readable event for the host runner. Two channels are written so a buffered
 * `adb shell am instrument` stdout cannot lose the event:
 *  1. `sendStatus` is forwarded by `am instrument -r` as `INSTRUMENTATION_STATUS:
 *     vpn_e2e_event=<event>` (fallback channel, also logged/printed);
 *  2. the event is appended to the app's private `filesDir/e2e_events.log`, which the host
 *     runner polls over `adb shell run-as app.komikun.dev cat ...` (primary channel).
 * The line format is `vpn_e2e_event=<event> <key>=<value> ...`; values never carry secrets.
 */
fun emitE2eEvent(event: String, extras: Map<String, String> = emptyMap()) {
    val bundle = Bundle().apply {
        putString("vpn_e2e_event", event)
        for ((key, value) in extras) putString(key, value)
    }
    InstrumentationRegistry.getInstrumentation().sendStatus(0, bundle)
    Log.i(VPN_E2E_TAG, "VPN_E2E_EVENT:$event")
    println("VPN_E2E_EVENT:$event")
    try {
        val line = buildString {
            append("vpn_e2e_event=").append(event)
            for ((key, value) in extras) {
                append(' ').append(key).append('=').append(value.replace('\n', ' ').replace('\r', ' '))
            }
            append('\n')
        }
        synchronized(E2E_EVENTS_LOCK) {
            val file = java.io.File(context.filesDir, E2E_EVENTS_FILE)
            file.appendText(line, Charsets.UTF_8)
        }
    } catch (_: Throwable) {
        // The status-bundle channel remains as fallback; never fail a test on event delivery.
    }
}

private const val E2E_EVENTS_FILE = "e2e_events.log"
private val E2E_EVENTS_LOCK = Any()
private val context: Context get() = VPN_E2E_CONTEXT

/**
 * Clears all feature state used by the E2E suite between tests: disconnects/retires the tunnel,
 * disables the master switch, clears the user-disconnect latch, restores every preference the
 * tests touch to its default, deletes every profile and clears the active profile. Best effort on
 * the suspend teardown calls so a test failure does not mask itself in cleanup; the preference/
 * profile cleanup is direct and asserted by subsequent tests.
 */
suspend fun resetVpnState(controller: VpnController) {
    runCatching { withTimeoutOrNull(20_000) { controller.disconnect() } }
    runCatching { withTimeoutOrNull(20_000) { controller.setEnabled(false) } }
    controller.preferences.clearConnectionLatches()
    controller.setOnDemand(true)
    controller.setIdleTimeoutSeconds(VpnPreferences.IDLE_TIMEOUT_DEFAULT)
    controller.setMinHoldSeconds(VpnPreferences.MIN_HOLD_DEFAULT)
    runCatching { withTimeoutOrNull(10_000) { controller.setDnsOverride("") } }
    runCatching { withTimeoutOrNull(10_000) { controller.setMtuOverride(0) } }
    controller.setWebViewTunneling(true)
    controller.setWebRtcMitigation(true)
    runCatching { context.appGraph.networkPreferences.dohProvider.set(-1) }
    controller.preferences.setSystemVpnPolicy(
        komikun.vpn.policy.SystemVpnPolicy.ALLOW_WITH_WARNING,
    )
    for (sourceId in E2E_SOURCE_IDS) {
        controller.setSourceMode(sourceId, SourceVpnMode.USE_VPN)
        controller.setSourceWebRtcMitigation(sourceId, SourceWebRtcMitigation.INHERIT)
    }
    for ((target, enabled) in E2E_TARGET_DEFAULTS) {
        controller.setTargetTunnelEnabled(target, enabled)
    }
    for (profile in controller.listProfiles()) {
        runCatching { withTimeoutOrNull(10_000) { controller.deleteProfile(profile.id) } }
    }
    runCatching { withTimeoutOrNull(10_000) { controller.selectActiveProfile(null) } }
    runCatching { waitForRelayEndpoint(controller, present = false, timeoutMs = 8_000) }
}

/** Imports [config] as [name] and returns the new profile id; asserts the import succeeds. */
fun importProfile(controller: VpnController, name: String, config: String): String {
    val result = try {
        controller.importConfig(config, name)
    } catch (e: Throwable) {
        throw AssertionError(
            "importConfig('$name') must succeed, threw ${e.javaClass.simpleName}: ${e.message}",
        )
    }
    assertEquals("imported profile name", name, result.profile.name)
    assertTrue("imported profile id must be non-blank", result.profile.id.isNotBlank())
    val listed = controller.listProfiles().any { it.id == result.profile.id }
    assertTrue("imported profile must be listed", listed)
    return result.profile.id
}

/** Polls [condition] until it holds or [timeoutMs] elapses; the failure names the state. */
fun waitFor(
    timeoutMs: Long,
    description: String,
    detail: () -> String = { "" },
    condition: () -> Boolean,
) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (condition()) return
        Thread.sleep(100)
    }
    if (!condition()) {
        throw AssertionError("Timed out after ${timeoutMs}ms waiting for $description; ${detail()}")
    }
}

fun waitForState(
    controller: VpnController,
    timeoutMs: Long,
    description: String,
    predicate: (VpnTunnelState) -> Boolean,
) {
    waitFor(
        timeoutMs,
        description,
        detail = { "state=${controller.state.value}" },
    ) { predicate(controller.state.value) }
}

suspend fun connectExpectSuccess(controller: VpnController, timeoutMs: Long = 45_000) {
    try {
        withTimeout(timeoutMs) { controller.connect() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        throw AssertionError(
            "connect() was expected to succeed, threw ${e.javaClass.simpleName}: " +
                "${e.message} (state=${controller.state.value})",
        )
    }
}

/** Runs [controller.connect] and returns the thrown failure; fails when connect succeeds. */
suspend fun connectExpectFailure(
    controller: VpnController,
    timeoutMs: Long = 45_000,
): Throwable {
    try {
        withTimeout(timeoutMs) { controller.connect() }
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        throw AssertionError(
            "connect() did not fail within ${timeoutMs}ms (state=${controller.state.value})",
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        return e
    }
    throw AssertionError(
        "connect() succeeded but a failure was expected (state=${controller.state.value})",
    )
}

/** First typed code found on [t] or its cause chain (`VpnException.failure` / `KunRouteException.code`). */
fun failureCodeOf(t: Throwable): String? {
    var current: Throwable? = t
    val seen = mutableSetOf<Throwable>()
    while (current != null && seen.add(current)) {
        when (current) {
            is KunRouteException -> return current.code
            is VpnException -> return current.failure.name
        }
        current = current.cause
    }
    return null
}

fun assertFailureCode(t: Throwable, expected: String, context: String) {
    val code = failureCodeOf(t)
    assertEquals(
        "$context: expected typed failure code $expected, got $code " +
            "(exception=${t.javaClass.name}: ${t.message})",
        expected,
        code,
    )
}

fun assertMessageHasNoProfileMaterial(message: String?) {
    val text = message.orEmpty()
    for (needle in listOf("10.0.2.2", "PrivateKey", "[Interface]", "10.88.0.")) {
        assertFalse(
            "message must not contain profile/endpoint material '$needle': $text",
            text.contains(needle),
        )
    }
}

/** Asserts an LNP permission failure: typed code, static message and ERROR state fields. */
fun assertPermissionRequiredFailure(controller: VpnController, failure: Throwable) {
    assertEquals(
        "failure must be the static permission message; got ${failure.javaClass.name}: ${failure.message}",
        LocalNetworkPolicy.PERMISSION_REQUIRED_MESSAGE,
        failure.message,
    )
    assertMessageHasNoProfileMaterial(failure.message)
    assertFailureCode(failure, "LOCAL_NETWORK_PERMISSION_REQUIRED", "LNP permission failure")
    val state = controller.state.value
    assertEquals("state phase after permission failure", TunnelPhase.ERROR, state.phase)
    assertEquals(
        "state.lastFailureCode after permission failure",
        "LOCAL_NETWORK_PERMISSION_REQUIRED",
        state.lastFailureCode,
    )
    assertEquals(
        "state.lastFailureMessage after permission failure",
        LocalNetworkPolicy.PERMISSION_REQUIRED_MESSAGE,
        state.lastFailureMessage,
    )
}

// --- HTTP helpers -----------------------------------------------------------------------------

fun scopedClient(scope: KunRouteScope): OkHttpClient {
    val builder = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
    return KunNetworkRouting.scopeClient(builder, scope).build()
}

/**
 * A deliberately non-VPN-routed client for the direct-traffic sentinel checks (the negative
 * control for tunnel-routing assertions). Since `App.onCreate` installs the process-default
 * `ProxySelector` wrapper that routes bare `OkHttpClient()` traffic through the VPN, this client
 * must explicitly opt out with `Proxy.NO_PROXY` — otherwise it would follow the extension-relay
 * path (the bare-client test covers that path separately).
 */
fun rawClient(): OkHttpClient = OkHttpClient.Builder()
    .proxy(Proxy.NO_PROXY)
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(15, TimeUnit.SECONDS)
    .writeTimeout(15, TimeUnit.SECONDS)
    .callTimeout(25, TimeUnit.SECONDS)
    .build()

/**
 * A genuinely extension-style client: the plain default constructor (no explicit proxy, no
 * proxy selector, no custom timeouts or authenticators). It captures whatever
 * `ProxySelector.getDefault()` is at construction time — which after `App.onCreate` is the
 * feature's process-default wrapper — so it exercises the unmanaged-client path extensions use.
 * Always create a fresh instance (fresh connection pool) per sub-phase.
 */
fun bareOkHttpClient(): OkHttpClient = OkHttpClient()

data class HttpResult(val code: Int, val body: String)

fun httpGet(client: OkHttpClient, url: String): HttpResult =
    client.newCall(Request.Builder().url(url).get().build()).execute().use { response ->
        HttpResult(response.code, response.body.string())
    }

fun fetchOk(client: OkHttpClient, url: String): String {
    val result = httpGet(client, url)
    if (result.code != 200) {
        throw AssertionError("GET $url expected HTTP 200, got ${result.code}: ${result.body.take(300)}")
    }
    return result.body
}

fun expectGetFailure(client: OkHttpClient, url: String): Throwable {
    try {
        val result = httpGet(client, url)
        throw AssertionError(
            "GET $url expected a failure, got HTTP ${result.code}: ${result.body.take(300)}",
        )
    } catch (e: AssertionError) {
        throw e
    } catch (e: Throwable) {
        return e
    }
}

fun assertSentinel(body: String, server: String, remote: String, context: String = "") {
    assertTrue(
        "$context sentinel body must contain server=$server; body=${body.take(500)}",
        body.contains("server=$server"),
    )
    assertTrue(
        "$context sentinel body must contain remote=$remote; body=${body.take(500)}",
        body.contains("remote=$remote"),
    )
}

fun sentinelField(body: String, field: String): String? =
    Regex("(?:^|[\\s<>])$field=([^<\\s&]+)").find(body)?.groupValues?.get(1)

fun assertDirectSentinel(body: String, context: String = "") {
    assertTrue(
        "$context direct sentinel body must contain server=direct-http; body=${body.take(500)}",
        body.contains("server=direct-http"),
    )
    val remote = sentinelField(body, "remote")
    assertTrue(
        "$context direct sentinel must report a non-tunnel remote; remote=$remote body=${body.take(500)}",
        remote != null && !remote.startsWith("10.88."),
    )
}

fun assertDirectHttpsSentinel(body: String, context: String = "") {
    assertTrue(
        "$context direct HTTPS sentinel body must contain server=direct-https; body=${body.take(500)}",
        body.contains("server=direct-https"),
    )
    val remote = sentinelField(body, "remote")
    assertTrue(
        "$context direct HTTPS sentinel must report a non-tunnel remote; remote=$remote body=${body.take(500)}",
        remote != null && !remote.startsWith("10.88."),
    )
}

/** GET a path from the host control server (`http://10.0.2.2:<controlPort>`) on a worker thread. */
fun controlGet(args: E2eArgs, path: String): String {
    val result = AtomicReference<String>()
    val error = AtomicReference<Throwable>()
    val worker = Thread {
        try {
            val connection = URL("http://10.0.2.2:${args.controlPort}$path").openConnection() as HttpURLConnection
            connection.connectTimeout = 10_000
            connection.readTimeout = 10_000
            try {
                val code = connection.responseCode
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                val text = stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
                if (code !in 200..299) {
                    // Never echo the control response body: `/wg` carries raw `wg show` output
                    // (its dump's first line is the lab interface private key).
                    error.set(AssertionError("control GET $path -> HTTP $code"))
                } else {
                    result.set(text)
                }
            } finally {
                connection.disconnect()
            }
        } catch (t: Throwable) {
            error.set(t)
        }
    }.also { it.start() }
    worker.join(20_000)
    if (worker.isAlive) throw AssertionError("control GET $path timed out")
    error.get()?.let { throw it }
    return result.get() ?: throw AssertionError("control GET $path returned nothing")
}

/**
 * Parses `wg show` output (`latest-handshakes` + `dump`) and returns the latest-handshake
 * timestamp for the peer whose `allowed-ips` contains [allowedIp] (0 when absent/unparsed).
 */
fun parseWgHandshakeForAllowedIp(output: String, allowedIp: String): Long {
    val lines = output.lines()
    val handshakes = mutableMapOf<String, Long>()
    for (line in lines) {
        val parts = line.trim().split('\t')
        if (parts.size == 2) {
            val timestamp = parts[1].trim().toLongOrNull()
            if (timestamp != null && parts[0].trim().length >= 16) {
                handshakes[parts[0].trim()] = timestamp
            }
        }
    }
    for (line in lines) {
        val parts = line.trim().split('\t')
        if (parts.size >= 5 && parts[3].contains(allowedIp)) {
            val peerKey = parts[0].trim()
            handshakes[peerKey]?.let { return it }
            parts[4].trim().toLongOrNull()?.let { return it }
        }
    }
    return 0L
}

// --- Raw proxy / relay reflection / shell helpers ---------------------------------------------

/** A raw request to the loopback HTTP proxy (no OkHttp): reads the response until EOF/timeout. */
fun rawProxyRequest(port: Int, request: String): String {
    java.net.Socket("127.0.0.1", port).use { socket ->
        socket.soTimeout = 10_000
        socket.getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
        socket.getOutputStream().flush()
        val input = socket.getInputStream()
        val buffer = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(4096)
        try {
            while (true) {
                val read = input.read(chunk)
                if (read < 0) break
                buffer.write(chunk, 0, read)
            }
        } catch (_: java.net.SocketTimeoutException) {
            // A keep-alive response may not close; whatever arrived is enough for assertions.
        }
        return buffer.toString(Charsets.UTF_8.name())
    }
}

/** Reads the private `webViewRelay` field of `VpnHost` and returns its current endpoint. */
fun relayEndpoint(controller: VpnController): WebViewRelayEndpoint? {
    val field = VpnHost::class.java.getDeclaredField("webViewRelay")
    field.isAccessible = true
    val relay = field.get(controller.host) as WebViewProxyRelay
    return relay.endpoint
}

/**
 * Reads the private `extensionRelay` field of `VpnHost` (the dedicated relay behind the
 * process-default proxy selector for extension-created clients) and returns its current endpoint.
 */
fun extensionRelayEndpoint(controller: VpnController): WebViewRelayEndpoint? {
    val field = VpnHost::class.java.getDeclaredField("extensionRelay")
    field.isAccessible = true
    val relay = field.get(controller.host) as WebViewProxyRelay
    return relay.endpoint
}

fun waitForExtensionRelayEndpoint(
    controller: VpnController,
    present: Boolean,
    timeoutMs: Long = 10_000,
): WebViewRelayEndpoint? {
    val holder = AtomicReference<WebViewRelayEndpoint?>()
    waitFor(
        timeoutMs,
        if (present) "extension relay endpoint present" else "extension relay endpoint cleared",
        detail = { "endpoint=${extensionRelayEndpoint(controller)}" },
    ) {
        val endpoint = extensionRelayEndpoint(controller)
        holder.set(endpoint)
        (endpoint != null) == present
    }
    return holder.get()
}

fun waitForRelayEndpoint(
    controller: VpnController,
    present: Boolean,
    timeoutMs: Long = 10_000,
): WebViewRelayEndpoint? {
    val holder = AtomicReference<WebViewRelayEndpoint?>()
    waitFor(
        timeoutMs,
        if (present) "WebView relay endpoint present" else "WebView relay endpoint cleared",
        detail = { "endpoint=${relayEndpoint(controller)}" },
    ) {
        val endpoint = relayEndpoint(controller)
        holder.set(endpoint)
        (endpoint != null) == present
    }
    return holder.get()
}

// --- WebView Activity driving -----------------------------------------------------------------

/** Decodes an `evaluateJavascript` result that is a JS string (JSON-encoded); null for null/undefined. */
fun decodeJsString(raw: String?): String? {
    if (raw == null) return null
    return try {
        when (val value = JSONTokener(raw).nextValue()) {
            null, JSONObject.NULL -> null
            is String -> value
            else -> raw
        }
    } catch (_: Exception) {
        raw
    }
}

/**
 * Drives the debug-only [VpnE2eWebViewActivity] from a test: launches it with [url]/[sourceId],
 * exposes its volatile state, and provides main-thread helpers for JS evaluation and teardown.
 */
class WebViewSessionDriver(
    context: Context,
    url: String,
    sourceId: Long? = null,
) : AutoCloseable {

    private val scenario: ActivityScenario<VpnE2eWebViewActivity>

    @Volatile private var activity: VpnE2eWebViewActivity? = null

    init {
        val intent = Intent(context, VpnE2eWebViewActivity::class.java)
            .putExtra(VpnE2eWebViewActivity.EXTRA_URL, url)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (sourceId != null) {
            intent.putExtra(VpnE2eWebViewActivity.EXTRA_SOURCE_ID, sourceId)
        }
        scenario = ActivityScenario.launch(intent)
        scenario.onActivity { activity = it }
    }

    private fun currentActivity(): VpnE2eWebViewActivity =
        activity ?: throw AssertionError("WebView activity is not available")

    fun waitForAcquire(timeoutMs: Long = 30_000): VpnE2eWebViewActivity {
        try {
            waitFor(timeoutMs, "WebView session acquire to finish") {
                val a = activity
                a != null &&
                    ((a.acquireSucceeded && a.webView != null) || a.acquireFailureCode != null)
            }
        } catch (e: AssertionError) {
            val a = activity
            throw AssertionError(
                "${e.message}; acquireSucceeded=${a?.acquireSucceeded}, " +
                    "webView=${a?.webView != null}, mitigationApplied=${a?.mitigationApplied}, " +
                    "failureCode=${a?.acquireFailureCode}, failure=${a?.acquireFailureMessage}",
            )
        }
        return currentActivity()
    }

    /**
     * Waits until the production gate holds a session (retry/re-acquire path). The success
     * signal is published only after the WebView factory assigned webView + mitigationApplied.
     */
    fun waitForAcquireSuccess(timeoutMs: Long = 30_000): VpnE2eWebViewActivity {
        waitFor(timeoutMs, "WebView session acquire success") {
            val a = activity
            a != null && a.acquireSucceeded && a.webView != null
        }
        return currentActivity()
    }

    /** Waits until the load of [expectedUrl] finishes or a main-frame error is recorded. */
    fun waitForPage(expectedUrl: String? = null, timeoutMs: Long = 30_000): VpnE2eWebViewActivity {
        val target = expectedUrl ?: activity?.lastRequestedUrl
        try {
            waitFor(timeoutMs, "page load to finish (url=$target)") {
                val a = activity ?: return@waitFor false
                a.loadErrorCode != null ||
                    (a.pageFinished && (target == null || a.pageFinishedUrl == target))
            }
        } catch (e: AssertionError) {
            val a = activity
            throw AssertionError(
                "${e.message}; pageFinished=${a?.pageFinished}, pageFinishedUrl=${a?.pageFinishedUrl}, " +
                    "lastRequestedUrl=${a?.lastRequestedUrl}, loadError=${a?.loadErrorDescription}",
            )
        }
        return currentActivity()
    }

    fun loadUrlAndReset(url: String) {
        scenario.onActivity { it.loadUrlAndReset(url) }
    }

    /** Clicks the production blocked pane's Retry action (via the gate). Main thread. */
    fun retryGate() {
        scenario.onActivity { it.retryGate() }
    }

    fun eval(script: String, timeoutMs: Long = 10_000): String? {
        val ref = AtomicReference<String?>()
        val latch = CountDownLatch(1)
        scenario.onActivity { activity ->
            activity.evaluateJs(script) { value ->
                ref.set(value)
                latch.countDown()
            }
        }
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            throw AssertionError("evaluateJavascript timed out after ${timeoutMs}ms")
        }
        return ref.get()
    }

    fun evalString(script: String, timeoutMs: Long = 10_000): String? =
        decodeJsString(eval(script, timeoutMs))

    fun evalObject(script: String, timeoutMs: Long = 10_000): JSONObject {
        val raw = eval(script, timeoutMs)
            ?: throw AssertionError("evaluateJavascript returned no value for object probe")
        try {
            return JSONObject(raw)
        } catch (e: Exception) {
            throw AssertionError("evaluateJavascript result is not a JSON object: ${raw.take(300)}")
        }
    }

    override fun close() {
        runCatching { scenario.onActivity { it.closeSession() } }
        runCatching { scenario.close() }
        activity = null
    }
}

/**
 * Drives the debug-only [VpnE2eRawWebViewActivity] (an UNMANAGED, extension-style WebView that
 * bypasses the production gate/session/lease/mitigation): exposes its volatile state and
 * main-thread helpers for JS evaluation and teardown.
 */
class RawWebViewDriver(
    context: Context,
    url: String,
) : AutoCloseable {

    private val scenario: ActivityScenario<VpnE2eRawWebViewActivity>

    @Volatile private var activity: VpnE2eRawWebViewActivity? = null

    init {
        val intent = Intent(context, VpnE2eRawWebViewActivity::class.java)
            .putExtra(VpnE2eRawWebViewActivity.EXTRA_URL, url)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        scenario = ActivityScenario.launch(intent)
        scenario.onActivity { activity = it }
    }

    private fun currentActivity(): VpnE2eRawWebViewActivity =
        activity ?: throw AssertionError("Raw WebView activity is not available")

    /** Waits until the page finishes, or a main-frame error/HTTP error is recorded. */
    fun waitForPage(expectedUrl: String? = null, timeoutMs: Long = 30_000): VpnE2eRawWebViewActivity {
        val target = expectedUrl ?: activity?.lastRequestedUrl
        try {
            waitFor(timeoutMs, "raw WebView page to finish (url=$target)") {
                val a = activity ?: return@waitFor false
                a.loadErrorCode != null ||
                    a.httpErrorCode != null ||
                    (a.pageFinished && (target == null || a.pageFinishedUrl == target))
            }
        } catch (e: AssertionError) {
            val a = activity
            throw AssertionError(
                "${e.message}; pageFinished=${a?.pageFinished}, pageFinishedUrl=${a?.pageFinishedUrl}, " +
                    "lastRequestedUrl=${a?.lastRequestedUrl}, loadError=${a?.loadErrorDescription}, " +
                    "httpError=${a?.httpErrorCode}",
            )
        }
        return currentActivity()
    }

    fun loadUrlAndReset(url: String) {
        scenario.onActivity { it.loadUrlAndReset(url) }
    }

    fun eval(script: String, timeoutMs: Long = 10_000): String? {
        val ref = AtomicReference<String?>()
        val latch = CountDownLatch(1)
        scenario.onActivity { activity ->
            activity.evaluateJs(script) { value ->
                ref.set(value)
                latch.countDown()
            }
        }
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            throw AssertionError("evaluateJavascript timed out after ${timeoutMs}ms")
        }
        return ref.get()
    }

    fun evalString(script: String, timeoutMs: Long = 10_000): String? =
        decodeJsString(eval(script, timeoutMs))

    fun evalObject(script: String, timeoutMs: Long = 10_000): JSONObject {
        val raw = eval(script, timeoutMs)
            ?: throw AssertionError("evaluateJavascript returned no value for object probe")
        try {
            return JSONObject(raw)
        } catch (e: Exception) {
            throw AssertionError("evaluateJavascript result is not a JSON object: ${raw.take(300)}")
        }
    }

    override fun close() {
        runCatching { scenario.onActivity { it.close() } }
        runCatching { scenario.close() }
        activity = null
    }
}

// --- JS probes --------------------------------------------------------------------------------

const val MITIGATION_PROBE_JS: String = """(function(){
  var names=['RTCPeerConnection','webkitRTCPeerConnection','RTCDataChannel','WebTransport'];
  var out={};
  for(var i=0;i<names.length;i++){
    var n=names[i];
    var d=null;
    var err=null;
    try{ d=Object.getOwnPropertyDescriptor(globalThis,n); }catch(e){ err=String(e); }
    out[n]={type:typeof globalThis[n], own:Object.prototype.hasOwnProperty.call(globalThis,n),
            writable:d?d.writable:null, configurable:d?d.configurable:null, enumerable:d?d.enumerable:null, err:err};
  }
  out.fetch=typeof fetch;
  out.XMLHttpRequest=typeof XMLHttpRequest;
  out.WebSocket=typeof WebSocket;
  return out;
})()"""

private val MITIGATION_TARGETS = listOf(
    "RTCPeerConnection",
    "webkitRTCPeerConnection",
    "RTCDataChannel",
    "WebTransport",
)

fun assertMitigationProbe(obj: JSONObject, expectedShadowed: Boolean, context: String) {
    for (name in MITIGATION_TARGETS) {
        assertTrue("$context: probe missing $name", obj.has(name))
        val entry = obj.getJSONObject(name)
        if (expectedShadowed) {
            assertEquals("$context: $name typeof must be undefined", "undefined", entry.getString("type"))
            assertTrue("$context: $name must be an own property of globalThis", entry.getBoolean("own"))
            assertFalse(
                "$context: $name must be non-writable: $entry",
                entry.isNull("writable") || entry.getBoolean("writable"),
            )
            assertFalse(
                "$context: $name must be non-configurable: $entry",
                entry.isNull("configurable") || entry.getBoolean("configurable"),
            )
        } else {
            val type = entry.getString("type")
            if (name == "WebTransport") {
                // WebTransport is only exposed in secure contexts: on a plain http:// page it
                // is legitimately undefined (not a mitigation shadow). It must never be an own
                // non-writable/non-configurable shadow while mitigation is off.
                assertTrue(
                    "$context: $name typeof must be function (or undefined on an insecure " +
                        "context): $entry",
                    type == "function" || type == "undefined",
                )
                if (type == "undefined") {
                    assertFalse(
                        "$context: $name must not be an own non-writable/non-configurable " +
                            "shadow when mitigation is off: $entry",
                        entry.getBoolean("own") &&
                            !entry.isNull("writable") && !entry.getBoolean("writable") &&
                            !entry.isNull("configurable") && !entry.getBoolean("configurable"),
                    )
                }
            } else {
                assertEquals("$context: $name typeof must be function", "function", type)
            }
        }
    }
    assertEquals("$context: fetch must remain a function", "function", obj.getString("fetch"))
    assertEquals(
        "$context: XMLHttpRequest must remain a function",
        "function",
        obj.getString("XMLHttpRequest"),
    )
    assertEquals(
        "$context: WebSocket must remain a function",
        "function",
        obj.getString("WebSocket"),
    )
}

// --- Profile blob path helper ------------------------------------------------------------------

fun profilesBlobDir(context: Context): File = File(context.noBackupFilesDir, "vpn/profiles")
