// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.routing

import komikun.network.KunRouteAction
import komikun.network.KunRouteException
import komikun.network.KunRouteScope
import komikun.vpn.model.VpnFailure
import okhttp3.Interceptor
import okhttp3.Response
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The routing interceptor of a DIRECT-configured client (`Proxy.NO_PROXY`, no proxy
 * authenticator, fresh pool).
 *
 * A direct client has no tunnel lease and no proxy transport. Its job is to fail closed instead of
 * silently riding the system network while the route now demands the tunnel (or refuses), and to
 * tag every forwarded request with its [komikun.network.KunRequestRouteTag]:
 * - token moved → the route/epoch changed under this client (ROUTE_CHANGED);
 * - route FAIL → the route's own failure code/message;
 * - route no longer DIRECT → ROUTE_CHANGED;
 * - a throwing Source id resolver fails closed before proceeding.
 *
 * The in-flight call is registered through [KunRoutingGateway.trackDirectCall] so a routing policy
 * change can cancel it; the handle is released exactly once when the response body finishes (EOF,
 * error, close), the response has no body, on a protocol upgrade, or when [Interceptor.Chain.proceed]
 * throws. Rebuilding the client is the caller's remediation for ROUTE_CHANGED — never an in-place
 * downgrade.
 */
class KunDirectRouteGuardInterceptor(
    private val scope: KunRouteScope,
    private val gateway: KunRoutingGateway,
    private val tokenAtConfig: Long,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        checkRoute()
        val tag = scope.resolveRequestRouteTag(KunRouteAction.DIRECT)
        val request = chain.request().withRouteTag(tag)

        val completed = AtomicBoolean(false)
        val handle = gateway.trackDirectCall {
            if (!completed.get()) {
                runCatching { chain.call().cancel() }
            }
        }
        // Close the race with a policy change that landed between the route check and handle
        // registration: the token/route is rechecked before any byte is sent.
        try {
            checkRoute()
        } catch (t: Throwable) {
            runCatching { handle.close() }
            throw t
        }

        val response =
            try {
                chain.proceed(request)
            } catch (t: Throwable) {
                completed.set(true)
                runCatching { handle.close() }
                throw t
            }
        if (response.code == 101) {
            // Direct-call tracking ends at the handshake; the upgraded call is the caller's.
            completed.set(true)
            runCatching { handle.close() }
            return response
        }
        val body = response.body
        if (body == null || body.contentLength() == 0L) {
            completed.set(true)
            runCatching { handle.close() }
            return response
        }
        return response.newBuilder()
            .body(
                wrapResponseBodyOnce(body) {
                    completed.set(true)
                    runCatching { handle.close() }
                },
            ).build()
    }

    private fun checkRoute() {
        if (gateway.currentToken(scope) != tokenAtConfig) {
            throw KunRouteException(
                "The tunnel route changed; this direct client must be rebuilt",
                VpnFailure.ROUTE_CHANGED.name,
            )
        }
        val route = gateway.routeInfo(scope)
        if (route.action == KunRouteAction.FAIL) {
            throw KunRouteException(
                route.failureMessage ?: "The route failed closed",
                route.failureCode,
            )
        }
        if (route.action != KunRouteAction.DIRECT) {
            throw KunRouteException(
                "The tunnel route now requires the proxy; this direct client must be rebuilt",
                VpnFailure.ROUTE_CHANGED.name,
            )
        }
    }
}
