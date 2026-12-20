// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.android

/**
 * Process-wide bridge between the notification's Disconnect action ([VpnActionReceiver], which
 * Android instantiates on the main thread with no constructor arguments) and the live [VpnHost].
 *
 * The receiver does NOTHING but forward: it holds no state, starts no services and touches no
 * tunnel internals. [VpnHost] installs its disconnect callback while installed and clears it on
 * close, so a broadcast after teardown is a no-op.
 */
object VpnRuntimeHolder {

    @Volatile
    private var onDisconnectRequested: (() -> Unit)? = null

    /** Installs (or replaces, passing null clears) the disconnect callback. */
    fun setDisconnectCallback(callback: (() -> Unit)?) {
        onDisconnectRequested = callback
    }

    /** Forwards a disconnect request; no-op when no host is installed. */
    fun requestDisconnect() {
        onDisconnectRequested?.invoke()
    }
}
