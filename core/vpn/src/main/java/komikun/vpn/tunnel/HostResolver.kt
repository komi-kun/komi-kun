// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.tunnel

import java.net.InetAddress

/**
 * Resolves a peer endpoint hostname to literal bootstrap addresses before the engine starts.
 * Default uses the platform stub resolver; tests/the host may inject another implementation.
 */
fun interface HostResolver {
    fun resolve(host: String): List<String>

    companion object {
        val DEFAULT: HostResolver = HostResolver { host ->
            InetAddress.getAllByName(host).mapNotNull { it.hostAddress }.filter { it.isNotBlank() }
        }
    }
}
