// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.routing

import komikun.vpn.config.ConfigProcessor
import komikun.vpn.tunnel.ProxyEndpoint
import okhttp3.Authenticator
import okhttp3.Credentials
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy

/**
 * The single, shared OkHttp [Authenticator] for the loopback HTTP listener of the in-app proxy.
 *
 * One instance lives per [komikun.vpn.android.VpnHost] and is handed to every tunnel-bound client
 * builder: OkHttp keeps the reference, so rotating the endpoint credentials behind this live
 * provider needs no client or source regeneration.
 *
 * Fail-safe rules:
 * - only a route whose proxy is `Proxy.Type.HTTP` at the CURRENT endpoint's
 *   `httpHost:httpPort` may be answered — any other route/host/port/proxy type returns `null`,
 *   so credentials never leave the loopback endpoint they were generated for;
 * - stale credentials fail closed: when the failed request already carried a `Proxy-Authorization`
 *   header and it does not equal the expected `Basic` header for the current credentials, no
 *   retry is produced (an old credential is never replayed and a reused response chain never
 *   loops);
 * - a bounded retry cap ([MAX_PRIOR_ATTEMPTS]) stops a stubborn proxy from looping;
 * - no error message, exception, or [toString] ever contains a credential or header value.
 */
class LoopbackProxyAuthenticator(
    private val endpointProvider: () -> ProxyEndpoint?,
) : Authenticator {

    companion object {
        /** The header the WG Tunnel proxy expects for HTTP-proxy authentication. */
        const val PROXY_AUTH_HEADER: String = "Proxy-Authorization"

        /**
         * Cap on how many prior attempts in one response chain are tolerated. Once the chain
         * shows this many attempts (including a request that already carried the header), the
         * authenticator stops answering and returns `null`.
         */
        const val MAX_PRIOR_ATTEMPTS: Int = 2
    }

    override fun authenticate(
        route: Route?,
        response: Response,
    ): Request? {
        // Only a 407 proxy-authentication challenge may be answered.
        if (response.code != 407) return null
        val proxy = route?.proxy ?: return null
        if (proxy.type() != Proxy.Type.HTTP) return null
        val address = proxy.address() as? InetSocketAddress ?: return null

        val endpoint = endpointProvider() ?: return null
        if (!matchesEndpoint(address, endpoint)) return null

        if (priorAttempts(response) >= MAX_PRIOR_ATTEMPTS) return null

        val expected = expectedProxyAuthorization(endpoint)
        val failedHeader = response.request.header(PROXY_AUTH_HEADER)
        if (failedHeader != null && failedHeader != expected) {
            // The request failed with stale/foreign credentials while the live endpoint has
            // moved on: never retry with the new secret on a stale response chain.
            return null
        }
        return response.request.newBuilder()
            .header(PROXY_AUTH_HEADER, expected)
            .build()
    }

    private fun expectedProxyAuthorization(endpoint: ProxyEndpoint): String =
        Credentials.basic(endpoint.username, endpoint.password)

    private fun matchesEndpoint(
        address: InetSocketAddress,
        endpoint: ProxyEndpoint,
    ): Boolean {
        if (address.port != endpoint.httpPort) return false
        if (address.hostString == endpoint.httpHost) return true
        // IPv6 loopback literals may be rendered in expanded form by InetSocketAddress
        // ("0:0:0:0:0:0:0:1" vs "::1"). Compare only strict numeric literals so a hostname can
        // never trigger a DNS lookup or match the endpoint.
        if (!ConfigProcessor.isNumericIp(address.hostString)) return false
        if (!ConfigProcessor.isNumericIp(endpoint.httpHost)) return false
        return try {
            InetAddress.getByName(address.hostString).hostAddress ==
                InetAddress.getByName(endpoint.httpHost).hostAddress
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Number of attempts already made in this response chain: every prior response plus one when
     * the request that produced [response] already carried proxy credentials.
     */
    private fun priorAttempts(response: Response): Int {
        var attempts = if (response.request.header(PROXY_AUTH_HEADER) != null) 1 else 0
        var prior = response.priorResponse
        while (prior != null) {
            attempts++
            prior = prior.priorResponse
        }
        return attempts
    }

    override fun toString(): String = "LoopbackProxyAuthenticator"
}
