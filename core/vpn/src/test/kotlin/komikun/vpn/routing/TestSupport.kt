// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.routing

import komikun.network.KunLease
import komikun.network.KunRouteInfo
import komikun.network.KunRouteScope
import komikun.vpn.tunnel.BoundTunnelLease
import okhttp3.Authenticator
import okhttp3.Cache
import okhttp3.Call
import okhttp3.CertificatePinner
import okhttp3.Connection
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

internal class CountingLease : KunLease {
    val closes = AtomicInteger(0)
    override fun close() {
        closes.incrementAndGet()
    }
}

internal class DirectCallHandle(
    val cancel: () -> Unit,
) : AutoCloseable {
    var closeCount: Int = 0
        private set
    var closed: Boolean = false
        private set

    override fun close() {
        closeCount++
        closed = true
    }
}

internal class TrackedTestHandle(
    val generation: Long,
    val cancel: () -> Unit,
) : AutoCloseable {
    var closeCount: Int = 0
        private set
    var closed: Boolean = false
        private set

    override fun close() {
        closeCount++
        closed = true
    }

    fun retire() {
        cancel()
    }
}

internal class TestRoutingGateway : KunRoutingGateway {
    var token: Long = 0L
    var route: KunRouteInfo = KunRouteInfo(komikun.network.KunRouteAction.DIRECT)
    var mainThread: Boolean = false
    var acquireLeaseError: Throwable? = null
    var acquireLeaseDelayMillis: Long = 0L
    var leaseAcquisitions: Int = 0
    var leaseProfileIds: MutableList<String?> = mutableListOf()
    var lastLease: CountingLease? = null
    var leaseGeneration: Long = 1L
    var trackedHandleFactory: ((Long, () -> Unit) -> AutoCloseable)? = null
    val trackedHandles: MutableList<TrackedTestHandle> = mutableListOf()
    val directCallHandles: MutableList<DirectCallHandle> = mutableListOf()
    var directCallCancelCount: Int = 0

    override fun currentToken(scope: KunRouteScope): Long = token

    override fun routeInfo(scope: KunRouteScope): KunRouteInfo = route

    override fun isMainThread(): Boolean = mainThread

    override suspend fun acquireLease(profileId: String?): BoundTunnelLease {
        leaseAcquisitions++
        leaseProfileIds += profileId
        if (acquireLeaseDelayMillis > 0) {
            kotlinx.coroutines.delay(acquireLeaseDelayMillis)
        }
        acquireLeaseError?.let { throw it }
        val lease = CountingLease()
        lastLease = lease
        return BoundTunnelLease(lease, leaseGeneration)
    }

    override fun registerTrackedHandle(generation: Long, cancel: () -> Unit): AutoCloseable {
        trackedHandleFactory?.let { return it(generation, cancel) }
        val handle = TrackedTestHandle(generation, cancel)
        trackedHandles += handle
        return handle
    }

    override fun trackDirectCall(cancel: () -> Unit): AutoCloseable {
        val handle = DirectCallHandle(cancel)
        directCallHandles += handle
        return handle
    }

    fun cancelActiveDirectCalls() {
        directCallCancelCount++
        directCallHandles.filterNot { it.closed }.forEach { it.cancel() }
    }
}

internal class TestChain(
    private val initialRequest: Request,
    val call: Call = OkHttpClient().newCall(initialRequest),
    private val onProceed: (Request) -> Response = { request -> okResponse(request) },
) : Interceptor.Chain {
    var proceedCount: Int = 0
    var proceedError: Throwable? = null
    var lastRequest: Request? = null

    override fun request(): Request = initialRequest

    override fun proceed(request: Request): Response {
        proceedCount++
        lastRequest = request
        proceedError?.let { throw it }
        return onProceed(request)
    }

    override fun connection(): Connection? = null

    override fun call(): Call = call

    override fun connectTimeoutMillis(): Int = 0

    override fun withConnectTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this

    override fun readTimeoutMillis(): Int = 0

    override fun withReadTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this

    override fun writeTimeoutMillis(): Int = 0

    override fun withWriteTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this

    override fun withCache(cache: Cache?): Interceptor.Chain = this

    override fun withProxy(proxy: Proxy?): Interceptor.Chain = this

    override fun withProxySelector(proxySelector: ProxySelector): Interceptor.Chain = this

    override fun withProxyAuthenticator(proxyAuthenticator: Authenticator): Interceptor.Chain = this

    override fun withSslSocketFactory(
        sslSocketFactory: SSLSocketFactory?,
        x509TrustManager: X509TrustManager?,
    ): Interceptor.Chain = this

    override fun withHostnameVerifier(hostnameVerifier: HostnameVerifier): Interceptor.Chain = this

    override fun withCertificatePinner(certificatePinner: CertificatePinner): Interceptor.Chain = this

    override fun withConnectionPool(connectionPool: ConnectionPool): Interceptor.Chain = this

    override fun withDns(dns: Dns): Interceptor.Chain = this

    override fun withSocketFactory(socketFactory: SocketFactory): Interceptor.Chain = this

    override fun withRetryOnConnectionFailure(retryOnConnectionFailure: Boolean): Interceptor.Chain = this

    override fun withAuthenticator(authenticator: Authenticator): Interceptor.Chain = this

    override fun withCookieJar(cookieJar: CookieJar): Interceptor.Chain = this

    private val defaults = OkHttpClient()

    override val followSslRedirects: Boolean get() = defaults.followSslRedirects

    override val followRedirects: Boolean get() = defaults.followRedirects

    override val dns: Dns get() = defaults.dns

    override val socketFactory: SocketFactory get() = defaults.socketFactory

    override val retryOnConnectionFailure: Boolean get() = defaults.retryOnConnectionFailure

    override val authenticator: Authenticator get() = defaults.authenticator

    override val cookieJar: CookieJar get() = defaults.cookieJar

    override val cache: Cache? get() = defaults.cache

    override val proxy: Proxy? get() = defaults.proxy

    override val proxySelector: ProxySelector get() = defaults.proxySelector

    override val proxyAuthenticator: Authenticator get() = defaults.proxyAuthenticator

    override val sslSocketFactoryOrNull: SSLSocketFactory? get() = null

    override val x509TrustManagerOrNull: X509TrustManager? get() = null

    override val hostnameVerifier: HostnameVerifier get() = defaults.hostnameVerifier

    override val certificatePinner: CertificatePinner get() = defaults.certificatePinner

    override val connectionPool: ConnectionPool get() = defaults.connectionPool

    override val eventListener: EventListener get() = EventListener.NONE
}

internal fun okResponse(
    request: Request,
    code: Int = 200,
    body: String = "hello",
): Response = Response.Builder()
    .request(request)
    .protocol(Protocol.HTTP_1_1)
    .code(code)
    .message(if (code == 200) "OK" else "STATUS")
    .body(body.toResponseBody())
    .build()

internal fun responseWith(
    request: Request,
    code: Int = 407,
    body: okhttp3.ResponseBody = "".toResponseBody(),
    prior: Response? = null,
): Response {
    val builder = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message(if (code == 407) "Proxy Authentication Required" else "STATUS")
        .body(body)
    if (prior != null) builder.priorResponse(prior)
    return builder.build()
}

/** A ResponseBody whose source throws [error] on the first read. */
internal class FailingResponseBody(private val error: IOException) : okhttp3.ResponseBody() {
    override fun contentType(): okhttp3.MediaType? = null

    override fun contentLength(): Long = 10L

    override fun source(): okio.BufferedSource {
        val failing = object : okio.Source {
            override fun read(sink: okio.Buffer, byteCount: Long): Long = throw error
            override fun timeout(): okio.Timeout = okio.Timeout.NONE
            override fun close() = Unit
        }
        return failing.buffer()
    }
}
