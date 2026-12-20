// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.policy

import com.wgtunnel.backend.exception.BackendException
import komikun.vpn.model.VpnFailure
import komikun.vpn.model.VpnRouteException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException

class LocalNetworkRuntimePolicyTest {

    private val enforcedGranted = LocalNetworkPermissionState(enforced = true, granted = true)
    private val enforcedMissing = LocalNetworkPermissionState(enforced = true, granted = false)
    private val notEnforced = LocalNetworkPermissionState(enforced = false, granted = false)

    private class FakePermissionDeniedException : Exception("permission denied")

    private fun assertResolverMaps(
        host: String,
        permission: LocalNetworkPermissionState,
        failure: Throwable?,
        expected: Boolean,
    ) {
        assertEquals(
            expected,
            LocalNetworkRuntimePolicy.resolverPermissionFailure(host, permission, failure),
            "resolver(host=$host, permission=$permission, failure=$failure)",
        )
    }

    // --- Resolver failure mapping --------------------------------------------------------------

    @Test
    fun `resolver mapping exempts loopback hosts even when blocked and permission-like`() {
        for (host in listOf("127.0.0.1", "127.255.255.255", "::1", "[::1]", "::ffff:127.0.0.1", "localhost", "foo.localhost")) {
            assertResolverMaps(host, enforcedMissing, SecurityException("denied"), expected = false)
            assertResolverMaps(host, enforcedMissing, FakePermissionDeniedException(), expected = false)
            assertResolverMaps(host, enforcedMissing, IOException("generic"), expected = false)
        }
    }

    @Test
    fun `resolver mapping maps local endpoints and permission-like failures when blocked`() {
        // Local literal / .local endpoints map even with a generic failure (conservative).
        for (host in listOf("192.168.1.10", "10.0.0.5", "printer.local", "a.b.local")) {
            assertResolverMaps(host, enforcedMissing, null, expected = true)
            assertResolverMaps(host, enforcedMissing, IOException("generic"), expected = true)
            assertResolverMaps(host, enforcedMissing, SecurityException("denied"), expected = true)
        }
        // Deferred hostnames only map for a permission-like failure (SecurityException/cause/named).
        assertResolverMaps("vpn.example.com", enforcedMissing, SecurityException("denied"), expected = true)
        assertResolverMaps("vpn.example.com", enforcedMissing, FakePermissionDeniedException(), expected = true)
        assertResolverMaps(
            "vpn.example.com",
            enforcedMissing,
            IOException("wrapper", RuntimeException(FakePermissionDeniedException())),
            expected = true,
        )
        // A generic failure on a public/deferred hostname stays a normal resolution failure.
        assertResolverMaps("vpn.example.com", enforcedMissing, IOException("nxdomain"), expected = false)
        assertResolverMaps("198.51.100.1", enforcedMissing, IOException("nxdomain"), expected = false)
    }

    @Test
    fun `resolver mapping keeps non-blocked permission states unchanged`() {
        for (host in listOf("192.168.1.10", "printer.local", "vpn.example.com", "198.51.100.1")) {
            for (failure in listOf(null, IOException("generic"), SecurityException("denied"))) {
                assertResolverMaps(host, enforcedGranted, failure, expected = false)
                assertResolverMaps(host, notEnforced, failure, expected = false)
            }
        }
    }

    // --- Backend start / attempt mapping -------------------------------------------------------

    @Test
    fun `backend start mapping only maps local targets when enforced without permission`() {
        assertTrue(LocalNetworkRuntimePolicy.backendStartPermissionFailure(true, enforcedMissing))
        assertFalse(LocalNetworkRuntimePolicy.backendStartPermissionFailure(true, enforcedGranted))
        assertFalse(LocalNetworkRuntimePolicy.backendStartPermissionFailure(true, notEnforced))
        // Public / loopback targets never set requiresLocalNetwork.
        assertFalse(LocalNetworkRuntimePolicy.backendStartPermissionFailure(false, enforcedMissing))
        assertFalse(LocalNetworkRuntimePolicy.backendStartPermissionFailure(false, enforcedGranted))
        assertFalse(LocalNetworkRuntimePolicy.backendStartPermissionFailure(false, notEnforced))
    }

    @Test
    fun `backend InternalError maps to permission before retry and probe failures stay unchanged`() {
        val internalError = BackendException.InternalError("bind failure")
        val portUnavailable = BackendException.HttpPortUnavailable("port in use", 18080)
        val probeFailure = VpnRouteException(VpnFailure.PROXY_PROBE_FAILED, "probe failed")

        // The retryable backend errors stay retryable, but the permission mapping is checked first.
        assertTrue(LocalNetworkRuntimePolicy.isRetryableStartFailure(internalError))
        assertTrue(LocalNetworkRuntimePolicy.isRetryableStartFailure(portUnavailable))
        assertFalse(LocalNetworkRuntimePolicy.isRetryableStartFailure(probeFailure))
        assertFalse(LocalNetworkRuntimePolicy.isRetryableStartFailure(IllegalStateException("other")))
        assertTrue(LocalNetworkRuntimePolicy.backendStartPermissionFailure(true, enforcedMissing))

        // A non-probe attempt failure maps when blocked; a probe failure never does.
        assertTrue(
            LocalNetworkRuntimePolicy.attemptFailurePermissionRequired(
                requiresLocalNetwork = true,
                permission = enforcedMissing,
                probeFailure = false,
            ),
        )
        assertFalse(
            LocalNetworkRuntimePolicy.attemptFailurePermissionRequired(
                requiresLocalNetwork = true,
                permission = enforcedMissing,
                probeFailure = true,
            ),
        )
        // Public/loopback targets, granted permission and non-enforced API stay unchanged.
        for (permission in listOf(enforcedGranted, notEnforced)) {
            assertFalse(
                LocalNetworkRuntimePolicy.attemptFailurePermissionRequired(
                    requiresLocalNetwork = true,
                    permission = permission,
                    probeFailure = false,
                ),
            )
        }
        assertFalse(
            LocalNetworkRuntimePolicy.attemptFailurePermissionRequired(
                requiresLocalNetwork = false,
                permission = enforcedMissing,
                probeFailure = false,
            ),
        )
    }

    // --- awaitReady / handshake / timeout mapping ----------------------------------------------

    @Test
    fun `awaitReady handshake and timeout failures map only for blocked local targets`() {
        // Handshake failure, missing active entry and readiness timeout all reach this mapping
        // through the same localRequiresPermission check (the runtime catch maps every non-
        // cancellation awaitReady exception).
        assertTrue(LocalNetworkRuntimePolicy.awaitReadyPermissionFailure(true, enforcedMissing))
        assertFalse(LocalNetworkRuntimePolicy.awaitReadyPermissionFailure(false, enforcedMissing)) // loopback/public
        assertFalse(LocalNetworkRuntimePolicy.awaitReadyPermissionFailure(true, enforcedGranted))
        assertFalse(LocalNetworkRuntimePolicy.awaitReadyPermissionFailure(true, notEnforced))
        assertFalse(LocalNetworkRuntimePolicy.awaitReadyPermissionFailure(false, enforcedGranted))
    }

    // --- Runtime-loss mapping ------------------------------------------------------------------

    @Test
    fun `runtime loss mapping applies only to blocked local tunnels`() {
        assertTrue(LocalNetworkRuntimePolicy.runtimeLossPermissionFailure(true, enforcedMissing))
        assertFalse(LocalNetworkRuntimePolicy.runtimeLossPermissionFailure(false, enforcedMissing))
        assertFalse(LocalNetworkRuntimePolicy.runtimeLossPermissionFailure(true, enforcedGranted))
        assertFalse(LocalNetworkRuntimePolicy.runtimeLossPermissionFailure(true, notEnforced))
        assertFalse(LocalNetworkRuntimePolicy.runtimeLossPermissionFailure(false, notEnforced))
    }
}
