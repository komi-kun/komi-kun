// SPDX-License-Identifier: Apache-2.0
package komikun.vpn

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.fail
import java.io.File

/**
 * Source-level guards for the two wiring facts that keep extension Cronet traffic on the
 * app-routed OkHttp client:
 * - every [komikun.vpn.routing.KunRoutedClientFactory.configureClient] call clears any explicit
 *   OkHttp proxy field and installs a fresh, unique, immutable selector (no shared
 *   `NullProxySelector` or shared system-selector identity that would let Cronet bypass the VPN);
 * - `HttpSource`'s anonymous `NetworkHelper` override scopes its own `network.client` through
 *   `NetworkHelper.scopedClient(sourceScope)` with a lazily resolved source id, so Keiyoushi's
 *   `network.client.newBuilder()...` clients are source-scoped too.
 *
 * The runtime selector/fallback behaviour is covered in `:core:vpn`'s
 * `KunRoutedClientFactoryTest` and `KunFixedRouteProxySelectorTest`.
 */
class CronetFallbackWiringTest {

    private fun coreVpn(path: String): String = File("../core/vpn/src/main/java/$path").readText()

    private fun coreCommon(path: String): String =
        File("../core/common/src/main/kotlin/$path").readText()

    private fun sourceApi(path: String): String =
        File("../source-api/src/main/kotlin/$path").readText()

    @Test
    fun `routed clients clear an explicit proxy and install a fresh selector on every configure call`() {
        val factory = coreVpn("komikun/vpn/routing/KunRoutedClientFactory.kt")

        factory shouldContain """builder\.proxy\(null\)"""
        factory shouldNotContain """builder\s*\.\s*proxy\s*\(\s*(?!null\s*\))"""
        factory shouldContain """KunFixedRouteProxySelector\.direct\(\)"""
        factory shouldContain
            """KunFixedRouteProxySelector\.fixedHttpProxy\(\s*endpoint\?\.httpHost,\s*endpoint\?\.httpPort\s*\)"""
        factory shouldContain """KunFixedRouteProxySelector\.dead\(\)"""
        factory shouldNotContain
            """builder\.proxySelector\(\s*KunDefaultProxySelector\.systemProxySelector\(\)\s*\)"""
        check(Regex("""builder\.proxySelector\(""").findAll(factory).count() == 2) {
            "both DIRECT and PROXY/FAIL branches must install a fresh selector"
        }

        val selector = coreVpn("komikun/vpn/routing/KunFixedRouteProxySelector.kt")
        selector shouldContain
            """systemDelegate\s*=\s*KunDefaultProxySelector\.systemProxySelector\(\)"""
        selector shouldContain """ProxyEndpointStore\.isValidLoopbackHost\(host\)"""
        selector shouldContain """private const val DEAD_PORT: Int = 1"""
        // Identity-based consumers compare selector instances; never override equality/hashCode.
        selector shouldNotContain """override\s+fun\s+equals\s*\(|override\s+fun\s+hashCode\s*\("""
    }

    @Test
    fun `HttpSource scopes its network client through NetworkHelper scopedClient with a lazy source id`() {
        val httpSource = sourceApi("eu/kanade/tachiyomi/source/online/HttpSource.kt")

        httpSource shouldContain
            """private\s+val\s+vpnRoutingScope:\s*KunRouteScope\.Source\s+by\s+lazy\s*\{\s*KunRouteScope\.Source\s*\{\s*id\s*\}\s*\}"""
        httpSource shouldContain
            """private\s+fun\s+sourceClient\(\s*scope:\s*KunRouteScope\s*\):\s*OkHttpClient"""

        val getterStart = httpSource.indexOf("override val client: OkHttpClient")
        check(getterStart >= 0) { "missing HttpSource anonymous NetworkHelper client override" }
        val getterEnd = httpSource.indexOf("override val cloudflareClient", getterStart)
        check(getterEnd > getterStart) { "missing cloudflareClient after client override" }
        val clientGetter = httpSource.substring(getterStart, getterEnd)
        clientGetter shouldContain
            """get\(\)\s*=\s*delegate\?\.networkHttpClient\s*\?:\s*sourceClient\(vpnRoutingScope\)"""
        // The getter must delegate to sourceClient (which owns the token cache + scoped
        // NetworkHelper.scopedClient call), never scope the client itself.
        clientGetter shouldNotContain """network\.scopedClient|KunNetworkRouting\.scopeClient"""

        val sourceClient = functionBody(httpSource, "private fun sourceClient(")
        sourceClient shouldContain """KunNetworkRouting\.routingToken\(scope\)"""
        sourceClient shouldContain """synchronized\(sourceClientLock\)"""
        sourceClient shouldContain """network\.scopedClient\(scope\)\s*\{\s*maybeInjectEHLogger\(\)\s*\}"""
        sourceClient shouldNotContain """KunNetworkRouting\.scopeClient\(|network\.client\b"""

        // NetworkHelper.scopedClient applies the source scope LAST, after the caller configure().
        val networkHelper = coreCommon("eu/kanade/tachiyomi/network/NetworkHelper.kt")
        val scopedClient = functionBody(networkHelper, "fun scopedClient(", "): OkHttpClient {")
        scopedClient shouldContain """clientBuilder\(applyScope = false\)"""
        scopedClient shouldContain """\.configure\(\)"""
        scopedClient shouldContain """return KunNetworkRouting\.scopeClient\(builder,\s*scope\)\.build\(\)"""
        val configureAt = scopedClient.indexOf(".configure()")
        val scopeAt = scopedClient.indexOf("KunNetworkRouting.scopeClient")
        check(configureAt >= 0 && scopeAt > configureAt) {
            "NetworkHelper.scopedClient must apply the routing scope after caller configure()"
        }
    }

    private fun functionBody(
        source: String,
        declaration: String,
        bodyOpen: String = "{",
    ): String {
        val start = source.indexOf(declaration)
        check(start >= 0) { "missing declaration: $declaration" }
        val markerAt = source.indexOf(bodyOpen, start)
        check(markerAt >= 0) { "no body for: $declaration" }
        val open = markerAt + bodyOpen.length - 1
        check(source[open] == '{') { "body does not start with '{': $declaration" }
        var depth = 0
        for (i in open until source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(open, i + 1)
                }
            }
        }
        error("unterminated body for: $declaration")
    }
}

private infix fun String.shouldContain(pattern: String) {
    if (!Regex(pattern).containsMatchIn(this)) {
        fail("expected the source to contain /$pattern/")
    }
}

private infix fun String.shouldNotContain(pattern: String) {
    if (Regex(pattern).containsMatchIn(this)) {
        fail("expected the source not to contain /$pattern/")
    }
}
