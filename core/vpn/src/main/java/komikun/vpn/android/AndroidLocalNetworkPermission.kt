// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.android

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import komikun.vpn.policy.LocalNetworkPermissionState
import komikun.vpn.policy.LocalNetworkPolicy

/**
 * Android probe for Local Network Protection (`ACCESS_LOCAL_NETWORK`, API 37+ with targetSdk 37+).
 *
 * Enforcement is a pure platform+target decision ([LocalNetworkPolicy.isEnforced]): on an older
 * OS or while the app targets < 37 the state is always `enforced = false, granted = false` and
 * the permission is never queried, so old-OS denial can never gate the tunnel. On API 37+ and
 * targetSdk 37+ the permission is queried through [ContextCompat.checkSelfPermission] and any
 * probe failure is treated as denied (fail closed).
 *
 * The primary constructor is Android-free so unit tests can drive the platform/target/grant
 * matrix directly; production uses the secondary constructor that reads the real SDK/package.
 */
class AndroidLocalNetworkPermission(
    private val platformSdk: Int,
    private val targetSdk: Int,
    private val permissionGranted: () -> Boolean,
) {
    constructor(context: Context) : this(
        platformSdk = Build.VERSION.SDK_INT,
        targetSdk = context.applicationInfo.targetSdkVersion,
        permissionGranted = {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_LOCAL_NETWORK) ==
                PackageManager.PERMISSION_GRANTED
        },
    )

    /** Current permission state; `enforced=false` on API < 37 or targetSdk < 37. */
    fun state(): LocalNetworkPermissionState {
        if (!LocalNetworkPolicy.isEnforced(platformSdk, targetSdk)) {
            return LocalNetworkPermissionState(enforced = false, granted = false)
        }
        val granted = runCatching { permissionGranted() }.getOrDefault(false)
        return LocalNetworkPermissionState(enforced = true, granted = granted)
    }
}
