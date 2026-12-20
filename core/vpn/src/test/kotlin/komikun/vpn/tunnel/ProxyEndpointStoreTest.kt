// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.tunnel

import komikun.vpn.model.VpnFailure
import komikun.vpn.model.VpnRouteException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ProxyEndpointStoreTest {

    private val validCreds = "u".repeat(16) to "p".repeat(16)

    private fun storeWith(
        ports: () -> Int = { 20000 },
        creds: () -> Pair<String, String> = { validCreds },
    ) = ProxyEndpointStore(portAllocator = ports, credentialGenerator = creds)

    @Test
    fun `endpoint is allocated lazily and published once`() {
        var allocated = 0
        val store = storeWith(ports = {
            allocated++
            20000
        })
        assertNull(store.currentOrNull())
        assertNull(store.endpoint.value)

        val endpoint = store.ensureEndpoint()
        assertEquals(1, allocated)
        assertEquals(endpoint, store.endpoint.value)
        assertEquals(endpoint, store.currentOrNull())

        // A second ensure returns the SAME endpoint without reallocating.
        assertEquals(endpoint, store.ensureEndpoint())
        assertEquals(1, allocated)
    }

    @Test
    fun `a valid allocation satisfies the endpoint contract`() {
        val store = storeWith()
        val endpoint = store.ensureEndpoint()
        assertEquals(ProxyEndpointStore.HOST, endpoint.httpHost)
        assertEquals("127.0.0.1", endpoint.httpHost)
        assertEquals(20000, endpoint.httpPort)
        assertEquals("u".repeat(16), endpoint.username)
        assertEquals("p".repeat(16), endpoint.password)
        assertEquals(1L, endpoint.portGeneration)
        assertEquals(1L, endpoint.credentialGeneration)
    }

    @Test
    fun `toString redacts credentials`() {
        val endpoint = storeWith().ensureEndpoint()
        val text = endpoint.toString()
        assertFalse(text.contains(endpoint.username), "username leaked into toString")
        assertFalse(text.contains(endpoint.password), "password leaked into toString")
        assertTrue(text.contains("httpPort=20000"))
        assertTrue(text.contains("portGeneration=1"))
        assertTrue(text.contains("credentialGeneration=1"))
        assertTrue(text.contains("redacted"))
    }

    @Test
    fun `port boundaries are inclusive`() {
        assertEquals(
            ProxyEndpointStore.PORT_MIN,
            storeWith(ports = { ProxyEndpointStore.PORT_MIN }).ensureEndpoint().httpPort,
        )
        assertEquals(
            ProxyEndpointStore.PORT_MAX,
            storeWith(ports = { ProxyEndpointStore.PORT_MAX }).ensureEndpoint().httpPort,
        )
    }

    @Test
    fun `loopback host contract accepts only loopback literals`() {
        assertTrue(ProxyEndpointStore.isValidLoopbackHost("127.0.0.1"))
        assertTrue(ProxyEndpointStore.isValidLoopbackHost("::1"))
        assertFalse(ProxyEndpointStore.isValidLoopbackHost("0.0.0.0"))
        assertFalse(ProxyEndpointStore.isValidLoopbackHost("localhost"))
        assertFalse(ProxyEndpointStore.isValidLoopbackHost(""))
        assertFalse(ProxyEndpointStore.isValidLoopbackHost("192.168.1.5"))
        assertEquals("127.0.0.1", ProxyEndpointStore.HOST)
        assertEquals("::1", ProxyEndpointStore.LOOPBACK_HOST_V6)
    }

    @Test
    fun `invalid port proposals fail closed with PROXY_ENDPOINT_INVALID and no value leak`() {
        val cases: List<Pair<String, () -> Int>> = listOf(
            "port below range" to { ProxyEndpointStore.PORT_MIN - 1 },
            "port above range" to { ProxyEndpointStore.PORT_MAX + 1 },
            "privileged port" to { 80 },
        )
        for ((name, ports) in cases) {
            val e = assertThrows(VpnRouteException::class.java, { storeWith(ports = ports).ensureEndpoint() }, name)
            assertEquals(VpnFailure.PROXY_ENDPOINT_INVALID, e.failure, name)
            val message = e.message.orEmpty()
            assertFalse(message.contains("${ports()}"), "$name: port leaked")
        }
    }

    @Test
    fun `invalid credential proposals fail closed with PROXY_ENDPOINT_INVALID and no value leak`() {
        val cases = listOf(
            "short username" to ("u".repeat(15) to "p".repeat(16)),
            "short password" to ("u".repeat(16) to "p".repeat(3)),
            "username with illegal char" to ("user name with spaces!" to "p".repeat(16)),
            "password with illegal char" to ("u".repeat(16) to "pass/w0rd:colon"),
        )
        for ((name, bad) in cases) {
            val e = assertThrows(
                VpnRouteException::class.java,
                { storeWith(creds = { bad }).ensureEndpoint() },
                name,
            )
            assertEquals(VpnFailure.PROXY_ENDPOINT_INVALID, e.failure, name)
            // The message must never carry the offending credential values.
            val message = e.message.orEmpty()
            assertFalse(message.contains(bad.first), "$name: username leaked")
            assertFalse(message.contains(bad.second), "$name: password leaked")
            assertFalse(message.contains("pass/w0rd"), "$name: password fragment leaked")
            assertFalse(message.contains("user name"), "$name: username fragment leaked")
        }
    }

    @Test
    fun `credential boundary is exactly the minimum length`() {
        // 16 chars is valid; 15 is not.
        storeWith(creds = { "a".repeat(16) to "b".repeat(16) }).ensureEndpoint()
        assertThrows(VpnRouteException::class.java) {
            storeWith(creds = { "a".repeat(15) to "b".repeat(16) }).ensureEndpoint()
        }
    }

    @Test
    fun `a throwing port allocator fails closed with PROXY_PORT_UNAVAILABLE and no chained cause`() {
        val e = assertThrows(VpnRouteException::class.java) {
            storeWith(ports = { throw IllegalStateException("allocator-secret") }).ensureEndpoint()
        }
        assertEquals(VpnFailure.PROXY_PORT_UNAVAILABLE, e.failure)
        assertNull(e.cause, "the allocator's exception must not be chained")
        assertFalse(e.message.orEmpty().contains("allocator-secret"))
    }

    @Test
    fun `an allocator VpnRouteException propagates unchanged`() {
        val e = assertThrows(VpnRouteException::class.java) {
            storeWith(ports = { throw VpnRouteException(VpnFailure.PROXY_PORT_UNAVAILABLE, "custom exhaustion") })
                .ensureEndpoint()
        }
        assertEquals(VpnFailure.PROXY_PORT_UNAVAILABLE, e.failure)
        assertEquals("custom exhaustion", e.message)
    }

    @Test
    fun `a throwing credential generator fails closed and never chains its message`() {
        val e = assertThrows(VpnRouteException::class.java) {
            storeWith(creds = { throw IllegalStateException("credential-secret") }).ensureEndpoint()
        }
        assertEquals(VpnFailure.PROXY_ENDPOINT_INVALID, e.failure)
        assertNull(e.cause, "the generator's exception must not be chained")
        assertFalse(e.message.orEmpty().contains("credential-secret"))
        // Nothing was published on a failed allocation.
        assertNull(storeWith(creds = { throw IllegalStateException("x") }).currentOrNull())
    }

    @Test
    fun `rotateCredentials keeps ports and port generation and bumps credential generation`() {
        var credCall = 0
        val store = storeWith(creds = {
            credCall++
            "u".repeat(16) + credCall to "p".repeat(16) + credCall
        })
        val first = store.ensureEndpoint()
        assertEquals(1L, first.credentialGeneration)
        assertEquals(1L, first.portGeneration)

        val rotated = store.rotateCredentials()
        assertEquals(first.httpHost, rotated.httpHost)
        assertEquals(first.httpPort, rotated.httpPort)
        assertEquals(first.portGeneration, rotated.portGeneration, "port generation must not move")
        assertEquals(2L, rotated.credentialGeneration)
        assertNotEquals(first.username, rotated.username)
        assertNotEquals(first.password, rotated.password)
        assertEquals(rotated, store.endpoint.value)
        assertEquals(rotated, store.currentOrNull())
    }

    @Test
    fun `rotatePorts allocates a fresh port and new credentials and bumps both generations`() {
        val portList = listOf(20000, 20100)
        var portCall = 0
        var credCall = 0
        val store = storeWith(
            ports = { portList[portCall++] },
            creds = {
                credCall++
                "u".repeat(16) + credCall to "p".repeat(16) + credCall
            },
        )
        val first = store.ensureEndpoint()
        assertEquals(20000, first.httpPort)

        val rotated = store.rotatePorts()
        assertEquals(20100, rotated.httpPort)
        assertEquals(ProxyEndpointStore.HOST, rotated.httpHost)
        assertEquals(2L, rotated.portGeneration)
        assertEquals(2L, rotated.credentialGeneration)
        assertNotEquals(first.httpPort, rotated.httpPort)
        assertNotEquals(first.username, rotated.username)
        assertNotEquals(first.password, rotated.password)
        assertEquals(rotated, store.endpoint.value)
    }

    @Test
    fun `rotation with no endpoint yet allocates one without bumping generations`() {
        val credStore = storeWith()
        val credEndpoint = credStore.rotateCredentials()
        assertNotNull(credEndpoint)
        assertEquals(1L, credEndpoint.portGeneration)
        assertEquals(1L, credEndpoint.credentialGeneration)
        assertEquals(credEndpoint, credStore.currentOrNull())

        val portStore = storeWith()
        val portEndpoint = portStore.rotatePorts()
        assertEquals(1L, portEndpoint.portGeneration)
        assertEquals(1L, portEndpoint.credentialGeneration)
        assertEquals(portEndpoint, portStore.currentOrNull())
    }

    @Test
    fun `invalid rotation proposal leaves the published endpoint untouched`() {
        var calls = 0
        val flaky = storeWith(creds = {
            calls++
            if (calls == 1) validCreds else "u".repeat(15) to "p".repeat(16)
        })
        val first = flaky.ensureEndpoint()
        assertEquals(first, flaky.currentOrNull())

        val e = assertThrows(VpnRouteException::class.java) { flaky.rotateCredentials() }
        assertEquals(VpnFailure.PROXY_ENDPOINT_INVALID, e.failure)
        assertEquals(first, flaky.currentOrNull(), "a failed rotation must not publish anything")
        assertEquals(first, flaky.endpoint.value)
    }

    @Test
    fun `the default allocator and random credentials satisfy the contract on every draw`() {
        val store = ProxyEndpointStore()
        var endpoint = store.ensureEndpoint()
        repeat(5) {
            assertEquals(ProxyEndpointStore.HOST, endpoint.httpHost)
            assertTrue(endpoint.httpPort in ProxyEndpointStore.PORT_MIN..ProxyEndpointStore.PORT_MAX)
            assertTrue(endpoint.username.length >= ProxyEndpointStore.CREDENTIAL_MIN_LENGTH)
            assertTrue(endpoint.password.length >= ProxyEndpointStore.CREDENTIAL_MIN_LENGTH)
            assertTrue(endpoint.username.all { it.isLetterOrDigit() || it == '_' || it == '-' })
            assertTrue(endpoint.password.all { it.isLetterOrDigit() || it == '_' || it == '-' })
            val rotated = store.rotatePorts()
            assertNotEquals(endpoint.httpPort, rotated.httpPort)
            assertNotEquals(endpoint.username, rotated.username)
            endpoint = rotated
        }
        assertEquals(6L, endpoint.portGeneration)
        assertEquals(6L, endpoint.credentialGeneration)
    }
}
