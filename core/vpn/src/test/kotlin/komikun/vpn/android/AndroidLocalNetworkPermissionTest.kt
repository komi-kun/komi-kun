// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.android

import komikun.vpn.policy.LocalNetworkPermissionState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class AndroidLocalNetworkPermissionTest {

    @Test
    fun `API 37 with target 37 probes the permission`() {
        assertEquals(
            LocalNetworkPermissionState(enforced = true, granted = true),
            AndroidLocalNetworkPermission(platformSdk = 37, targetSdk = 37) { true }.state(),
        )
        assertEquals(
            LocalNetworkPermissionState(enforced = true, granted = false),
            AndroidLocalNetworkPermission(platformSdk = 37, targetSdk = 37) { false }.state(),
        )
        assertEquals(
            LocalNetworkPermissionState(enforced = true, granted = true),
            AndroidLocalNetworkPermission(platformSdk = 38, targetSdk = 37) { true }.state(),
        )
    }

    @Test
    fun `API below 37 never enforces and never probes`() {
        var probes = 0
        val state = AndroidLocalNetworkPermission(platformSdk = 36, targetSdk = 37) {
            probes++
            true
        }.state()
        assertEquals(LocalNetworkPermissionState(enforced = false, granted = false), state)
        assertEquals(0, probes)
    }

    @Test
    fun `target below 37 never enforces and never probes even on API 37`() {
        var probes = 0
        val state = AndroidLocalNetworkPermission(platformSdk = 37, targetSdk = 36) {
            probes++
            true
        }.state()
        assertEquals(LocalNetworkPermissionState(enforced = false, granted = false), state)
        assertEquals(0, probes)
    }

    @Test
    fun `a throwing permission probe fails closed to denied`() {
        val state = AndroidLocalNetworkPermission(platformSdk = 37, targetSdk = 37) {
            throw SecurityException("probe failed")
        }.state()
        assertEquals(LocalNetworkPermissionState(enforced = true, granted = false), state)
    }
}
