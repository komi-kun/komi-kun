// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.policy

/**
 * What the in-app proxy tunnel does while a SYSTEM (OS-level) VPN is connected.
 *
 * The in-app tunnel is a userspace proxy over loopback, not a TUN slot, so it can coexist with
 * a system VPN in principle; the policy decides whether the feature relies on that or fails
 * closed instead. There is no system-VPN consent/confirmation flow: the decision is pure.
 */
enum class SystemVpnPolicy {
    /** Keep the proxy tunnel running while a system VPN is active; only warn (default). */
    ALLOW_WITH_WARNING,

    /** Fail closed: a system VPN blocks starting the proxy tunnel and retires a live one. */
    BLOCK_WHEN_VPN_ACTIVE,
}
