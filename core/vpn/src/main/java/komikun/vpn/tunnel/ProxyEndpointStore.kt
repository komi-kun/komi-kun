// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.tunnel

import komikun.vpn.model.VpnFailure
import komikun.vpn.model.VpnRouteException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.InetAddress
import java.net.ServerSocket
import java.security.SecureRandom

/**
 * One userspace proxy endpoint of the running tunnel: the loopback HTTP proxy and the loopback
 * WebView proxy (distinct ports so the two consumers never share a port), plus the credentials
 * the proxy demands from local clients.
 *
 * Two independent epochs: [portGeneration] bumps when the ports rotate, [credentialGeneration]
 * when the credentials rotate. A consumer that pinned one of them (a routing token, an
 * authenticator, a tracked handle) can tell exactly what moved underneath it. Both start at 1
 * with the first allocation.
 */
data class ProxyEndpoint(
    val httpHost: String,
    val httpPort: Int,
    val webViewHost: String,
    val webViewPort: Int,
    val username: String,
    val password: String,
    /** Bumped by every port rotation ([ProxyEndpointStore.rotatePorts]); 1 for a fresh endpoint. */
    val portGeneration: Long = 1L,
    /** Bumped by every credential rotation ([ProxyEndpointStore.rotateCredentials]); 1 for a fresh endpoint. */
    val credentialGeneration: Long = 1L,
) {
    /** Credentials are secrets: never include them in logs, exception messages or `toString`. */
    override fun toString(): String =
        "ProxyEndpoint(" +
            "httpHost=$httpHost, httpPort=$httpPort, " +
            "webViewHost=$webViewHost, webViewPort=$webViewPort, " +
            "username=<redacted>, password=<redacted>, " +
            "portGeneration=$portGeneration, credentialGeneration=$credentialGeneration)"
}

/**
 * Generates, validates and rotates the loopback proxy endpoints. The store owns the contract
 * (loopback-literal hosts, ephemeral distinct ports in [PORT_MIN]..[PORT_MAX], strong
 * credentials); the candidate ports/credentials come from injectable generators so tests can
 * drive both the happy path and invalid-generator output.
 *
 * Lifecycle: the endpoint is allocated LAZILY — [ensureEndpoint] allocates on first use and
 * [endpoint] starts null. [rotateCredentials] / [rotatePorts] rotate the current endpoint (or
 * allocate one when none exists yet, without bumping a generation). The runtime calls
 * [rotateCredentials] on every start: a tunnel restart must never keep serving the previous
 * run's credentials.
 *
 * The generated credentials are secrets: never log them, never persist them outside the running
 * process, and never include them (or the generator's exception messages) in exception messages.
 */
class ProxyEndpointStore(
    private val random: SecureRandom = SecureRandom(),
    private val portAllocator: (() -> Pair<Int, Int>)? = null,
    private val credentialGenerator: (() -> Pair<String, String>)? = null,
) {

    companion object {
        /** The host the store proposes: loopback, never a routable interface. */
        const val HOST = "127.0.0.1"

        /** The IPv6 loopback literal, also accepted by the host contract. */
        const val LOOPBACK_HOST_V6 = "::1"

        const val PORT_MIN = 1024
        const val PORT_MAX = 65535

        /** Minimum credential length; credentials draw from `[A-Za-z0-9_-]` only. */
        const val CREDENTIAL_MIN_LENGTH = 16

        private const val CREDENTIAL_LENGTH = 32
        private const val CREDENTIAL_ALPHABET =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_-"

        /** Bound on the default (bind-based) port allocator's attempts. */
        private const val PORT_ALLOCATION_ATTEMPTS = 8

        /** The listen backlog handed to the allocator's probe sockets. */
        private const val PROBE_BACKLOG = 50

        /** True for the loopback literals the endpoint contract accepts. */
        fun isValidLoopbackHost(host: String): Boolean = host == HOST || host == LOOPBACK_HOST_V6
    }

    private val lock = Any()
    private val portGeneration = java.util.concurrent.atomic.AtomicLong(0)
    private val credentialGeneration = java.util.concurrent.atomic.AtomicLong(0)

    private val _endpoint = MutableStateFlow<ProxyEndpoint?>(null)

    /** The current endpoint; null until [ensureEndpoint] (or a rotation) allocates one. */
    val endpoint: StateFlow<ProxyEndpoint?> = _endpoint.asStateFlow()

    /** The current endpoint without allocating; null when none exists yet. */
    fun currentOrNull(): ProxyEndpoint? = _endpoint.value

    /**
     * Returns the current endpoint, allocating a fresh one (distinct loopback ports + fresh
     * credentials, both generations 1) when none exists.
     *
     * @throws VpnRouteException [VpnFailure.PROXY_PORT_UNAVAILABLE] when the port allocator
     *         fails, [VpnFailure.PROXY_ENDPOINT_INVALID] when a proposal violates the contract.
     *         Messages never contain credential values.
     */
    fun ensureEndpoint(): ProxyEndpoint = synchronized(lock) {
        _endpoint.value ?: allocateLocked().also { _endpoint.value = it }
    }

    /**
     * Fresh credentials on the current endpoint: ports and [ProxyEndpoint.portGeneration] are
     * untouched, [ProxyEndpoint.credentialGeneration] bumps. When no endpoint exists yet, this
     * allocates one (generations 1/1) instead of rotating.
     */
    fun rotateCredentials(): ProxyEndpoint = synchronized(lock) {
        val current = _endpoint.value ?: return@synchronized allocateAndPublishLocked()
        val (username, password) = newCredentials()
        val rotated = current.copy(
            username = username,
            password = password,
            credentialGeneration = credentialGeneration.incrementAndGet(),
        )
        validateEndpoint(rotated)
        _endpoint.value = rotated
        rotated
    }

    /**
     * Fresh distinct loopback ports AND fresh credentials on the current endpoint: both
     * [ProxyEndpoint.portGeneration] and [ProxyEndpoint.credentialGeneration] bump. When no
     * endpoint exists yet, this allocates one (generations 1/1) instead of rotating.
     */
    fun rotatePorts(): ProxyEndpoint = synchronized(lock) {
        val current = _endpoint.value ?: return@synchronized allocateAndPublishLocked()
        val (httpPort, webViewPort) = allocatePorts()
        val (username, password) = newCredentials()
        val rotated = current.copy(
            httpPort = httpPort,
            webViewPort = webViewPort,
            username = username,
            password = password,
            portGeneration = portGeneration.incrementAndGet(),
            credentialGeneration = credentialGeneration.incrementAndGet(),
        )
        validateEndpoint(rotated)
        _endpoint.value = rotated
        rotated
    }

    // --- Internals ----------------------------------------------------------------------

    private fun allocateAndPublishLocked(): ProxyEndpoint {
        val endpoint = allocateLocked()
        _endpoint.value = endpoint
        return endpoint
    }

    private fun allocateLocked(): ProxyEndpoint {
        val (httpPort, webViewPort) = allocatePorts()
        val (username, password) = newCredentials()
        val endpoint = ProxyEndpoint(
            httpHost = HOST,
            httpPort = httpPort,
            webViewHost = HOST,
            webViewPort = webViewPort,
            username = username,
            password = password,
            portGeneration = portGeneration.incrementAndGet(),
            credentialGeneration = credentialGeneration.incrementAndGet(),
        )
        validateEndpoint(endpoint)
        return endpoint
    }

    private fun allocatePorts(): Pair<Int, Int> {
        val allocator = portAllocator ?: ::bindLoopbackPortPair
        val ports = try {
            allocator()
        } catch (e: VpnRouteException) {
            throw e // the default allocator's own exhaustion failure
        } catch (_: Exception) {
            // An injected allocator's exception message could carry anything; never chain it.
            throw VpnRouteException(VpnFailure.PROXY_PORT_UNAVAILABLE, "Loopback port allocation failed")
        }
        val (httpPort, webViewPort) = ports
        if (httpPort !in PORT_MIN..PORT_MAX ||
            webViewPort !in PORT_MIN..PORT_MAX ||
            httpPort == webViewPort
        ) {
            throw VpnRouteException(
                VpnFailure.PROXY_ENDPOINT_INVALID,
                "Proposed loopback ports violate the endpoint contract",
            )
        }
        return httpPort to webViewPort
    }

    /**
     * The default allocator: binds two probe [ServerSocket]s on the loopback literal (the OS
     * hands out distinct free ephemeral ports while both are open), reads their ports and
     * closes them. Bounded retries; exhaustion (or an out-of-range/distinctness violation on
     * every attempt) fails with [VpnFailure.PROXY_PORT_UNAVAILABLE].
     */
    private fun bindLoopbackPortPair(): Pair<Int, Int> {
        repeat(PORT_ALLOCATION_ATTEMPTS) {
            val http = openProbeSocket() ?: return@repeat
            val web = openProbeSocket()
            if (web != null) {
                val httpPort = http.localPort
                val webPort = web.localPort
                http.close()
                web.close()
                if (httpPort != webPort &&
                    httpPort in PORT_MIN..PORT_MAX &&
                    webPort in PORT_MIN..PORT_MAX
                ) {
                    return httpPort to webPort
                }
            } else {
                http.close()
            }
        }
        throw VpnRouteException(
            VpnFailure.PROXY_PORT_UNAVAILABLE,
            "Could not allocate distinct loopback ports after $PORT_ALLOCATION_ATTEMPTS attempts",
        )
    }

    private fun openProbeSocket(): ServerSocket? = try {
        ServerSocket(0, PROBE_BACKLOG, InetAddress.getByName(HOST))
    } catch (_: Exception) {
        null
    }

    private fun newCredentials(): Pair<String, String> {
        val generator = credentialGenerator
            ?: return randomCredential() to randomCredential()
        val pair = try {
            generator()
        } catch (_: Exception) {
            // Never chain the generator's exception: its message could carry secrets.
            throw VpnRouteException(VpnFailure.PROXY_ENDPOINT_INVALID, "Credential proposal is invalid")
        }
        return pair
    }

    private fun randomCredential(): String =
        buildString(CREDENTIAL_LENGTH) {
            repeat(CREDENTIAL_LENGTH) {
                append(CREDENTIAL_ALPHABET[random.nextInt(CREDENTIAL_ALPHABET.length)])
            }
        }

    /**
     * The endpoint contract, checked before anything is published. Every failure names the
     * violated rule but NEVER the offending value (credentials are secrets; ports are not
     * sensitive but the message stays value-free for uniformity).
     */
    private fun validateEndpoint(endpoint: ProxyEndpoint) {
        fun fail(detail: String): Nothing =
            throw VpnRouteException(VpnFailure.PROXY_ENDPOINT_INVALID, "Proxy endpoint proposal is invalid: $detail")

        if (!isValidLoopbackHost(endpoint.httpHost)) fail("http host must be a loopback literal")
        if (!isValidLoopbackHost(endpoint.webViewHost)) fail("webview host must be a loopback literal")
        if (endpoint.httpPort !in PORT_MIN..PORT_MAX) fail("http port out of range")
        if (endpoint.webViewPort !in PORT_MIN..PORT_MAX) fail("webview port out of range")
        if (endpoint.httpPort == endpoint.webViewPort) fail("http and webview ports must differ")
        if (!isValidCredential(endpoint.username)) fail("username does not satisfy the credential contract")
        if (!isValidCredential(endpoint.password)) fail("password does not satisfy the credential contract")
    }

    private fun isValidCredential(value: String): Boolean =
        value.length >= CREDENTIAL_MIN_LENGTH && value.all { it in CREDENTIAL_ALPHABET }
}
