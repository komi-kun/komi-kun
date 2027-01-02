// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.routing

import komikun.network.KunRequestRouteTag
import komikun.network.KunRouteAction
import komikun.network.KunRouteException
import komikun.network.KunRouteScope
import komikun.vpn.model.VpnFailure
import okhttp3.Request

/**
 * Builds the [KunRequestRouteTag] for a forwarded request. Resolving a Source scope's id is done
 * here at request time; a throwing id resolver fails closed (ROUTE_CHANGED) before the request is
 * handed to [okhttp3.Interceptor.Chain.proceed].
 */
internal fun KunRouteScope.resolveRequestRouteTag(action: KunRouteAction): KunRequestRouteTag =
    when (this) {
        is KunRouteScope.Source -> {
            val id = try {
                sourceId()
            } catch (_: Exception) {
                throw KunRouteException(
                    "Source routing id unavailable",
                    VpnFailure.ROUTE_CHANGED.name,
                )
            }
            KunRequestRouteTag(action = action, sourceId = id)
        }

        is KunRouteScope.Target -> KunRequestRouteTag(action = action, target = target)
        KunRouteScope.AppDefault -> KunRequestRouteTag(action = action)
    }

internal fun Request.withRouteTag(tag: KunRequestRouteTag): Request =
    newBuilder().tag(KunRequestRouteTag::class.java, tag).build()
