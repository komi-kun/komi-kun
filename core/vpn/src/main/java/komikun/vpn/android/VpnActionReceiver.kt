// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * The notification's Disconnect action target. Declared `android:exported="false"` in the
 * module manifest — only this app can post the action — and it only ever forwards to
 * [VpnRuntimeHolder]: no tunnel logic, no service start, no state.
 */
class VpnActionReceiver : BroadcastReceiver() {

    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent?.action != ACTION_DISCONNECT) return
        VpnRuntimeHolder.requestDisconnect()
    }

    companion object {
        const val ACTION_DISCONNECT: String = "komikun.vpn.action.DISCONNECT"
    }
}
