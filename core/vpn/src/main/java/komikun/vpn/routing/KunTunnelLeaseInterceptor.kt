// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.routing

import komikun.network.KunRouteAction
import komikun.network.KunRouteException
import komikun.network.KunRouteInfo
import komikun.network.KunRouteScope
import komikun.vpn.model.VpnException
import komikun.vpn.model.VpnFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Interceptor
import okhttp3.Response
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The routing interceptor of a PROXY/FAIL-configured client: every request must pass the route
 * checks, hold a generation-bound tunnel request lease for the duration of the response body and
 * keep a tracked handle that cancels the in-flight call when its generation retires.
 *
 * Order of checks (all fail closed, never downgrade to direct):
 * 1. token check — the client was configured under a route/epoch that no longer holds
 *    (ROUTE_CHANGED);
 * 2. FAIL route — the route's own failure code/message ([KunRouteException]); a PROXY route whose
 *    endpoint was missing at configuration time is forced to PROXY_PORT_UNAVAILABLE too;
 * 3. non-PROXY route — the route moved away from the proxy this client is bound to
 *    (ROUTE_CHANGED);
 * 4. request route tag — a throwing Source id resolver fails closed before any lease;
 * 5. main thread — the lease path can start the tunnel; it must never block the UI
 *    (MAIN_THREAD_BLOCKED);
 * 6. bounded lease acquisition — [runBlocking] + [withTimeoutOrNull] around
 *    [KunRoutingGateway.acquireLease] (the caller is on a worker thread by this point);
 * 7. tracked handle — generation retire cancels the call; a generation that is already dead at
 *    registration time releases the lease and fails closed.
 *
 * Response handling:
 * - `101` (protocol upgrade): the request lease is released ONCE and the tracked handle is KEPT
 *   (never explicitly closed) so a later retire still cancels the upgraded call;
 * - zero-length body: nothing to hold the lease for — release everything immediately;
 * - otherwise the body is wrapped: the lease and handle release exactly once when the body is
 *   done (closed / fully read to EOF / errored), so an idle close can never retire the tunnel
 *   mid-download.
 */
class KunTunnelLeaseInterceptor(
    private val scope: KunRouteScope,
    private val gateway: KunRoutingGateway,
    private val tokenAtConfig: Long,
    private val leaseTimeoutMillis: Long = DEFAULT_LEASE_TIMEOUT_MS,
    /** Set by the client factory when a PROXY route had no endpoint (fail closed). */
    private val forcedFailure: KunRouteInfo? = null,
) : Interceptor {

    companion object {
        /** Bound on the lease acquisition (which may start the tunnel); never unbounded. */
        const val DEFAULT_LEASE_TIMEOUT_MS: Long = 35_000L
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        // 1. Token first: stale client configuration is the one failure a cached connection can
        //    never recover from on its own.
        if (gateway.currentToken(scope) != tokenAtConfig) {
            throw KunRouteException(
                "The tunnel route changed; this client's proxy configuration is stale",
                VpnFailure.ROUTE_CHANGED.name,
            )
        }
        val route = gateway.routeInfo(scope)
        // 2. FAIL: the route itself explains the refusal.
        if (route.action == KunRouteAction.FAIL) {
            throw KunRouteException(
                route.failureMessage ?: "The route failed closed",
                route.failureCode,
            )
        }
        if (forcedFailure != null) {
            throw KunRouteException(
                forcedFailure.failureMessage ?: "The local proxy endpoint is unavailable",
                forcedFailure.failureCode,
            )
        }
        // 3. The route no longer needs the proxy, but this client is proxy-bound.
        if (route.action != KunRouteAction.PROXY) {
            throw KunRouteException(
                "The tunnel route no longer requires the proxy but this client is proxy-bound",
                VpnFailure.ROUTE_CHANGED.name,
            )
        }
        // 4. Route tag (also validates a lazy Source id before any lease is acquired).
        val tag = scope.resolveRequestRouteTag(route.action)
        val request = chain.request().withRouteTag(tag)
        // 5. The lease may start the tunnel: never on the main thread.
        if (gateway.isMainThread()) {
            throw KunRouteException(
                "Tunnel-bound HTTP is blocked on the main thread",
                VpnFailure.MAIN_THREAD_BLOCKED.name,
            )
        }
        // 6. Bounded lease acquisition under the resolved profile.
        val bound = try {
            runBlocking {
                withTimeoutOrNull(leaseTimeoutMillis) {
                    gateway.acquireLease(route.profileId)
                }
            } ?: throw KunRouteException(
                "Timed out after ${leaseTimeoutMillis}ms acquiring the tunnel lease",
                VpnFailure.ENGINE_START_TIMEOUT.name,
            )
        } catch (e: KunRouteException) {
            throw e
        } catch (e: VpnException) {
            throw KunRouteException(e.message ?: e.failure.name, e.failure.name, e)
        } catch (e: CancellationException) {
            throw KunRouteException(
                "The tunnel lease acquisition was cancelled",
                VpnFailure.TUNNEL_ERROR.name,
                e,
            )
        } catch (e: Exception) {
            throw KunRouteException(
                "The tunnel lease could not be acquired",
                VpnFailure.TUNNEL_ERROR.name,
                e,
            )
        }
        // 7. Tracked handle: a retire of this generation cancels the in-flight call.
        val completed = AtomicBoolean(false)
        val retired = AtomicBoolean(false)
        val handle = try {
            gateway.registerTrackedHandle(bound.generation) {
                retired.set(true)
                if (!completed.get()) {
                    runCatching { chain.call().cancel() }
                }
            }
        } catch (t: Throwable) {
            runCatching { bound.lease.close() }
            if (t is CancellationException) throw t
            throw KunRouteException(
                "The tunnel call could not be tracked",
                VpnFailure.TUNNEL_ERROR.name,
                t,
            )
        }
        if (retired.get() || chain.call().isCanceled()) {
            // The generation died between acquiring and registering: release and fail closed.
            runCatching { bound.lease.close() }
            runCatching { handle.close() }
            throw KunRouteException(
                "The tunnel retired while the request was being bound to it",
                VpnFailure.TUNNEL_ERROR.name,
            )
        }
        val response =
            try {
                chain.proceed(request)
            } catch (t: Throwable) {
                completed.set(true)
                runCatching { bound.lease.close() }
                runCatching { handle.close() }
                throw t
            }
        if (response.code == 101) {
            // Protocol upgrade: the request lease's job is done — release it ONCE. The tracked
            // handle stays registered (nobody closes it here) so a retire still tears the
            // upgraded call down when the tunnel dies.
            runCatching { bound.lease.close() }
            return response
        }
        val body = response.body
        if (body == null || body.contentLength() == 0L) {
            // Nothing to hold the lease for (204/304/HEAD/definitely-empty body).
            completed.set(true)
            runCatching { bound.lease.close() }
            runCatching { handle.close() }
            return response
        }
        // Hold the lease + handle until the body is fully consumed.
        return response.newBuilder()
            .body(
                wrapResponseBodyOnce(body) {
                    completed.set(true)
                    runCatching { bound.lease.close() }
                    runCatching { handle.close() }
                },
            ).build()
    }
}
