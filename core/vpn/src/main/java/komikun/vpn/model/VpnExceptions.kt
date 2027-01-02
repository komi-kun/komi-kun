// SPDX-License-Identifier: Apache-2.0
package komikun.vpn.model

/**
 * Typed failure codes for every fail-closed decision in the in-app VPN feature. Shared by the
 * config processor, the profile repository, the route policy and the tunnel manager so UI and
 * provider layers can react to a stable code instead of matching messages.
 */
enum class VpnFailure {
    /** The wg-quick-style config text is malformed or violates an invariant. */
    INVALID_CONFIG,

    /** No numeric DNS server in the profile and no DNS override; the tunnel refuses to start. */
    NO_DNS,

    /** The DNS override setting contains a non-numeric or malformed token. */
    INVALID_DNS_OVERRIDE,

    /** The MTU override is outside the supported range. */
    INVALID_MTU,

    /** The stored profile blob exists but cannot be decrypted (wrong key / corrupted). */
    PROFILE_UNDECRYPTABLE,

    /** The referenced profile id is unknown (metadata or blob missing). */
    PROFILE_NOT_FOUND,

    /** A tunnel was requested but no profile is active. */
    NO_ACTIVE_PROFILE,

    /** The requested/active profile does not match the one the route resolves to. */
    PROFILE_MISMATCH,

    /** On-demand routing is disabled and no explicit connect is in progress. */
    ON_DEMAND_DISABLED,

    /** The user explicitly disconnected; latched until an explicit connect. */
    USER_DISCONNECTED,

    /** The tunnel runtime failed to start or stopped unexpectedly. */
    TUNNEL_ERROR,

    /** Too many recent failures; retry is not allowed until the backoff window passes. */
    BACKOFF,

    /** The circuit breaker is open after repeated failures; only an explicit connect resets it. */
    CIRCUIT_OPEN,

    /** A system (OS-level) VPN is active and the policy refuses to run the proxy tunnel anyway. */
    SYSTEM_VPN_ACTIVE,

    /** The local proxy port allocation failed or the allocated ports were unusable. */
    PROXY_PORT_UNAVAILABLE,

    /** The local proxy listener did not pass the HTTP proxy probe (challenge/auth/listener). */
    PROXY_PROBE_FAILED,

    /** A proxy endpoint proposal violated the endpoint contract (host or credential rules). */
    PROXY_ENDPOINT_INVALID,

    /** A peer endpoint hostname could not be resolved to bootstrap addresses. */
    ENDPOINT_RESOLUTION_FAILED,

    /** The route changed underneath an in-flight operation (profile/config switch). */
    ROUTE_CHANGED,

    /** The WebView proxy session could not be handed out because one is already in use. */
    WEBVIEW_BUSY,

    /** A proxy-routed WebView load was requested but no proxy endpoint is available. */
    WEBVIEW_PROXY_UNAVAILABLE,

    /** The proxy-routed WebView load failed at the proxy/engine level. */
    WEBVIEW_PROXY_FAILED,

    /** The tunnel engine did not reach UP within the engine start timeout. */
    ENGINE_START_TIMEOUT,

    /** The underlying network is unavailable. */
    NETWORK_UNAVAILABLE,

    /** The call would block the main thread (e.g. a runBlocking bridge on the UI looper). */
    MAIN_THREAD_BLOCKED,

    /** The tunnel is switching (profile change / reconnect); operations fail closed meanwhile. */
    TUNNEL_SWITCHING,

    /** The feature master switch is off while a tunnel-bound operation was requested. */
    FEATURE_DISABLED,

    /** Encrypting or persisting a profile failed. */
    PROFILE_STORAGE_ERROR,

    /** A profile name is blank or too long. */
    INVALID_PROFILE_NAME,

    /**
     * Android Local Network Protection (API 37+ with targetSdk 37+) is enforced, the peer
     * endpoint needs local-network access (local/private/link-local/multicast literal, `.local`
     * hostname, or a hostname resolving to such an address) and `ACCESS_LOCAL_NETWORK` is not
     * granted. Non-retryable until the user grants the permission; never falls back to direct.
     */
    LOCAL_NETWORK_PERMISSION_REQUIRED,
}

/** Base class for the feature's typed exceptions; carries the stable [VpnFailure] code. */
abstract class VpnException(
    open val failure: VpnFailure,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/** A wg-quick-style config could not be sanitized/parsed/built. */
class VpnConfigException(
    failure: VpnFailure,
    message: String,
    cause: Throwable? = null,
) : VpnException(failure, message, cause)

/** Profile import/rename/delete/load failed. */
class VpnProfileException(
    failure: VpnFailure,
    message: String,
    cause: Throwable? = null,
) : VpnException(failure, message, cause)

/** A routing/tunnel decision failed closed; thrown by the provider and the tunnel manager. */
class VpnRouteException(
    failure: VpnFailure,
    message: String,
    cause: Throwable? = null,
) : VpnException(failure, message, cause)
