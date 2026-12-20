package eu.kanade.tachiyomi.data.sync.service

import eu.kanade.tachiyomi.network.await
import komikun.network.KunNetworkRouting
import komikun.network.KunRouteScope
import komikun.network.KunRouteTarget
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * SY-specific file
 *
 * Ported from TachiyomiSY (jobobby04/TachiyomiSY#1707), adapted to this fork:
 *
 * - The merge `POST` is sent through [RetryingHttp.sendOnce] and never replayed here. A merge that
 *   the server applied but whose answer was lost cannot be told apart from one it did not apply, so
 *   a replay is a second merge of the same cursor; the next run retries it instead.
 * - The shared client keeps this fork's budgets (a `connect` timeout and one request timeout that
 *   the probe shortens per call) instead of upstream's fixed read/write split, and still follows
 *   redirects: an install whose host answers with one must keep working.
 */
private const val ERROR_PREVIEW_LENGTH = 200

/** A fixed-size answer (an error, a capabilities probe) is read up to this; a protobuf payload is not capped. */
internal const val BODY_LIMIT_BYTES = 64L * 1024

private const val SERVER_STATUS_ERRORS_FROM = 500
private const val SERVER_STATUS_ERRORS_TO = 599

private val RETRY_DELAYS = listOf(5.seconds, 20.seconds)

// KUN -->
/**
 * The bare SyncYomi builder (timeouts only). Callers that need a generation-aware client install
 * it into a [komikun.network.KunScopedClientCache] whose factory returns this builder; the cache
 * applies [KunNetworkRouting.scopeClient] as the last step.
 */
internal fun buildSyncClientBuilder(connectTimeout: Duration, requestTimeout: Duration): OkHttpClient.Builder =
    OkHttpClient.Builder()
        .connectTimeout(connectTimeout)
        .readTimeout(requestTimeout)
        .writeTimeout(requestTimeout)

/**
 * SyncYomi is a named VPN route target, so its client is scoped as such and follows the target
 * toggle: default direct (no proxy, no tunnel lease); with the toggle on it uses the authenticated
 * loopback proxy and fails closed when the tunnel cannot be acquired. No-op while no routing
 * provider is installed.
 */
internal fun buildSyncClient(connectTimeout: Duration, requestTimeout: Duration): OkHttpClient {
    val builder = buildSyncClientBuilder(connectTimeout, requestTimeout)
    return KunNetworkRouting.scopeClient(
        builder,
        KunRouteScope.Target(KunRouteTarget.SYNC_YOMI),
    ).build()
}
// KUN <--

/** One answer of [RetryingHttp], read into memory so the caller owns it after the call is closed. */
internal class HttpAnswer(
    val code: Int,
    val headers: Headers,
    val body: ByteArray,
) {
    val isSuccessful: Boolean get() = code in 200..299

    val isServerError: Boolean get() = code in SERVER_STATUS_ERRORS_FROM..SERVER_STATUS_ERRORS_TO

    fun text(): String = body.decodeToString()

    fun preview(): String = text().take(ERROR_PREVIEW_LENGTH)
}

private fun Throwable.causedByOutOfMemory(): Boolean =
    generateSequence(this) { it.cause }.any { it is OutOfMemoryError }

/**
 * Whether [this] failure is a connectivity failure the same request may succeed after, rather than a
 * final one. A request that ran out of memory is not retried: the next attempt would only do it again.
 */
internal fun Throwable.isTransientNetworkFailure(): Boolean = this is IOException && !causedByOutOfMemory()

/**
 * Sends a request and retries the ones that may safely be sent twice: a transport failure and a 5xx
 * answer are retried on the fixed [delays], and the last answer (or failure) is returned.
 *
 * Only an idempotent request may use [send]. A request the server applies on receipt goes through
 * [sendOnce], which makes exactly one attempt.
 */
internal class RetryingHttp(
    private val client: OkHttpClient,
    private val delays: List<Duration> = RETRY_DELAYS,
    private val pause: suspend (Duration) -> Unit = { delay(it) },
) {
    suspend fun send(
        request: Request,
        callTimeout: Duration? = null,
        bodyLimit: Long = Long.MAX_VALUE,
    ): HttpAnswer {
        var retries = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val attempt = try {
                Result.success(sendOnce(request, callTimeout, bodyLimit))
            } catch (e: IOException) {
                if (!e.isTransientNetworkFailure()) throw e
                Result.failure(e)
            }
            val retryable = attempt.isFailure || attempt.getOrThrow().isServerError
            if (!retryable || retries == delays.size) return attempt.getOrThrow()
            pause(delays[retries++])
        }
    }

    suspend fun sendOnce(
        request: Request,
        callTimeout: Duration? = null,
        bodyLimit: Long = Long.MAX_VALUE,
    ): HttpAnswer {
        val call = client.newCall(request)
        callTimeout?.let { call.timeout().timeout(it.inWholeMilliseconds, TimeUnit.MILLISECONDS) }
        return call.await().use { response ->
            // Only a success payload is ever decoded from bytes, so only it is trusted with the whole body.
            val limit = if (response.isSuccessful) bodyLimit else BODY_LIMIT_BYTES
            val body = if (limit == Long.MAX_VALUE) response.body.bytes() else response.peekBody(limit).bytes()
            HttpAnswer(response.code, response.headers, body)
        }
    }
}
