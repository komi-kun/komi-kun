// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.config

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
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DohProviderCatalogTest {

    private data class Expected(
        val id: Int,
        val serverName: String,
        val path: String,
        val ipv4: List<String>,
        val ipv6: List<String>,
    )

    private val allProviders = listOf(
        Expected(
            PREF_DOH_CLOUDFLARE,
            "cloudflare-dns.com",
            "/dns-query",
            listOf("162.159.36.1", "162.159.46.1", "1.1.1.1", "1.0.0.1", "162.159.132.53"),
            listOf("2606:4700:4700::1111", "2606:4700:4700::1001", "2606:4700:4700::0064", "2606:4700:4700::6400"),
        ),
        Expected(
            PREF_DOH_GOOGLE,
            "dns.google",
            "/dns-query",
            listOf("8.8.4.4", "8.8.8.8"),
            listOf("2001:4860:4860::8888", "2001:4860:4860::8844"),
        ),
        Expected(
            PREF_DOH_ADGUARD,
            "dns-unfiltered.adguard.com",
            "/dns-query",
            listOf("94.140.14.140", "94.140.14.141"),
            listOf("2a10:50c0::1:ff", "2a10:50c0::2:ff"),
        ),
        Expected(
            PREF_DOH_QUAD9,
            "dns.quad9.net",
            "/dns-query",
            listOf("9.9.9.9", "149.112.112.112"),
            listOf("2620:fe::fe", "2620:fe::9"),
        ),
        Expected(
            PREF_DOH_ALIDNS,
            "dns.alidns.com",
            "/dns-query",
            listOf("223.5.5.5", "223.6.6.6"),
            listOf("2400:3200::1", "2400:3200:baba::1"),
        ),
        Expected(
            PREF_DOH_DNSPOD,
            "doh.pub",
            "/dns-query",
            listOf("1.12.12.12", "120.53.53.53"),
            emptyList(),
        ),
        Expected(
            PREF_DOH_360,
            "doh.360.cn",
            "/dns-query",
            listOf("101.226.4.6", "218.30.118.6", "123.125.81.6", "140.207.198.6", "180.163.249.75", "101.199.113.208", "36.99.170.86"),
            emptyList(),
        ),
        Expected(
            PREF_DOH_QUAD101,
            "dns.twnic.tw",
            "/dns-query",
            listOf("101.101.101.101"),
            listOf("2001:de4::101", "2001:de4::102"),
        ),
        Expected(
            PREF_DOH_MULLVAD,
            "dns.mullvad.net",
            "/dns-query",
            listOf("194.242.2.2"),
            listOf("2a07:e340::2"),
        ),
        Expected(
            PREF_DOH_CONTROLD,
            "freedns.controld.com",
            "/p0",
            listOf("76.76.2.0", "76.76.10.0"),
            listOf("2606:1a40::", "2606:1a40:1::"),
        ),
        Expected(
            PREF_DOH_NJALLA,
            "dns.njal.la",
            "/dns-query",
            listOf("95.215.19.53"),
            listOf("2001:67c:2354:2::53"),
        ),
        Expected(
            PREF_DOH_SHECAN,
            "free.shecan.ir",
            "/dns-query",
            listOf("178.22.122.100", "185.51.200.2"),
            emptyList(),
        ),
    )

    @Test
    fun `every pref doh provider has a literal-bootstrap tunnel descriptor`() {
        assertEquals(12, allProviders.size)
        for (expected in allProviders) {
            val descriptor = DohProviderCatalog.dohProviderDescriptor(expected.id)
            assertNotNull(descriptor, "missing descriptor for id ${expected.id}")
            descriptor!!
            assertEquals(expected.id, descriptor.id)
            assertEquals(expected.serverName, descriptor.serverName)
            assertEquals(expected.path, descriptor.pathAndQuery)
            assertEquals(expected.ipv4, descriptor.bootstrapIpv4)
            assertEquals(expected.ipv6, descriptor.bootstrapIpv6)

            val config = DohProviderCatalog.dohTunnelDnsConfig(descriptor)
            assertEquals("doh", config.defaultTransport)
            assertEquals(expected.serverName, config.serverName)
            val expectedUpstream = expected.ipv4.map { "https://$it${expected.path}" } +
                expected.ipv6.map { "https://[$it]${expected.path}" }
            assertEquals(expectedUpstream, config.upstream)
            // Upstream URLs use only literal IPs; the provider hostname is the TLS server name.
            assertTrue(config.upstream.all { it.startsWith("https://") })
            assertTrue(config.upstream.none { it.contains(expected.serverName) })
            assertTrue(config.upstream.isNotEmpty())
        }
        // Every descriptor id is unique (the table above covers all 12).
        assertEquals(12, allProviders.map { it.id }.toSet().size)
    }
}
