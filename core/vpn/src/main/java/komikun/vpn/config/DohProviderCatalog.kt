// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.config

import com.wgtunnel.backend.model.dns.TunnelDnsConfig
import eu.kanade.tachiyomi.network.PREF_DOH_360
import eu.kanade.tachiyomi.network.PREF_DOH_ADGUARD
import eu.kanade.tachiyomi.network.PREF_DOH_ALIDNS
import eu.kanade.tachiyomi.network.PREF_DOH_CLOUDFLARE
import eu.kanade.tachiyomi.network.PREF_DOH_CONTROLD
import eu.kanade.tachiyomi.network.PREF_DOH_DNSPOD
import eu.kanade.tachiyomi.network.PREF_DOH_GOOGLE
import eu.kanade.tachiyomi.network.PREF_DOH_MULLVAD
import eu.kanade.tachiyomi.network.PREF_DOH_NJALLA
import eu.kanade.tachiyomi.network.PREF_DOH_QUAD101
import eu.kanade.tachiyomi.network.PREF_DOH_QUAD9
import eu.kanade.tachiyomi.network.PREF_DOH_SHECAN

/**
 * The app's DoH providers ([eu.kanade.tachiyomi.network.DohProviders] ids) described in terms the
 * WireGuard Tunnel backend understands, so the tunnel can resolve names through the SAME DoH
 * provider the app uses outside the tunnel instead of the profile's (possibly absent) numeric DNS.
 *
 * The ids/hosts/addresses mirror [eu.kanade.tachiyomi.network.DohProviders] exactly — one source of
 * truth for the ids (the `PREF_DOH_*` constants); the URL paths and bootstrap literals below are
 * the tunnel-facing form of the same providers. Known deviations from the app-side builders:
 * - Control D uses its unfiltered endpoint `/p0` (NOT `/dns-query`);
 * - Mullvad's URL is `https://dns.mullvad.net/dns-query` (the app-side builder carries a
 *   leading-space bug that is deliberately NOT copied here).
 */
object DohProviderCatalog {

    /** One DoH provider in tunnel terms. Addresses are literal bootstrap IPs, never hostnames. */
    data class DohProviderDescriptor(
        val id: Int,
        /** The provider's hostname — the TLS server name for the DoH connections. */
        val serverName: String,
        /** Path (+query) of the DoH endpoint, appended to every bootstrap address. */
        val pathAndQuery: String,
        val bootstrapIpv4: List<String>,
        val bootstrapIpv6: List<String>,
    )

    private val descriptors: Map<Int, DohProviderDescriptor> = listOf(
        DohProviderDescriptor(
            id = PREF_DOH_CLOUDFLARE,
            serverName = "cloudflare-dns.com",
            pathAndQuery = "/dns-query",
            bootstrapIpv4 = listOf("162.159.36.1", "162.159.46.1", "1.1.1.1", "1.0.0.1", "162.159.132.53"),
            bootstrapIpv6 = listOf("2606:4700:4700::1111", "2606:4700:4700::1001", "2606:4700:4700::0064", "2606:4700:4700::6400"),
        ),
        DohProviderDescriptor(
            id = PREF_DOH_GOOGLE,
            serverName = "dns.google",
            pathAndQuery = "/dns-query",
            bootstrapIpv4 = listOf("8.8.4.4", "8.8.8.8"),
            bootstrapIpv6 = listOf("2001:4860:4860::8888", "2001:4860:4860::8844"),
        ),
        DohProviderDescriptor(
            id = PREF_DOH_ADGUARD,
            serverName = "dns-unfiltered.adguard.com",
            pathAndQuery = "/dns-query",
            bootstrapIpv4 = listOf("94.140.14.140", "94.140.14.141"),
            bootstrapIpv6 = listOf("2a10:50c0::1:ff", "2a10:50c0::2:ff"),
        ),
        DohProviderDescriptor(
            id = PREF_DOH_QUAD9,
            serverName = "dns.quad9.net",
            pathAndQuery = "/dns-query",
            bootstrapIpv4 = listOf("9.9.9.9", "149.112.112.112"),
            bootstrapIpv6 = listOf("2620:fe::fe", "2620:fe::9"),
        ),
        DohProviderDescriptor(
            id = PREF_DOH_ALIDNS,
            serverName = "dns.alidns.com",
            pathAndQuery = "/dns-query",
            bootstrapIpv4 = listOf("223.5.5.5", "223.6.6.6"),
            bootstrapIpv6 = listOf("2400:3200::1", "2400:3200:baba::1"),
        ),
        DohProviderDescriptor(
            id = PREF_DOH_DNSPOD,
            serverName = "doh.pub",
            pathAndQuery = "/dns-query",
            bootstrapIpv4 = listOf("1.12.12.12", "120.53.53.53"),
            bootstrapIpv6 = emptyList(),
        ),
        DohProviderDescriptor(
            id = PREF_DOH_360,
            serverName = "doh.360.cn",
            pathAndQuery = "/dns-query",
            bootstrapIpv4 = listOf("101.226.4.6", "218.30.118.6", "123.125.81.6", "140.207.198.6", "180.163.249.75", "101.199.113.208", "36.99.170.86"),
            bootstrapIpv6 = emptyList(),
        ),
        DohProviderDescriptor(
            id = PREF_DOH_QUAD101,
            serverName = "dns.twnic.tw",
            pathAndQuery = "/dns-query",
            bootstrapIpv4 = listOf("101.101.101.101"),
            bootstrapIpv6 = listOf("2001:de4::101", "2001:de4::102"),
        ),
        DohProviderDescriptor(
            id = PREF_DOH_MULLVAD,
            serverName = "dns.mullvad.net",
            pathAndQuery = "/dns-query",
            bootstrapIpv4 = listOf("194.242.2.2"),
            bootstrapIpv6 = listOf("2a07:e340::2"),
        ),
        DohProviderDescriptor(
            id = PREF_DOH_CONTROLD,
            serverName = "freedns.controld.com",
            pathAndQuery = "/p0",
            bootstrapIpv4 = listOf("76.76.2.0", "76.76.10.0"),
            bootstrapIpv6 = listOf("2606:1a40::", "2606:1a40:1::"),
        ),
        DohProviderDescriptor(
            id = PREF_DOH_NJALLA,
            serverName = "dns.njal.la",
            pathAndQuery = "/dns-query",
            bootstrapIpv4 = listOf("95.215.19.53"),
            bootstrapIpv6 = listOf("2001:67c:2354:2::53"),
        ),
        DohProviderDescriptor(
            id = PREF_DOH_SHECAN,
            serverName = "free.shecan.ir",
            pathAndQuery = "/dns-query",
            bootstrapIpv4 = listOf("178.22.122.100", "185.51.200.2"),
            bootstrapIpv6 = emptyList(),
        ),
    ).associateBy { it.id }

    /** The descriptor for a [DohProviders] preference id, or null for unknown ids (incl. -1). */
    fun dohProviderDescriptor(id: Int): DohProviderDescriptor? = descriptors[id]

    /**
     * The WG Tunnel [TunnelDnsConfig] for [descriptor]: `doh` transport over the literal
     * bootstrap addresses (IPv4 URLs first, then IPv6 bracketed literals), the provider hostname
     * as TLS server name, and the backend's default fake-DNS addresses.
     *
     * Every bootstrap address must be a literal IP (the catalog guarantees it); a non-literal is
     * a catalog bug and fails loudly instead of producing a tunnel that resolves through a
     * hostname the tunnel itself cannot reach yet.
     */
    fun dohTunnelDnsConfig(descriptor: DohProviderDescriptor): TunnelDnsConfig {
        val upstream = descriptor.bootstrapIpv4.map { ip ->
            requireLiteral(ip)
            "https://$ip${descriptor.pathAndQuery}"
        } + descriptor.bootstrapIpv6.map { ip ->
            requireLiteral(ip)
            "https://[$ip]${descriptor.pathAndQuery}"
        }
        require(upstream.isNotEmpty()) { "DoH provider ${descriptor.id} has no bootstrap addresses" }
        return TunnelDnsConfig(
            defaultTransport = "doh",
            upstream = upstream,
            serverName = descriptor.serverName,
        )
    }

    private fun requireLiteral(ip: String) {
        require(ConfigProcessor.isNumericIp(ip)) { "DoH bootstrap address is not a literal IP" }
    }
}
