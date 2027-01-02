// SPDX-License-Identifier: Apache-2.0
// Process-default ProxySelector seam for the in-app VPN feature (`:core:vpn`).
//
// Extensions run in-process and many build their own OkHttp clients (`OkHttpClient()`,
// `OkHttpClient.Builder().build()`), which capture `ProxySelector.getDefault()` at construction.
// This GPL-free seam installs ONE stable wrapper as the process default so those clients (and
// `HttpURLConnection`/`URL.openConnection` traffic) follow the feature's AppDefault route without
// touching any app-owned routed client. It is deliberately free of OkHttp and Android types and
// performs no I/O, DNS or blocking inside `select`: the feature supplies a cheap, non-blocking
// provider that returns one of [KunDefaultProxyDecision]'s outcomes.
//
// Contract:
// - `install(provider)` captures the previous default ONCE, installs the single stable wrapper
//   object (repeated installs only replace the provider and never nest the wrapper) and leaves
//   the previous default intact for delegation.
// - `uninstall(expected)` clears the provider and restores the previous default only when the
//   current default is still this wrapper (a newer foreign default is never overwritten).
// - `select(uri)`: `http`/`https` only; a provider decision of DELEGATE_SYSTEM delegates to the
//   previous selector (NO_PROXY when there is none or it returns nothing); PROXY returns exactly
//   one HTTP proxy for the feature's loopback relay; FAIL returns exactly one dead loopback HTTP
//   proxy (`127.0.0.1:1`) — never empty, null or a NO_PROXY fallback. Unsupported schemes delegate
//   unchanged. A null URI is the documented [IllegalArgumentException]. A provider failure fails
//   closed (dead proxy) instead of throwing an ordinary route failure.
// - `connectFailed` is forwarded to the previous selector only for system-delegated results; it
//   is a no-op for our relay/dead endpoint (never leaks our internal port to the platform).
// - `systemProxySelector()` and `selectSystemProxies(uri)` expose the underlying system selector
//   (live delegation to the captured previous default, never a snapshot of selected proxies) so
//   app-owned clients and WebView system-proxy detection ignore the VPN wrapper.
package komikun.network

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

/** Outcome of the feature's cheap, non-blocking proxy-decision provider for one `http(s)` URI. */
sealed interface KunDefaultProxyDecision {
    /** Follow the platform/system proxy configuration (the previous default selector). */
    data object DelegateSystem : KunDefaultProxyDecision

    /** Send the request through the feature's local relay at [host]:[port] (HTTP proxy). */
    data class Proxy(val host: String, val port: Int) : KunDefaultProxyDecision

    /** Fail closed: return a dead loopback HTTP proxy so the request can never reach the origin. */
    data object Fail : KunDefaultProxyDecision
}

/**
 * Non-blocking decision provider installed into [KunDefaultProxySelector]. Implementations must
 * not block, resolve names or perform I/O: `select` is called on arbitrary client threads.
 */
fun interface KunDefaultProxyDecisionProvider {
    fun decide(uri: URI): KunDefaultProxyDecision
}

/**
 * Process-wide default [ProxySelector] wrapper. See the file header for the full contract.
 */
object KunDefaultProxySelector {

    /** Loopback literal the relay/dead placeholder bind to (never resolved through DNS). */
    const val LOOPBACK_HOST: String = "127.0.0.1"

    /** Unreachable loopback port used for a fail-closed decision. */
    const val DEAD_PORT: Int = 1

    private val lock = Any()

    private val loopbackAddress: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    private val deadProxy: Proxy =
        Proxy(Proxy.Type.HTTP, InetSocketAddress(loopbackAddress, DEAD_PORT))

    @Volatile
    private var provider: KunDefaultProxyDecisionProvider? = null

    @Volatile
    private var previousSelector: ProxySelector? = null

    private var wrapperInstalled: Boolean = false

    private val wrapper: ProxySelector = object : ProxySelector() {
        override fun select(uri: URI?): List<Proxy> {
            if (uri == null) {
                throw IllegalArgumentException("The URI must not be null")
            }
            val scheme = uri.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") {
                return delegateToPrevious(uri)
            }
            val decision = try {
                provider?.decide(uri) ?: KunDefaultProxyDecision.DelegateSystem
            } catch (_: Throwable) {
                KunDefaultProxyDecision.Fail
            }
            return when (decision) {
                KunDefaultProxyDecision.DelegateSystem -> delegateToPrevious(uri)
                is KunDefaultProxyDecision.Proxy -> proxyOrDead(decision)
                KunDefaultProxyDecision.Fail -> listOf(deadProxy)
            }
        }

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
            // Only forward diagnostics for traffic that was actually delegated to the system
            // selector; our relay/dead endpoint is an internal detail that must never reach it.
            if (uri != null) {
                val scheme = uri.scheme?.lowercase()
                if (scheme == "http" || scheme == "https") {
                    val decision = try {
                        provider?.decide(uri)
                    } catch (_: Throwable) {
                        return
                    }
                    if (decision != null && decision !is KunDefaultProxyDecision.DelegateSystem) {
                        return
                    }
                }
            }
            val previous = previousSelector ?: return
            runCatching { previous.connectFailed(uri, sa, ioe) }
        }
    }

    private val systemSelector: ProxySelector = object : ProxySelector() {
        override fun select(uri: URI?): List<Proxy> {
            if (uri == null) {
                throw IllegalArgumentException("The URI must not be null")
            }
            val selector = previousOrCurrentSystem() ?: return listOf(Proxy.NO_PROXY)
            val selected = try {
                selector.select(uri)
            } catch (_: Throwable) {
                null
            }
            return normalize(selected)
        }

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
            val selector = previousOrCurrentSystem() ?: return
            runCatching { selector.connectFailed(uri, sa, ioe) }
        }
    }

    /**
     * Installs the stable wrapper as the process default (or updates the decision provider when
     * it is already installed) and captures the previous default once.
     */
    fun install(provider: KunDefaultProxyDecisionProvider) {
        synchronized(lock) {
            this.provider = provider
            if (wrapperInstalled) return
            val previous = ProxySelector.getDefault()
            previousSelector = if (previous === wrapper) null else previous
            ProxySelector.setDefault(wrapper)
            wrapperInstalled = true
        }
    }

    /**
     * Clears the decision provider and restores the captured previous default, but only while
     * the process default is still this wrapper. [expected], when given, must be the installed
     * provider instance so a stale uninstall cannot drop a newer provider.
     */
    fun uninstall(expected: KunDefaultProxyDecisionProvider? = null) {
        synchronized(lock) {
            val current = provider ?: return
            if (expected != null && expected !== current) return
            provider = null
            if (!wrapperInstalled) return
            wrapperInstalled = false
            val previous = previousSelector
            previousSelector = null
            if (ProxySelector.getDefault() === wrapper) {
                ProxySelector.setDefault(previous)
            }
        }
    }

    /** True while the wrapper is installed as the process default. */
    fun isInstalled(): Boolean = synchronized(lock) { wrapperInstalled }

    /**
     * A selector that delegates live to the underlying system selector (the captured previous
     * default), ignoring the VPN wrapper. Non-null; returns NO_PROXY when there is no system
     * selector. Intended for app-owned direct clients: passing it explicitly to a builder keeps
     * system/corporate proxy behaviour while opting out of the VPN wrapper.
     */
    fun systemProxySelector(): ProxySelector = systemSelector

    /**
     * The proxies the system selector would select for [uri], ignoring the VPN wrapper. Returns
     * NO_PROXY when there is no system selector or it selects nothing.
     */
    fun selectSystemProxies(uri: URI): List<Proxy> = systemSelector.select(uri)

    private fun delegateToPrevious(uri: URI): List<Proxy> {
        val previous = previousSelector ?: return listOf(Proxy.NO_PROXY)
        val selected = try {
            previous.select(uri)
        } catch (_: Throwable) {
            null
        }
        return normalize(selected)
    }

    private fun normalize(selected: List<Proxy>?): List<Proxy> {
        if (selected.isNullOrEmpty()) return listOf(Proxy.NO_PROXY)
        return selected
    }

    private fun previousOrCurrentSystem(): ProxySelector? {
        previousSelector?.let { return it }
        val current = ProxySelector.getDefault()
        return if (current === wrapper) null else current
    }

    private fun proxyOrDead(decision: KunDefaultProxyDecision.Proxy): List<Proxy> {
        // Only the feature's loopback relay literal is accepted, so select() never performs DNS
        // and a bad provider value fails closed instead of pointing at an arbitrary host.
        if (decision.host != LOOPBACK_HOST) return listOf(deadProxy)
        if (decision.port !in 1..65535) return listOf(deadProxy)
        return listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress(loopbackAddress, decision.port)))
    }
}
