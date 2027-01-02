# Design: in-app VPN (userspace WireGuard localhost proxy) for komi-kun

Status: **locked v1, implemented** · Branch: `feat/in-app-vpn` · Modules: `:core:vpn` (Apache-2.0)
+ the `komikun.network` seam in `:core:common` + app-side wiring in `:app` · Upstream reference:
none — a komi-kun feature, not a port.

This document is the feature-level design of the in-app VPN: an opt-in, app-local WireGuard
tunnel built on **WG Tunnel 1.14.9** (`com.wgtunnel:parser/backend/backend-android-jni`, stock
Maven Central artifacts). The tunnel runs **in userspace inside the app process** and terminates
in a single authenticated loopback **HTTP** proxy, used directly by OkHttp, through the app-owned
`LoopbackHttpRelay` (a loopback-only authenticated-injecting HTTP relay) for every WebView, and
through a separate extension relay for unscoped extension clients. There is **no `VpnService`, no
TUN interface, no system VPN slot and no consent dialog**, and no native build/fetch task in this
repository. It routes only tunnel-designated traffic from komi-kun through a user-imported
profile; the rest of the device is untouched. Module internals live in
[`core/vpn/README.md`](../../core/vpn/README.md).

---

## 1. Summary

- **Opt-in, default off.** `pref_vpn_enabled` defaults to `false`. While off every routing hook is
  inert: `KunNetworkRouting` returns untouched builders, `DIRECT` routes and no-op leases; no
  listener is opened and no profile/cipher path runs.
- **One profile, one tunnel, manual switching.** A single active profile feeds one userspace
  tunnel (fixed `TUNNEL_ID = 1`). Profiles are imported (SAF or paste, ≤ 256 KiB), sanitized,
  encrypted at rest, and never activate on import.
- **Userspace localhost proxy, not a TUN capture.** The WG Tunnel engine (`libam-go.so` +
  `libhev-socks5-tunnel.so`) exposes one **authenticated loopback HTTP listener** with rotating
  CSPRNG Basic credentials — used directly by OkHttp, by the app-owned `LoopbackHttpRelay` for
  WebViews, and by a separate extension relay (next bullets). **WebView routing is global-only**:
  while the feature is enabled and global `pref_vpn_webview_tunneling` is on, one app-owned
  loopback WebView relay and the process-wide AndroidX WebKit `PROXY_OVERRIDE` stay installed for
  the **whole enabled period** (after a successful apply) on one stable loopback port, covering
  every WebView in the process — app screens, login screens, the hidden Cloudflare challenge and
  extension-created unmanaged WebViews. App WebViews acquire gated `WEBVIEW` sessions/leases; the
  extension WebViews have no gate/session/lease and simply follow the override. While the tunnel is
  DOWN/STARTING/DRAINING/ERROR, has no active profile or DNS, is LNP-blocked, has not started on
  demand or is manually disconnected, the relay stays bound and fails closed HTTP 502 — no direct
  fallback, no `addDirect()`, no clear between tunnel states and no port churn. Turning the feature
  or global WebView tunneling off confirms the override clear before returning and stops the
  WebView relay. No SOCKS listener is exposed.
- **Extension clients follow a process-default ProxySelector seam (compatibility net) + unique
  client selector identity.** App-routed OkHttp clients get an explicit, **fixed** route selector
  per client generation (never a live selector). A survey of the Keiyoushi extension repository
  (1,842 modules) found extension HTTP goes through the host-provided OkHttp 5.5.1 — `KeiSource`
  builds `network.client.newBuilder()...configureClient()`, which `HttpSource` scopes through an
  anonymous `NetworkHelper` with a lazy `KunRouteScope.Source { id }` — with 0 direct
  `OkHttpClient`/`HttpURLConnection`/raw-socket clients in extension Kotlin except **Cronet** (6
  modules), raw SMB/CIFS TCP/445 (1 module, network share), ~279 WebView/Turnstile modules (covered
  by the global WebView override above, not the selector) and 7 LAN custom-`Dns` modules. Every
  routed client therefore gets a fresh immutable `KunFixedRouteProxySelector` identity per built
  client/scope/generation (`builder.proxy(null)` then selector; `newBuilder()` copies the selector
  identity), so the Keiyoushi Cronet guard (`client.proxySelector !== app.proxySelector` /
  `client.proxyAuthenticator !== Authenticator.NONE`) forces the OkHttp fallback on every route. The
  process-default wrapper (`komikun.network.KunDefaultProxySelector`) remains for the remaining
  unscoped/legacy/sideloaded clients that build their own `OkHttpClient()`/`HttpURLConnection`; it
  is driven by a cheap non-blocking provider (`DefaultProxyRoutePolicy`) and routes through the
  **separate** extension loopback relay only while the feature is on, a profile is active and the
  tunnel is UP; otherwise it delegates to the real system selector (feature off / direct / local
  destinations) or returns one dead loopback proxy `127.0.0.1:1` (fail closed). It never starts the
  tunnel, never performs I/O/DNS/locking in `select`, and never falls back to `NO_PROXY`.
- **Fail closed everywhere.** A route that needs the tunnel but cannot honour it throws a typed
  `KunRouteException`/`VpnRouteException` with a stable `VpnFailure` code; it never downgrades to
  direct, never retries with stale credentials, and never replays a request across a route
  change. Direct traffic keeps the app's existing OkHttp DoH/system DNS behaviour.
- **Route policy.** Feature on + active profile → app-default and all sources default to the
  proxy (`USE_VPN`), with a per-source `DIRECT` override. Named feature targets have per-target
  defaults/toggles (sync/OCR/audio default direct; extension updates, app updates and Discord RPC
  default proxy; Google Drive is unavailable/direct-only).
- **No auto start/restart after a stop.** Enabling does not connect; manual disconnect latches;
  process death does not auto-resume; an engine death goes to `ERROR` + backoff with no
  auto-restart loop; a hostname-endpoint network change restarts once, debounced.
- **Backup/SyncYomi isolation.** Every `pref_vpn_` key is dropped from backup creation,
  restore and SyncYomi; encrypted profile blobs live under `noBackupFilesDir/vpn/profiles`.

## 2. Goals, non-goals and deferrals

**Goals**

- Import wg-quick-style (and AmneziaWG-extended) profiles from file or paste (≤ 256 KiB UTF-8),
  sanitize unsupported directives with explicit warnings, store them encrypted (AndroidKeyStore
  AES-256-GCM) and never activate on import.
- Route app HTTP clients per scope (`Source`, `AppDefault`, `Target`) through a fixed loopback
  authenticated HTTP proxy when the route resolves to the active profile.
- Route every WebView in the process (main browser, login screens, hidden Cloudflare challenge,
  extension-created unmanaged WebViews) through the app-owned loopback HTTP relay
  (`LoopbackHttpRelay`) via one process-wide AndroidX WebKit `PROXY_OVERRIDE` installed for the
  whole `featureEnabled && pref_vpn_webview_tunneling` enabled period (not per session), fail
  closed; the relay forwards to WG Tunnel's authenticated HTTP listener. Per-source `DIRECT` is
  OkHttp/source-only for WebViews. App WebViews hold gated sessions/leases; extension WebViews have
  no gate/session/lease and no mitigation. Two owners share the override through one serialized
  coordinator (`KunWebViewProxyCoordinator` / `KunWebViewProxyController`, VPN relay over direct
  alignment; a deferred direct apply resumes after the VPN releases and upstream direct alignment
  works when global VPN mode is off).
- Route extension-created HTTP clients whose Keiyoushi-side code is not app-scoped (legacy or
  sideloaded bare `OkHttpClient()`, `HttpURLConnection`, Jsoup) through a separate app-owned
  loopback relay via the process-default `ProxySelector` wrapper (`KunDefaultProxySelector`), fail
  closed while armed-not-ready. Keiyoushi modules almost all use the host-provided OkHttp
  (`network.client.newBuilder()...configureClient()`); a fresh immutable
  `KunFixedRouteProxySelector` per routed client/generation makes the Cronet guard fall back to
  OkHttp on every route (including `Source` scopes). Explicit per-client proxies/selectors, raw
  sockets/SMB, native code, bundled HTTP stacks, custom LAN DNS and per-source `DIRECT` inference
  are documented limits.
- Per-source override `USE_VPN`/`DIRECT` (no per-source profile), per-target route targets with
  defaults/toggles, system-VPN coexistence warning and an optional pause policy.
- Configurable DNS precedence (`override` > app DoH > profile numeric DNS > `NO_DNS`) and MTU.
- Source/client regeneration when the source route or the endpoint port generation changes.
- Keep the routing seam GPL-free (Apache-2.0) so every client-creation site calls it
  unconditionally; the shared WebView proxy coordinator/binding and the default ProxySelector seam
  are GPL-free too.

**Non-goals / deferrals (explicitly not in v1)**

- OpenVPN or any protocol other than WireGuard/AmneziaWG.
- Multiple concurrent tunnels, multiple active profiles, or per-source profile selection
  (switching is manual; a profile switch retires the old tunnel).
- DoQ (DNS-over-QUIC); only plain numeric DNS or DoH through WG Tunnel's `TunnelDnsConfig`.
- A transport-level proxy for Google Drive's `NetHttpTransport` (raw `HttpURLConnection`); Google
  Drive is direct-only / unavailable as a proxy target and its target toggle is inert. There is no
  app-side block in v1: Drive sync is simply not routed through the tunnel and follows the system
  network (the UI copy says exactly that — see §11 and §16).
- Per-source or per-screen WebView split: WebView routing/proxy override is global-only
  (Option C caveats in §2.1; per-source `DIRECT` is OkHttp/source-only for WebViews).
- Foreign-VPN owner/package exceptions; there is no replacement/foreign-VPN policy, only
  `ALLOW_WITH_WARNING` (default) vs `BLOCK_WHEN_VPN_ACTIVE` pause.
- Always-on VPN, auto-start on boot, auto-reconnect, auto-resume after process death, automatic
  rollback or automatic profile switching.
- A relay server, a Go fork, a patched AAR, or a vendored WireGuard/GoBackend implementation.
- Transparent local DoT/DoH/DoQ proxy, system-wide kill switch, root/wg-quick hooks, or running
  wg-quick scripts.
- Replacing or managing the OS system VPN slot (the app never requests `VpnService` consent).
- A general per-extension network sandbox: extension-created OkHttp clients are covered through the
  host-provided scoped clients when they use `network.client`/`newBuilder()`, and the
  process-default `ProxySelector` wrapper covers remaining unscoped clients, so extensions that
  set their own `.proxy(...)` / `.proxySelector(...)`, use raw sockets (including raw SMB/CIFS
  TCP/445), native code or a bundled HTTP stack bypass it; per-source `DIRECT` cannot be inferred
  for unscoped clients; custom `Dns` settings for LAN hostnames inside extensions are not applied
  (HTTP proxy/CONNECT resolves hostnames inside the tunnel/relay, so LAN/private resolution needs a
  source `DIRECT` route or a public host); and extension WebViews/external intents are not covered
  by the selector (extension WebViews are covered by the global WebView proxy override above, but
  have no app gate/session/lease and no WebRTC mitigation). Google Drive sync stays explicitly
  direct (`NetHttpTransport.Builder().setProxy(Proxy.NO_PROXY)`), which also bypasses the OS
  proxy.

**2.1 WebView Option C caveats (accepted v1 trade-offs)**

- **Global-only routing.** AndroidX WebKit `ProxyController.setProxyOverride` is process-wide and
  extensions create plain `WebView(context)` instances the app cannot gate. While the feature is
  enabled **and** global `pref_vpn_webview_tunneling` is on, **all** WebViews in the process — app
  screens, login screens, the hidden Cloudflare challenge and extension-created unmanaged WebViews
  — follow the same global AppDefault route through the app-owned loopback relay. Per-source
  `DIRECT` applies only to OkHttp/source requests; it never makes a WebView direct. When the
  feature is off or global WebView tunneling is off, all WebViews are direct and the legacy
  upstream direct-alignment/Cloudflare direct path works through the shared coordinator (VPN
  relay owner wins while active; a deferred direct apply resumes after VPN release). A direct-vs-
  tunneled `WEBVIEW_BUSY` conflict no longer applies in normal global-mode operation: app sessions
  are direct only while global mode is inactive and transitions fail closed; the manager's bounded
  opposite-route wait remains covered by unit tests for the transition edge (e.g. a stale direct
  session held across activation).
- **Process-wide override and one stable relay for the whole enabled period.** After a successful
  apply the override points at `http://127.0.0.1:<relayPort>` (one stable ephemeral port of
  `LoopbackHttpRelay`) with `removeImplicitRules()` and **no `addDirect()`**: loopback/private/
  link-local addresses are proxied too (no implicit bypass). The relay and override are installed
  once and stay installed for the whole enabled period — not only while an app WebView screen is
  open. While the tunnel is DOWN/STARTING/DRAINING/ERROR, has no active profile or DNS, is
  LNP-blocked, has not started on demand or after manual disconnect, the relay stays bound and
  fails closed HTTP 502; it never falls back direct, never clears between tunnel states and never
  changes port between states. Startup restore runs from `VpnHost.installRouting()` (main
  process); runtime enable/disable (`VpnController.setEnabled`, suspend `setWebViewTunneling`)
  await the sync, with disable/global-off confirming the override clear before returning and
  stopping the relay. Cold-start async apply may race unmanaged extension WebViews (documented in
  the settings caveat); app-gated WebViews wait for a confirmed override and fail closed. A
  failed/unsupported apply or failed clear stays fail-closed; a direct session opens only after a
  confirmed clear while global mode is inactive. `WebViewGlobalModeRetryPolicy` retries a FAILED
  activation with bounded backoff (initial 2 s, doubling capped at 30 s, max 6 attempts), triggered
  by startup, routing-policy changes, live tunnel transitions and app refresh, cancelled when
  active/disabled/closed, and never starts the tunnel.
- **Coordinator.** `KunWebViewProxyCoordinator` serializes every set/clear for both owners
  (`VPN_RELAY` > `DIRECT_ALIGNMENT` > clear): one platform set/clear in flight, pending-clear
  sequencing, per-op callback tokens, `UNKNOWN` fail-closed + clear fallback, `isOwnerActive`
  verify/re-apply; a failed SET drops that owner's desired override and falls back to `CLEAR` so a
  later clear/apply cannot wedge. While the VPN owns the override, a direct clear is dropped and a
  direct apply deferred; the deferred direct apply resumes while/after the VPN releases.
- **Session/lease lifecycle is app WebViews only; extension WebViews are unmanaged.**
  `VpnWebViewGate` acquires gated sessions on IO before creating/loading an app WebView, fails
  closed when no session is valid, and holds a `WEBVIEW` session lease; the background-release
  policy (5 s grace) releases only that app session lease — it does **not** stop the relay or
  clear the override. Extension-created WebViews hold no gate/session/lease, never start the
  tunnel, and simply follow the installed override (failing closed via 502 while the tunnel is
  down). They receive no WebRTC/WebTransport mitigation and are not affected by the global or
  per-source WebRTC setting; app-owned tunneled WebViews keep the setting-controlled document-start
  mitigation.
- **Unmanaged extension WebView residual.** Extension-created WebViews cannot be blocked by the
  app: if `WebViewFeature.PROXY_OVERRIDE` is unsupported, or on a cold start before the
  asynchronous override apply completes (or while activation is FAILED and retrying), they may
  load directly without the tunnel. App-gated WebViews always wait for the apply and fail closed
  (`WEBVIEW_PROXY_UNAVAILABLE`/`WEBVIEW_PROXY_FAILED`). Cloudflare's hidden WebView follows the VPN
  relay while global mode is active; the legacy direct alignment path is used only when global VPN
  mode is off.
- **Relay hardening and localhost exposure.** The relay is loopback-only via a blocking NIO channel
  with direct `SocketChannel` read/write streams (deliberately avoiding `SocketAdaptor`/`Channels`
  streams, whose shared `blockingLock` deadlocks a bidirectional splice); `stop()` wakes a blocked
  `accept()` immediately and waits bounded for that in-flight accept to close the listening fd
  (the JDK defers the fd close until it returns), never waiting on a stalled accept loop or the
  worker/splice pools. A per-session scheduler/watchdog bounds the **whole** request head
  with one total deadline, bounds request-body idle time, and closes both sides of a splice after a
  full-duplex stream-idle watchdog (immediate close on upstream EOF; half-close preserved on
  client EOF); connection/splice pools are capped with fail-closed 400/502 responses and excess
  connections rejected. During the **whole enabled period** (after apply, until deactivation) any
  other app on the device with network permission can reach this unauthenticated relay and proxy
  through the tunnel, and a local app can contend for connection slots (local DoS within the
  caps/timeouts). WG Tunnel's own HTTP listener still requires the rotating credentials; there is
  no unauthenticated SOCKS listener. The separate extension relay is exposed for the whole
  tunnel-ready period.
- IP-literal WebView destinations (e.g. `http://10.66.0.81/…`) work through the HTTP relay (WG
  Tunnel's HTTP proxy accepts IPv4/IPv6 literals and hostnames). The earlier first-run SOCKS5
  failure (`net::ERR_SOCKS_CONNECTION_FAILED`, Chromium sent literals as SOCKS5 DOMAINNAME) was
  fixed by replacing the SOCKS5 override with this HTTP relay and is superseded (§16).
- WebRTC/UDP is not proxied; QUIC/HTTP3/WebTransport do not bypass the HTTP proxy (QUIC is
  disabled or falls back to TCP depending on WebView), and WebSockets go through the proxy.
  Ordinary `RTCPeerConnection`/legacy `webkitRTCPeerConnection`/`RTCDataChannel` can still use
  direct UDP/TCP because no WebView setting disables them without disabling JavaScript. Tunneled
  **app-owned** WebViews therefore get an optional **document-start mitigation** (§10), controlled
  by a global setting (default ON) plus a per-source tri-state override; extension WebViews cannot
  be injected. It shadows those names plus `WebTransport` as `undefined` non-writable
  non-configurable; wildcard origins cover the main frame and iframes. It is best-effort:
  unsupported `WebViewFeature.DOCUMENT_START_SCRIPT` skips it gracefully (page still loads,
  RTCPeerConnection may remain); the script does **not** run in Service Worker or worker globals;
  and it is a mitigation, not a guarantee. The setting text warns that it modifies page JavaScript
  globals and may affect fingerprinting/bot checks, and that disabling it is an advanced
  compatibility choice. Direct-route WebViews are never injected (regardless of the setting);
  JavaScript stays enabled and normal media/network APIs are not changed. When disabled,
  `addDocumentStartJavaScript` is skipped entirely while proxying continues; a live change applies
  to newly created WebViews (existing WebViews are not retroactively updated).
- Sockets/pages opened before the override or while it is unclear may survive; Service Worker and
  WebView engine details are device-dependent; an unmanaged extension WebView created during the
  cold-start apply window may already have captured the direct path.
- Unsupported `WebViewFeature.PROXY_OVERRIDE`, apply/clear failure or timeout fails closed: no
  direct fallback. A stale or uncertain override state blocks direct WebViews until a confirmed
  clear; the app retries activation with `WebViewGlobalModeRetryPolicy`.

## 3. Architecture and module layout

| Path | Contents |
|------|----------|
| `core/common/src/main/kotlin/komikun/network/KunNetworkRouting.kt` | **The seam** (Apache-2.0, GPL-free): `KunNetworkRouting`, `KunNetworkRoutingProvider`, `KunRouteScope.{Source,AppDefault,Target}`, `KunRouteTarget`, `KunSessionLeaseType`, `KunLease`, `KunRouteAction`, `KunRouteInfo`, `KunRequestRouteTag`, `KunWebViewProxyEndpoint`, `KunWebViewSession`, `KunRouteException`. |
| `core/common/src/main/kotlin/komikun/network/KunScopedClientCache.kt` | Generation-aware OkHttp client cache (token-keyed; `get()` rebuilds through `builderFactory` + `scopeClient`). |
| `core/common/src/main/kotlin/komikun/network/KunWebViewProxyCoordinator.kt` | Shared, serialized owner/coordinator for AndroidX WebKit's process-wide `PROXY_OVERRIDE` (GPL-free, pure Kotlin): owner priority `VPN_RELAY` > `DIRECT_ALIGNMENT` > clear, pending-clear sequencing, stale-callback tokens, `UNKNOWN` fail-closed + clear fallback on failed apply, a failed SET drops that owner's desired override and falls back to `CLEAR`, a deferred direct apply resumes after VPN release. |
| `core/common/src/main/kotlin/komikun/network/KunWebViewProxyController.kt` | Android binding for the coordinator — the **only** production file that touches `ProxyController` (both upstream `WebViewProxy` and `AndroidWebViewProxyDriver` call it). |
| `core/common/src/main/kotlin/komikun/network/KunDefaultProxySelector.kt` | Process-default `ProxySelector` seam (GPL-free): the only production `ProxySelector.setDefault` call site; one stable wrapper, previous-selector capture/delegation, dead loopback fail-closed, `systemProxySelector()`/`selectSystemProxies(uri)`. |
| `core/common/src/main/kotlin/komikun/webview/KunWebViewDocumentMitigation.kt` | GPL-free WebView follow-up: `KUN_VPN_WEBRTC_MITIGATION_JS`, `WebView.applyVpnWebRtcMitigation(tunnelRequired)`, and the recorded mitigation status (`VpnWebRtcMitigationState`/`VpnWebRtcMitigationStatus`). Used by the app WebView screens and the hidden Cloudflare WebView. |
| `core/vpn/src/main/java/komikun/vpn/{model,prefs,config,profile,policy}/` | Pure Kotlin: failure codes, `VpnPreferences`/`SourceVpnMode`/`SourceWebRtcMitigation`, `ConfigProcessor`/`PreparedTunnelSpec`/`TunnelDnsResolution`, `DohProviderCatalog`, `VpnProfileRepository`/`ProfilePayloadFraming`, `RoutePolicy`/`RouteDecision`/`SystemVpnPolicy`, `DefaultProxyRoutePolicy`/`ExtensionRelayEndpoint`, `LocalNetworkPolicy` (`LocalNetworkPermissionState`/`LocalNetworkAccess`/`LocalNetworkHostKind`; pure Android 17 API 37 Local Network Protection classification, loopback exemption and enforcement decision), `LocalNetworkRuntimePolicy` (pure resolver/backend-start/attempt/awaitReady/runtime-loss permission-failure mapping). |
| `core/vpn/src/main/java/komikun/vpn/tunnel/` | Pure tunnel core: `TunnelPhase`/`VpnTunnelState`, `TunnelRuntime`/`VpnEnvironment`, `VpnTunnelManager` (control-intent supersession, `SupersedeKind`, pre-STARTING `preparingStart`, stale-live retire, atomic post-start recheck + UP publication), `LeaseRegistry`, `TunnelReadinessPolicy`, `ProxyEndpointStore`, `HttpProxyProbe`, `HostResolver`. |
| `core/vpn/src/main/java/komikun/vpn/routing/` | Pure routing: `KunRoutingGateway`, `KunRoutedClientFactory` (fresh immutable `KunFixedRouteProxySelector` per built client/generation, `builder.proxy(null)` then selector; DIRECT delegates live to the real system selector, PROXY fixed endpoint, FAIL dead `127.0.0.1:1`), `KunFixedRouteProxySelector`, `ClientRouteSnapshotPolicy`, `KunTunnelLeaseInterceptor` (101 tracked-handle release via wrapped socket), `KunDirectRouteGuardInterceptor`, `LoopbackProxyAuthenticator`, `RoutingTokenPolicy`, `RequestRouteTag`, `ResponseBodyRelease`, `EndpointNetworkRestartPolicy`, `WebViewProxySessionManager` (global-only WebView mode: relay/override lifecycle for the whole enabled period, app session leases, confirmed-clear direct mode, `isProxyActive` verify/re-apply, bounded opposite-route transition wait), `WebViewGlobalModeRetryPolicy` (bounded 2 s→30 s capped ×6 retry of a FAILED activation), `ExtensionProxyRelayManager`, `ExtensionProxyWiring`, `WeakConnectionPoolRegistry`. |
| `core/vpn/src/main/java/komikun/vpn/relay/` | App-owned loopback HTTP relay (`LoopbackHttpRelay`, `WebViewProxyRelay`): binds `127.0.0.1` ephemeral via a blocking NIO channel with direct `SocketChannel` read/write streams (no `SocketAdaptor`/`Channels` blockingLock deadlock), per-session scheduler/watchdog for the whole request-head deadline, body idle timeout and full-duplex splice idle watchdog (closing both sides, immediate close on upstream EOF, half-close preserved on client EOF), bounded pools/connection cap, `stop()` with a bounded wait for an in-flight `accept()` to close the listening fd (never joins a stalled accept loop or the pools), injects tunnel Basic credentials, forwards CONNECT/plain HTTP/Upgrade with streaming and fail-closed 400/502. One instance for all WebViews (bound for the whole enabled period once applied), a second (`threadNamePrefix = komikun-extension-relay`) for the extension relay. |
| `core/vpn/src/main/java/komikun/vpn/android/` | Android layer: `VpnHost` (feature graph + `KunNetworkRoutingProvider` + default-proxy provider install; owns WebView relay/global-mode sync/startup restore/bounded activation retry/driver/manager, extension relay/manager/snapshot, `WeakConnectionPoolRegistry` pools), `WgTunnelRuntime` (`TunnelRuntime` over WG Tunnel `Backend`/`TunnelBackend`, HTTP-only `ProxyConfig`), `WgApplicationProvider`, `AndroidVpnEnvironment` + `AndroidNetworkMonitor`, `AndroidLocalNetworkPermission` (`ACCESS_LOCAL_NETWORK` probe; API/target < 37 never gated), `AndroidKeyStoreProfileCipher` (shared key-creation lock + `ProfileKeyProvider` seam), `AndroidProfileBlobStorage`, `AndroidWebViewProxyDriver` (coordinator-backed, `isProxyActive` verify, global mode), `VpnNotificationStrings`, `VpnRuntimeHolder`, `VpnActionReceiver`. |
| `app/src/main/java/komikun/vpn/` | App side: `VpnController` (`@SingleIn(AppScope)` entry point; `setEnabled`/suspend `setWebViewTunneling` await the global WebView sync), `MainProcessDetector` (real process-name resolution on every API; API 26/27 fail-closed), `AndroidVpnNotificationStrings`, `webview/VpnWebViewGate` (incl. `rememberVpnWebRtcMitigationEnabled` + background release that releases only the app session lease) and `VpnWebViewBackgroundReleasePolicy`, `ui/SettingsVpnScreen` (incl. local-network permission status/Request/Settings flow, mitigation status row, extension-clients limitation), `ui/VpnSourceSection`, `ui/VpnUiStrings`. |
| `app/src/main/AndroidManifest.xml` | Removes WG Tunnel's `com.wgtunnel.backend.service.VpnService` and `VpnCompanionService` with `tools:node="remove"`; keeps the AAR's special-use `TunnelService` (the persistent notification) and declares `FOREGROUND_SERVICE_SPECIAL_USE`; explicitly declares `ACCESS_LOCAL_NETWORK` (API 37 LNP; the AAR also merges it; no `USE_LOOPBACK_INTERFACE` because loopback is exempt). App targets SDK 37. Verified merged manifest: no `VpnService` / `BIND_VPN_SERVICE` declarations, `targetSdkVersion=37` + `ACCESS_LOCAL_NETWORK`, and only `TunnelService` special-use (`0x40000000`). |

Dependency flow: `app` → `:core:vpn` → `:core:common` (seam). `:core:vpn` must never depend on
`:core:ocr` or `:core:dictionary`; neither GPL module depends on it. `:core:vpn` depends on the
WG Tunnel Maven artifacts (MIT) and `androidx.webkit` (Apache-2.0).

**Wiring order.** `VpnController` is built by Metro; constructing `VpnHost` constructs
`WgTunnelRuntime` → `TunnelBackend(...)`, which initializes WG Tunnel's `BackendRuntime` early.
`App.onCreate` installs the routing provider once, main process only, **after**
`graph.inject(this)` and **before** the Injekt interop module imports:

```kotlin
val isMainProcess: Boolean = MainProcessDetector.isMainProcess(packageName)
if (isMainProcess) {
    graph.vpnController.installRouting()
}
```

`VpnHost.installRouting()` installs both the `KunNetworkRouting` provider and the
`KunDefaultProxySelector` provider (`KunDefaultProxySelector.install(defaultProxyDecisionProvider)`)
and refreshes the extension relay. `MainProcessDetector` resolves the real process name on every
supported API — API 28+ `Application.getProcessName()`, API 26/27 `ActivityThread` reflection then
`/proc/self/cmdline` — and fails closed (`false`) on any missing/blank/throwing probe, so a
secondary process (`:error_handler`) never constructs `VpnHost`/`WgTunnelRuntime` or installs
routing/selector. (`VpnAppWiringTest` pins the order and the single reference; `MainProcessDetectorTest`
pins the process-name matrix; `NetworkEgressWiringTest` pins every egress site and the single
`ProxySelector.setDefault`/`ProxyController` call sites at source level.)

## 4. Routing seam, scopes and route targets

`KunNetworkRouting` is a no-op until `install(provider)`; `uninstall(expected)` refuses to drop a
newer provider. Clients built before install/while the feature is off get the routing interceptor
attached anyway, so enabling later cannot be missed by a cached client.

**Scopes**

| Scope | For | Examples / wiring |
|-------|-----|------------------|
| `Source(sourceId: () -> Long)` | Catalogue/tracker source HTTP, lazy id resolved at request time | `HttpSource.network.client` → token-keyed `sourceClient(vpnRoutingScope)` via `NetworkHelper.scopedClient`; never reads `Source.id` in a constructor |
| `AppDefault` | App-wide egress | `NetworkHelper.client` getter (`appDefaultClientCache`), trackers (`ClientBoundApi`), updater download/check (`downloadFileWithResume`), `EHConfigurator`, paging sources (`MangaDexSimilar`, `Comick`, `Recommendation` sources use their source/helper), Coil dynamic `Call.Factory`, anything calling `NetworkHelper.scopedClient(AppDefault)` |
| `Target(KunRouteTarget)` | Named feature targets with own defaults/toggles | `NetworkHelper.targetClient(target)` / `KunRouteScope.Target(target)` caches |

**Route targets** (`KunRouteTarget`, preference key `pref_vpn_target_<lowercase>`):

| Target | Default when feature on + active profile | Toggle in Settings | Wired client site |
|--------|------------------------------------------|--------------------|-------------------|
| `SYNC_YOMI` | **direct** | yes (`SettingsVpnScreen`) | `SyncHttp.buildSyncClient`, `SyncYomiSyncService` (token-keyed cache) |
| `SYNC_WEBDAV` | **direct** | yes | `WebDavSyncService` (`KunScopedClientCache`) |
| `OCR_MODELS` | **direct** | yes | `OcrBindings` → `ModelDownloader.clientProvider` (`targetClient`) |
| `DICTIONARY_AUDIO` | **direct** | yes | `OkHttpAudioHttp` (`KunScopedClientCache` + dynamic `clientProvider`) |
| `EXTENSION_UPDATES` | **proxy** | no (fixed default) | `ExtensionInstaller.httpClient` (`targetClient`) |
| `APP_UPDATES` | **proxy** (declared; see note) | no | No separate production client site: app-update check/download currently uses app-default/`NetworkHelper.clientWithTimeOut` (AppDefault, also proxy by default) |
| `DISCORD_RPC` | **proxy** | no (fixed default) | `DiscordRPCService` (`targetClient`), `DiscordWebsocket` (token-keyed cache + `WEBSOCKET` session lease) |
| `SYNC_GOOGLE_DRIVE` | **direct only / unavailable** | inert (shown disabled) | No proxy wiring and no block guard; `RoutePolicy.isTargetAvailable = false`; `GoogleDriveSyncService` is untouched upstream `NetHttpTransport` traffic (direct, not routed through the tunnel) |

A target toggled **on** resolves to `Proxy(activeProfile)` and **fails closed** if no profile is
active or the tunnel cannot be acquired (including background starts): `RoutePolicy.resolveTargetRoute`
returns `Fail(NO_ACTIVE_PROFILE)` with no active profile; the client interceptor throws the typed
`KunRouteException` when the lease/start fails. Sync targets default direct; their failure mode
is only reached after the user explicitly opts them in.

**Precedence and decisions** (`RoutePolicy`, pure):

- Feature off → `Direct` for sources, app-default and targets.
- Source `DIRECT` → `Direct` (no proxy, no lease). Source `USE_VPN` (default, also for unknown
  stored values) with active profile → `Proxy(activeProfile)`; with no active profile →
  `Fail(NO_ACTIVE_PROFILE)`.
- App-default: feature on + no active profile → `Fail(NO_ACTIVE_PROFILE)`; else `Proxy(activeProfile)`.
- Target: `Direct` if feature off, target unavailable or toggle off; otherwise `Proxy`/`Fail`
  as above.
- WebView route (global-only): `Direct` when `pref_vpn_webview_tunneling` is off; otherwise the
  global app-default route (`resolveAppRoute`), ignoring the source id — including the fail-closed
  `NO_ACTIVE_PROFILE`. Per-source `DIRECT` never makes a WebView direct. App screens, login
  screens, the hidden Cloudflare challenge and extension-created WebViews all follow this one
  route.
- There is **no per-source profile override** and no `PROFILE_MISMATCH` auto-switching path;
  the only profile resolution is the single active profile (a mismatched `profileId` hint to
  `acquireTunnelLease` still fails closed).

**Seam API surface**: `scopeClient(builder, scope)`, `routingToken(scope)`, `sourceRoute(id)`,
`appRoute()`, `targetRoute(target)`, `acquireSessionLease(type, sourceId?)`,
`acquireKeepAliveLease(type, sourceId?)`, `isTunnelRouteRequiredForSource(id)`,
`isSystemVpnActive()`, `acquireWebViewSession(sourceId?)`, `webViewRoute(sourceId?)`,
`isWebRtcMitigationEnabled(sourceId?)`. `acquireWebViewSession` keeps `sourceId` only for
per-source WebRTC mitigation and request route tags; its session route and `WEBVIEW` lease are
global (app-default, source id null).

### 4.1 Extension HTTP clients (process-default `ProxySelector` + unique client selectors)

App-routed OkHttp clients are scoped through `KunNetworkRouting` (§4/§5). Keiyoushi extensions
also usually use the host-provided OkHttp client: an audit of the Keiyoushi extension repository
(1,842 modules) found `KeiSource` builds its source client as
`network.client.newBuilder()...configureClient()`, which `HttpSource.network.client` scopes through
an anonymous `NetworkHelper` with a lazy `KunRouteScope.Source { id }`; across the surveyed
extension Kotlin there were 0 direct `OkHttpClient`/`HttpURLConnection`/raw-socket clients except
**Cronet** (6 modules), raw SMB/CIFS TCP/445 (1 module, network share), ~279 WebView/Turnstile
modules (covered by the global WebView override, §2.1/§10) and 7 LAN custom-`Dns` modules. The
remaining gap is unscoped/legacy/sideloaded code that builds a bare `OkHttpClient()` or
`HttpURLConnection` and captures `ProxySelector.getDefault()` at construction. The GPL-free seam
`komikun.network.KunDefaultProxySelector`
(`core/common/src/main/kotlin/komikun/network/KunDefaultProxySelector.kt`, listed in
`scripts/verify-gpl-free.sh`) covers that gap as a compatibility net:

- **Cronet bypass fixed by unique client selector identity.** Extensions such as Keiyoushi's
  `CronetInterceptor` decide whether real Cronet is safe by comparing the call client with the
  app-default client (`client.proxySelector === app.proxySelector`, plus explicit
  `client.proxy`, `proxyAuthenticator !== Authenticator.NONE`, `authenticator !== Authenticator.NONE`)
  and otherwise fall back to OkHttp. A shared selector identity let a source client look equal to
  app-default and bypass the tunnel through Cronet. Every routed client now gets a fresh immutable
  `KunFixedRouteProxySelector` per `configureClient` call (§5.2): source vs app-default, each
  scope and every route/token rebuild differ; DIRECT also gets a unique delegating selector;
  `newBuilder()` copies the selector identity (so a derived source client keeps its own unique
  identity, distinct from app-default); `builder.proxy(null)` avoids OkHttp replacing the selector
  with the shared `NullProxySelector`. KeiSource's scoping checks are preserved (the
  `HttpSource`/`NetworkHelper.scopedClient` route and lazy `KunRouteScope.Source`); pinned by
  `CronetFallbackWiringTest`, `KunRoutedClientFactoryTest` and
  `KunFixedRouteProxySelectorTest`, and end-to-end by the instrumentation test
  `cronetGuardDerivedSourceClientTunnelsViaOkHttp` (which emulates the guard condition plus the
  real OkHttp proxy path; the real Cronet runtime is not loaded in the lab).
- **Contract.** `install(provider)` captures the previous default **once**, installs **one stable
  wrapper** object (repeated installs only replace the provider and never nest the wrapper) and
  keeps the previous default for delegation. `uninstall(expected)` clears the provider and
  restores the previous default **only when** the current default is still this wrapper and
  `expected` is the installed provider (a stale uninstall cannot drop a newer provider / a newer
  foreign default is never overwritten). `isInstalled()` reports installation.
  `systemProxySelector()` returns a live delegating selector that ignores the VPN wrapper (used by
  `KunFixedRouteProxySelector.direct()` for app-owned DIRECT clients, by DoH child clients and by
  `WebViewProxy.hasSystemProxy`); `selectSystemProxies(uri)` returns what the underlying system
  selector would select (NO_PROXY when none/nothing) — both delegate live to the captured previous
  default, never a snapshot.
- **`select(uri)` semantics.** `http`/`https` only (other schemes delegate unchanged); a null URI
  throws `IllegalArgumentException`. The provider returns one of `KunDefaultProxyDecision`:
  `DelegateSystem` → delegate to the previous selector (NO_PROXY when none or it returns nothing);
  `Proxy(host, port)` → exactly one loopback HTTP proxy (only `127.0.0.1` and a valid port are
  accepted, and the address is built from a loopback literal — never a DNS lookup); `Fail` →
  exactly one **dead** loopback HTTP proxy `127.0.0.1:1` — never empty, null or a NO_PROXY
  fallback. A provider exception also fails closed to the dead proxy. `connectFailed` is forwarded
  to the previous selector only for system-delegated results (our relay/dead port never reaches
  the platform). No I/O, DNS or locking happens in `select`; the provider reads one volatile atomic
  snapshot.
- **`DefaultProxyRoutePolicy` (pure).** An unscoped client has no source identity, so it follows
  the **AppDefault** route: feature off or `Direct`/local destination → `DelegateSystem`; armed
  with no active profile or a `Fail` route → `Fail`; `Proxy` requires feature on + non-blank active
  profile + tunnel **UP** for that active profile + a bound relay endpoint, else `Fail`. Loopback
  hosts, local-network literals and `.local`/`localhost` hostnames are delegated to the system
  selector **without DNS** (reusing `LocalNetworkPolicy.classifyHost`). Nothing in the policy
  starts the tunnel, so while armed-not-ready selector-routed extension traffic fails closed and
  never triggers a start/on-demand.
- **`ExtensionProxyRelayManager` / `ExtensionProxyWiring`.** The feature keeps a **separate**
  `LoopbackHttpRelay` instance for extension clients (owned by `VpnHost`, independent of the
  WebView relay and its `ProxyController` override, same live tunnel endpoint provider,
  `threadNamePrefix = komikun-extension-relay`). `ExtensionProxyRelayManager` owns its lifecycle
  and publishes one atomic `ExtensionProxySnapshot` (`generation`, `featureEnabled`,
  `activeProfileId`, `tunnelUpForActiveProfile`, `relayEndpoint`): eager start only when feature
  enabled + active profile + tunnel UP for that profile; leaving ready (tunnel stop/fail/leave-UP,
  feature disable, no active profile, profile change) publishes the next delegated/fail-closed
  snapshot **before** stopping the relay (no new selector decision can see an endpoint whose
  listener is going away); a bind failure keeps the relay stopped and publishes no endpoint (dead
  fail-closed proxy). The manager never starts/stops/leases the tunnel (the relay alone does not
  keep it alive; idle close is unaffected) and closes active connections when it stops. `VpnHost`
  wires the snapshot from `enabled` + `activeProfileId` + manager state via `ExtensionProxyWiring`
  while routing is installed and the host is not closed; `uninstallRouting` deactivates the relay.
- **Relay behaviour and exposure.** The extension relay is the same `LoopbackHttpRelay` (see
  §10): loopback-only, unauthenticated to local callers, strips caller
  `Proxy-Authorization`/`Proxy-Connection`/hop-by-hop `Connection`/`Keep-Alive`, injects WG Tunnel
  Basic auth, forces `Connection: close` for one upstream request per plain connection, fails closed
  502. Because the selector needs a live relay for the **whole tunnel-ready period**, the
  unauthenticated loopback listener is exposed from tunnel UP until the tunnel stops, the feature
  is disabled or the profile changes — **not** limited to an open WebView (see §17).
- **Limits (not covered by the selector).** Explicit `.proxy(...)` / `.proxySelector(...)`,
  raw sockets (including raw SMB/CIFS TCP/445, e.g. the Keiyoushi network-share module),
  native libraries/bundled HTTP stacks, clients constructed before the wrapper install, extension
  WebViews (covered by the global WebView override instead, with no gate/session/lease/mitigation)
  and external intents; per-source `DIRECT` cannot be inferred for unscoped clients; pooled
  connections or cached bodies opened before enabling keep their old path until the pool/client
  rotates; arbitrary extension `HttpURLConnection` code may call the selector differently. Custom
  `Dns` settings inside extensions do not apply to proxied traffic (the HTTP proxy/CONNECT
  resolves hostnames inside the tunnel/relay, so a LAN/private hostname needs a source `DIRECT`
  route or a public host; `DefaultProxyRoutePolicy` still delegates literal loopback/local
  destinations to the system selector without DNS). Google Drive is explicitly direct
  (`NetHttpTransport.Builder().setProxy(Proxy.NO_PROXY)`), and `Proxy.NO_PROXY` itself bypasses the
  OS proxy too.
- **App-owned clients.** `KunRoutedClientFactory` DIRECT installs a fresh
  `KunFixedRouteProxySelector.direct()` that delegates live to the underlying system selector
  (`builder.proxy(null)`, then selector; not `Proxy.NO_PROXY`) and resets a previously bound
  authenticator, so app-owned direct clients keep real system/corporate proxy behaviour while
  opting out of the VPN wrapper. `NetworkEgressWiringTest` pins the single
  `ProxySelector.setDefault` site and that no bare production `OkHttpClient()` exists outside the
  audited seams.

## 5. Client / proxy model

### 5.1 Fixed loopback endpoints and ports

`ProxyEndpointStore` owns one `ProxyEndpoint(httpHost=127.0.0.1, httpPort, username, password,
portGeneration, credentialGeneration)`:

- Allocated lazily on first proxy-class client configuration (`ensureEndpoint()` in
  `VpnHost.configureClient`); the single HTTP port is loopback-literal, in `1024..65535`.
  The default allocator binds one probe `ServerSocket` on `127.0.0.1` (OS-assigned free port),
  closes it, validates the range, and retries up to `PORT_ALLOCATION_ATTEMPTS` times; exhaustion
  throws `PROXY_PORT_UNAVAILABLE`. Violations throw `PROXY_ENDPOINT_INVALID`.
- Credentials are 32 random chars from `[A-Za-z0-9_-]` (`SecureRandom`), minimum 16. They are
  secrets: never logged, persisted, or included in exception messages/`toString`.
- `portGeneration` bumps on first allocation and on every `rotatePorts()`; `credentialGeneration`
  bumps on every `rotateCredentials()`. Both start at 1.
- **Fixed per-process port**: the tunnel start calls `rotateCredentials()` (the port and
  `portGeneration` stay stable); retries on bind/probe conflict call `rotatePorts()` (port and
  credentials change). A port generation change regenerates clients and sources; a credential
  rotation does not.
- The WebView relay binds its own ephemeral loopback relay port separately (not stored here) and
  resolves the tunnel `ProxyEndpoint` per connection/request, so credential rotation works
  without restarting the relay. In global WebView mode it binds one stable port once and stays
  bound for the whole enabled period; deactivation stops it.

### 5.2 Fixed route selector per client generation (no live mutable ProxySelector for app clients)

`KunRoutedClientFactory.configureClient(builder, scope, gateway, endpoint, liveAuthenticator,
onPoolCreated, route: KunRouteInfo? = null, tokenAtConfig: Long? = null)` is the only
PROXY/DIRECT transport split:

- Removes any previously attached routing interceptor (idempotent reconfiguration), then attaches
  exactly one at application-interceptor index 0.
- `VpnHost.configureClient` takes one consistent route/endpoint/token snapshot with
  `ClientRouteSnapshotPolicy.take` (bounded `MAX_ATTEMPTS = 4` reads; retries when route or
  endpoint port generation moves; credential rotation on the same ports does not destabilize it)
  and passes `route`/`tokenAtConfig`; the factory then uses that snapshot for transport/proxy
  binding and initial token instead of re-reading the gateway for them (defaults fall back to the
  gateway when omitted; the attached interceptor still consults the gateway per request). An
  unsettled snapshot is a fail-closed `FAIL(ROUTE_CHANGED)` with `UNSTABLE_TOKEN`
  (`Long.MAX_VALUE`).
- **Unique fixed route selector per client generation.** Every `configureClient` call clears any
  explicit OkHttp proxy (`builder.proxy(null)`) and installs a **new immutable**
  `KunFixedRouteProxySelector` — never a shared or live selector, and never an explicit `Proxy`
  (setting an explicit proxy makes OkHttp replace the selector with the shared
  `NullProxySelector`, which would defeat the distinct identity). The selector fixes the route
  decision for its lifetime:
  - **DIRECT**: `KunFixedRouteProxySelector.direct()` delegates live to the underlying system
    selector (`KunDefaultProxySelector.systemProxySelector()` — real system/corporate proxy
    behaviour while opting out of the VPN wrapper; not `Proxy.NO_PROXY`), forwarding
    `connectFailed`; `KunRoutedClientFactory` sets `builder.proxyAuthenticator(Authenticator.NONE)`,
    a fresh `ConnectionPool`, preserves the caller cache; interceptor
    `KunDirectRouteGuardInterceptor` (token check, route check, lazy source-id tag, direct-call
    tracking).
  - **PROXY / FAIL**: `KunFixedRouteProxySelector.fixedHttpProxy(endpoint.httpHost,
    endpoint.httpPort)` selects exactly one fixed loopback HTTP proxy, or `dead()` selects the
    dead loopback placeholder `127.0.0.1:1` for `FAIL` (and for an invalid/absent endpoint); an
    invalid/proxy-without-endpoint normalizes to `FAIL(PROXY_PORT_UNAVAILABLE)` in both factory and
    interceptor, never a direct fallback. `builder.proxyAuthenticator(liveAuthenticator)`, fresh
    `ConnectionPool`, `builder.cache(null)`, interceptor `KunTunnelLeaseInterceptor`.
  - **Distinct identities.** Every call returns a fresh object, so source vs app-default, two
    scopes, and rebuilds on a routing-token/route change all differ; a `newBuilder()` copy keeps
    the same selector object. This is what makes extension Cronet guards compare unequal to the
    app-default client and fall back to OkHttp on every route (§4.1).
- App-owned routed clients never use a live `ProxySelector`: the only production
  `ProxySelector.setDefault` site is the GPL-free `KunDefaultProxySelector.kt` seam (for remaining
  unscoped extension clients, §4.1); `bindProcessToNetwork`, `VpnService`, `allowBypass`, TUN, and
  per-call `Chain.withConnectionPool` remain forbidden. The allowed single
  `ProxySelector.setDefault` site and the forbidden list are pinned by
  `NetworkEgressWiringTest`. `NetworkHelperDohProxyTest` asserts the DoH bootstrap child client
  uses the system-selector view and never captures the VPN wrapper, and that each configured
  client carries the factory's fresh unique selector (never an explicit proxy, never the wrapper,
  never a shared `systemProxySelector()` object).

### 5.3 Shared live authenticator (credential rotation without client rebuild)

One `LoopbackProxyAuthenticator` per `VpnHost`, handed to every tunnel-bound client builder. It
reads the current endpoint on every `407` challenge:

- Answers only a `407` on `Proxy.Type.HTTP` whose host/port matches the **current** endpoint
  (loopback literals; IPv6 expanded-form compare is numeric-only, never DNS).
- Recomputes `Basic` from the live credentials; if the failed request already carried a
  `Proxy-Authorization` that differs from the expected header (stale/foreign credentials), it
  returns `null` (no replay, no loop). Caps prior attempts at `MAX_PRIOR_ATTEMPTS = 2`.
- `toString`/messages never contain credentials or header values.
- Because the authenticator tracks the live endpoint, a profile switch/credential rotation needs
  no client or source rebuild; the `ConnectionPool` is still evicted and in-flight tunnel calls
  aborted by the manager/host generation hooks.

### 5.4 Routing tokens, stale-client guard and route tags

- `RoutingTokenPolicy.token(action, portGeneration)`: `DIRECT` → 0; `PROXY`/`FAIL` →
  `portGeneration * 2 + 1` (non-zero); no endpoint → `FAILED_ENDPOINT_TOKEN (Long.MIN_VALUE)`.
  The token depends **only** on the port generation (not credentials/profile), so profile
  switches keep existing clients valid; port rotation or route-class change moves it.
- `KunTunnelLeaseInterceptor` checks, in order: token match (`ROUTE_CHANGED`), `FAIL` route code,
  forced missing-endpoint failure, route moved off PROXY (`ROUTE_CHANGED`), request route tag
  (lazy `Source` id; a throwing resolver fails `ROUTE_CHANGED`), main thread (`MAIN_THREAD_BLOCKED`),
  bounded `acquireLease` (`runBlocking` + `withTimeoutOrNull(35_000)`, timeout →
  `ENGINE_START_TIMEOUT`, `VpnException` → `KunRouteException`), tracked handle registration
  (retire cancels the in-flight call; already-dead generation releases the lease and fails). It
  attaches `KunRequestRouteTag(action, sourceId?, target?)` to the forwarded request for hidden
  WebView/Cloudflare helpers.
- Response handling: `101` releases the request lease once and keeps the tracked handle
  registered for the lifetime of the upgraded stream by wrapping `response.socket` in a
  delegating `ReleaseOnDoneSocket` that releases the handle exactly once at source EOF, source/sink
  close, error or cancel (so a tunnel retire still cancels an in-flight upgraded call, and
  repeated upgrades never accumulate handles); zero-length body releases immediately; otherwise a
  once-only response-body wrapper releases the lease + handle at EOF/error/close.
- `KunDirectRouteGuardInterceptor` mirrors the token/route checks for direct clients, tags
  requests, and registers the call through `trackDirectCall` (a policy change cancels it).
- `KunScopedClientCache` rebuilds a cached client whenever `routingToken(scope)` changes (or
  `invalidate()`); a stale client fails closed until the next `get()` rebuilds.

### 5.5 Host generations and pool eviction

- `notifyRoutingPolicyChanged(affectsSources)` (master switch, source mode, target toggle,
  WebView tunneling): bumps `routeGeneration`, optionally `sourceRouteGeneration`, cancels all
  tracked direct calls, evicts direct and tunnel pools.
- Endpoint `portGeneration` change: bumps both generations, evicts tunnel pools only.
- A new live tunnel generation (UP/STARTING/DRAINING) or leaving live: evicts tunnel pools only;
  no source regeneration, no direct-call cancellation, no generation bump.
- `VpnHost` keeps created direct/tunnel `ConnectionPool`s in a `WeakConnectionPoolRegistry`
  (one per action; weak references, every access pruned/serialized under one lock, eviction
  snapshots live pools under the lock and calls `evictAll()` outside it) — avoiding both pinning
  old pools and the GC race in a `WeakHashMap`-backed collection's iterator (see §16.1).

## 6. Source regeneration and cached clients

`sourceRouteGeneration` is observed by `ExtensionManager.loadExtensions(forceReload = true)`:
it passes `alreadyLoaded = emptyMap()` to `ExtensionLoader`, re-instantiating every extension and
source, and bumps `loadedExtensionsRevision` when the resulting map did not change so
`AndroidSourceManager` (which collects `loadedExtensionsFlow`) still rebuilds fresh in-repo/
delegated sources. A source-mode change, master switch change or port rotation triggers this; a
profile switch or credential rotation does not.

| Cached consumer | Mechanism | When it rebuilds |
|-----------------|-----------|------------------|
| `NetworkHelper.client` | `KunScopedClientCache(AppDefault)` getter | token change (route/master/profile/port as above) |
| `NetworkHelper.scopedClient(scope, configure)` | fresh build + `scopeClient` last | caller decides |
| `NetworkHelper.targetClient(target)` | per-target `ConcurrentHashMap<KunRouteTarget, KunScopedClientCache>` | target token change |
| `HttpSource` source client | `Pair(token, client)` cache keyed by `routingToken(Source)` | token change |
| Trackers (`BaseTracker`/`ClientBoundApi`) | binds API to the `NetworkHelper.client` instance identity | client instance change |
| Paging sources (`MangaDexSimilar`, `Comick`, `Recommendation`) | `NetworkHelper.scopedClient`/client getter | per call/getter |
| `EHConfigurator` | `KunScopedClientCache(AppDefault)` | token change |
| `DiscordWebsocket` / `DiscordRPCService` | `KunScopedClientCache(Target(DISCORD_RPC))` / `targetClient` | target token change |
| `ExtensionInstaller` | `networkHelper.targetClient(EXTENSION_UPDATES)` getter | target token change |
| `OkHttpAudioHttp` (`:core:dictionary`) | `KunScopedClientCache(Target(DICTIONARY_AUDIO))` + dynamic `clientProvider` | target token change |
| `ModelDownloader` (`:core/ocr`) | `clientProvider = { networkHelper.targetClient(OCR_MODELS) }` | target token change |
| `SyncHttp` / `SyncYomiSyncService` / `WebDavSyncService` | `KunScopedClientCache`/token-keyed cache `Target(SYNC_YOMI/SYNC_WEBDAV)` | target token change |
| Coil (`App.kt` `ImageLoader`) | dynamic `Call.Factory { request -> networkHelper.value.client.newCall(request) }` | resolves current app-default client per request |
| `SyncYomiSyncService` / EH / paging / trackers | explicitly no `by lazy` capture of one client generation | — |

Leases: `Downloader` holds a `DOWNLOAD_BATCH` **keep-alive** lease for the batch (never starts the
tunnel, never throws, released on any completion/cancel/failure); `ReaderViewModel` holds a
`READER` **session** lease only while the current chapter is online (`pageLoader?.isLocal ==
false`, not downloaded/local) and the source route requires the tunnel (`isTunnelRouteRequiredForSource`),
with a lock + request generation so a chapter switch/teardown closes superseded leases; a failed
lease acquisition is swallowed so the reader never crashes (requests still fail closed).
`DiscordWebsocket` opens its socket only after `acquireSessionLease(WEBSOCKET)` and re-acquires
on reconnect; `VpnWebViewGate` holds `WEBVIEW` session leases for app WebViews only (extension
WebViews have no gate/session/lease and never start the tunnel; the global WebView relay is not
tied to any session lease).

## 7. HTTP proxy readiness, port rotation and runtime behavior

`WgTunnelRuntime` uses `com.wgtunnel.backend.Backend` (`TunnelBackend(appScope, applicationProvider,
networkMonitor)`) and `TunnelBackend`/`Tunnel` APIs, in `BackendMode.Proxy.Standard(config,
ProxyConfig(socks5 = null, http = ProxyConfig.Http(host = endpoint.httpHost,
port = endpoint.httpPort, username, password)))` — WG Tunnel exposes **only** an authenticated
loopback HTTP listener (no unauthenticated SOCKS listener). OkHttp uses it directly; tunneled
WebViews reach it through the app-owned `LoopbackHttpRelay` (§10).

Start sequence:

1. Resolve hostname peer endpoints (`ConfigProcessor.rewritePeerEndpoints` via `HostResolver` on
   IO, 10 s bound); rewrite to literal IPs so the engine needs no own bootstrap resolver.
   Resolution failure → `ENDPOINT_RESOLUTION_FAILED`; invalid/empty/junk results fail closed.
2. Attempt 1 rotates credentials; each retry rotates ports + credentials and stops the
   half-started tunnel first (`stopBackendBestEffort`, NonCancellable, 5 s bound). `MAX_START_ATTEMPTS
   = 3`.
3. `clearStaleTunnel()`: if `backend.status` already has `TUNNEL_ID = 1`, stop it; if still
   present throw retryable stale failure (`TUNNEL_ERROR` "A previous local proxy tunnel is still
   active"). `backend.start(tunnel, mode, tunnelDnsConfig)` exceptions (engine/FGS/security/
   IllegalState) are wrapped as secret-free `VpnRouteException(TUNNEL_ERROR)`.
   `BackendException.Socks5PortUnavailable`/`HttpPortUnavailable`/`ListenPortUnavailable`/
   `InternalError` are retryable port conflicts. If the active entry is missing or its
   `ProxyConfig` differs from ours (start no-op on an existing id), treat as port conflict,
   stop and retry with fresh ports.
4. `awaitReady()` polls `backend.status` until
   `TunnelReadinessPolicy.isReady(activeTunnels[1].transportState)` (only `Up.Healthy` counts;
   15 s deadline, 150 ms poll). `Up.HandshakeFailure` or missing entry fails `TUNNEL_ERROR`
   ("handshake failed" / "did not register"); timeout → `ENGINE_START_TIMEOUT`.
5. `awaitProbe(endpoint)` runs `HttpProxyProbe` on IO with a 5 s deadline (150 ms retry): first
   unauthenticated `GET http://probe.invalid/` must be `407` with `Proxy-Authenticate` offering
   `Basic`, then the same request with `Host: probe.invalid` + `Proxy-Authorization: Basic
   <user:pass>` must get any non-407 HTTP status. `AUTH_REJECTED`/`INVALID_ENDPOINT` fail
   immediately; otherwise retry until deadline. Failure is a retryable PROBE attempt
   (`PROXY_PROBE_FAILED` after attempts exhausted).
6. Only after ready + accepted probe is the generation marked ready (`readyGeneration`), with
   `TunnelReadinessPolicy.isReady` re-checked after the probe. The manager re-evaluates every
   control intent and authoritative state (user latch, feature enabled, active profile, system-VPN
   policy/environment, LNP permission, plus any intent recorded on the in-flight start) **under the
   same state lock as the UP publication**: a control intent recorded before that block wins and UP
   is never published; one recorded after it sees a live generation and retires it. A superseded
   start never publishes UP — it cancels the never-UP generation's handles, applies the intent's
   lease action (release-all for disconnect/feature-off/system-VPN/LNP; invalidate generation for
   profile/config change), stops the engine best-effort and settles to the intent's final state
   (the acquire/connect caller receives the fail-closed typed exception). A tunnel that died in
   between fails the start with `TUNNEL_ERROR`. A status observer reports an **unexpected** death
   (`TunnelReadinessPolicy.isReady` false: active entry missing or transport no longer `Up.Healthy`)
   to `onRuntimeLost(generation)` once per generation, never during our own `stopInProgress`; the
   manager moves to `ERROR` + backoff with no auto-restart.
7. Stop is idempotent and bounded (5 s `backend.stop(1)` under NonCancellable); `close()` cancels
   the observer, stops best-effort, and closes `AndroidNetworkMonitor`.

**Notification/FGS.** `WgApplicationProvider` implements WG Tunnel's
`AndroidApplicationProvider`: ids `VPN_NOTIFICATION_ID = 0x5610`, `PROXY_NOTIFICATION_ID =
0x5611`, channel `komikun_vpn`; it emits `persistentNotificationSignals` on each state update.
On API 35 the VPN id `0x5610` was observed; on the API 37 proxy run the FGS notification id was
`0x5611` (`22033`) on channel `komikun_vpn`.
Title/text come from `VpnNotificationStrings` (`AndroidVpnNotificationStrings`, `KUNMR` strings)
and never include failure details or config material; a Disconnect action targets
`VpnActionReceiver` (`exported=false`, action `komikun.vpn.action.DISCONNECT`) →
`VpnRuntimeHolder` → `VpnController.disconnect()`. The WG Tunnel AAR's `TunnelService`
(special-use foreground service) is the only service left in the merged manifest; its
`VpnService`/`VpnCompanionService` are removed with `tools:node="remove"` and no
`BIND_VPN_SERVICE`. `App.onCreate` (main process) builds the controller before any Injekt import
so `BackendRuntime` is initialized before a sticky `TunnelService` could run; secondary processes
(`:error_handler`) install no provider and are outside the routing caveat.

**Runtime-lost / failure types.** Start/stop errors map to `VpnFailure` codes:
`PROXY_PORT_UNAVAILABLE`, `PROXY_PROBE_FAILED`, `PROXY_ENDPOINT_INVALID`,
`ENDPOINT_RESOLUTION_FAILED`, `ENGINE_START_TIMEOUT`, `NETWORK_UNAVAILABLE`, `TUNNEL_ERROR`,
`TUNNEL_SWITCHING`, `SYSTEM_VPN_ACTIVE`, `LOCAL_NETWORK_PERMISSION_REQUIRED` (API 37 LNP; see
§9), etc. `LOCAL_NETWORK_PERMISSION_REQUIRED` is non-retryable and records `ERROR` without
charging backoff/circuit counters; loopback probe/proxy errors and public-endpoint failures stay
`PROXY_PROBE_FAILED`/`TUNNEL_ERROR`. `VpnTunnelManager` records `lastFailureCode/message` in state;
`VpnUiStrings` maps every `VpnFailure` to a localized string.

## 8. Lifecycle state machine, leases and manager

`VpnTunnelManager` serializes transitions with `transitionMutex` (waiters bounded at 30 s →
`TUNNEL_SWITCHING`) and guards state/fields with `stateLock` (fast, non-suspending).

**Control intents and supersession.** Every control operation (`disconnect`,
`onFeatureDisabled`, `onSystemVpnChanged(true)`, `onActiveProfileChanged`, `onProfileConfigChanged`,
`onNetworkChanged`, `refreshLocalNetworkPermission`, `close`) first writes its latch/preference
profile change and records a `SupersedeKind` intent against the in-flight start under
`stateLock` (`recordControlIntentLocked`, priority `NONE < CONFIG_CHANGED < PROFILE_CHANGED <
LOCAL_NETWORK_BLOCKED < SYSTEM_VPN_BLOCKED < FEATURE_DISABLED < SHUTDOWN < DISCONNECTED`; several
intents combine via `atLeast`), then cancels the start's `Job` outside the lock. The start is
tracked as `inFlightStart` once it is inside `runtime.start`; the `evaluateSupersedeLocked`
re-check combines the recorded intent with the authoritative state read under the lock and runs
again at settle/UP publication, so a cancelled start stops the engine and settles to the intent's
state instead of publishing UP (see §7 item 6). Control operations run under `runControlTransition`,
which takes the transition mutex with the same bounded wait but **never fails with
`TUNNEL_SWITCHING`**: because the intent is already recorded and the start cancelled, a
still-held mutex means that start will settle to the intended state; a control operation is never
dropped just because a non-cooperative start holds the mutex (request waiters still fail closed
with `TUNNEL_SWITCHING` on timeout). A start that has not yet published STARTING is recorded as
`preparingStart(profileId)` while `loadPreparedConfig` runs, so a profile switch arriving in that
window still knows it must restart the new profile once after the old start self-supersedes.

**Single live tunnel invariant.** `ensureTunnelUpLocked` first checks for a **stale live
generation** — a tunnel in a live phase (`STARTING`/`UP`/`DRAINING`) whose `activeProfileId`
differs from the current active profile (or the active profile is blank, e.g. a previous profile
switch whose control call could not run) — and fully retires it (handles, REQUEST leases, idle
timer, runtime, phase `DOWN` if latched else `IDLE`) before any join/start decision, so a new
generation can never start while a stale one is still live. A profile switch during that window is
coherent: `onActiveProfileChanged` detects `preparingStart` for the old profile, retires the old
generation when needed and starts the new profile once.

**Phases** (`TunnelPhase`): `IDLE`, `STARTING`, `UP`, `DRAINING`, `DOWN`, `ERROR`.

- `IDLE`: no tunnel; on-demand or explicit start may run.
- `STARTING`: start in flight; a concurrent acquire waits on the transition lock then joins the
  settled `UP` generation.
- `UP`: serving the proxy endpoints; `connectedAtMillis` set.
- `DRAINING`: stop in flight (idle close, disconnect, feature disable, profile switch, config or
  network change, system-VPN block policy, runtime loss).
- `DOWN`: stopped by an explicit user disconnect; latched (`USER_DISCONNECTED`) until explicit
  `connect()`.
- `ERROR`: last start/engine death failed; failure code/message recorded; backoff/circuit apply;
  no auto-restart.

`VpnTunnelState(phase, activeProfileId, profileName, generation, connectedAtMillis,
lastFailureCode, lastFailureMessage)`; `generation` starts at 0 and increments on every start;
every start/stop/handle/lease is bound to a generation. There is no `REVOKED` phase and no
system-VPN consent/confirm flow.

**Start gates** (all non-explicit/on-demand starts, in order): `isEnabled` (checked by callers;
manager's `acquireTunnelLease` throws `FEATURE_DISABLED`), `onDemand` (`ON_DEMAND_DISABLED`),
circuit breaker (≥ 3 consecutive failures → `CIRCUIT_OPEN`; only `connect()` resets), backoff
window (`BACKOFF`), system-VPN policy (`BLOCK_WHEN_VPN_ACTIVE` + active system VPN →
`SYSTEM_VPN_ACTIVE`; default `ALLOW_WITH_WARNING`), network availability (`NETWORK_UNAVAILABLE`).
The user-disconnect latch (`USER_DISCONNECTED`) is checked on every path including explicit
`connect()`? No: `connect()` clears the latch first. A missing active profile is
`NO_ACTIVE_PROFILE`; a non-blank profile hint differing from the active id is `PROFILE_MISMATCH`.
Config/profile load failures set `ERROR` with the config/profile code but do not increment the
backoff/circuit counters.

**Backoff/circuit**: `2 s × 2^(failures-1)` capped at 60 s; 3 consecutive failures open the
circuit; `connect()` resets both. Unexpected stops (`onRuntimeLost`) also bump the counters.

**Idle close**: when the last lease drops and the phase is `UP`, schedule close after
`max(idleTimeoutSeconds, minHoldSeconds)` (defaults 90 s / 15 s; ranges 15..3600 s and 0..300 s).
At expiry, re-check under the transition lock that the generation is still `UP` and lease count
is 0, transition `DRAINING`, cancel handles, stop runtime, set `IDLE` (no latch); a new acquire
cancels the pending timer; an explicit connect/join with zero leases reschedules rather than
leaving a stale timer. A fresh start with zero leases also schedules idle close.

**Leases** (`LeaseRegistry`, `LeaseKind`): `REQUEST` (generation-bound; `invalidateGeneration`
force-closes only REQUEST leases of a retired generation), `SESSION` (generation-independent;
survives profile/config switch; counted for idle; `DOWNLOAD_BATCH`/`READER`/`WEBVIEW`/`WEBSOCKET`/
`OTHER`), `KEEP_ALIVE` (never starts the tunnel; counts only when enabled and the source/app route
requires the proxy). `close()` is synchronous/idempotent; `releaseAll()` on explicit disconnect,
feature disable, runtime loss, system-VPN block retire, close. `LeaseRegistry` fires
`onCountChanged` only after releasing its lock (lock-order contract with the manager).

**Lifecycle operations**:

- `connect()`: clear latch + counters → `ensureTunnelUpLocked(explicit=true)` → UP (or join).
- `disconnect()`: set latch + record intent → `runControlTransition` retires to `DOWN`, release
  all leases, cancel handles, stop runtime.
- `onFeatureDisabled()`: record intent → retire to `IDLE`, release everything, clear failure;
  `onFeatureEnabled()` does nothing (no auto-start).
- `onActiveProfileChanged(old, new)`: reset counters; if live **or** a start is `preparingStart`
  for the old profile, retire (when live) to `IDLE` with `releaseAllLeases=false` (REQUEST
  invalidated; SESSION/KEEP_ALIVE survive) then start the new profile once when
  enabled/non-blank/not latched. A profile mismatch never auto-switches.
- `onProfileConfigChanged()` (DNS/MTU/DoH/profile re-import), `onNetworkChanged()` (hostname
  endpoint only via `EndpointNetworkRestartPolicy`): record `CONFIG_CHANGED`, then if the phase was
  live at request time (including a start the intent cancelled) reset counters, retire with
  REQUEST invalidation, and `restartSameProfileOnceLocked()` (same enabled/non-blank/not-latched
  guard). A failed restart stays `ERROR` + backoff, no loop.
- `onRuntimeLost(generation)`: only for the live generation; retire to `ERROR` (release all
  leases, cancel handles, stop best-effort), record failure; no auto-restart.
- `onSystemVpnChanged(true)`: under `BLOCK_WHEN_VPN_ACTIVE` record `SYSTEM_VPN_BLOCKED`; a live
  tunnel (or in-flight start) retires to `IDLE` with `SYSTEM_VPN_ACTIVE`, every lease released, no
  auto-restart.
- `refreshLocalNetworkPermission()`: re-evaluates LNP; records `LOCAL_NETWORK_BLOCKED` against a
  starting local-network attempt (cancelling it), retires a live local-network tunnel fail-closed
  to `ERROR` with `LOCAL_NETWORK_PERMISSION_REQUIRED` (handles cancelled, all leases released,
  runtime stopped, no direct fallback, no auto-restart), while a grant clears a prior
  permission-failure `ERROR` to `IDLE`/`lastFailureCode=null`; loopback/public tunnels and
  non-enforced API/target combinations are unaffected.
- `close()`: record `SHUTDOWN`; cancel timers/handles/leases, retire, stop runtime.

**Tracked handles**: `registerTrackedHandle(generation, cancel)` attaches a handle to a live
generation; retire cancels it exactly once; registration for a dead/non-live generation cancels
immediately; closing after retire is a no-op. The routing interceptors use it so a route
switch/config change aborts in-flight tunnel calls (and complete callers receive the typed
failure instead of a replay).

**No rollback/auto behavior**: no automatic rollback, profile switching, reconnect after
disconnect/process death, or sticky service restart. Process death loses state; the next launch
is `IDLE` and requires a user/on-demand start.

**System-VPN coexistence**: `AndroidVpnEnvironment` probes `ConnectivityManager` for any network
with `TRANSPORT_VPN` (active network + conservative `allNetworks`; no own-uid/package exception —
the proxy owns no network) and exposes `systemVpnActive: StateFlow<Boolean>` refreshed by the
default-network callback; `isSystemVpnActive()` re-probes on demand. `SystemVpnPolicy`:
`ALLOW_WITH_WARNING` (default; the proxy rides above the OS TUN, double tunneling possible) or
`BLOCK_WHEN_VPN_ACTIVE` (pure `RoutePolicy.resolveSystemVpnStart` gate + live-tunnel retire).
The settings UI warns when a system VPN is active.

## 9. DNS, endpoint bootstrap and network changes

**Tunnel DNS precedence** (`ConfigProcessor.buildPreparedTunnelSpec`, fail closed):

1. **Numeric override** (`pref_vpn_dns_override`): comma/whitespace-separated numeric IPv4/IPv6
   only; duplicates dropped keeping first; non-numeric token → `INVALID_DNS_OVERRIDE`. Effective
   interface DNS is the override list.
2. **App DoH provider** (`NetworkPreferences.dohProvider`, injected into `VpnTunnelManager` as
   `dohProviderId: () -> Int`): when it names a known `PREF_DOH_*` id, `DohProviderCatalog` maps
   it to `TunnelDnsConfig(defaultTransport="doh", upstream=[literal https://<bootstrap IP><path>
   ...], serverName=<provider host>, default fake DNS)`. Bootstrap IPs are hardcoded literals
   (IPv4 first, then bracketed IPv6); URLs are literal upstream addresses; TLS server name is the
   provider hostname. The config's profile DNS line is kept untouched because the engine replaces
   interface DNS with fake-DNS. **Limitations/tradeoffs**: profile search domains are **not**
   forwarded in DoH mode; **no DoQ**; unknown/stale provider id falls through to profile DNS (does
   not fail); an id is always a hardcoded catalog entry (no user URL input). **Behaviour verified
   from local artifacts (no production change needed):** WG Tunnel 1.14.9's `TunnelDnsConfig`
   `defaultTransport="doh"` dials through the gVisor netstack (`proxy.startProxy`'s netstack
   `DialContext` → `dunwrap.Setup` → `doh.Transport`'s `http.Transport.DialContext`), so the DoH
   dial is tunnel-routed rather than using the host stack; the engine's fake DNS uses
   `198.18.0.2`/`2001:db8::53`; literal upstream URLs avoid host DNS for the bootstrap; a latent
   wireproxy empty-interface-DNS system fallback is prevented because the fake DNS rewrite is
   always installed. Because the DoH dial is Go TLS inside the backend, it trusts the platform
   trust store rather than Android user CAs, so full app-DoH TLS resolution against a local lab CA
   may not be observable on device (see §16.1 and §16 item 1).
3. **Profile numeric `[Interface] DNS`**: numeric tokens are servers; hostname tokens are wg-quick
   search domains (warned `dns_hostname_as_search_domain:<token>` on import), preserved and
   comma-normalized in this mode. Hostname-only profile DNS never becomes a server.
4. **None → `NO_DNS`**: the tunnel refuses to start; never falls back to system DNS.

**Direct traffic** preserves the existing app OkHttp DoH configuration (`NetworkHelper`'s
`dohProvider` builder chain) and system DNS; the proxy route resolves names through the tunnel
engine, not the app's OkHttp DNS. For extension clients, a custom `Dns` configured on an OkHttp
client is **ignored** on a proxied route: the loopback HTTP proxy/CONNECT resolves the target
hostname inside the tunnel (or relay) instead. A LAN/private hostname therefore needs a source
`DIRECT` route (or a public host); literal loopback/local destinations still delegate to the
system selector without DNS in `DefaultProxyRoutePolicy`.

**Endpoint hostnames**: a peer `Endpoint` hostname is warned at import (`hostname_endpoint:<host>`)
and resolved on the **underlying/host network** before the engine starts (`HostResolver.DEFAULT`
= `InetAddress.getAllByName`, bounded 10 s on IO), rewritten to the first IPv4 (else first IPv6
bracketed) with ports/peer order preserved, so the userspace engine never needs its own system
bootstrap resolver. Empty/junk/throwing resolution → `ENDPOINT_RESOLUTION_FAILED` (resolver
exception never chained; message names the host only). Numeric endpoints are untouched and never
cause a restart on network change.

**Network-change restart**: `AndroidNetworkMonitor` feeds `networkState` snapshots keyed by
`System.identityHashCode(Network)` from the default-network callback; `VpnHost` debounces 1.5 s
after a key change and reloads the active prepared config; `EndpointNetworkRestartPolicy.shouldRestart`
(hostname endpoint + enabled + not latched + live phase) gates `manager.onNetworkChanged()`
(one retire + restart, REQUEST leases invalidated, SESSION/KEEP_ALIVE survive). Numeric endpoints
are a no-op. Because hostname bootstrap ran on the old network, this is the only safe way to
re-resolve under the new one.

### Local network access (API 37 LNP)

Android 17 (API 37) introduces **Local Network Protection (LNP)**: when an app targets API 37+,
its underlay accesses to local-network destinations are gated behind the runtime
`ACCESS_LOCAL_NETWORK` (`dangerous`, shown by the OS as the "Nearby devices" permission). The app
targets **SDK 37** (`AndroidConfig.TARGET_SDK = 37`) and explicitly declares
`ACCESS_LOCAL_NETWORK` in `app/src/main/AndroidManifest.xml` (the WG Tunnel AAR also merges it; the
app declares it explicitly so it owns the requirement). It does **not** declare
`USE_LOOPBACK_INTERFACE` — loopback is exempt and never gated, so the loopback proxy, relay and
probe never need it. Enforcement is decided by the pure `LocalNetworkPolicy.isEnforced(platformSdk,
targetSdk)`: it requires **both** `platformSdk >= 37` **and** `targetSdk >= 37`. On an older OS or
target the permission is never queried, `LocalNetworkPermissionState(enforced=false, granted=false)`
allows everything, and no prompt is possible.

**Pure policy (`LocalNetworkPolicy`, `LocalNetworkPermissionState`, `LocalNetworkAccess`).**
`classifyHost` never performs DNS:

- **Loopback (exempt, checked first; `NOT_REQUIRED`):** IPv4 `127.0.0.0/8`, IPv6 `::1`, IPv4-mapped
  loopback (`::ffff:127.0.0.0/104`), and hostnames `localhost` / `*.localhost` (case-insensitive,
  optional trailing dot). Loopback proxy/relay/probe endpoints are never gated.
- **Public literals (`NOT_REQUIRED`):** global unicast IPv4/IPv6 (e.g. IPv6 not in the local
  prefixes below) and public endpoints such as `192.0.2.1` never require permission — an ungranted
  attempt simply reaches the engine and fails normally (`TUNNEL_ERROR` handshake timeout on the
  device test), not as a permission failure.
- **Local literals (`PERMISSION_REQUIRED` when enforced and ungranted):** RFC1918 `10/8`,
  `172.16/12`, `192.168/16`; link-local `169.254/16`; CGNAT `100.64/10`; multicast `224/4`;
  broadcast `255.255.255.255`; unspecified `0.0.0.0`/`::` (conservatively local); IPv6 link-local
  `fe80::/10`, ULA `fc00::/7`, multicast `ff00::/8`; IPv4-mapped IPv6 `::ffff:a.b.c.d` classified
  by the mapped IPv4 rules.
- **`.local` mDNS hostnames (`LOCAL_SUFFIX_HOSTNAME`):** require permission **before any resolver
  call** (pre-resolution gate; no DNS query is issued while ungranted).
- **Malformed/ambiguous literals:** malformed IP-like input (unbalanced/empty brackets, invalid
  characters, wrong group count, out-of-range octets) never throws and never parses as a public or
  loopback literal — it falls through to the deferred hostname path. An ambiguous leading-zero
  dotted-quad (`012.0.0.1`) is conservatively `LOCAL_LITERAL` (requires permission when enforced),
  so an octal-reading resolver cannot bypass LNP as a public or loopback host.
- **Other hostnames (`HOSTNAME`):** resolution is deferred; a normal hostname requires permission
  only when a resolved address is a local literal (post-resolution classification). A resolved
  public literal does not.

`decide(requiresLocalNetwork, permission)` returns `NOT_REQUIRED` (no local endpoint), `ALLOWED`
(not enforced or explicitly granted), or `PERMISSION_REQUIRED`; `isBlocked` is true exactly for
`PERMISSION_REQUIRED`. The shared static message is
`LocalNetworkPolicy.PERMISSION_REQUIRED_MESSAGE` = "Local network permission is required to reach
this VPN peer endpoint" — no endpoint host/address, credential or profile material.

**Pure runtime failure mapping (`LocalNetworkRuntimePolicy`).** A separate pure
(no-Android-imports) object maps runtime failures for the tunnel engine and manager, unit-tested
by `LocalNetworkRuntimePolicyTest`: `resolverPermissionFailure` (loopback checked first; local
literal/`.local`/local-resolved or permission-like `SecurityException`/named-cause failure on a
non-loopback host maps when enforced and ungranted; a generic failure on a public/deferred
hostname stays a normal resolution failure), `backendStartPermissionFailure`,
`attemptFailurePermissionRequired` (probe failures are never mapped, so loopback
proxy/relay/probe failures keep their existing path), `awaitReadyPermissionFailure`
(handshake/readiness/timeout), `runtimeLossPermissionFailure`, `isPermissionLike` (bounded cause
chain) and `isRetryableStartFailure`. Every mapping fires only for a local-network target when LNP
is enforced without the grant.

**Android probe and environment.** `AndroidLocalNetworkPermission` reads `Build.VERSION.SDK_INT`
and `applicationInfo.targetSdkVersion`, returns `enforced=false` (never querying) when
`isEnforced` is false, and otherwise checks `ContextCompat.checkSelfPermission(context,
Manifest.permission.ACCESS_LOCAL_NETWORK)`; a probe exception fails closed (`granted=false`).
`AndroidVpnEnvironment.localNetworkPermissionState()` delegates to it; `VpnEnvironment`'s default
is `enforced=false, granted=false`, so tests/older targets are never gated.

**Gate order.** `VpnTunnelManager` checks a prepared endpoint **after** `loadPreparedConfig` and
**before** `STARTING`/`runtime.start`: a pre-start local literal or `.local` endpoint with LNP
enforced and missing permission records `ERROR` + `lastFailureCode=LOCAL_NETWORK_PERMISSION_REQUIRED`
(the same static message) and throws typed `VpnRouteException(LOCAL_NETWORK_PERMISSION_REQUIRED)`
without starting the engine or charging backoff/circuit counters. Inside `WgTunnelRuntime.start`:
the `.local` pre-resolution gate runs before `hostResolver` (no resolver call/query);
`resolvePeerEndpoints` then classifies the resolved result (post-resolution local literal) before
any start attempt; backend-start, handshake, readiness-timeout and runtime-loss failures for a
local-required target while permission is missing/revoked map to the typed non-retryable
`VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED` (resolver permission-like failures on non-loopback
hosts map similarly; loopback targets stay unchanged; loopback proxy-probe errors are never mapped).
`VpnTunnelManager.recordStartFailure` records this code as `ERROR`/`lastFailureCode` **without**
incrementing backoff/circuit counters, so granting the permission permits an immediate retry
(and never opens the circuit against the retry). A runtime loss on a local tunnel with LNP enforced
and missing permission retires to `ERROR`/`LOCAL_NETWORK_PERMISSION_REQUIRED` (handles cancelled,
leases released, runtime stopped, no direct fallback, no auto-restart, no backoff charge).

**Background/on-demand never prompts.** A background or on-demand start (`acquireSessionLease`,
OkHttp request, on-demand connect) fails closed with the typed
`KunRouteException`/`VpnRouteException(LOCAL_NETWORK_PERMISSION_REQUIRED)` and **never** shows an
OS permission dialog. The only prompt is user-initiated in `SettingsVpnScreen` through
`rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission())` for
`Manifest.permission.ACCESS_LOCAL_NETWORK`: a user Connect that hits the typed failure or the
Request/`Request permission` action launches it. The pending Connect flag is `rememberSaveable`
(survives rotation while the dialog is open); a grant replays the pending Connect exactly once
(`connectNow(allowPermissionRequest = false)`), so a still-failing replay does not re-prompt and
keeps the localized failure plus the Settings link visible; a denial clears the pending retry and
shows the localized permission failure; a `LaunchedEffect` never auto-launches it.

**Refresh/revocation.** `VpnTunnelManager.refreshLocalNetworkPermission()` (exposed by `VpnHost`
and `VpnController.refreshLocalNetworkPermission()` on IO + NonCancellable, no prompt) re-evaluates
LNP: a live local-network tunnel whose permission was revoked retires fail-closed to
`ERROR`/`LOCAL_NETWORK_PERMISSION_REQUIRED` (message exact; tracked handles cancelled; every lease
released; runtime stopped; relay/session invalid; no direct fallback; no auto-restart), while a
grant clears a prior permission-failure `ERROR` to `IDLE` with `lastFailureCode=null` so the next
connect/request can retry immediately. Loopback/public tunnels and API/target < 37 are unaffected.
The controller wraps the refresh best-effort and swallows `VpnException`/other failures without
logging or surfacing raw text; `SettingsVpnScreen` calls it on `onResume` (returning from OS
Settings) and in the permission launcher callback under `runCatching` and still re-reads
`localNetworkPermissionState()`, so a refused transition (`TUNNEL_SWITCHING`) on a long tunnel
transition never crashes Compose.

**UI.** The `SettingsVpnScreen` local-network access `PreferenceGroup` is **always visible, even
while the VPN master switch is off** — the permission is app-wide (LAN tunnel endpoints plus direct
LAN source URLs), so a default-off VPN still has an in-app grant path — and sits separate from the
feature-gated network group. It shows a local-network access status `TextPreference` whose `title`
is "not required on this Android version or target", "Granted", or "Not granted - required for
local-network endpoints and direct LAN source URLs" (no subtitle); separate informational summary
and background-hint rows; and while enforced + not granted a `Request permission` action and an
`Open app settings` action
(`ACTION_APPLICATION_DETAILS_SETTINGS` with the package URI). The summary states that the
permission is app-wide (LAN tunnel endpoints plus direct LAN source URLs), loopback/public
endpoints never need it, and background/on-demand starts fail closed without prompting. All
strings are `KUNMR` in `i18n-kun` base + ja/ko/zh-rCN/zh-rTW:
`vpn_failure_local_network_permission_required`, `vpn_local_network_permission_title`, `_summary`,
`_granted`, `_not_granted`, `_not_required`, `_grant`, `_open_settings`, `_background_hint`.
`VpnUiStrings` maps the new failure code exhaustively to localized text (never raw exception text).

**Play Console declaration.** Apps targeting API 37+ that use `ACCESS_LOCAL_NETWORK` must complete
the Play Console **Local Network declaration** (deadline **August 2027**). This is an
out-of-repository console action for the release owner; it is not enforced by code or tests here.

## 10. WebView (Option C): loopback HTTP relay override

- **Stock WebView + AndroidX WebKit `PROXY_OVERRIDE`, globally routed.** While the feature is
  enabled **and** global `pref_vpn_webview_tunneling` is on, **all** WebViews in the process —
  app screens, login screens, hidden Cloudflare challenge and extension-created unmanaged
  WebViews — follow the one global AppDefault route through the app-owned loopback HTTP relay
  (`LoopbackHttpRelay`, `komikun.vpn.relay`), which forwards to WG Tunnel's authenticated HTTP
  listener. Per-source `DIRECT` is OkHttp/source-only for WebViews. The process-wide override is
  installed once for the whole enabled period (after a successful apply), pointing at one stable
  ephemeral loopback port; the relay stays bound and fails closed HTTP 502 while the tunnel is
  DOWN/STARTING/DRAINING/ERROR, has no active profile/DNS, is LNP-blocked, has not started on
  demand or after manual disconnect. It never falls back direct, never calls `addDirect()`, never
  clears between tunnel states and never changes port between states. Startup restore runs from
  `VpnHost.installRouting()`; `VpnController.setEnabled` and the suspend `setWebViewTunneling`
  await `syncWebViewGlobalMode()`; disable/global-off confirms the override clear before returning
  and stops the relay. Cold-start async apply may race unmanaged extension WebViews (documented in
  the settings copy); app-gated WebViews wait for a confirmed override. A `FAILED` activation is
  retried by `WebViewGlobalModeRetryPolicy` (bounded backoff 2 s→30 s, max 6 attempts; triggers
  startup, routing-policy changes, live tunnel transitions and app refresh; cancelled when
  active/disabled/closed; only re-applies relay/override, never starts the tunnel). When global
  mode is off (feature off or WebView tunneling off), WebViews are direct and the legacy upstream
  direct path applies. **Only `KunWebViewProxyController.kt`** (`core/common`, GPL-free) touches
  `ProxyController`; both owners — upstream `WebViewProxy` (the direct-flow Cloudflare
  address-alignment proxy, acquired only while the VPN WebView session is direct) and
  `AndroidWebViewProxyDriver` (the VPN relay) — go through the shared serialized
  `KunWebViewProxyCoordinator` (pinned by `NetworkEgressWiringTest`).
  - **Coordinator (`KunWebViewProxyCoordinator`).** One serialized operation queue: at most one
    platform set/clear is in flight and the next starts only after the previous callback or
    timeout, so a pending direct clear always finishes before a VPN apply. Owners are prioritized
    (`VPN_RELAY` > `DIRECT_ALIGNMENT` > clear): while the VPN owner has a desired override, a direct
    clear is dropped (never issued) and a direct apply is deferred until the VPN releases, so a
    direct WebView can never replace/clear the VPN relay override and a deferred direct apply
    resumes after VPN release. Callbacks carry per-operation tokens (late callbacks from a
    timed-out/cancelled op are ignored). Platform failure/timeout marks the applied state `UNKNOWN`
    (fail-closed: direct is never assumed safe), fails all waiting requests, does not auto-retry
    the same target, drops that owner's desired state, and falls back to issuing `CLEAR` (so a
    failed apply cannot wedge a later clear/apply; a failed direct apply also recovers this way).
    `isOwnerActive(owner)` reports whether the owner's current desired override is what the
    platform actually has applied.
  - `isSupported()` = `WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)`; any
    exception returns false.
  - `AndroidWebViewProxyDriver.setProxy(host, port)` validates loopback literal/port range,
    brackets IPv6, builds
    `ProxyConfig.Builder().addProxyRule("http://<host>:<port>").removeImplicitRules().build()`
    (no `addDirect()`), and requests `KunWebViewProxyController.requestSet(VPN_RELAY, config, …)`;
    `clearProxy()` requests `requestClear(VPN_RELAY, …)`. Requests are bounded by a 5 s timeout
    (`withTimeoutOrNull`, failures throw `WebViewProxyDriverException`). `isProxyActive(host,
    port)` verifies the driver's last set **and** `isOwnerActive(VPN_RELAY)` so the manager
    verifies/re-applies instead of trusting a cached boolean. A device whose WebView rejects
    `http://` throws and the manager fails closed (`WEBVIEW_PROXY_FAILED`).
  - `WebViewProxy.hasSystemProxy()` consults `KunDefaultProxySelector.selectSystemProxies(URI(
    "https://example.com"))` (underlying system selector, ignoring the VPN wrapper) in addition
    to `ConnectivityManager`'s network proxy, so a tunneled VPN relay is not mistaken for a system
    proxy.
- **`LoopbackHttpRelay`** (app-owned, pure JVM):
  - Binds **only** `127.0.0.1` on an OS-assigned ephemeral port (`start()` idempotent) through a
    blocking `ServerSocketChannel` (closing it wakes a blocked `accept()` immediately and, when no
    accept is in flight, closes the listening fd synchronously; when an `accept()` is blocked the
    JDK defers the fd close until that accept returns). `stop()` is idempotent: it closes the
    channel and every active client/upstream socket and waits **bounded** (500 ms) for an
    in-flight `accept()` to finish and the listener to be really closed; it never waits on a
    stalled accept loop that has not entered `accept()` or on the bounded worker/splice pools, so
    it is safe under a caller lock or on the main thread.
    Connection and splice pools are separately bounded (excess connections rejected fail-closed).
    The accepted socket's blocking streams are **direct `SocketChannel` read/write streams** —
    deliberately not `SocketAdaptor`/`Channels` streams, whose shared `blockingLock` deadlocks a
    concurrent bidirectional splice; deadlines are enforced by a per-session scheduler/watchdog
    that shuts down the channel input side.
  - Accepts unauthenticated WebView proxy requests, strips caller `Proxy-Authorization`,
    `Proxy-Connection` and hop-by-hop `Connection`/`Keep-Alive`, and injects `Basic` auth for the
    current tunnel HTTP listener (resolved per connection/request so credential rotation needs no
    relay restart). Never logs or stringifies credentials.
  - Forwards `CONNECT` (IPv4, bracketed IPv6, hostnames; buffered bytes; bidirectional splice with
    half-close) and plain absolute-form HTTP (streaming Content-Length/chunked/EOF bodies, forced
    `Connection: close` so one request per connection gets fresh credentials, preserves
    Upgrade/101/WebSocket splice, no full buffering). The **whole request head** shares one total
    deadline (a slow-trickling local socket cannot pin a worker slot); request bodies have an idle
    timeout; a **full-duplex splice idle watchdog** closes both sockets when neither direction
    makes progress for `streamIdleTimeoutMillis` (a blocked write or a non-reading client cannot
    pin a slot either), upstream EOF closes both sides promptly (signalling the client first),
    and client EOF preserves the half-close; header line/block sizes are bounded, connection/splice
    pools are capped and excess connections are rejected fail-closed. Residual local DoS within
    the caps/timeouts remains possible.
  - Fails closed — 400 for a malformed request, 502 to the client, no direct connection — when no
    endpoint or tunnel is available or the upstream connect fails.
  - **Localhost exposure (global mode):** the WebView relay is an unauthenticated loopback
    listener for the **whole enabled period** after the applied override, not only while an app
    WebView session is open (it accepts arbitrary local proxy requests and injects tunnel auth).
    It stays bound while the tunnel is down/starting/draining/error/no profile/no DNS/LNP-blocked/
    on-demand-not-started/disconnect, failing closed 502; it is stopped only when global WebView
    mode is deactivated (feature off or WebView tunneling off, after the override clear is
    confirmed) and on host close. During that entire exposure window any other app with network
    permission can reach the relay and proxy through the tunnel; the WG Tunnel HTTP listener itself
    still requires the rotating credentials. The separate **extension relay** is exposed for the
    whole tunnel-ready period (§4.1/§17).
- **`WebViewProxySessionManager`**:
  - **Global mode.** `setGlobalMode(active)` activates/deactivates global WebView routing:
    activation binds the relay on one stable ephemeral loopback port and applies/verifies the
    process-wide override (`driver.isProxyActive`), returning only after it settles (or recording
    `FAILED` + an uncertain override state on unsupported/apply failure); it never requires the
    tunnel to be UP (the bound relay fails closed 502). Deactivation confirms the override clear
    before returning and stops the relay; a failed/unsupported clear leaves `globalState = FAILED`
    and direct sessions blocked until a later confirmed clear. `globalModeStatus`
    (`INACTIVE`/`ACTIVE`/`FAILED`) drives the host's bounded retry and is never `ACTIVE` without an
    applied override and a bound relay.
  - **App sessions.** `acquire(sourceId)` serializes driver/global-mode operations under
    `operationLock`. A PROXY session requires driver support, waits a bounded 2000 ms for direct
    sessions only across the global transition, acquires a `WEBVIEW` session lease first (any
    failure releases it), re-checks the route, requires a valid endpoint and tunnel UP for the
    active profile, ensures global mode is active with the override installed and confirmed, then
    registers a `ProxySession`. Closing an app session removes it and releases its lease only — it
    never stops the global relay or clears the override. A direct session is opened only when
    global mode is confirmed clear/inactive; if an override is active/uncertain the manager drives a
    bounded clear first (`WEBVIEW_PROXY_FAILED` if unconfirmed) and re-checks the route after the
    suspend. Multiple direct sessions are allowed in direct mode.
  - **Session validity:** `ProxySession.isValid` requires route still PROXY, endpoint
    `portGeneration` unchanged, tunnel UP for the active profile and `globalProxyReady()` (global
    mode `ACTIVE`, override active and `driver.isProxyActive` true); `DirectSession.isValid`
    requires route still DIRECT and `directRouteSafe()` (confirmed clear, global `INACTIVE`). A
    tunnel drop invalidates proxy sessions but does not deactivate global mode or stop the relay.
  - **FAIL route:** throws its failure without touching driver/relay/lease. **`close()`** closes
    sessions, deactivates global mode (clear confirmed where possible) and stops the relay;
    idempotent; `closeDriver()` closes the driver. There is no `onTunnelStopped` relay close in
    global mode: a tunnel stop keeps the relay bound and fail-closed (502) so WebViews never fall
    back direct. **`WEBVIEW_BUSY`:** only the transition edge (a stale direct session held while
    global mode becomes active, or vice versa) uses the bounded wait; normal global-mode operation
    has no per-session direct/proxy conflict (`WebViewProxySessionManagerTest` pins the bounded
    wait; the E2E global-mode transition test exercises the transition).
- **Host gates**: `VpnWebViewGate` (`rememberVpnWebViewGate(sourceId)`) acquires the session on
  `Dispatchers.IO` **before** any WebView is created; exposes `session`/`isLoading`/
  `failureCode`/`retry`; a validity watcher closes an invalidated session and transitions to
  Blocked, re-acquiring only on a policy change (master switch, `webViewTunneling`, source mode,
  port rotation); a tunnel drop without a policy change stays Blocked (no retry loop; Retry is
  explicit); `DisposableEffect` closes the session. **Background release:** leaving the app does
  not keep the app session lease alive until process death — `VpnWebViewBackgroundReleasePolicy`
  (5 s grace) schedules a bounded release on `ON_STOP`, a quick `ON_START` cancels it, a return
  after release re-acquires, and an acquire that races a release discards its session via an epoch
  check. Under global-only routing this release drops **only** the app session lease: the
  process-wide override and the loopback HTTP relay stay installed/bound while global mode is
  active (they belong to the session manager, not the screen). A Blocked screen is never
  overwritten to Loading and is never auto-retried on return (explicit Retry or a policy change
  only). `WebViewScreenContent`
  does not mount a WebView while loading/blocked, stops/destroys retained `windowStack` WebViews
  on block, and swallows `shouldOverrideUrlLoading` when the session is absent/invalid.
  `EhLoginWebViewScreen`, `DiscordLoginScreen` and `WebViewScreen` use the gate/blocked screen
  before `rememberWebViewState`; their WebView clients swallow navigation when invalid.
  **Production WebView audit (`VpnWebViewAuditWiringTest`):** every production Android WebView
  creation path is classified — VPN-gated (`WebViewScreenContent`, `EhLoginWebViewScreen`,
  `DiscordLoginScreen`, hidden `WebViewInterceptor`) or network-blocked (`DictionaryWebView` shell
  with `blockNetworkLoads = true`, `DictionaryEntryWebView`, `DictionaryPopupWebViewWarmup`,
  `SettingsAdvancedScreen` clear-data helper with `blockNetworkLoads = true` before clearing,
  `WebViewUtil`'s never-loading UA probe) — and a new unclassified creation path fails the test.
  Extension-created WebViews are outside the app gate by construction: they have no session/lease
  and follow the global override.
- **Hidden Cloudflare WebView**: in global mode the hidden Cloudflare WebView uses the global VPN
  relay through the process-wide override; the legacy upstream direct-align path is used only when
  global VPN mode is off. `WebViewInterceptor.acquireWebViewRouteSession(request)` reads
  `KunRequestRouteTag` from the forwarded request: a `FAIL` tag throws
  `KunRouteException` before any WebView is created; otherwise it `runBlocking`s
  `KunNetworkRouting.acquireWebViewSession(tag?.sourceId)` (routing is global; a null/tag source
  only affects mitigation/route-tag context). The Cloudflare interceptor closes that app session
  exactly once on every path (teardown, timeout, failure); closing it releases only its lease, not
  the global relay/override.
- **WebRTC/WebTransport document-start mitigation (setting-controlled, best-effort, not a
  guarantee)**:
  - `VpnPreferences` owns global `pref_vpn_webview_webrtc_mitigation` (default **ON**), exposed
    as `isWebRtcMitigationEnabled()`; per-source tri-state `SourceWebRtcMitigation { INHERIT,
    ENABLED, DISABLED }` under `pref_vpn_source_<id>_webrtc_mitigation` (default `INHERIT`) is
    resolved by `isWebRtcMitigationEnabled(sourceId)`: source `ENABLED`/`DISABLED` wins in both
    directions, `INHERIT`/null uses the global setting. Routing is never affected. A source
    disabled may still be tunneled (proxying continues); it just skips the script.
  - The UI exposes the global switch in the Compatibility group of `SettingsVpnScreen` and the
    per-source tri-state widget in `VpnSourceSection`; strings are `KUNMR` in `i18n-kun` (base +
    ja/ko/zh-rCN/zh-rTW: `vpn_webview_webrtc_mitigation`/`_summary`, `vpn_source_webrtc_*`).
    The summary warns that it modifies page JavaScript globals and may affect fingerprinting/bot
    checks; disabling is an advanced compatibility choice, and the copy no longer guarantees the
    mitigation is in effect. **Honest status:** `VpnWebRtcMitigationTracker` /
    `VpnWebRtcMitigationStatus` (GPL-free in `:core:common`) records the outcome of the last
    tunnel-required attempt (`VpnWebRtcMitigationState`: `NOT_REPORTED`, `APPLIED`, `UNSUPPORTED`,
    `FAILED`), and `SettingsVpnScreen` shows a status row from
    `vpn_webview_webrtc_mitigation_status_{not_reported,applied,unsupported,failed}` so an
    unsupported/failed registration is surfaced rather than claiming the default-ON switch always
    takes effect (`KunWebViewDocumentMitigationStatusTest`).
  - `komikun.webview.applyVpnWebRtcMitigation(tunnelRequired)` in `:core:common` registers
    `KUN_VPN_WEBRTC_MITIGATION_JS` with
    `WebViewCompat.addDocumentStartJavaScript(webView, script, setOf("*"))`, first guarded by
    `WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)`, and records the
    state through `VpnWebRtcMitigationStatus`. Callers pass
    `session.usesProxy && mitigationSetting` for app-owned WebViews, so direct-route WebViews are
    never injected even when the setting is on, and disabled tunneled WebViews skip
    `addDocumentStartJavaScript` entirely while proxying continues. Extension-created WebViews
    cannot be gated or injected: they receive no script regardless of the global/per-source
    setting. It returns `false` without throwing when the feature is
    unsupported or registration fails (the page still loads, with the documented limitation that
    direct WebRTC/WebTransport may remain) and `false` untouched when not required.
  - The script shadows `RTCPeerConnection`, `webkitRTCPeerConnection`, `RTCDataChannel` and
    `WebTransport` on `globalThis` as `undefined`, non-writable and non-configurable, wrapping
    each target independently in `try`/`catch` with a `delete` fallback; it does **not** touch
    `MediaStream`/`getUserMedia`/media APIs, `fetch`/XHR/POST/cookies/WebSocket/ServiceWorker, and
    JavaScript stays enabled (no `javaScriptEnabled = false`).
  - The mitigation setting is resolved as a composition value:
    `rememberVpnWebRtcMitigationEnabled(sourceId)` collects
    `controller.webRtcMitigationRevision` (bumped by every global/per-source mitigation setter) so
    a live change recomposes, then reads `controller.isWebRtcMitigationEnabled(sourceId)`
    (`CloudflareInterceptor` reads `KunNetworkRouting.isWebRtcMitigationEnabled` with the request's
    `KunRequestRouteTag.sourceId` when present, else null/global). No source context — EH/Discord
    login WebViews and an app-wide Cloudflare request without a source tag — uses the global
    setting. The per-source override applies only to app-owned WebViews; extension-created WebViews
    are never injected and are unaffected by it. A live change applies to newly created WebViews
    only; an existing WebView is not retroactively updated.
  - Injection happens **before any page can load**: `WebViewScreenContent` from its `WebView`
    factory (also before the popup transport `initializePopup`), `EhLoginWebViewScreen` and
    `DiscordLoginScreen` at the start of Accompanist's `onCreated` (invoked inside its factory
    before its load effect), and `CloudflareInterceptor.resolveWithWebView` after `createWebView`
    and before `wv.loadUrl(challengeUrl, headers)`. Popup/retained WebViews are injected on every
    creation. The wildcard origin rule applies to the main frame and its iframes per WebKit;
    document-start scripts do **not** run in Service Worker or dedicated/shared worker globals
    (device-observed: SW/worker `RTCPeerConnection` stays undefined/absent through the script only
    where the engine exposes it, but `WebTransport` constructor remains a function in workers/SW,
    and the SW/worker context is not targeted by the script); network WebTransport is still
    blocked by the HTTP-only proxy, and this remains a mitigation, not a guarantee.
- **IP-literal WebView URLs (fixed)**: the earlier SOCKS5 override failed for IP-literal
  destinations (Chromium sent the literal as a SOCKS5 DOMAINNAME → tunnel DNS NXDOMAIN →
  `net::ERR_SOCKS_CONNECTION_FAILED`). The HTTP relay path uses WG Tunnel's HTTP proxy, which
  handles literal IPv4/IPv6 and hostnames; device validation 2026-12-20 (second run) loaded
  `http(s)://10.66.0.81/page` and `http(s)://webview.test/page` markers with no
  `ERR_SOCKS_CONNECTION_FAILED`/`ERR_PROXY_CONNECTION_FAILED`; the API 37 third run repeated
  hostname/IP-literal HTTP/HTTPS loading (`http(s)://webview.test/page`, `http(s)://10.77.0.81/page`)
  with strict TLS on HTTPS (no SSL bypass). No app-side rewrite is needed.
- **Leases**: app WebView sessions set the session lease; while held, idle close is suppressed.
  Extension WebViews hold no gate/session/lease and never start the tunnel.
- **Service Worker / HTTPS notes (historical temporary-harness runs, 2026-12-20 second and API 37
  third run; they predate the global-only WebView model but still describe the relay's TLS/auth
  behaviour)**: ServiceWorker over HTTPS works through the relay
  when a locally generated CA is trusted as a **user CA** (app `network_security_config` trusts
  user CAs): `isSecureContext=true`, SW available/registered/ready/controller, SW intercept and
  network fetch, page fetch, XHR POST and cookies all traverse the tunnel; the relay injects auth
  so WebView never handles 407. CA findings are observed behaviour, not Chromium internal status
  codes: a 10-year leaf certificate failed TLS/certificate validation; a regenerated 365-day leaf
  loaded HTTPS pages; with the CA in the **system** store HTTPS pages loaded but the Service
  Worker script fetch failed TLS (`TypeError: Failed to register a ServiceWorker ... An SSL
  certificate error occurred when fetching the script`); moving the CA to the **user-only** store
  (system CA and the Conscrypt APEX bind mount removed; final `TRUST_DIAG`: `userCA=true`,
  `apexCA=false`, `sysCA=false`, `trustManagerTotal=146`) fixed the HTTPS page and SW
  registration. The `http://sw.localhost/` fallback is not needed. On the non-root API 37 Play
  Store image direct CertInstaller CA installation is blocked (`Install CA certificates in
  Settings`); installing the same lab CA as a user CA via Settings UI worked: `https://sw.test/`
  had `isSecureContext=true` with a registered/active/controller Service Worker and strict TLS
  (`sslBypassed=false`); `http://sw.localhost/` is a secure context (plain HTTP, no TLS claim)
  with a working Service Worker/controller.

## 11. Profiles, encryption, import and sanitizer

- **`VpnProfileRepository`**: metadata JSON in `pref_vpn_profiles`; blobs in
  `noBackupFilesDir/vpn/profiles/<uuid>.bin` via `AndroidProfileBlobStorage` (atomic temp+rename;
  id regex `[A-Za-z0-9_-]{1,128}`, `.bin`; directory outside backup). Every public mutation/read
  is serialized on one reentrant `mutationLock` (no interleaved metadata read-modify-write from
  concurrent import/delete/setActive/rename). `importConfig`:
  size cap `MAX_IMPORT_BYTES = 256 * 1024` UTF-8 bytes checked before parsing
  (`INVALID_CONFIG` "too large"); `ConfigProcessor.sanitizeAndParse` first (failure stores
  nothing); generate UUID; name sanitized (control chars stripped, trim, ≤ 64 chars; fallback
  "Profile N"); encrypt canonical config; write blob; persist metadata; rollback blob if metadata
  fails. It **never** activates/connects. `setActive` validates existence
  (`PROFILE_NOT_FOUND`); `delete` clears active when deleted; `rename` validates non-blank/≤ 64
  (`INVALID_PROFILE_NAME`); `loadPreparedConfig` re-sanitizes the decrypted canonical config;
  `isReadable` checks decrypt+parse; decryption failure → `PROFILE_UNDECRYPTABLE` ("re-import
  it"), still listed/deletable.
- **At rest**: `AndroidKeyStoreProfileCipher` AES-256-GCM, key alias
  `komikun_vpn_profiles_v1` in `AndroidKeyStore`, non-exportable, random IV per encryption
  (`Cipher.init(ENCRYPT_MODE)`), payload frame `ProfilePayloadFraming`:
  `[0x01][ivLen:1][iv][ciphertext+GCM tag]` (128-bit tag). First-time key creation is serialized
  under one shared process-wide lock (`keyCreationLock`), and the keystore seam is injectable via
  the internal `ProfileKeyProvider` interface so the concurrency behaviour is JVM-testable
  (`AndroidKeyStoreProfileCipherTest`); without the lock two concurrent first encrypts could both
  generate a key and the second would replace the first, leaving the first blob undecryptable.
  Decrypt validates version/ivLen/non-empty ciphertext; errors are static
  `ProfileCipherException`s.
- **Import UI**: `SettingsVpnScreen` SAF `OpenDocument` (`*/*`, reads at most `cap + 1` bytes and
  rejects oversize; only `.conf`/`.txt` display names) or paste (UTF-8 byte size checked against
  `VpnProfileRepository.MAX_IMPORT_BYTES` before `controller.importConfig`); neither activates or
  connects. Warnings shown per profile.
- **Sanitizer** (`ConfigProcessor`): strips wg-quick hooks (`postup`, `postdown`, `preup`,
  `predown`, `saveconfig`, `table`, `fwmark` → `ignored_wg_quick:*`), application lists
  (`includedapplications`, `excludedapplications` → `ignored_app_list:*`), unsupported keys
  (`reserved`, `disallowedips`, unknown keys → `ignored_unsupported:*`), unknown sections
  (`ignored_section:*`), outside-section/malformed lines (warned by key, never content). Every
  echoed token passes `safeWarningToken`: only a ≤ 32-char `[A-Za-z0-9_.-]` token is echoed,
  otherwise the fixed `redacted` marker (so a base64 WireGuard key or malformed line — including a
  bare base64 key line with only `=` padding — can never appear in a persisted/UI warning); a
  key/value line needs a non-empty value with a non-`=` character, else it warns as `malformed`
  without content. Keeps
  supported WireGuard + AmneziaWG Interface keys (`privatekey`, `address`, `dns`, `mtu`,
  `listenport`, `jc`, `jmin`, `jmax`, `s1..s4`, `h1..h4`, `i1..i5`, `headerprotectionkey`,
  `contentpaddingaddition`, `rekeyaftertime`, `rekeytimeout`, `rejectaftertime`,
  `keepalivetimeout`, `maxhandshakeattempts`, `randomtrailers`, `disablecookies`) and peer keys
  (`publickey`, `presharedkey`, `allowedips`, `endpoint`, `persistentkeepalive`). Preserves
  `[Interface]`/`[Peer]` headers so the parser routes keys. Warnings for DNS hostname tokens,
  missing numeric DNS, hostname endpoints, split tunnel (no default route for one/both
  families); missing `[Interface]`/`Address`/peer/`AllowedIPs` → `INVALID_CONFIG` with
  errorType/field only (never raw line/key material). Comments (`#`/`;`) are stripped before
  classification.
- **No app scoping**: no `addAllowedApplication`/`includeApplication`; the proxy is app-local by
  construction and only app clients are configured to it.

## 12. Backup and SyncYomi exclusion

`PreferenceBackupCreator.toBackupPreferences` filters out every key starting with
`VpnPreferences.KEY_PREFIX = "pref_vpn_"` (single export funnel used by backup and SyncYomi);
`filterAppPreferencesBySections`/`isAppPreferenceInEnabledSection` drop the same prefix on every
sync filter/merge/diff path; `PreferenceRestorer` unconditionally skips any `pref_vpn_` key on
every restore path (including app and source-settings restores and hand-edited/older payloads).
Profile blobs live under `noBackupFilesDir` and are never in the preference set.
`VpnBackupExclusionTest` drives the real creator/restorer/filter over real `VpnPreferences`
(master switch, active profile, source mode, WebRTC mitigation global/source override, target
toggle). Every VPN preference key (master, on-demand, active profile, metadata, DNS/MTU
overrides, idle/min-hold, system-VPN policy, user-disconnect latch, WebView tunneling,
`pref_vpn_webview_webrtc_mitigation`, per-source `pref_vpn_source_<id>_mode`,
`pref_vpn_source_<id>_webrtc_mitigation`, per-target `pref_vpn_target_<name>`) shares the prefix.

## 13. Settings UI and i18n

- `SettingsVpnScreen` (`komikun.vpn.ui`, a `SearchableSettings`) is in the Settings main list
  (`SettingsMainScreen`), the search index (`SettingsSearchScreen`) and `AppNavGraph.appEntries()`
  (`entry<SettingsVpnScreen>`). It exposes: master switch (`featureEnabled`); tunnel status + last
  failure (mapped via `VpnUiStrings` testable table, never raw exception messages) + Connect/
  Disconnect; profiles list (active badge, undecryptable warning, set/clear active, rename,
  delete, import file/paste, warnings); an always-visible local-network access group (status row
  "not required"/"Granted"/"Not granted", summary/background hint, and while enforced + ungranted a
  `Request permission` action and an `Open app settings` `ACTION_APPLICATION_DETAILS_SETTINGS`
  package-URI link; user Connect hitting `LOCAL_NETWORK_PERMISSION_REQUIRED` or the Request action
  launches `ActivityResultContracts.RequestPermission(ACCESS_LOCAL_NETWORK)`, pending Connect is
  `rememberSaveable` and replayed once on grant, a still-failing replay does not re-prompt, a
  denial clears it and shows the localized failure, and `onResume`/launcher refresh under
  `runCatching` is best-effort re-evaluation; background/on-demand never prompts); feature-gated
  network section (DNS override, MTU override, system-VPN active warning +
  `BLOCK_WHEN_VPN_ACTIVE` pause switch); per-feature routing section with
  toggles for `SYNC_YOMI`, `SYNC_WEBDAV`, `OCR_MODELS`, `DICTIONARY_AUDIO` and a disabled Google
  Drive row (the three fixed-default proxy targets — extension/app updates and Discord RPC — are
  not exposed as toggles); behaviour section (`webViewTunneling`, on-demand, idle timeout,
  min-hold, WebView caveats); compatibility section (`vpn_compatibility_title`, global
  `webViewWebRtcMitigation` switch `vpn_webview_webrtc_mitigation`, default ON, with the
  fingerprinting/bot-check warning and advanced-compatibility wording, and the honest mitigation
  status row from `VpnWebRtcMitigationStatus.state`); limitations section (including
  `vpn_limitation_extension_clients`, which describes the process-default `ProxySelector` route,
  its fail-closed/whole-tunnel-ready exposure and its bypass limits). While the master switch is
  off, the actionable groups are hidden (`visible = featureEnabled`), except the local-network
  access group, which stays **always visible** (the permission is app-wide for direct LAN source
  URLs too, so a default-off VPN still needs an in-app grant path); the screen remains reachable.
- `VpnSourceSection` renders in the source preferences screen (`SourcePreferencesScreen`, inside
  a `// KUN` item after title-filter), hidden while the feature is off; it offers `USE_VPN` /
  `DIRECT` and **no per-source profile selector**, plus the per-source WebRTC mitigation
  tri-state (`INHERIT`/`ENABLED`/`DISABLED`, `vpn_source_webrtc_mitigation`), routing unchanged.
  Its copy (`vpn_source_webview_note`, all locales) accurately says per-source Direct applies only
  to the source's OkHttp/source requests; WebViews are routed globally and never follow the
  per-source setting — while global WebView tunneling is on, every WebView (including
  extension-created) follows the global AppDefault route through the tunnel relay (fail closed
  when the tunnel/profile is unavailable), an extension-created WebView may load directly if
  `PROXY_OVERRIDE` is unsupported or before the cold-start apply completes, and with global
  WebView tunneling off all WebViews are direct. The settings copy (`vpn_webview_tunneling_summary`,
  `vpn_webview_caveats`, `vpn_limitation_local_proxy`, `vpn_limitation_extension_clients`)
  describes the whole-enabled-period global relay, per-source Direct being OkHttp-only for
  WebViews, extension WebView limits (no gate/session/lease/mitigation; unmanaged
  unsupported/cold-start load-direct caveat), raw sockets/SMB and custom LAN DNS limits, and the
  local exposure/DoS residual.
- The notification Disconnect action via `VpnActionReceiver` is non-exported and forwards only
  to `VpnRuntimeHolder` (no service start).
- All strings are `KUNMR` in `i18n-kun` base + ja/ko/zh-rCN/zh-rTW (including the WebRTC
  mitigation global/source keys, `vpn_webview_webrtc_mitigation_status_*`,
  `vpn_limitation_extension_clients`, `vpn_source_webview_note`, Compatibility group title and
  `vpn_failure_local_network_permission_required`/`vpn_local_network_permission_*`); no TUN-era
  keys (`vpn_foreign_*`, `vpn_failure_consent`, `vpn_failure_revoked`, `vpn_source_profile`,
  `vpn_source_no_profiles`) remain in the base. `VpnUiWiringTest` verifies placeholder parity, no
  obsolete keys, exhaustive failure mapping, the always-visible local-network group (not gated by
  `featureEnabled` and separate from the feature-gated network group), the `rememberSaveable`
  pending-Connect single post-grant replay, best-effort refresh call sites and no raw `e.message`/
  log in the UI; `VpnStringCopyTest` guards the mitigation/status/extension-limited copy and
  `vpn_source_webview_note` in every locale; `VpnLocalNetworkWiringTest` covers the app-specific
  LNP wiring (manifest/`targetSdk`, app code never re-implements classification, no
  background/interceptor prompt, controller state/forwarding and the screen
  status/Request/Settings-link/launcher/refresh/retry, with no
  `LaunchedEffect`/`DisposableEffect` auto-prompt). Core call-site/order invariants are canonical
  in `:core:vpn`'s `LocalNetworkProtectionWiringTest` (see §15).

## 14. Licensing, provenance and upstream drift

- **komi-kun code**: `:core:vpn` and the `komikun.network` seam are Apache-2.0 (SPDX headers;
  root `LICENSE`). The seam is GPL-free and enforced by `./gradlew verifyGplFree` (seam list
  includes `KunNetworkRouting.kt`, `KunScopedClientCache.kt`,
  `KunWebViewProxyCoordinator.kt`, `KunWebViewProxyController.kt` and
  `KunDefaultProxySelector.kt`; the guard checks imports/same-package/star-import/fully qualified
  references to GPL declarations; 22 seam files pass).
- **WG Tunnel 1.14.9** (`https://github.com/wgtunnel/core`, release 1.14.9) — MIT © 2023-2026
  Zane Schepke; stock Maven Central artifacts, **unmodified**, no vendored sources, no fetch task,
  no patch:
  - `com.wgtunnel:backend-android-jni:1.14.9` AAR SHA-256
    `3e950d9edb2befa5c807dd505afd8d687a85854e20f73fa9267a294fc854ca57`
  - `com.wgtunnel:backend:1.14.9` jar SHA-256
    `245602ab4accdd87a38139417920c5e2d41d2ed320bbb47ea3e7327a2326e35e`
  - `com.wgtunnel:parser:1.14.9` jar SHA-256
    `b3d9eaf582217db7d27d4a70f24d69132030888e17023b5b1e0f10fb8247c5a8`
  - transitive `com.wgtunnel:backend-android:1.14.9` AAR SHA-256
    `bf9419d7d72c4357f446af21c30e63ef05af53ccb08dd58b97e257119c4c99b7` and
    `com.wgtunnel:hevtunnel:1.14.9` AAR SHA-256
    `97e19bb52c95837609cf2b6f8c5ea8f9af51bc82f662a8dc2b4b798ce577097a`
  - `gradle/libs.versions.toml`: `wgtunnel = "1.14.9"`. Kotlin 2.4.21 reads the artifacts'
    metadata version 2.5.0 successfully.
- **Embedded component licenses** (verified from WG Tunnel's `LICENSE`, `NOTICE`,
  `core-src/LICENSES/*`, fork `LICENSE` files and POMs; full text in `LICENSES/`):
  - WG Tunnel / parser / backend / backend-android / backend-android-jni / hevtunnel — **MIT**
    (`LICENSES/MIT.txt`).
  - amneziawg-go fork `github.com/wgtunnel/amneziawg-go/v3` — **MIT**; fork `LICENSE` says
    Copyright (C) 2017-2025 WireGuard LLC; core `NOTICE` attributes upstream
    `amnezia-vpn/amneziawg-go` MIT © AmneziaVPN and contributors.
  - wireproxy-awg fork `github.com/wgtunnel/wireproxy-awg` — **ISC** (not 0BSD), Copyright (c)
    2024 Wind Wong <me@windtfw.com> (`LICENSES/ISC.txt`); the license file's "provided that the
    above copyright notice ... appear in all copies" is the ISC form.
  - hev-socks5-tunnel — **MIT** © hev and contributors (`libhev-socks5-tunnel.so`).
  - Tailscale-derived firewall/router + `tailscale/wf` — **BSD-3-Clause** © Tailscale Inc &
    contributors (`LICENSES/BSD-3-Clause.txt`).
  - Curve25519 (`parser`) — **Apache-2.0** (Southern Storm Software / WireGuard LLC; root
    `LICENSE`).
  - Other Go/Kotlin transitive deps (gVisor, `miekg/dns`, `golang.org/x/*` BSD-3; btree, ini,
    libsu, commons-validator, ipaddress, kotlincrypto crypto-rand Apache-2.0; go-socks5, heredoc
    MIT; etc.) — listed in `core/vpn/NOTICE` and the generated aboutLibraries list.
- **Shipped native libs**: from the stock AARs, as-is: `libam-go.so`, `libam-quick.so`,
  `libam.so`, `libhev-socks5-tunnel.so`; AARs publish `arm64-v8a`, `armeabi-v7a`, `x86`,
  `x86_64`; the app's `ndk.abiFilters`/`splits.abi` keep only `arm64-v8a`, `armeabi-v7a`,
  `x86_64` (no `x86` split; universal APK filtered too). Existing debug APK outputs verify
  splits `app-armeabi-v7a`, `app-arm64-v8a`, `app-x86_64`, `app-universal`; final-APK static
  evidence `/tmp/opencode/vpn-lab-lnp/logs/lnp-static-16kb.txt` shows `zipalign -c -P 16 -v 4` OK
  for both the x86_64 and arm64-v8a APKs, all 20 `.so` entries per ABI stored/uncompressed
  (`extractNativeLibs=false`, including `libam.so`, `libam-quick.so`, `libam-go.so` and
  `libhev-socks5-tunnel.so`), each local-header data offset 16 KB-aligned (`mod16384=0`), and
  every `PT_LOAD` `p_align=0x4000`; runtime cold-launch logcat on the x86_64 API 37 16 KB emulator
  only maps `libam-go.so` from `base.apk` at a 16 KB-aligned offset (nativeloader ok) — the other
  WG Tunnel libs are statically packaged/aligned but not mapped in proxy mode (see §16 item 14).
  No `libwg-go.so`, no `com.wireguard.*`, no
  `GoBackend`, no WireGuard Android AAR (`app/proguard-rules.pro` has no WireGuard keep rule;
  `VpnAppWiringTest` asserts these are gone).
- **Manifest**: merged debug manifest contains the AAR's
  `com.wgtunnel.backend.service.TunnelService` (special-use foreground service) and
  `FOREGROUND_SERVICE_SPECIAL_USE`; the app's `tools:node="remove"` removes
  `com.wgtunnel.backend.service.VpnService` and `VpnCompanionService`; no `BIND_VPN_SERVICE`
  declaration remains (`accessNetworkState` is already in the manifest). The app targets SDK 37
  (`AndroidConfig.TARGET_SDK = 37`) and explicitly declares `ACCESS_LOCAL_NETWORK` in
  `app/src/main/AndroidManifest.xml` (the AAR also merges it; declared explicitly so the app owns
  the API 37 LNP requirement); there is **no `USE_LOOPBACK_INTERFACE`** because loopback is exempt
  and never gated. Verified merged/APK manifest: `targetSdkVersion=37` + `ACCESS_LOCAL_NETWORK`,
  only `TunnelService` `specialUse` (`0x40000000`), no `VpnService`/`BIND_VPN_SERVICE`; on API 37
  the permission is `dangerous` and `granted=false` on fresh install (see §9 LNP and §16).
  Apps targeting API 37+ that use `ACCESS_LOCAL_NETWORK` must complete the Play Console Local
  Network declaration (out-of-repo console action; deadline August 2027). `<service>` in
  `:core:vpn`'s own manifest is only the non-exported `VpnActionReceiver` (a receiver).
- **JNI gate**: `./gradlew verifyJniSymbols` scans `external fun` under `core/dictionary` and
  `core/ocr` only (17 external functions checked); `:core:vpn`'s JNI surface is WG Tunnel's
  Java/Kotlin `com.wgtunnel.backend` AAR, protected by the AARs' own consumer/ProGuard keep
  rules (and `hevtunnel`'s `TproxyService` native keep), not by `verifyJniSymbols`. This is
  documented, not faked.
- **R8 / minified builds**: `core/vpn/consumer-rules.pro` keeps the WG Tunnel parser/backend
  serializers and bridge callbacks plus the `komikun.vpn` persisted/state/policy types, and
  `./gradlew :app:verifyVpnR8` (`scripts/verify-vpn-r8.sh`, skipped when
  `-Pdisable-code-shrink`) runs as a gate in `build_pull_request.yml` (both the CI and normal
  paths), `build_push.yml` and `build_nightly.yml` after `assembleNightly`, checking the R8
  mapping/APK still contain the required classes/methods. Runtime behaviour of the **minified**
  build is still not device-validated.
- **Upstream drift**: the feature has no upstream; a WG Tunnel bump is a version-catalog change
  + re-check of the AAR hashes, manifest removals, proguard rules and licence notices. No
  custom fork/relay/patched AAR is used. `:core:vpn` adds no stricter obligation to the combined
  GPL-3.0-or-later distribution (still GPL because of `:core:dictionary`/`:core:ocr`).

## 15. Tests and verified checks

| Suite | Location | What it pins |
|-------|----------|--------------|
| `ConfigProcessorTest` | `core/vpn/src/test/kotlin/komikun/vpn/config/` | sanitizer warnings (hooks/apps/Reserved/unknown), Amnezia fields, structural invariants, no key leakage, DNS precedence (override > DoH > profile > NO_DNS), DoH literal bootstraps/fake DNS/no search domains, endpoint rewrite (IPv4 first/IPv6 bracket/ports/dedup/fail closed), MTU. |
| `DohProviderCatalogTest` | `core/vpn/.../config` | all 12 `PREF_DOH_*` providers map to literal-bootstrap descriptors: unique ids, serverName/path/bootstrap IPv4+IPv6, DoH upstream URLs use only literal IPs (never the provider hostname as URL host), DoH transport + `serverName` + fake DNS. |
| `VpnProfileRepositoryTest`, `ProfilePayloadFramingTest` | `core/vpn/.../profile` | import size cap, sanitize-first, encrypt/decrypt round-trip, blob rollback, rename/delete/active/readability, undecryptable typed failure, at-rest framing. |
| `VpnPreferencesTest`, `RoutePolicyTest`, `LocalNetworkPolicyTest`, `LocalNetworkRuntimePolicyTest` | `core/vpn/.../{prefs,policy}` | preference keys/defaults/ranges/coercion, global/per-source WebRTC mitigation defaults (`pref_vpn_webview_webrtc_mitigation` ON, `SourceWebRtcMitigation` INHERIT/ENABLED/DISABLED, corrupt fallback, override wins both directions), source/app/target/WebView/system-VPN decisions, target defaults/availability, fail-closed `NO_ACTIVE_PROFILE`; LNP loopback exemption (`127/8`, `::1`, mapped loopback, `localhost`/`*.localhost`), local literals (RFC1918/link-local/CGNAT/multicast/broadcast/unspecified/ULA/link-local/multicast IPv6/mapped), public literals, malformed IP-like literals rejected safely (never throws/public/loopback, deferred to hostname), ambiguous leading-zero dotted-quads conservatively `LOCAL_LITERAL` requiring permission, `.local` pre-resolution, deferred hostname post-resolution, `isEnforced` requires both platformSdk≥37 and targetSdk≥37, `decide`/`isBlocked`/`allowsLocalNetwork`; pure `LocalNetworkRuntimePolicy` mapping: loopback exemption first, local/literal/`.local`/permission-like resolver failures, backend-start/attempt mapping before retry (probe failures never mapped), awaitReady handshake/readiness/timeout, runtime-loss, only when enforced and ungranted. |
| `VpnTunnelManagerTest`, `LeaseRegistryTest`, `TunnelReadinessPolicyTest` | `core/vpn/.../tunnel` | phases/generations, join/waiter timeout, on-demand gates, backoff/circuit/reset, user disconnect latch, feature off/on no auto-start, system-VPN policies, profile switch/config/network one-shot restarts, runtime loss, idle close max(idle,minHold), lease kinds/invalidation/count callback ordering, tracked handles, DoH supplier at start; only `Up.Healthy` counts as ready (null/down/starting/stopping/handshake failure are not ready); LNP pre-start gate (`LOCAL_NETWORK_PERMISSION_REQUIRED`, `ERROR` without backoff/circuit), `refreshLocalNetworkPermission()` revocation retire and grant clears failure, runtime-loss permission mapping. **New control-intent/supersession cases:** disconnect/feature-disable/system-VPN/LNP-revocation during a slow start cancel and settle to the intent's state (never UP); profile switch during a pre-STARTING config load (`preparingStart`) and during a slow start aborts the old generation and starts the new profile once; network change during a slow start restarts once; a control op timing out on a non-cooperative start is not dropped (no `TUNNEL_SWITCHING`) and the start later settles DOWN; profile switch timing out never publishes UP and the next acquire converges; a live tunnel of another profile is fully retired before a new generation starts (single live tunnel invariant); a failed profile switch retires the old tunnel and the next acquire converges. |
| `AndroidLocalNetworkPermissionTest`, `LocalNetworkProtectionWiringTest` | `core/vpn/.../android` | platform/target/grant matrix (API/target < 37 never gated, probe exception fails closed), `ACCESS_LOCAL_NETWORK` probe and `ContextCompat.checkSelfPermission`; canonical core wiring guard for call sites/ordering (not declaration-only): manager pre-start gate after `loadPreparedConfig` before `STARTING`/`runtime.start` and runtime-loss mapping, `.local` pre-resolution gate before resolver, resolved-literal post-resolution gate before the attempt loop, backend/awaitReady/attempt mapping through the pure runtime policy before retry/generic errors (single `awaitReadyWithPermission` path; already-typed permission failure rethrown; probe failures untouched), loopback checked first and loopback relay/driver/endpoint/probe LNP-free, host/environment permission forwarding and refresh. |
| `ProxyEndpointStoreTest`, `HttpProxyProbeTest` | `core/vpn/.../{tunnel,routing}` | single HTTP port allocation/validation/rotation generations, credential contract/no leakage, 407+Basic challenge and authenticated non-407 probe, timeouts/failures. |
| `LoopbackHttpRelayTest` (34 tests) | `core/vpn/.../relay` | loopback-only ephemeral bind/stop idempotence, non-blocking `stop()` (does not join a held accept loop via the test hook), direct `SocketChannel` stream splice (no `blockingLock` deadlock), auth/hop-by-hop stripping + Basic injection, CONNECT (IPv4/bracketed IPv6/hostname, buffered bytes) and plain absolute-form streaming bodies, forced `Connection: close`, Upgrade/101 splice, immediate close on upstream EOF, half-close semantics, fail-closed 400/502, credential rotation without restart, total request-head deadline / body idle / full-duplex splice idle watchdog / connection cap fail-closed, no credential leakage. |
| `KunRoutedClientFactoryTest`, `KunFixedRouteProxySelectorTest`, `ClientRouteSnapshotPolicyTest`, `LoopbackProxyAuthenticatorTest`, `RoutingTokenPolicyTest`, `KunTunnelLeaseInterceptorTest`, `EndpointNetworkRestartPolicyTest` | `core/vpn/.../routing` | fresh unique immutable route selector per client/generation (source vs app-default and rebuilds differ, `newBuilder()` copies it), `builder.proxy(null)` clearing an explicit proxy, DIRECT live system delegation + `connectFailed`, fixed endpoint/dead `127.0.0.1:1` selection + invalid endpoint fail-closed, unique-selector Cronet guard fallback on every route (incl. KeiSource `network.client.newBuilder()` pattern), explicit snapshot route/token overriding gateway reads, FAIL guards, pool/cache behavior, idempotent reconfiguration, token rules (portGeneration only), interceptor order/forced failures/101 wrapped-socket tracked-handle release/body release/tracked-handle cancel, stale credential refusal/retry cap/endpoint match, hostname-endpoint restart predicate; snapshot bounded retry on route/port-generation change, credential-rotation stability, fail-closed `ROUTE_CHANGED`/`UNSTABLE_TOKEN` when unsettled. |
| `WebViewProxySessionManagerTest`, `WebViewGlobalModeRetryPolicyTest` | `core/vpn/.../routing` | global-mode activation/deactivation (stable relay port, override apply/verify, deactivation confirms clear then stops relay), `globalModeStatus` INACTIVE/ACTIVE/FAILED, relay/override staying bound while the tunnel is down (fail closed), app session lease acquisition/release only (closing last session never stops the global relay), direct sessions only after a confirmed clear while global is inactive, bounded 2000 ms opposite-route transition wait → `WEBVIEW_BUSY`, `isProxyActive` verify/re-apply, unsupported/apply/clear failures + uncertain-state blocking, session validity (route/port generation/tunnel-UP/global ready), FAIL route, close; retry policy (2 s initial, ×2 capped 30 s, max 6 attempts, only while enabled+tunneling+not closed+FAILED, retry loop never starts the tunnel/cancels). |
| `DefaultProxyRoutePolicyTest`, `ExtensionProxyRelayManagerTest`, `ExtensionProxyWiringTest`, `WeakConnectionPoolRegistryTest` | `core/vpn/.../{policy,routing}` | unscoped-client AppDefault policy (off/direct → delegate, armed/no-profile/fail → dead fail-closed, proxy only feature on + active profile + tunnel UP + relay bound, loopback/local/`.local` delegated without DNS, no tunnel start); extension relay manager eager start/stop ordering (snapshot published before stop), bind-failure dead snapshot, deactivate/close idempotence, no tunnel start; wiring state/refresh guard; weak pool registry pruning/eviction-under-lock. |
| `KunWebViewProxyCoordinatorTest` | `core/common/src/test/kotlin/komikun/network/` | serialized queue (one in-flight op), owner priority VPN over direct (direct clear dropped, direct apply deferred), pending-clear sequencing before VPN apply, stale-callback tokens, `UNKNOWN` fail-closed + clear fallback on failed apply, `isOwnerActive`. |
| `KunDefaultProxySelectorTest` | `core/common/src/test/kotlin/komikun/network/` | wrapper install/uninstall/providers (stable non-nesting, previous-capture, restore-only-if-still-wrapper), `select` decisions (delegate / one loopback HTTP proxy / dead `127.0.0.1:1` / provider exception fail-closed / non-http(s) unchanged / null URI), `connectFailed` forwarding only for delegated results, `systemProxySelector`/`selectSystemProxies` live delegation ignoring the wrapper. |
| `KunWebViewDocumentMitigationStatusTest` | `core/common/src/test/kotlin/komikun/webview/` | mitigation state transitions (not-reported/applied/unsupported/failed) and direct-route no-op. |
| `SensitiveHeaderRedactionTest`, `NetworkHelperDohProxyTest` | `core/common/src/test/kotlin/eu/kanade/tachiyomi/network/` | `Proxy-Authorization`/`Proxy-Authenticate` (+ `Authorization`/`Auth`) values never appear in debug `HEADERS` logs even on a 407 retry (real loopback proxy); NetworkHelper DoH-vs-proxy wiring aligned to the unique-selector shape: DoH bootstrap child ignores the VPN wrapper (system selector view), each routed client carries a fresh unique selector (no explicit proxy, never the wrapper/system selector object), newBuilder keeps selector identity, source vs app-default differ. |
| `KunNetworkRoutingTest`, `KunScopedClientCacheTest` | `core/common/src/test/kotlin/komikun/network/` | seam install/uninstall/identity/no-op default, token-keyed cache rebuild/invalidate. |
| `NetworkEgressWiringTest`, `VpnAppWiringTest`, `VpnTargetsAndClientsWiringTest`, `VpnBackupExclusionTest`, `VpnUiWiringTest`, `VpnWebRtcMitigationTest`, `VpnLocalNetworkWiringTest`, `VpnWebViewAuditWiringTest`, `VpnWebViewBackgroundReleasePolicyTest`, `MainProcessDetectorTest`, `VpnStringCopyTest`, `CronetFallbackWiringTest`, `WebViewGlobalModeRetryWiringTest` | `app/src/test/java/komikun/vpn/` | every egress site uses the seam/scopes, forbidden TUN-era APIs absent, only `KunWebViewProxyController.kt` touches `ProxyController` while both owners call the coordinator (`http://` relay rule, `removeImplicitRules()`, no `addDirect()`, upstream proxy skipped while the VPN session uses the proxy), only `KunDefaultProxySelector.kt` calls `ProxySelector.setDefault` (and it is in the GPL-free list), install order/main process (real process-name matrix incl. API 26/27 fail-closed), manifest removals/permissions (explicit `ACCESS_LOCAL_NETWORK`, `targetSdk=37`, no `USE_LOOPBACK_INTERFACE`), controller API (global/per-source mitigation methods, `webRtcMitigationRevision`, LNP state/refresh without prompting), route generations, target/client wiring and `ClientBoundApi`, ExtensionManager force reload, reader/downloader leases, tracked handles, backup/restore prefix exclusion (including mitigation keys), UI/search/nav registration, failure mapping, import cap, only four toggles + disabled Drive, per-source `USE_VPN`/`DIRECT` and mitigation tri-state, WebView gates/hidden Cloudflare, document-start WebRTC/WebTransport mitigation script/helper/wiring + status row/keys (global/per-source setting, proxy-only, before load, direct untouched, disabled skips injection, JS enabled, live revision), background-release policy + production WebView creation audit (`blockNetworkLoads` dictionary/clear-data shells, only gated files construct loading WebViews), per-locale `vpn_source_webview_note` copy (global-only WebView routing wording), `CronetFallbackWiringTest` (routed clients clear explicit proxy and install a fresh selector on every configure call; `HttpSource` scopes `network.client` through `NetworkHelper.scopedClient` with a lazy source id), `WebViewGlobalModeRetryWiringTest` (host bounded-backoff retry wiring, triggers, cancellation, never starts tunnel, manager status), app-specific LNP wiring (manifest/`targetSdk=37`, no app-side re-classification, no background/interceptor prompt, controller state/forwarding + best-effort refresh, `SettingsVpnScreen` always-visible group, status/Request/Settings-link/launcher, `rememberSaveable` pending-Connect single replay, user-initiated only — overlapping core call-site invariants are deduped to `LocalNetworkProtectionWiringTest`), notification/string/parity checks. |

**Committed device E2E suite (2026-12-31; global-WebView/Cronet expansion 2027-01-02).** The
committed instrumented classes (`app/src/androidTestDebug/java/komikun/vpn/e2e/`, **45 tests**:
`VpnE2eUngrantedTest` 8, `VpnE2eTunnelTest` 14, `VpnE2eWebViewTest` 19,
`VpnE2eOnDemandTest`/`VpnE2eRevokeHoldTest`/`VpnE2eAfterRevokeTest`/`VpnE2eRegrantTest` 1 each)
plus host-side checks and offline self-tests run against a Docker WireGuard lab and a disposable
API 37 16 KB emulator by `scripts/vpn-e2e/run-e2e.sh` locally and by
`.github/workflows/vpn_e2e.yml` (advisory). The runner enforces the expected per-class test counts
(`OK (8 tests)`, `OK (14 tests)`, `OK (19 tests)`, etc.) and fails on helper crashes. A full run is
**133 checks** (offline self-tests 26 e2e-checks/8 install-ca/59 runner cases + host/device/static/
CA/cold-launch/DoH/pcap checks). The final local validation passed **133/133 checks** on two
consecutive runs after the fixes: `/tmp/opencode/vpn-e2e-final2-run1/summary.txt` (wall 191 s) and
`/tmp/opencode/vpn-e2e-final2-run2/summary.txt` (wall 190 s); both ran the 45 instrumentation
tests (8/14/19/1/1/1/1). See §16.1 for the components, coverage per §16 item, and remaining gaps.

Host JVM gates on this branch (the suites above cover the pure layers and wiring guards; re-run
`./gradlew spotlessApply spotlessCheck assembleDebug testDebugUnitTest verifyGplFree verifyJniSymbols`
after edits). Historical host-gate evidence (for the earlier four-run device validation, separate
from device logs) is `/tmp/opencode/vpn-lab-lnp/logs/lnp-host-gates.txt`:
`BUILD SUCCESSFUL` with `spotlessApply`/`spotlessCheck`, `:core:vpn` 336 tests, `:core:common` 62
tests, `:app` 1675 tests (1 skipped), `:app:compileDebugKotlin`, `:app:assembleDebug`
(x86_64/arm64-v8a/armeabi-v7a/universal APKs), `verifyGplFree` (19 seam files at that run; the
seam list is now 22 with the coordinator/controller and default-selector files; guard self-test 14
cases) and clean `git diff --check`. The current branch adds the Cronet/global-WebView/relay tests
and the current E2E evidence is the 133/133 runs above; re-run the host gates after these docs/
code changes.

- APK splits are `arm64-v8a`, `armeabi-v7a`, `x86_64`, `universal` with no `x86`; native libs
  `libam-go.so`, `libam-quick.so`, `libam.so`, `libhev-socks5-tunnel.so`; all x86_64/arm64-v8a
  libs stored uncompressed (`extractNativeLibs=false`), every `PT_LOAD` `p_align=0x4000`, and
  `zipalign -c -P 16 -v 4` successful (final-APK static evidence `lnp-static-16kb.txt`: both
  x86_64 and arm64-v8a APKs, 20 `.so` per ABI, 16 KB-aligned data offsets); runtime cold-launch
  logcat on the x86_64 emulator only maps `libam-go.so` from `base.apk` (the other WG Tunnel libs
  are statically aligned, not mapped in proxy mode; see §16 item 14); no `libwg-go` / `com.wireguard`.
- `verifyGplFree` covered 19 seam files in that run (now 22); `verifyJniSymbols` covers 17 external functions; merged
  debug manifest has no `VpnService`/`BIND_VPN_SERVICE` and keeps `TunnelService` +
  `FOREGROUND_SERVICE_SPECIAL_USE`; `AndroidConfig.TARGET_SDK = 37` and the manifest explicitly
  declares `ACCESS_LOCAL_NETWORK` (no `USE_LOOPBACK_INTERFACE`); merged/APK manifest reports
  `targetSdkVersion=37` + `ACCESS_LOCAL_NETWORK`, only `TunnelService` `specialUse`
  (`0x40000000`).

**Device validation runs (2026-12-20).** Four runs (API 37 as the third and fourth) plus a
post-review-fix rerun of the fourth-run checks on the final APK: the first and
second on disposable API 35 (Android 15) `google_apis` x86_64 emulators (the second with a
post-fix re-run of its harness), the third on a disposable API 37 (Android 17) 16 KB-page
`google_apis_playstore_ps16k` x86_64 emulator with the app still targeting SDK 36 (historical),
and the fourth on the same API 37/16 KB image with the targetSdk 37 LNP build; all used temporary
instrumentation harnesses (**not committed**; deleted). **These runs predate the global-only
WebView routing/relay model; their per-session relay lifecycle observations (relay closing on last
session/tunnel stop) are historical and superseded by the committed E2E harness's global-mode
runs.** They covered the matrix below against API 35 x86_64 and (third and fourth runs + rerun)
API 37/16 KB x86_64; see §16 for exact pass/partial/not-tested boundaries.

- **First run (historical; superseded where noted).** Emulator with `-dns-server` pointed at
  `vpn-lab-7f3a` (tunnel `10.66.0.0/24`, server `10.66.0.1`, client `10.66.0.2`):
  `DeviceLabValidationTest` 9/9 pass, `DeviceLabColdStartTest` 1/1 pass, plus a host-issued
  `am force-stop` live-kill check. Fixed a real device blocker
  (`AndroidKeyStoreProfileCipher`: `KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,
  ANDROID_KEYSTORE)` instead of the single-arg form, which threw `NoSuchAlgorithmException` on
  device and blocked every import) and found the IP-literal WebView SOCKS5 failure (`§2.1/§10`),
  **now fixed** by the HTTP relay; its SOCKS5/two-listener observations are superseded.
- **Second run and post-fix re-run (`vpn-lab-sw` incus WireGuard lab; 79/79 checks PASS each).**
  The post-fix re-run executed the same harness after the relay/manager review fixes and matched
  the second run's checks/values. Current evidence logs:
  `/tmp/opencode/vpn-lab-sw/logs/rerun-result.txt`, `rerun-http-excerpt.jsonl`,
  `rerun-sentinel-excerpt.jsonl`; the prior second-run logs remain as `final-result.txt`,
  `final-http-excerpt.jsonl`, `final-sentinel-excerpt.jsonl` (temporary working-tree logs) and its
  lab server logs are archived under `archive-before-rerun/` (`http.log.before-rerun`,
  `sentinel.log.before-rerun`). Verified tunnel UP and all 31
  WebView/Service Worker server requests remote `10.66.0.2` (no direct egress); hostname and
  IP-literal HTTP/HTTPS (`http(s)://10.66.0.81/page`, `http(s)://webview.test/page`) all loaded
  their markers with no `ERR_SOCKS_CONNECTION_FAILED`/`ERR_PROXY_CONNECTION_FAILED`; ServiceWorker
  over HTTPS with a locally generated CA trusted as a **user CA** (`http://sw.localhost/` fallback
  not needed): `https://sw.test/` `isSecureContext=true`, SW available/registered/ready/controller,
  SW-intercepted `/sw-echo`, SW network fetch `/sw-network`, page fetch `/echo`, XHR POST and
  cookie all worked through tunnel `10.66.0.2` with no 407/auth failures; mitigation ON/OFF and
  per-source resolver matched the expected matrix with prefs persisted; relay lifecycle/security
  (shell UID 2000 reached the relay unauthenticated while a session was alive and loaded the
  marker, after last session close the relay endpoint was null/refused in 1 ms (0 ms in the
  post-fix re-run), after `disconnect()` closed in 16 ms (14 ms in the post-fix re-run), sentinel
  saw no direct request when the tunnel was down with a
  dead relay configured (`net::ERR_PROXY_CONNECTION_FAILED`), `acquireWebViewSession` after
  disconnect failed `USER_DISCONNECTED`). HTTPS CA findings (observed behaviour; no Chromium
  internal error codes claimed): a 10-year leaf certificate failed TLS/certificate validation, a
  regenerated 365-day leaf loaded HTTPS pages; with the CA in the **system** store HTTPS pages
  loaded but the Service Worker script fetch failed TLS (`An SSL certificate error occurred when
  fetching the script`); moving the CA to the **user-only** store (system CA + Conscrypt APEX
  bind mount removed; final `TRUST_DIAG`: `apexCA=false apexCount=145 sysCA=false userCA=true
  trustManagerTotal=146`) fixed the HTTPS page and SW registration. Mitigation ON: main-frame `RTCPeerConnection`/`webkitRTCPeerConnection`/`RTCDataChannel`/
  `WebTransport` are `undefined` non-writable/non-configurable, while `fetch`/XHR/WebSocket/
  `MediaStream`/`getUserMedia` remain functions; OFF: main-frame types are functions and SW/tunnel
  still work. Worker/SW scope confirmed: SW `rtc:undefined` but `webTransport:function`; dedicated
  worker `hasRTCPeerConnection:false`, `hasWebTransport:true`; SharedWorker is unavailable in
  WebView 124 — the document-start script does not run in Service Worker/worker globals, so
  `WebTransport` there remains a constructor (residual gap; network WebTransport is still blocked
  by the HTTP-only proxy).
- **Third run — API 37 / 16 KB (`vpn-lab-api37` incus WireGuard lab; 61/61 checks PASS).**
  Disposable AVD `vpnlab-api37` (`system-images;android-37.0;google_apis_playstore_ps16k;x86_64`,
  API 37 / Android 17 build `CE2A.260420.050`, user/dev-keys, `ro.debuggable=0`, `ro.secure=1`,
  non-root Play Store image, shell uid 2000; `getconf PAGE_SIZE=16384`, props `16384/16384`,
  cmdline `page_shift=14`; WebView `145.0.7632.218`, GMS 26.11.36, Play Store 55.1.11-34); lab
  tunnel client `10.77.0.2`, server `10.77.0.1`, tunnel-only endpoints `10.77.0.81`, sentinel
  `10.55.6.93:8080`. Harness run 2 passed **61/61** checks (run 1 had 42 pass / 18
  harness-script failures fixed in the harness, not production; no production code changes) and
  cold install/launch passed with no `FATAL`/`UnsatisfiedLinkError`/`dlopen`/`CANNOT LINK`/
  linker errors; `libam-go.so` mapped from `base.apk` at a 16 KB-aligned offset (nativeloader
  ok; the only WG Tunnel `.so` mapped at runtime in proxy mode). Static 16 KB: `zipalign -c -P 16
  -v 4` Verification successful; all x86_64 and arm64-v8a APK native libs Stored/uncompressed,
  every `PT_LOAD` `p_align=0x4000`, `extractNativeLibs=false` (final-APK static evidence
  `/tmp/opencode/vpn-lab-lnp/logs/lnp-static-16kb.txt`: both x86_64 and arm64-v8a APKs, 20 `.so`
  per ABI, 16 KB-aligned data offsets; `libam.so`/`libam-quick.so`/`libhev-socks5-tunnel.so` are
  statically packaged and aligned but not mapped in proxy mode).
  Runtime: tunnel `UP`; raw proxy 200 remote `10.77.0.2` / unauthenticated 407; merged manifest
  has `FOREGROUND_SERVICE_SPECIAL_USE`, `ACCESS_LOCAL_NETWORK` (from AAR), `TunnelService`
  specialUse + `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`, no `VpnService`/`BIND_VPN_SERVICE`;
  `ACCESS_LOCAL_NETWORK` was declared but `granted=false`/appop `ignore` with no prompt/denial
  while app targetSdk 36, and tunnel UDP to underlay + tunneled traffic worked; FGS notification
  observed at proxy id `0x5611` (`22033`, prior API 35 id `0x5610`), channel `komikun_vpn`, title
  `Local tunnel`, `TunnelService isForeground=true foregroundId=22033 types=0x40000000`;
  `POST_NOTIFICATIONS` denied on fresh install and granted for the notification check. WebView
  `PROXY_OVERRIDE`/`DOCUMENT_START_SCRIPT` true; HTTP/HTTPS hostname and IP-literal markers
  loaded with strict TLS (no SSL bypass) after a lab CA was installed as user CA via Settings UI
  (non-root API 37 blocks direct CertInstaller CA install: `Install CA certificates in Settings`);
  ServiceWorker `https://sw.test/` strict TLS `isSecureContext=true` registered/active/controller
  with `/sw-echo`, `/sw-network`, `/sw-log` through tunnel `10.77.0.2`; `http://sw.localhost/` also
  secure context with working SW/controller; fetch/XHR POST/cookie through tunnel (`POST
  /post?x=1` 200 remote `10.77.0.2`, cookie readback); all 68 post-setup server requests remote
  `{10.77.0.2: 65, 10.77.0.3: 3}` with no direct egress and sentinel saw no app/emulator direct
  hits; mitigation ON main-frame `RTCPeerConnection`/`webkitRTCPeerConnection`/`RTCDataChannel`/
  `WebTransport` `undefined` non-writable/non-configurable while `fetch`/XHR/WebSocket/
  `MediaStream`/`getUserMedia` remain functions, OFF all four functions; SW globals RTC types
  `undefined` but `WebTransport` function, blob worker `WebTransport` `undefined` under
  mitigation ON / function OFF, SharedWorker unavailable in WebView 145; relay loopback-only
  ephemeral, shell uid 2000 reached it unauthenticated and loaded the marker, endpoint
  null/listener gone/`nc` Connection refused after last session close and after Disconnect
  broadcast, dead relay with override set gave WebView `ERR_PROXY_CONNECTION_FAILED` and no
  sentinel hit, `acquireWebViewSession` gave `USER_DISCONNECTED`; reconnect `credGen 1→2` with old
  credentials 407 and tunnel working; profile switch LabA→LabB (`gen 2→3`, egress `10.77.0.3`)
  left a held raw WebView session failing closed (`ERR_PROXY_CONNECTION_FAILED`, relay stopped)
  until re-acquired then worked, switch back egress `10.77.0.2`, Disconnect broadcast → DOWN.
  API 37 differences: CertInstaller redirects CA install to Settings, proxy-mode notification id
  `0x5611` (prior API 35 doc recorded `0x5610`), 16 KB page image/non-root Play Store. Evidence
  logs:
  `/tmp/opencode/vpn-lab-api37/logs/api37-*` (`api37-summary.txt`, `api37-result-run2.txt`,
  `api37-harness-run2.txt`, `api37-logcat-run2.txt`, `api37-cold-launch-logcat.txt`,
  `api37-device-info.txt`, `api37-merged-manifest-snippet.txt`, `api37-ca-trust-notes.txt`,
  `api37-http-summary.txt`, `api37-sentinel-summary.txt`).
- **Fourth run — targetSdk 37 LNP (API 37 / 16 KB, current).** Same disposable API 37 / Android
  17 16 KB x86_64 image plus a disposable WireGuard lab; targetSdk 37 build; host-side local gates
  passed (final evidence `/tmp/opencode/vpn-lab-lnp/logs/lnp-host-gates.txt`: `BUILD SUCCESSFUL`,
  `spotlessApply`/`spotlessCheck`, `:core:vpn` 336 tests, `:core:common` 62, `:app` 1675 (1
  skipped), `:app:compileDebugKotlin`, `:app:assembleDebug`, `verifyGplFree`, clean
  `git diff --check`; host gates are separate from the device logs).
  **Method:** fresh install + `dumpsys`/manifest checks, cold launch, a temporary test Activity
  (removed) for the OS `ActivityResultContracts.RequestPermission` dialog and Settings intent
  resolution, a harness against the lab (ungranted, public, `.local`, granted, revocation), and
  `adb shell pm revoke`/`pm grant`; `SettingsVpnScreen` Compose navigation was not driven on the
  device (source wiring tests + standalone dialog + intent resolution). **Results:** fresh install
  `versionCode=83 minSdk=26 targetSdk=37`; `ACCESS_LOCAL_NETWORK` is a `dangerous` runtime
  permission `granted=false`; no `USE_LOOPBACK_INTERFACE`, no `VpnService`/`BIND_VPN_SERVICE`;
  `FOREGROUND_SERVICE_SPECIAL_USE` granted; APK manifest `targetSdkVersion=37` +
  `ACCESS_LOCAL_NETWORK`; only `TunnelService` specialUse (`0x40000000`); cold launch MainActivity
  ~2.5 s with no FATAL/linker/16 KB errors, `libam-go.so` mapped from `base.apk` at a 16 KB-aligned
  offset (nativeloader ok) — runtime logcat maps only `libam-go.so` on the x86_64 emulator;
  `libam.so`/`libam-quick.so`/`libhev-socks5-tunnel.so` are statically packaged/16 KB-aligned but
  not mapped in proxy mode, while final-APK static evidence
  `/tmp/opencode/vpn-lab-lnp/logs/lnp-static-16kb.txt` confirms `zipalign -c -P 16 -v 4` OK for
  both x86_64 and arm64-v8a APKs, all 20 `.so` per ABI stored/uncompressed with 16 KB-aligned
  local-header data offsets and every `PT_LOAD` `p_align=0x4000`; no auto permission prompt at
  launch; FGS specialUse notification active (id `22033`/`0x5611`, channel `komikun_vpn`, types
  `0x40000000`). Ungranted
  `LocalNetworkPermissionState(enforced=true, granted=false)`: manual connect to LAN endpoint
  `10.55.6.158` → `VpnRouteException LOCAL_NETWORK_PERMISSION_REQUIRED`,
  `ERROR`/`lastFailureCode` same, message exact (no endpoint/key/credential leak), no WG
  handshake, no sentinel/direct hit; on-demand `acquireSessionLease` →
  `KunRouteException LOCAL_NETWORK_PERMISSION_REQUIRED`; routed OkHttp failed the same before
  connect with no sentinel hit; `.local` (`peer.local`) failed the same typed failure **before
  any DNS query**; loopback `127.0.0.1` IPv4/IPv6 `ServerSocket`/`Socket` worked ungranted; public
  endpoint `192.0.2.1:51820` (TEST-NET) ungranted → `TUNNEL_ERROR` handshake timeout (~5.3 s), not
  a permission error; no permission dialog during connect/on-demand. Permission flow (temporary
  standalone test Activity using `ActivityResultContracts.RequestPermission`, removed): API 37
  `com.google.android.permissioncontroller` dialog "Allow app.komikun.dev.test to find, connect
  to, and determine the relative position of nearby devices?" — Deny left the test package
  `app.komikun.dev.test` at `granted=false`, Allow set it `granted=true` (the dialog run did not
  attempt or observe a tunnel start; app ungranted fail-closed is verified separately in the
  ungranted harness); Settings link `ACTION_APPLICATION_DETAILS_SETTINGS` with
  `package:app.komikun.dev` resolved to `com.android.settings/.applications.InstalledAppDetails`.
  Granted: LabA connect → `TunnelPhase.UP` generation 1, WG latest-handshake nonzero; tunneled
  OkHttp `http://10.88.0.81/echo` and `http://webview.test/echo` → 200 remote `10.88.0.2` (WG
  proxy DNS resolved `webview.test` via `10.88.0.53`); WebView session `usesProxy`/`isValid`,
  loopback relay `127.0.0.1:43209` raw proxy request → 200 remote `10.88.0.2`, relay closed; no
  sentinel leak. **`.local` granted partial/lab blocker:** blocked before the tunnel with
  `ENDPOINT_RESOLUTION_FAILED: Timed out resolving the peer endpoint hostname` (not LNP); direct
  harness resolution `peer.ddns.test` 19 ms / `public.test` 15 ms, `peer.local` 21425 ms (Android
  mDNS attempts + repeated AAAA forwarding with no NODATA) vs app 10 s `HOST_RESOLVE_TIMEOUT_MS`;
  pre-resolution LNP gate verified ungranted (no DNS query) — granted `.local` end-to-end remains
  unvalidated for lab DNS/Android-resolver timing, not a permission failure. Revocation: real
  `adb shell pm revoke ... ACCESS_LOCAL_NETWORK` while UP caused Android to kill the app process
  (`ActivityManager: Killing ... permissions revoked`; no app FATAL/SecurityException, no sentinel
  hit, tunnel/relay died with process — fail-closed); in-process probe-swap revocation after
  `refreshLocalNetworkPermission()` → `ERROR`/`LOCAL_NETWORK_PERMISSION_REQUIRED` with exact
  message, relay null, session invalid, old relay port refuses, routed request and new WebView
  acquire failing typed, no sentinel hit; restore granted → `IDLE`/`lastFailureCode=null`,
  reconnect `UP`, traffic `10.88.0.2`. After a real revoke a fresh process was `IDLE`, connect
  failed permission `ERROR`, `pm grant` + refresh → `IDLE`/null, retry connect → `UP`
  (`echo?lnp=after-regrant` 200 remote `10.88.0.2`, no sentinel leak). Host unit tests all passed
  (see host-gate evidence above; `lnp-host-gates.txt`).
  **Post-review-fix device rerun (final APK, same API 37 / 16 KB x86_64 emulator + disposable
  lab):** key LNP checks were repeated with identical behaviour. Fresh install
  `targetSdk=37`/`ACCESS_LOCAL_NETWORK` `dangerous`/`granted=false`
  (`lnp-rerun-dumpsys-package-fresh.txt`, `lnp-rerun-permission-props.txt`); ungranted manual
  connect, on-demand `acquireSessionLease`, routed OkHttp and a new WebView session all failed
  typed `LOCAL_NETWORK_PERMISSION_REQUIRED` with the exact static message and no WG
  handshake/sentinel/direct hit, `.local` (`peer.local`) failed the same typed failure before any
  DNS query (no `peer.local` query in the rerun DNS window) and loopback `127.0.0.1` IPv4/IPv6
  `ServerSocket`/`Socket` worked ungranted (`lnp-rerun-ungranted.txt`,
  `lnp-rerun-dns-excerpts.txt`); public endpoint `192.0.2.1:51820` gave `TUNNEL_ERROR` handshake
  timeout (5.46 s, not gated; `lnp-rerun-public.txt`); OS permission dialog Deny/Allow left the
  test package permission false/true (`testPkg=app.komikun.dev.test`; no tunnel start in that
  dialog run) and `ACTION_APPLICATION_DETAILS_SETTINGS` resolved to `InstalledAppDetails`
  (`lnp-rerun-permission-flow.txt`); granted LabA connect reached `UP` generation 1, tunneled
  OkHttp `http://10.88.0.81/echo` and `http://webview.test/echo` returned 200 remote `10.88.0.2`,
  WebView session `usesProxy=true`/`isValid=true` with loopback relay `127.0.0.1:41901` raw
  request 200 remote `10.88.0.2`, relay endpoint null after session close, Disconnect → `DOWN`
  (`lnp-rerun-granted.txt`, `lnp-rerun-http-excerpts.txt`); in-process probe-swap revocation via
  `refreshLocalNetworkPermission()` → `ERROR`/`LOCAL_NETWORK_PERMISSION_REQUIRED` exact message,
  relay stopped/endpoint null, session invalid, old relay port refused, routed OkHttp and new
  WebView acquire typed failures, no sentinel hit; restore grant → `IDLE`/`lastFailureCode=null`,
  retry connect `UP` generation 2 with traffic `10.88.0.2` (`lnp-rerun-revocation-sim.txt`);
  sentinel unchanged (`lnp-rerun-sentinel-excerpts.txt`). Granted `.local` end-to-end was not
  rechecked in this rerun (same lab resolver-timing blocker).
  **Evidence logs:** `/tmp/opencode/vpn-lab-lnp/logs/lnp-*`: `lnp-dumpsys-package-fresh.txt`,
  `lnp-manifest-xmltree.txt`, `lnp-access-local-net-permission-properties.txt`,
  `lnp-coldlaunch-*.log/txt`, `lnp-harness-ungranted.txt`, `lnp-harness-public.txt`,
  `lnp-harness-permission-flow.txt`, `lnp-harness-granted.txt`, `lnp-harness-real-revoke.txt`,
  `lnp-harness-revocation-sim.txt`, `lnp-harness-after-revoke.txt`,
  `lnp-harness-resolve-local.txt`, `lnp-harness-fgs.txt`, `lnp-http-excerpts.txt`,
  `lnp-sentinel-excerpts.txt`, `lnp-dns-excerpts.txt`, static 16 KB
  `lnp-static-16kb.txt`, host gates `lnp-host-gates.txt`, and post-review rerun
  `lnp-rerun-*` (`lnp-rerun-dumpsys-package-fresh.txt`, `lnp-rerun-permission-props.txt`,
  `lnp-rerun-ungranted.txt`, `lnp-rerun-dns-excerpts.txt`, `lnp-rerun-public.txt`,
  `lnp-rerun-permission-flow.txt`, `lnp-rerun-granted.txt`, `lnp-rerun-http-excerpts.txt`,
  `lnp-rerun-sentinel-excerpts.txt`, `lnp-rerun-revocation-sim.txt`, `lnp-rerun-wg-show.txt`,
  `lnp-rerun-wg-before.txt`).
- **Remaining gaps after fourth (API 37/16 KB targetSdk 37) run:** Play Console Local Network
  declaration (out-of-repo console action required for API 37+ apps using `ACCESS_LOCAL_NETWORK`;
  deadline August 2027); arm64/physical device (x86_64 emulators only; arm64/physical 16 KB still
  unvalidated); runtime loading of `libam.so`/`libam-quick.so`/`libhev-socks5-tunnel.so` not
  exercised in proxy mode (final-APK static 16 KB alignment verified for x86_64+arm64-v8a in
  `lnp-static-16kb.txt`; runtime cold-launch logcat maps only `libam-go.so`); granted
  `.local` endpoint end-to-end (lab DNS/Android resolver timing: `peer.local` resolution 21425 ms
  vs 10 s app timeout; pre-resolution LNP gate verified ungranted, but granted `.local` completes
  unvalidated and was not rechecked in the post-review rerun); real `SettingsVpnScreen` Compose UI
  navigation on a device (source wiring tests + test-Activity OS dialog + Settings intent
  resolution only); real `pm revoke` graceful in-process
  retire (Android kills the process; graceful retire observed only via the probe-swap in-process
  path); CA install on non-root API 37 requires Settings UI; real Cloudflare + real extension;
  SW-global `WebTransport` constructor not shadowed (document-start does not run in SW globals;
  blob worker matched ON undefined/OFF function on API 37; network WebTransport still blocked by
  HTTP-only proxy); SharedWorker unavailable in WebView 124/145; system-VPN coexistence; full
  sync/background; Android 14/16 FGS/DND; secondary process; app UI screens not driven by the
  device harness (underlying seams validated); actual WebTransport traffic not exercised beyond
  constructor probing; unsupported `PROXY_OVERRIDE`/`DOCUMENT_START_SCRIPT` fail-closed not
  exercised on device; STUN/QUIC/UDP capture observations remain from the first run (not
  re-measured in later runs).
- The JVM tests still never load the Android-ABI `.so`s or run a real WebView/engine; the only
  committed instrumented test in the repo remains `OcrBakeArchiveTest` (device-only).

## 16. Device validation matrix (merge blockers)

Each item must be run on a real device/emulator (arm64 + x86_64 as available) before this feature
is claimed device-verified; record the outcome per build. The **committed E2E harness** in §16.1
automates a subset of these items (runnable locally and in CI); the rest stay manual/physical —
its per-item coverage matrix says which is which:

1. **DNS leak / Private DNS**: strict Private DNS on and off; profile with numeric DNS, numeric
   override, and app DoH provider (Cloudflare/Google/Control D); verify tunnel traffic resolves
   only through the selected resolver (no system DNS fallback), `NO_DNS` refuses start, DoH
   bootstrap literals work, DoQ absent; direct traffic still uses OkHttp DoH/system DNS. App DoH
   must be resolved through the tunnel: the WG Tunnel DoH dial runs inside the gVisor netstack
   (§9), the lab checks the DoH listener sees the query from a tunnel remote, no system/profile
   DNS query for the DoH test host and no underlay packet to the provider bootstrap IPs (§16.1);
   full-path TLS resolution depends on the Go backend trusting the lab user CA and may be
   dial-only/limited on device until proven.
2. **Cloudflare POST/XHR/cookie handoff**: a Cloudflare-protected source triggers the hidden
   WebView, solves the challenge through the HTTP relay override while the app is armed, returns
   cookies to the OkHttp client, and fails closed on a `FAIL` tag/unsupported WebView.
3. **Wi-Fi ↔ cellular handover + hostname endpoint**: a live hostname-endpoint tunnel restarts
   once after the debounce and re-resolves on the new network; a numeric-endpoint tunnel does
   not auto-restart; in-flight requests fail/retry safely; session/keep-alive leases survive.
4. **DNS/MTU edit or profile switch while HTTP/2 keep-alive active**: old generation calls are
   aborted (tracked handles), request leases invalidated, old tunnel stopped, pools evicted,
   fresh credentials, no request replayed or downgraded; new calls use fresh client/token.
5. **External app reaching the WebView loopback relay / tunnel HTTP port**: from another app with
   network permission, attempt to connect to the relay and HTTP ports while the feature and global
   WebView tunneling are on; confirm the relay is loopback-only/unauthenticated as documented (any
   local app can proxy through the tunnel during the whole enabled period), the WG Tunnel HTTP port
   requires the rotating credentials, the WebView relay stays bound and returns 502 while the
   tunnel is down/starting/draining/error/no profile/LNP-blocked/disconnected, and the relay closes
   only on global-mode deactivation (feature off or WebView tunneling off, after the override clear)
   or host close; confirm no SOCKS listener exists. Also confirm the **extension relay**'s wider
   exposure: it is an unauthenticated loopback listener for the whole tunnel-ready period and
   closes on tunnel stop/feature disable/profile change, and that it strips caller proxy/hop-by-hop
   headers before reaching the origin. Connection caps/timeouts bound but do not eliminate local
   contention (local DoS residual).
6. **WebRTC / WebTransport / QUIC / ServiceWorker leak checks**: on a tunnel-required WebView
   page with mitigation ON (global default or source `ENABLED`), verify
   `window.RTCPeerConnection`, `webkitRTCPeerConnection`, `RTCDataChannel` and `WebTransport` are
   `undefined` non-writable non-configurable in the main frame and iframes, while
   `MediaStream`/normal media APIs, `fetch`/XHR/POST/cookies/`WebSocket`/ServiceWorker keep
   working; with mitigation OFF (global off or source `DISABLED`) verify the script is skipped
   (types are functions) while routing/proxying continues; verify a direct-route WebView is never
   injected regardless of setting; verify extension-created unmanaged WebViews are never injected
   and are unaffected by the global/per-source setting; verify source override wins in both
   directions and applies to newly created app WebViews (existing not retroactively updated);
   verify a WebView without
   `DOCUMENT_START_SCRIPT` skips gracefully (no crash; RTCPeerConnection may remain — documented
   limitation); verify the worker/SW scope gap (document-start does not run in Service Worker or
   dedicated/shared worker globals; `WebTransport` constructor remains there, though network
   WebTransport is still blocked by the HTTP-only proxy); verify ServiceWorker over HTTPS with a
   trusted user CA (`isSecureContext`, registration/controller, intercept/network fetch, page
   fetch, XHR POST, cookie through the tunnel, no 407); attempt QUIC and UDP; verify behavior
   matches the known caveats (UDP not proxied; QUIC disabled/fallback) and no unexpected direct
   path opens; verify old sockets behavior.
7. **Single tunnel / on-demand notification / background FGS / port / probe**: background
   (app-swiped or idle) on-demand start, notification permission denied/DND, Android 14/15/16
   FGS restrictions, port conflict/probe failure rotation to fresh ports (and client/source
   regeneration), `PROXY_PORT_UNAVAILABLE`/`PROXY_PROBE_FAILED` fail closed.
8. **Profile switch and credential rotation**: switch profiles while source/tracker/WebView
   clients are live; verify old tunnel stops, credentials rotate, live authenticator answers the
   new 407, stale credentials are refused (no replay), port generation stays stable unless
   rotation occurs.
9. **Source/global Direct ↔ tunnel source regeneration and cached clients**: flip master switch
   and per-source mode; verify extensions/source map rebuild, `HttpSource` client cache,
   trackers (`ClientBoundApi`), paging sources, Coil loader, audio/OCR/installer targets and
   EHConfigurator all pick up the new token; no cached direct client leaks after arming and no
   cached proxy client rides after direct.
10. **Sync targets fail closed / background restrictions**: enable SyncYomi and WebDAV targets
    and run sync with no active profile / a failing tunnel / background execution; verify
    `NO_ACTIVE_PROFILE`/tunnel failure rather than direct fallback; default-direct sync works
    while armed; background start restrictions surface typed errors.
11. **Google Drive direct**: with the tunnel armed, run Google Drive sync and confirm the Drive
    transport is not proxied (direct system network); the UI copy says direct only / not routed
    through the tunnel and there is no app-side block in v1.
12. **System VPN coexistence / double tunnel**: fake/real system VPN active with
    `ALLOW_WITH_WARNING` (proxy rides above OS TUN; warning shown) and `BLOCK_WHEN_VPN_ACTIVE`
    (start refused, live tunnel retired, no auto-restart); verify no `VpnService` slot or consent
    is created by komi-kun.
13. **`http://` accepted by WebView `ProxyController` or fail closed**: on old/new WebView
    versions (supported/unsupported `PROXY_OVERRIDE`), verify `http://127.0.0.1:<relayPort>` is
    accepted and applied and hostname/IP-literal pages load through the relay, or the app gate
    blocks with `WEBVIEW_PROXY_UNAVAILABLE`/`WEBVIEW_PROXY_FAILED` and never loads direct; verify
    the process-wide override is installed once for the whole enabled period (surviving tunnel
    stop / app session close / background grace, failing closed 502 while down), that direct
    WebViews open only after a confirmed clear when global mode is off, and that the
    direct-vs-proxy transition edge (`WEBVIEW_BUSY` bounded wait) is closed/fail-safe while normal
    global mode has no per-session conflict. Also verify cold-start async apply/warm retry
    (`WebViewGlobalModeRetryPolicy`).
14. **16 KB page loading**: on a 16 KB-page device/boot image, verify the WG Tunnel native libs
    (`libam-go.so`, `libam.so`, `libam-quick.so`, `libhev-socks5-tunnel.so`) load and the tunnel
    starts (APK alignment is 0x4000; device loader is the proof).
15. **Profile import/paste/encryption/undecryptable**: SAF and paste at/over the 256 KiB cap,
    malformed configs (no key material in errors/warnings), wg-quick/app-list/unsupported
    warnings, rename/delete/active, keystore loss → `PROFILE_UNDECRYPTABLE` and re-import,
    blob path outside backup, no decryptable config in backup/SyncYomi.
16. **Process death**: kill the process while the tunnel is up; relaunch → `IDLE`, no auto
    resume/connection, sticky `TunnelService` does not resurrect a tunnel, provider reinstalled
    once per main process.
17. **Notification permission / FGS Android 14/15/16**: POST_NOTIFICATIONS denied, DND, FGS
    start restrictions (`ForegroundServiceStartNotAllowedException` wrapped as typed
    `TUNNEL_ERROR`), Disconnect action works and latches `DOWN`.
18. **Secondary process caveat**: the `:error_handler` process installs no provider and carries
    no app traffic; verify no client/tunnel is built there and no `VpnHost` is constructed.
19. **WebView loopback relay + local/private ranges + override lifecycle**: WebView requests to
    localhost/private IPs and IP-literal destinations are proxied (no implicit bypass; no SOCKS5
    failure); the global relay/override stay installed and the relay stays bound for the whole
    enabled period (not tied to an app WebView session; closing the last app session or the 5 s
    background grace releases only the app session lease), failing closed 502 while the tunnel is
    down/starting/draining/error/no profile/LNP-blocked/disconnected, and stopping only when
    global mode is deactivated after a confirmed clear; WebView sockets opened before a route
    change may survive (document/observe); app-gated direct WebViews open only after a confirmed
    clear when global mode is off, and the upstream direct-alignment proxy works through the
    shared coordinator while VPN global mode is off.
20. **API 37 Local Network Protection (LNP)**: on an API 37+ device with the app targeting API 37+,
    verify `ACCESS_LOCAL_NETWORK` is declared (dangerous, not granted on fresh install), no
    `USE_LOOPBACK_INTERFACE` is declared (loopback is exempt), launch/connect/on-demand never prompt; ungranted local
    literal and `.local` endpoints fail closed typed `LOCAL_NETWORK_PERMISSION_REQUIRED` before
    handshake (`ERROR` without backoff/circuit, no endpoint/key leak, `.local` makes no DNS query),
    routed OkHttp/WebView fail typed; loopback works ungranted; a public endpoint is not gated;
    the user-initiated Connect/Request dialog deny/allow and Settings link behave; granted tunnel
    reaches `UP` with traffic through the tunnel; revoking via `pm revoke`/`refresh` retires
    fail-closed (or Android kills the process) with no direct fallback; regrant recovers; `.local`
    granted end-to-end works (or its resolver timing blocker is recorded); Play Console Local
    Network declaration is completed out-of-repo (API 37+ apps using `ACCESS_LOCAL_NETWORK`,
    deadline August 2027).
21. **Extension-created HTTP clients (process-default `ProxySelector`)**: verify a bare
    `OkHttpClient()` inside the app process (no explicit proxy/selector/authenticator) follows the
    feature state — feature off → delegated/system path (direct sentinel); armed with a profile but
    tunnel not UP → dead loopback proxy `127.0.0.1:1`, request fails closed, no direct/tunnel
    sentinel hit and **no tunnel auto-start**; tunnel UP → routed through the separate extension
    loopback relay to the tunnel sentinel, with caller `Proxy-Authorization`/`Proxy-Connection`/
    hop-by-hop headers stripped at the origin; tunnel stopped while armed → fail closed with the
    relay closed; feature disabled → delegation resumes, relay closed. Confirm loopback/local
    destinations stay direct (no DNS), the process-default wrapper is installed once by
    `App.onCreate` in the main process only, and the unauthenticated extension relay is exposed
    for the whole tunnel-ready period (documented trade-off). Documented limits (not covered):
    explicit `.proxy(...)`/`.proxySelector(...)`, clients built before install, raw sockets
    (including raw SMB/CIFS TCP/445)/native/bundled HTTP stacks, extension WebViews/external
    intents via the selector, per-source `DIRECT` inference, pooled/cached connections before
    enable, arbitrary `HttpURLConnection` selector usage; custom `Dns` for LAN hostnames is
    ignored on proxied routes (proxy/CONNECT resolves in the tunnel; needs source `DIRECT` or a
    public host); Google Drive stays direct via `Proxy.NO_PROXY` (which also bypasses the OS
    proxy).
22. **Global WebView routing for extension-created (unmanaged) WebViews + Cronet fallback**:
    verify a plain extension-style `WebView(context)` (no app gate/session/lease/mitigation)
    follows the installed global override — tunnels while the tunnel is UP, fails closed 502
    while the tunnel is down/no profile and recovers only after explicit connect (never starts
    the tunnel), goes direct when global WebView tunneling or the feature is off, and is not
    affected by per-source `DIRECT` (source OkHttp direct, WebView still tunnels); verify an
    unmanaged WebView may load directly if `PROXY_OVERRIDE` is unsupported or during the cold-start
    async apply window (documented residual; app-gated WebViews wait/fail closed); verify
    `newBuilder()`-derived source clients and direct-route clients carry a fresh selector identity
    distinct from app-default (and `newBuilder()` preserves the source client's identity), the
    network-share raw SMB/TCP-445 module is unsupported, and the Cronet guard falls back to
    OkHttp whose proxy path tunnels/fails closed/directs by route. The real Cronet runtime is
    **not** device-tested (no extension APK); the guard condition + actual OkHttp proxy path are
    proven by `cronetGuardDerivedSourceClientTunnelsViaOkHttp`.

### Validation run — 2026-12-20 (first run, historical; superseded where noted)

First-run observations below are kept for history; the SOCKS5/two-listener setup and IP-literal
failure were superseded by the HTTP-only WG Tunnel listener + loopback HTTP relay (second run).

**Setup.** Disposable incus container `vpn-lab-7f3a` (`10.55.6.186`): WireGuard server wg0
`10.66.0.1/24` UDP 51820, tunnel-only endpoints, dnsmasq/underlay DNS `.53`/`.54`, HTTP/HTTPS/WS/
challenge/QUIC/STUN sentinels and wg0/eth0 packet captures. Disposable API 35 (Android 15)
`google_apis` x86_64 emulator `emulator-5556`, WebView `124.0.6367.219`, `-dns-server
10.55.6.186`; direct vs tunnel egress distinguished by source IP (`10.55.6.1` vs `10.66.0.2`).
Committed production APK `app-x86_64-debug.apk` + temporary instrumentation harness (deleted
before commit): `./gradlew :app:assembleDebug :app:assembleDebugAndroidTest`, adb install, `am
instrument -e class komikun.vpn.DeviceLabValidationTest` (**OK, 9 tests**),
`DeviceLabColdStartTest` (**OK, 1 test**), `DeviceLabLiveKillTest` + host `am force-stop`.

**Fixed device blocker.** `AndroidKeyStoreProfileCipher` called single-arg
`KeyGenerator.getInstance(ANDROID_KEYSTORE)`, which throws `NoSuchAlgorithmException:
AndroidKeyStore KeyGenerator not available` on device and blocked every profile import; fixed to
`KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)`. Re-import,
decrypt and persistence across a cold restart verified on device. The IP-literal WebView SOCKS5
failure found in this run was fixed later the same day by the HTTP relay (second run below).

**Note: the 2026-12-20 runs below were executed on the pre-global-WebView code; their per-session
relay start/close observations are historical. Current behaviour is validated by the committed
E2E harness (2027-01-02, see "Committed E2E harness" below): the WebView relay stays bound for the
whole enabled period and closes only on global-mode deactivation.**

### Validation run — 2026-12-20 (second run + post-fix re-run, API 35)

**Setup / method.** Disposable API 35 (Android 15) `google_apis` x86_64 emulator plus the
`vpn-lab-sw` incus WireGuard lab (tunnel `10.66.0.2` client, server `10.66.0.1`, sentinels on
wg0/eth0); temporary uncommitted instrumentation harness deleted before commit. **79/79 checks
PASS** in the second run and again in a post-fix re-run of the same harness after the relay/manager
review fixes, with identical checks/values. Current evidence logs:
`/tmp/opencode/vpn-lab-sw/logs/rerun-result.txt`, `rerun-http-excerpt.jsonl`,
`rerun-sentinel-excerpt.jsonl`; prior second-run logs remain as `final-result.txt`,
`final-http-excerpt.jsonl`, `final-sentinel-excerpt.jsonl` and its lab server logs are archived
under `archive-before-rerun/` (`http.log.before-rerun`, `sentinel.log.before-rerun`). The runs
re-validated routing through the single authenticated HTTP listener + loopback HTTP relay: all 31
WebView/SW server requests were remote `10.66.0.2`; hostname and IP-literal HTTP/HTTPS
(`http(s)://10.66.0.81/page`, `http(s)://webview.test/page`) loaded markers with no
`ERR_SOCKS_CONNECTION_FAILED`/`ERR_PROXY_CONNECTION_FAILED`; HTTPS ServiceWorker worked with a
local CA trusted as a user CA (same SWRESULT/CA results in the post-fix re-run; details in the
matrix rows); mitigation ON/OFF and per-source resolver matched the expected matrix (same in the
post-fix re-run); relay exposure/lifecycle was probed from shell UID 2000 (unauthenticated reach
while a session lived, closed in 1 ms after last session and 16 ms after `disconnect()` in the
pre-fix second run, 0 ms and 14 ms in the post-fix re-run, endpoint null/refused; sentinel saw no
direct request with the tunnel down/dead relay → `ERR_PROXY_CONNECTION_FAILED`,
`acquireWebViewSession` after disconnect `USER_DISCONNECTED`).

### Validation run — 2026-12-20 (third run — API 37 / 16 KB, targetSdk 36 historical)

*Historical pre-global-WebView run; per-session relay observations superseded (see note above).*

**Setup / method.** Disposable AVD `vpnlab-api37` from
`system-images;android-37.0;google_apis_playstore_ps16k;x86_64`: API 37 / Android 17 build
`CE2A.260420.050` (user/dev-keys, `ro.debuggable=0`, `ro.secure=1`, non-root Play Store image,
shell uid 2000); `getconf PAGE_SIZE=16384`, props `16384/16384`, cmdline `page_shift=14`; WebView
`145.0.7632.218`, GMS 26.11.36, Play Store 55.1.11-34. Disposable incus WireGuard lab
`vpn-lab-api37` (client tunnel `10.77.0.2`, server `10.77.0.1`, tunnel-only endpoints
`10.77.0.81`, sentinel `10.55.6.93:8080`). Temporary uncommitted instrumentation harness deleted
before commit; harness run 2 **61/61 checks PASS** (run 1 had 42 pass / 18 harness-script
failures fixed in the harness, not production; no production code changes). Static 16 KB check:
`zipalign -c -P 16 -v 4` Verification successful; all x86_64 and arm64-v8a APK native libs
Stored/uncompressed, every `PT_LOAD` `p_align=0x4000`, `extractNativeLibs=false` (re-verified on
the final post-review APK: `/tmp/opencode/vpn-lab-lnp/logs/lnp-static-16kb.txt` — both x86_64 and
arm64-v8a APKs, 20 `.so` per ABI, 16 KB-aligned data offsets; runtime cold-launch logcat maps only
`libam-go.so` on the x86_64 emulator, while `libam.so`/`libam-quick.so`/`libhev-socks5-tunnel.so`
are statically packaged/aligned and not mapped in proxy mode).

**Results.** Cold install/launch passed (MainActivity displayed; logcat had no
`FATAL`/`UnsatisfiedLinkError`/`dlopen`/`CANNOT LINK`/linker errors); `libam-go.so` mapped from
`base.apk` at a 16 KB-aligned offset with nativeloader ok (the only WG Tunnel `.so` mapped at
runtime in proxy mode). Tunnel `UP`; raw authenticated proxy
200 remote `10.77.0.2`, unauthenticated 407. Merged manifest: `FOREGROUND_SERVICE_SPECIAL_USE`,
`ACCESS_LOCAL_NETWORK` (from AAR), `TunnelService` specialUse + `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`,
no `VpnService`/`BIND_VPN_SERVICE`. API 37 local network: declared, `granted=false`/appop
`ignore`, no prompt/denial observed, tunnel UDP to underlay + tunneled traffic worked (app targetSdk
36). FGS notification present (proxy-mode id `0x5611` / `22033`, prior API 35 id `0x5610`;
channel `komikun_vpn`, title `Local tunnel`, `TunnelService isForeground=true foregroundId=22033
types=0x40000000`); `POST_NOTIFICATIONS` default denied on fresh install and granted for the
notification check. WebView `PROXY_OVERRIDE`/`DOCUMENT_START_SCRIPT` true; HTTP/HTTPS hostname
and IP-literal pages (`http(s)://webview.test/page`, `http(s)://10.77.0.81/page`) loaded markers
with strict TLS on HTTPS (no SSL bypass) after the lab CA was installed as **user CA via Settings
UI** (non-root API 37 blocks direct CertInstaller CA install: `Install CA certificates in
Settings`); ServiceWorker `https://sw.test/` strict TLS `isSecureContext=true`,
registered/active/controller, `/sw-echo` + `/sw-network` + `/sw-log` through tunnel `10.77.0.2`,
`http://sw.localhost/` also secure context with working SW/controller; fetch/XHR POST/cookie
through tunnel (`POST /post?x=1` 200 remote `10.77.0.2`, cookie readback). All 68 post-setup
server requests remote `{10.77.0.2: 65, 10.77.0.3: 3}`, no direct; sentinel unchanged (no
app/emulator direct hits). Mitigation ON main-frame `RTCPeerConnection`/
`webkitRTCPeerConnection`/`RTCDataChannel`/`WebTransport` `undefined`
non-writable/non-configurable, `fetch`/XHR/WebSocket/`MediaStream`/`getUserMedia` functions; OFF
all four functions. SW globals: RTC types `undefined` but `WebTransport` function; blob worker
`WebTransport` `undefined` under mitigation ON / function OFF; SharedWorker unavailable in
WebView 145. Relay loopback-only ephemeral; shell uid 2000 unauthenticated `nc` probe reached
relay and loaded marker; after last session close and after Disconnect broadcast endpoint null,
listener gone, `nc` Connection refused; dead relay with override set → WebView
`ERR_PROXY_CONNECTION_FAILED`, no sentinel hit, `USER_DISCONNECTED`; reconnect `credGen 1→2`, old
credentials 407, tunnel works; second disposable WG peer `10.77.0.3` profile switch LabA→LabB
(`gen 2→3`, egress `10.77.0.3`): the raw held WebView session's loads fail closed after the profile
switch — relay stopped, `ERR_PROXY_CONNECTION_FAILED` — until a fresh session is acquired, then
work; the production `VpnWebViewGate` close/block/Retry path was not device-exercised (JVM/UI
wiring covers it); switch back egress `10.77.0.2`, Disconnect broadcast → DOWN.

**API 37 differences observed:** CertInstaller redirects CA install to Settings; proxy-mode
notification id `0x5611` (prior API 35 doc recorded
`0x5610`); 16 KB page image/non-root Play Store. **Not exercised in this run:** arm64/physical
16 KB; runtime loading of `libam.so`/`libam-quick.so`/`libhev-socks5-tunnel.so` (packaged and
16 KB-aligned but not mapped in proxy mode; WG Tunnel proxy backend loads only `libam-go.so`, and
`libhev-socks5-tunnel.so` belongs to the removed TUN path); API 37 local-network runtime
protection when targeting API 37; STUN/QUIC/UDP captures; port rotation; DND/Android 14/16 FGS
restrictions; system-VPN coexistence; full sync/background; secondary process; real Cloudflare.

**Evidence logs.** `/tmp/opencode/vpn-lab-api37/logs/api37-*`: `api37-summary.txt`,
`api37-result-run2.txt`, `api37-harness-run2.txt`, `api37-logcat-run2.txt`,
`api37-cold-launch-logcat.txt`, `api37-device-info.txt`, `api37-merged-manifest-snippet.txt`,
`api37-ca-trust-notes.txt`, `api37-http-summary.txt`, `api37-sentinel-summary.txt`.

### Validation run — 2026-12-20 (fourth run — targetSdk 37 LNP, API 37 / 16 KB, historical pre-global-WebView)

*Historical pre-global-WebView run; per-session relay observations superseded (see note above).*

**Setup / method.** Same disposable API 37 / Android 17 16 KB x86_64 emulator image and a disposable
WireGuard lab, building the app with `targetSdk 37` (`AndroidConfig.TARGET_SDK = 37`) and the
explicit `ACCESS_LOCAL_NETWORK` declaration; host-side local gates passed (evidence
`/tmp/opencode/vpn-lab-lnp/logs/lnp-host-gates.txt`: `BUILD SUCCESSFUL`, `spotlessApply`/
`spotlessCheck`, `:core:vpn` 336 tests, `:core:common` 62, `:app` 1675 (1 skipped),
`:app:compileDebugKotlin`, `:app:assembleDebug`, `verifyGplFree`, clean `git diff --check`; host
gates are separate from the device logs). Temporary uncommitted
instrumentation/harness code (including a standalone test Activity for the OS permission dialog)
was deleted before commit; `SettingsVpnScreen` Compose UI navigation was not driven on device
(source wiring tests + test Activity for the OS dialog + device Settings-intent resolution).
Method: fresh install + `dumpsys package`/manifest checks, cold launch, harness runs for ungranted
(local endpoint, on-demand, routed OkHttp, `.local`, loopback, public endpoint), permission flow
(Deny/Allow dialog, Settings intent), granted (tunnel + OkHttp + WebView/relay traffic), revocation
(`adb shell pm revoke`/`pm grant` and in-process probe-swap revocation via
`refreshLocalNetworkPermission()`).

**Results.** Fresh install: `versionCode=83 minSdk=26 targetSdk=37`;
`ACCESS_LOCAL_NETWORK` runtime permission `prot=dangerous`, `granted=false`; no
`USE_LOOPBACK_INTERFACE`, no `VpnService`/`BIND_VPN_SERVICE`; `FOREGROUND_SERVICE_SPECIAL_USE`
granted; APK manifest `targetSdkVersion=37` + `ACCESS_LOCAL_NETWORK`; only `TunnelService`
specialUse (`0x40000000`); cold launch MainActivity ~2.5 s with no FATAL/linker/16 KB errors,
`libam-go.so` mapped from `base.apk` at a 16 KB-aligned offset (nativeloader ok) — runtime logcat
maps only `libam-go.so` on the x86_64 emulator; `libam.so`/`libam-quick.so`/
`libhev-socks5-tunnel.so` are statically packaged/16 KB-aligned but not mapped in proxy mode.
Final-APK static evidence `/tmp/opencode/vpn-lab-lnp/logs/lnp-static-16kb.txt`: `zipalign -c -P 16
-v 4` OK for both x86_64 and arm64-v8a APKs, all 20 `.so` per ABI stored/uncompressed with
16 KB-aligned local-header data offsets and every `PT_LOAD` `p_align=0x4000`. No auto
permission prompt at launch; FGS specialUse notification active (id `22033`/`0x5611`, channel
`komikun_vpn`, types `0x40000000`). Ungranted
`LocalNetworkPermissionState(enforced=true, granted=false)`: manual connect to LAN endpoint
`10.55.6.158` → `VpnRouteException LOCAL_NETWORK_PERMISSION_REQUIRED`, `ERROR`/`lastFailureCode`
same, exact static message `Local network permission is required to reach this VPN peer endpoint`
(no endpoint/key/credential leak), no WG handshake, no sentinel/direct hit; on-demand
`acquireSessionLease` → `KunRouteException LOCAL_NETWORK_PERMISSION_REQUIRED`; routed OkHttp failed
the same before connect with no sentinel hit; `.local` (`peer.local`) failed the same typed
failure before DNS (no query); loopback `127.0.0.1` IPv4/IPv6 `ServerSocket`/`Socket` worked
ungranted; public endpoint `192.0.2.1:51820` (TEST-NET) ungranted → `TUNNEL_ERROR` handshake
timeout (~5.3 s), not a permission error; no permission dialog during connect/on-demand. Permission
flow (temporary test Activity using `ActivityResultContracts.RequestPermission`, removed): API 37
`com.google.android.permissioncontroller` dialog "Allow app.komikun.dev.test to find, connect to,
and determine the relative position of nearby devices?" — Deny left the test package
`app.komikun.dev.test` at `granted=false`, Allow set it `granted=true` (the dialog run did not
attempt or observe a tunnel start; app ungranted fail-closed is verified separately in the
ungranted harness); Settings link `ACTION_APPLICATION_DETAILS_SETTINGS` with
`package:app.komikun.dev` resolved to
`com.android.settings/.applications.InstalledAppDetails`. Granted: LabA connect →
`TunnelPhase.UP` generation 1, WG latest-handshake nonzero; tunneled OkHttp
`http://10.88.0.81/echo` and `http://webview.test/echo` → 200 remote `10.88.0.2` (WG proxy DNS
resolved `webview.test` via `10.88.0.53`); WebView session `usesProxy`/`isValid`, loopback relay
`127.0.0.1:43209` raw proxy request → 200 remote `10.88.0.2`, relay closed; no sentinel leak.
**`.local` granted partial/lab blocker:** blocked before the tunnel with
`ENDPOINT_RESOLUTION_FAILED: Timed out resolving the peer endpoint hostname` (not LNP); direct
harness resolution `peer.ddns.test` 19 ms / `public.test` 15 ms, `peer.local` 21425 ms (Android
mDNS attempts + repeated AAAA forwarding with no NODATA) vs app 10 s `HOST_RESOLVE_TIMEOUT_MS`;
pre-resolution LNP gate verified ungranted (no DNS query) — granted `.local` end-to-end remains
unvalidated for lab DNS/Android-resolver timing, not a permission failure. Revocation: real
`adb shell pm revoke ... ACCESS_LOCAL_NETWORK` while UP caused Android to kill the app process
(`ActivityManager: Killing ... permissions revoked`; no app FATAL/SecurityException, no sentinel
hit, tunnel/relay died with process — fail-closed); in-process probe-swap revocation after
`refreshLocalNetworkPermission()` → `ERROR`/`LOCAL_NETWORK_PERMISSION_REQUIRED` with exact
message, relay null, session invalid, old relay port refuses, routed request and new WebView
acquire failing typed, no sentinel hit; restore granted → `IDLE`/`lastFailureCode=null`,
reconnect `UP`, traffic `10.88.0.2`. After a real revoke a fresh process was `IDLE`, connect
failed permission `ERROR`, `pm grant` + refresh → `IDLE`/null, retry connect → `UP`
(`echo?lnp=after-regrant` 200 remote `10.88.0.2`, no sentinel leak). Host unit tests all passed
(host-gate evidence above; `lnp-host-gates.txt`).

**Post-review-fix device rerun (final APK, same API 37 / 16 KB x86_64 emulator + disposable
lab).** Key LNP checks were repeated with identical behaviour: fresh install `targetSdk=37`/
`ACCESS_LOCAL_NETWORK` `dangerous`/`granted=false` (`lnp-rerun-dumpsys-package-fresh.txt`,
`lnp-rerun-permission-props.txt`); ungranted manual connect, on-demand `acquireSessionLease`,
routed OkHttp and a new WebView session all failed typed `LOCAL_NETWORK_PERMISSION_REQUIRED` with
the exact static message and no WG handshake/sentinel/direct hit, `.local` (`peer.local`) failed
the same typed failure before any DNS query (no `peer.local` query in the rerun DNS window) and
loopback `127.0.0.1` IPv4/IPv6 `ServerSocket`/`Socket` worked ungranted
(`lnp-rerun-ungranted.txt`, `lnp-rerun-dns-excerpts.txt`); public endpoint `192.0.2.1:51820` gave
`TUNNEL_ERROR` handshake timeout (5.46 s, not gated; `lnp-rerun-public.txt`); OS permission dialog
Deny/Allow left the test package (`testPkg=app.komikun.dev.test`) permission false/true (no tunnel
start in that dialog run) and `ACTION_APPLICATION_DETAILS_SETTINGS` resolved to
`InstalledAppDetails` (`lnp-rerun-permission-flow.txt`); granted LabA connect reached `UP`
generation 1, tunneled OkHttp `http://10.88.0.81/echo` and `http://webview.test/echo` returned 200
remote `10.88.0.2`, WebView session `usesProxy=true`/`isValid=true` with loopback relay
`127.0.0.1:41901` raw request 200 remote `10.88.0.2`, relay endpoint null after session close,
Disconnect → `DOWN` (`lnp-rerun-granted.txt`, `lnp-rerun-http-excerpts.txt`); in-process
probe-swap revocation via `refreshLocalNetworkPermission()` → `ERROR`/
`LOCAL_NETWORK_PERMISSION_REQUIRED` exact message, relay stopped/endpoint null, session invalid,
old relay port refused, routed OkHttp and new WebView acquire typed failures, no sentinel hit;
restore grant → `IDLE`/`lastFailureCode=null`, retry connect `UP` generation 2 with traffic
`10.88.0.2` (`lnp-rerun-revocation-sim.txt`); sentinel unchanged
(`lnp-rerun-sentinel-excerpts.txt`). Granted `.local` end-to-end was not rechecked in this rerun
(same lab resolver-timing blocker).

**Evidence logs.** `/tmp/opencode/vpn-lab-lnp/logs/lnp-*`: `lnp-dumpsys-package-fresh.txt`,
`lnp-manifest-xmltree.txt`, `lnp-access-local-net-permission-properties.txt`,
`lnp-coldlaunch-*.log/txt`, `lnp-harness-ungranted.txt`, `lnp-harness-public.txt`,
`lnp-harness-permission-flow.txt`, `lnp-harness-granted.txt`, `lnp-harness-real-revoke.txt`,
`lnp-harness-revocation-sim.txt`, `lnp-harness-after-revoke.txt`,
`lnp-harness-resolve-local.txt`, `lnp-harness-fgs.txt`, `lnp-http-excerpts.txt`,
`lnp-sentinel-excerpts.txt`, `lnp-dns-excerpts.txt`, `lnp-static-16kb.txt`,
`lnp-host-gates.txt`, `lnp-rerun-*` (`lnp-rerun-dumpsys-package-fresh.txt`,
`lnp-rerun-permission-props.txt`, `lnp-rerun-ungranted.txt`, `lnp-rerun-dns-excerpts.txt`,
`lnp-rerun-public.txt`, `lnp-rerun-permission-flow.txt`, `lnp-rerun-granted.txt`,
`lnp-rerun-http-excerpts.txt`, `lnp-rerun-sentinel-excerpts.txt`,
`lnp-rerun-revocation-sim.txt`, `lnp-rerun-wg-show.txt`, `lnp-rerun-wg-before.txt`).

**Matrix outcome (items above; updated rows from the second run/post-fix re-run, third API 37 targetSdk 36 run, fourth targetSdk 37 LNP run and its post-review-fix rerun on the final APK where noted, others first run):**

| Item | Outcome | Evidence / boundary |
|---|---|---|
| 1 DNS / Private DNS / DoH / NO_DNS | **PASS** | Profile `.53` (`tunnel.test`→10.66.0.80), override `.54` (`override.test`, zero `.53` queries), profile DNS `.54`; DoH Cloudflare mapped, TCP/443 `162.159.36.1` through tunnel (`10.66.0.2` wg0, NAT eth0), no `.53`/underlay lookup; strict Private DNS bogus specifier no leak (one intermediate `PrivateDnsBroken` revalidation 502/5 s DNS timeout, settled run 200); `NO_DNS` import warning + connect `VpnConfigException:NO_DNS` → `ERROR`, request `KunRouteException:NO_DNS`, no tunnel UP. |
| 2 Cloudflare POST/XHR/cookie handoff | **PASS (synthetic) / NOT TESTED (real)** | Synthetic 503 `cf-mitigated: challenge` through hidden WebView: fetch/XHR POST/cookie/WS/challenge passed via tunnel source `10.66.0.2`, hidden-WebView report confirms mitigation, retry 200 with cookies; real Cloudflare challenge not attempted. Second run revalidated SW/page fetch/XHR POST/cookie handoff through the HTTP relay; real Cloudflare still not attempted. |
| 3 Handover / hostname endpoint | **PASS** | Hostname-endpoint profile UP; airplane network toggle restarted/re-resolved generations 20→22; numeric profile generation 23 unchanged; idle close ~15 s and on-demand restart works. (Wi-Fi↔cellular specifically not exercised.) |
| 4 DNS/MTU edit or profile switch with live traffic | **PASS** | Profile switch aborted in-flight `/slow` (client `SocketException: Socket closed` ~200 ms, server `slow_aborted` `ConnectionResetError`) then new profile UP/rotated credential/new request; same-profile MTU edit aborted the client call while the server `/slow` still buffered to `slow_complete` after 20 s — client socket closed, no direct egress (residual server-side observation). |
| 5 External loopback probes | **PASS (historical 2026-12-20 runs pre-global-mode; current committed E2E covers global-mode lifecycle)** | Historical pre-global-mode runs: shell UID 2000 reached the loopback HTTP relay unauthenticated while a tunneled WebView session was alive and loaded the marker; after the last session closed the relay endpoint was null/refused in 1 ms (0 ms in the post-fix re-run); after `disconnect()` the relay closed in 16 ms (14 ms in the post-fix re-run); no SOCKS listener exists. WG Tunnel's authenticated HTTP listener (`407` + Basic challenge, bogus-credential rejection) was **not re-probed in the API 35 runs** — that contract is covered by the first-run probe and the JVM `HttpProxyProbe` tests. First run had `127.0.0.1:46575` (HTTP) / `:37455` (SOCKS) with unauthenticated SOCKS greeting/CONNECT — superseded. API 37 third run revalidated the historical relay exposure/lifecycle (shell uid 2000 unauthenticated `nc` reached the relay and loaded the marker; endpoint null, listener gone, `nc` Connection refused after last session close and after Disconnect broadcast) and probed the raw WG Tunnel HTTP listener (unauthenticated `407`, old credentials `407` after reconnect). **Current global-mode behaviour (committed E2E 2027-01-02, 133/133 checks):** the WebView relay stays bound and unauthenticated for the whole enabled period (shell UID 2000 reaches it while global mode is active; relay fails closed 502 while tunnel down/no profile; it closes/refuses only when global mode is deactivated — feature off or WebView tunneling off — not on last app session close); the extension relay remains whole-tunnel-ready. |
| 6 WebRTC/WebTransport/QUIC/ServiceWorker | **PASS (historical 2026-12-20 runs; current committed E2E covers app mitigation/iframe; extension WebViews unmitigated; scope caveat)** | Mitigation ON main-frame `RTCPeerConnection`/`webkitRTCPeerConnection`/`RTCDataChannel`/`WebTransport` `undefined` non-writable/non-configurable, while `fetch`/XHR/WebSocket/`MediaStream`/`getUserMedia` remain functions; OFF main-frame types are functions and SW/tunnel still work; per-source resolver matched expected matrix and prefs persisted. Committed E2E (current) revalidates app-owned mitigation ON/OFF, same-origin/cross-origin/sandboxed/srcdoc iframes and per-source override, direct WebView never injected, and raw extension WebViews never mitigated (document-start not injected); ServiceWorker HTTPS and real QUIC/UDP captures remain historical/manual. Baseline STUN (`10.55.6.1`) and QUIC UDP/443 capture observations belong to the first run and were **not re-measured in these runs** (captures dir empty). **ServiceWorker over HTTPS PASS** with a locally generated CA trusted as **user CA** (same SWRESULT/CA results in the post-fix re-run): `https://sw.test/` `isSecureContext=true`, SW available/registered/ready/controller, SW-intercepted `/sw-echo`, SW network fetch `/sw-network`, page fetch `/echo`, XHR POST, cookie all through tunnel `10.66.0.2`, no 407/auth failures (relay injects auth; WebView never handles 407). CA findings (observed behaviour; no Chromium internal codes claimed): a 10-year leaf failed TLS/certificate validation, a regenerated 365-day leaf loaded HTTPS pages; with the CA in the **system** store HTTPS pages loaded but the SW script fetch failed TLS (`An SSL certificate error occurred when fetching the script`); moving the CA to the **user-only** store (system CA + Conscrypt APEX bind mount removed; final `TRUST_DIAG` `userCA=true apexCA=false sysCA=false`) fixed the HTTPS page and SW registration. `http://sw.localhost/` fallback not needed. **Scope caveat:** document-start does not run in SW/workers — SW `rtc:undefined` but `webTransport:function`, dedicated worker `hasRTCPeerConnection:false`/`hasWebTransport:true`, SharedWorker unavailable in WebView 124/145; worker/SW `WebTransport` constructor remains a residual gap (network WebTransport still blocked by HTTP-only proxy). Real Cloudflare not tested. API 37 third run: mitigation ON main-frame `RTCPeerConnection`/`webkitRTCPeerConnection`/`RTCDataChannel`/`WebTransport` `undefined` non-writable/non-configurable with `fetch`/XHR/WebSocket/`MediaStream`/`getUserMedia` functions; OFF all four are functions; strict TLS HTTPS pages and `https://sw.test/`/`http://sw.localhost/` ServiceWorker worked after the lab CA was installed as a user CA via Settings UI (non-root API 37 blocks direct CertInstaller CA install); SW globals RTC types `undefined` but `WebTransport` function, blob worker `WebTransport` `undefined` under mitigation ON / function OFF, SharedWorker unavailable in WebView 145; STUN/QUIC captures not re-measured in this run. |
| 7 Single tunnel / notification / FGS / port rotation | **PASS (API 35 subset; API 37 notification/FGS revalidated)** | `TunnelService` FGS notification after `POST_NOTIFICATIONS` grant (channel `komikun_vpn`, id `0x5610` on API 35); notification denied on fresh install leaves no record (documented caveat); binding the old HTTP port forced rotation `46575/37455`→`42775/44359`, `portGen 1→2`, route/source generations bump, stale client `ROUTE_CHANGED`; Disconnect broadcast → DOWN. API 37 third run: proxy-mode FGS notification id `0x5611` (`22033`), channel `komikun_vpn`, title `Local tunnel`, `POST_NOTIFICATIONS` denied on fresh install and granted for the check, `TunnelService isForeground=true foregroundId=22033 types=0x40000000`, Disconnect broadcast → DOWN; port rotation not re-exercised. DND, Android 14/16 FGS restrictions and background-start restrictions not tested. |
| 8 Profile switch / credential rotation | **PASS** | Same-profile reconnect keeps ports/portGen and bumps `credGen`; profile switch aborts old calls, rotates creds, new request uses new client IP/profile. |
| 9 Source/global Direct↔tunnel regeneration | **PASS (partial)** | Synthetic source 424242 `USE_VPN`↔`DIRECT`: generation bumps, old source client `ROUTE_CHANGED`, direct sentinel `10.55.6.1` vs tunnel `10.66.0.2`; target defaults (sync/Drive/OCR/dictionary direct), SYNC_YOMI toggle→proxy, extension updates/app updates/Discord proxy default, Google Drive toggle inert, disconnect latch `USER_DISCONNECTED`. **Partial:** ExtensionManager source reload not directly observed (no third-party extension fixture). |
| 10 Sync targets fail closed / background | **PARTIAL** | Target policy asserts fail closed under latch (`USER_DISCONNECTED`, no direct sentinel); no full sync/background run. |
| 11 Google Drive direct | **PASS (policy only)** | Drive target route stays DIRECT and toggle inert; no actual Drive sync executed. |
| 12 System VPN coexistence | **NOT TESTED** | No foreign `VpnService` test app in the lab. |
| 13 `http://` accepted by WebView `ProxyController` | **PASS (historical 2026-12-20 runs + current committed E2E global-mode runtime)** | Historical: WebView 124 accepts `http://127.0.0.1:<relayPort>` and hostname/IP-literal HTTP/HTTPS pages load through the relay/tunnel with no `ERR_SOCKS_CONNECTION_FAILED`/`ERR_PROXY_CONNECTION_FAILED`; API 37 third run (WebView 145): `PROXY_OVERRIDE=true`, `DOCUMENT_START_SCRIPT=true`, strict TLS on HTTPS. Current committed E2E: real WebView 145 loads HTTP/HTTPS hostname+IP-literal through global relay; process-wide override installed once for whole enabled period, relay 502 fail-closed while tunnel down/no profile (raw and gated WebViews never direct), global proxy↔direct transition without `WEBVIEW_BUSY` (confirmed clear required before direct sessions), production gate block/retry, upstream direct alignment via shared coordinator with VPN on/off; unsupported/old-WebView and apply/clear failure-on-device remain untested (JVM covers fail-closed); cold-start async apply race remains documented (unmanaged extension WebView can load direct before apply; app-gated waits/fails closed). |
| 14 16 KB page loading | **PASS (API 37 16 KB x86_64 emulator; arm64/physical 16 KB still unvalidated)** | API 37 (Android 17) `google_apis_playstore_ps16k` x86_64 AVD `vpnlab-api37` (`getconf PAGE_SIZE=16384`, props `16384/16384`, cmdline `page_shift=14`, non-root Play Store image, shell uid 2000): cold install/launch passed with no `FATAL`/`UnsatisfiedLinkError`/`dlopen`/`CANNOT LINK`/linker errors; `libam-go.so` mapped from `base.apk` at a 16 KB-aligned offset (`0x3340000`, nativeloader ok); tunnel UP and WebView traffic worked. Static (final-APK evidence `/tmp/opencode/vpn-lab-lnp/logs/lnp-static-16kb.txt`): `zipalign -c -P 16 -v 4` OK for both x86_64 and arm64-v8a APKs; all 20 `.so` per ABI stored/uncompressed, local-header data offsets 16 KB-aligned, every `PT_LOAD` `p_align=0x4000`, `extractNativeLibs=false`. Boundary: runtime cold-launch logcat maps only `libam-go.so` on the x86_64 emulator; `libam.so`/`libam-quick.so`/`libhev-socks5-tunnel.so` are statically packaged and 16 KB-aligned but not mapped in proxy mode (WG Tunnel proxy backend loads only `libam-go.so`; `libhev-socks5-tunnel.so` belongs to the removed TUN path), so their runtime loading was not exercised; API 35 x86_64 4 KB image only previously. |
| 15 Profile import/paste/encryption/undecryptable | **PASS (partial; API 37 read/decrypt/switch subset)** | 5 profiles import/encrypt/decrypt on device and survive cold restart; `missing_dns` warning, NO_DNS failures; SAF/paste size cap, keystore loss/`PROFILE_UNDECRYPTABLE` and backup exclusion not exercised on device (JVM tests cover). API 37 third run: profiles LabA/LabB were read/decrypted and switched live (`LabA→LabB→LabA`). |
| 16 Process death | **PASS** | Live `am force-stop` while UP removed process, `TunnelService`, listeners and notification; cold start `IDLE gen0`, no auto-tunnel, profiles readable, explicit connect works. |
| 17 Notification permission / FGS | **PASS (API 35; API 37 revalidated)** | Denied install has no notification record; granted shows FGS notification; Disconnect action → DOWN. DND/Android 14/16 restrictions not tested. API 37 third run: `POST_NOTIFICATIONS` denied on fresh install, granted for the notification check; FGS notification id `0x5611` (`22033`), channel `komikun_vpn`, title `Local tunnel`, `TunnelService` specialUse (foregroundId `22033`), Disconnect broadcast → DOWN. |
| 18 Secondary process caveat | **NOT TESTED** | Host tests pin main-process installation only. |
| 19 Loopback/private ranges + relay/override lifecycle | **PASS (historical pre-global-mode + current committed E2E global-mode lifecycle; IP-literal fixed)** | Historical runs: tunnel UP all 31 WebView/SW requests remote `10.66.0.2`; hostname and IP-literal HTTP/HTTPS loaded; relay then closed per session (superseded lifecycle). API 37 third run: all 68 post-setup requests remote `{10.77.0.2: 65, 10.77.0.3: 3}`, strict TLS HTTPS markers, dead relay `ERR_PROXY_CONNECTION_FAILED`, `USER_DISCONNECTED`; profile switch invalidated held raw WebView. **Current committed E2E:** relay stays bound and fails closed 502 while tunnel down/no profile; raw extension WebView fails closed while tunnel down/no profile and recovers only after explicit connect (never auto-starts); raw WebView direct when global tunneling/feature off and tunnels again on re-enable; per-source `DIRECT` makes OkHttp direct but WebView still tunnels; global proxy↔direct transition requires confirmed clear (`proxySession.isValid` false, no `WEBVIEW_BUSY`); app session close/background grace does not stop the global relay; direct WebView never injected; shell UID 2000 relay probe while active and refusal after deactivation. Old-socket survival and localhost/private-destination matrix remain manual. |
| 20 API 37 Local Network Protection (LNP) | **PASS with `.local`-granted lab partial + Play Console out-of-repo action** | API 37/16 KB x86_64 emulator + disposable WireGuard lab, targetSdk 37 build: fresh install `versionCode=83 minSdk=26 targetSdk=37`, `ACCESS_LOCAL_NETWORK` `dangerous`/`granted=false`, no `USE_LOOPBACK_INTERFACE`, no `VpnService`/`BIND_VPN_SERVICE`, APK manifest `targetSdkVersion=37` + `ACCESS_LOCAL_NETWORK`, only `TunnelService` specialUse `0x40000000`, no launch prompt, cold launch ~2.5 s no FATAL/linker/16 KB errors, `libam-go.so` mapped from `base.apk` at a 16 KB offset (the only WG Tunnel lib mapped at runtime on x86_64; final-APK static check `/tmp/opencode/vpn-lab-lnp/logs/lnp-static-16kb.txt`: `zipalign -P 16` OK for x86_64+arm64-v8a, all 20 `.so` per ABI stored/16 KB-aligned, `PT_LOAD` `p_align=0x4000`), FGS notification `22033`/`0x5611`. Ungranted `LocalNetworkPermissionState(enforced=true, granted=false)`: manual connect LAN `10.55.6.158`, on-demand `acquireSessionLease`, routed OkHttp, new WebView acquire and `.local` all failed typed `LOCAL_NETWORK_PERMISSION_REQUIRED` before handshake/DNS (exact static message, no endpoint/key/credential leak, no sentinel/direct hit); loopback `127.0.0.1` IPv4/IPv6 worked ungranted; public endpoint `192.0.2.1:51820` (TEST-NET) gave `TUNNEL_ERROR` handshake timeout ~5.3 s (not gated); no dialog during connect/on-demand. OS dialog via temporary test Activity (removed): "Allow app.komikun.dev.test to find, connect to, and determine the relative position of nearby devices?" — Deny left the test-package permission `granted=false`, Allow set it `granted=true` (the dialog run did not attempt/observe a tunnel start; app ungranted fail-closed verified separately in the ungranted harness); `ACTION_APPLICATION_DETAILS_SETTINGS` package link resolved to `InstalledAppDetails`; real `SettingsVpnScreen` Compose navigation was not device-driven. Granted: LabA `UP` gen 1 with handshake; tunneled OkHttp `10.88.0.81/echo` and `webview.test/echo` 200 remote `10.88.0.2` (proxy DNS `10.88.0.53`); WebView session `usesProxy`/`isValid`, loopback relay `127.0.0.1:43209` raw proxy request 200 remote `10.88.0.2`, relay closed; no sentinel leak. `.local` granted **PARTIAL/lab blocker**: failed before tunnel with `ENDPOINT_RESOLUTION_FAILED` timeout (not LNP; direct `peer.local` resolution 21425 ms vs 10 s app timeout; pre-resolution gate verified ungranted with no DNS query), so granted `.local` end-to-end remains unvalidated. Revocation: real `pm revoke ... ACCESS_LOCAL_NETWORK` while UP made Android kill the process (`ActivityManager: Killing ... permissions revoked`, no app FATAL/SecurityException, no sentinel hit, tunnel/relay died — fail-closed); in-process probe-swap `refreshLocalNetworkPermission()` → `ERROR`/`LOCAL_NETWORK_PERMISSION_REQUIRED` exact message, relay null, session invalid, old relay port refuses, routed/WebView typed failures, no sentinel hit; restore → `IDLE`/null, reconnect `UP`, traffic `10.88.0.2`; after real revoke fresh process `IDLE`, failed permission `ERROR`, `pm grant` + refresh → `IDLE`/null, retry `UP` (`echo?lnp=after-regrant` 200 remote `10.88.0.2`, no sentinel leak). Host unit tests pass (host-gate evidence `lnp-host-gates.txt`, separate from device logs). **Post-review-fix rerun on the final APK** repeated the key ungranted/granted/revocation checks identically (fresh install targetSdk 37 `granted=false`; ungranted manual/on-demand/OkHttp/WebView typed fail-closed, `.local` before DNS, loopback OK; public `192.0.2.1` `TUNNEL_ERROR` 5.46 s; dialog Deny/Allow test-package state; granted `UP` gen 1 traffic `10.88.0.2`, relay `127.0.0.1:41901` closed; probe-swap revocation fail-closed then restore `IDLE`→retry `UP` gen 2 traffic `10.88.0.2`; sentinel unchanged; evidence `/tmp/opencode/vpn-lab-lnp/logs/lnp-rerun-*`); granted `.local` not rechecked. Boundary: x86_64/16 KB emulator only (arm64/physical unvalidated), real `pm revoke` kills process rather than in-process graceful retire, Play Console Local Network declaration is an out-of-repo console action (API 37+ apps using `ACCESS_LOCAL_NETWORK`; deadline August 2027). Evidence `/tmp/opencode/vpn-lab-lnp/logs/lnp-*` (`lnp-harness-*.txt`, `lnp-manifest-xmltree.txt`, `lnp-dumpsys-package-fresh.txt`, `lnp-access-local-net-permission-properties.txt`, `lnp-coldlaunch-*.log/txt`, `lnp-http-excerpts.txt`, `lnp-sentinel-excerpts.txt`, `lnp-dns-excerpts.txt`, `lnp-static-16kb.txt`, `lnp-host-gates.txt`, `lnp-rerun-*`). |
| 21 Extension clients via process-default ProxySelector | **COVERED core (+ committed E2E current)** — `bareOkHttpExtensionClientFollowsFeatureState` (feature off → direct sentinel + delegate decision; armed-not-ready → dead `127.0.0.1:1` fail-closed IO failure with no direct/tunnel sentinel, relay unbound, no tunnel start; tunnel UP → extension relay HTTP/HTTPS 200 remote `10.88.0.2`; disconnect → dead fail-closed + relay closed; disable → delegate/direct), host checks for extension tunnel remotes, caller header strip (booleans only), fail-closed-absent paths; `B-host-proxy-header-strip-observed` covers the proxy path. Current E2E also covers `cronetGuardDerivedSourceClientTunnelsViaOkHttp` (unique selector identity forces guard fallback; derived source client tunnels, fails closed down/FAIL, directs when feature off). | Non-bare extension clients (explicit proxy/selector, raw sockets/SMB/native/bundled stacks), custom LAN Dns inside extensions (ignored on proxied routes; needs source DIRECT/public host), per-source Direct inference, external-app/UID probe of the extension relay, pooled/cached connections before enable, real Cronet runtime (guard + OkHttp path only); extension relay exposure is documented as whole-tunnel-ready. |
| 22 Global WebView routing for extension-created WebViews + Cronet fallback | **COVERED by committed E2E (2027-01-02)** — raw extension-style `WebView(context)` tunnels without an app session/lease and survives app session open/close (global relay/override stay installed); fails closed (502) while tunnel down/no profile and recovers only after explicit connect (never auto-starts; gated path `USER_DISCONNECTED`/`NO_ACTIVE_PROFILE` creates/loads no WebView); direct when global WebView tunneling or feature off and tunnels again on re-enable; per-source `DIRECT` keeps OkHttp direct while WebView still tunnels; raw extension WebView receives no WebRTC mitigation; upstream direct alignment works when VPN global mode off and is preempted while VPN on; Cronet guard derived source client OK (HTTP/HTTPS), fail-closed, DIRECT/FAIL paths. | Unsupported `PROXY_OVERRIDE` / cold-start async apply race (unmanaged extension WebView may load direct; app-gated waits/fails closed); real Cronet runtime not loaded (no extension APK); real SMB/network-share extension; production Eh/Discord login screens not driven on device (shared gated `sourceId=null` path only). |

**Packaging/runtime (API 35 x86_64 and API 37 16 KB x86_64; current targetSdk 37 LNP build):**
install + cold launch pass, `TunnelService` present (`specialUse`), manifest removes
`VpnService`/`VpnCompanionService`/`BIND_VPN_SERVICE`, x86_64 native libs stored uncompressed
(`extractNativeLibs=false`, mapped from `base.apk`) and tunnel traffic proves the engine loads,
keystore works, no VPN consent/slot, no `FATAL`/`UnsatisfiedLink`. On API 37/16 KB, `libam-go.so`
mapped from `base.apk` at a 16 KB offset with no linker/FATAL errors (runtime logcat maps only
`libam-go.so`; `libam.so`/`libam-quick.so`/`libhev-socks5-tunnel.so` are statically
packaged/16 KB-aligned but not mapped in proxy mode; final-APK static evidence
`lnp-static-16kb.txt`: `zipalign -P 16` OK for x86_64 and arm64-v8a APKs, all 20 `.so` per ABI
stored/uncompressed, data offsets 16 KB-aligned, every `PT_LOAD` `p_align=0x4000`). The app targets
SDK 37 and explicitly declares `ACCESS_LOCAL_NETWORK` (no `USE_LOOPBACK_INTERFACE`); on the API 37
LNP build it is a `dangerous` runtime permission `granted=false` on fresh install, no prompt at
launch, and only `TunnelService` `specialUse` (`0x40000000`) is present. LNP behavior (ungranted
fail-closed, `.local` pre-resolution gate, loopback exempt, public not gated, OS dialog Deny/Allow
observed on the test package's permission state — no tunnel start attempted in that dialog run,
app ungranted fail-closed verified in the harness, Settings intent, granted tunnel/WebView traffic,
real `pm revoke` kills process, in-process probe-swap retire/regrant, granted `.local` lab
resolver-timing partial) is recorded in the fourth run, the post-review-fix device rerun
(`lnp-rerun-*`, identical key LNP behavior) and matrix item 20. The FGS notification used proxy id
`0x5611` (`22033`) on API 37 vs `0x5610` on API 35; CA install on the non-root API 37 image
required Settings UI. UI settings screens were verified via controller/instrumentation assertions
and source wiring tests, not uiautomator/Compose navigation on device.

**Residual merge blockers / follow-up gaps:** Play Console Local Network declaration (out-of-repo
console action required for API 37+ apps using `ACCESS_LOCAL_NETWORK`; deadline August 2027);
arm64/physical-device run (x86_64 emulators only; arm64/physical 16 KB still unvalidated);
runtime loading of `libam.so`/`libam-quick.so`/`libhev-socks5-tunnel.so` not exercised in proxy
mode (static 16 KB alignment verified for x86_64+arm64-v8a APKs in `lnp-static-16kb.txt`; runtime
logcat maps only `libam-go.so`); granted `.local` endpoint
end-to-end (lab DNS/Android resolver timing: `peer.local` resolution 21425 ms vs 10 s app timeout;
pre-resolution LNP gate verified ungranted, granted `.local` remains unvalidated and was not
rechecked in the rerun); public endpoint device test is a TEST-NET handshake timeout (not gated,
not a reachability proof); real
`SettingsVpnScreen` Compose UI navigation on a device (source wiring tests + standalone test
Activity OS dialog + Settings intent resolution only); real `pm revoke` graceful in-process retire
(Android kills the process; graceful retire observed only via the probe-swap in-process path);
CA install on non-root API 37 requires Settings UI; real Cloudflare + real extension;
SW-global `WebTransport` constructor not shadowed (document-start does not run in SW globals;
blob worker matched ON undefined/OFF function on API 37; network WebTransport still blocked by
HTTP-only proxy); SharedWorker unavailable in WebView 124/145; system-VPN coexistence
(`ALLOW_WITH_WARNING` / `BLOCK_WHEN_VPN_ACTIVE`); unsupported `PROXY_OVERRIDE`/
`DOCUMENT_START_SCRIPT` fail-closed on device; ExtensionManager reload with a real extension;
full sync/background runs; Android 14/16 FGS restrictions/DND; secondary process; app UI screens
not driven by the device harness (underlying seams validated); actual WebTransport traffic not
exercised beyond constructor probing; STUN/QUIC/UDP capture observations remain from the first
run (not re-measured in later runs).

### Committed E2E harness (2026-12-31; global-WebView/Cronet update 2027-01-02)

A committed, reproducible real-device harness now replaces the temporary uncommitted harnesses
above. Local dev and CI drive the same code; the coverage matrix at the end of this section is
the current truth for which §16 items are automated vs still manual/physical.

**Lab (`scripts/vpn-e2e/lab.sh` + `scripts/vpn-e2e/lab/{Dockerfile,entrypoint.sh,server.py}`).**
Isolated Docker WireGuard server on a per-run user-defined bridge chosen from a free subnet
(`172.30.N.0/24` or `172.31.N.0/24`, scanning existing Docker networks; container static IP `.2`):
tunnel `10.88.0.0/24`, server `10.88.0.1`, tunnel DNS `10.88.0.53`, HTTP/HTTPS
sentinel `10.88.0.81`, system DNS on the chosen container IP (passed to `server.py` as
`VPN_E2E_SYSTEM_DNS_IP`), control `/health` + `/wg`. **Shared port leak-trap:** one free high TCP
port **P** (HTTP) and one **Q** (HTTPS) are published by the tunnel sentinel (`10.88.0.81:P/Q`)
and the direct sentinel (`10.0.2.2:P/Q` / `127.0.0.1:Q` via the direct bind); both the direct and
tunnel paths are tested on the **same numeric port**, so a leaked request that stays on a wrong
path cannot hide behind a different port. A direct HTTPS sentinel is also exposed. DNS zones:
system zone (`direct.test -> 10.0.2.2`), tunnel zone (`tunnel.test`/`webview.test`/`sw.test`/
`direct.test -> 10.88.0.81`; `direct.test` present in the tunnel zone makes a tunnel-side leak of
the direct host reach the tunnel sentinel and be detected), plus an in-tunnel DoH endpoint
(`server.py`: binds the selected provider's literal bootstrap IPs on loopback in the lab
container, TLS with a cert SAN including `doh.pub`, answers `appdoh.test -> 10.88.0.81` with AAAA
NODATA, logs queries to
`doh.jsonl` and TLS connection events to `doh_conns.jsonl`; cert SAN includes `doh.pub`). Fresh
WireGuard keys/configs are generated per run: labA `10.88.0.2`, labB `10.88.0.3`, labNoDns
`10.88.0.4` (no DNS), labLocalEndpoint `10.88.0.5` (`peer.local`), labPublicEndpoint `10.88.0.6`
(`192.0.2.1`), plus a fresh test CA and server cert, all into the ephemeral state dir (never
committed; key files 0600). No host iptables/sysctl/route changes. `lab.sh up|down|status
--state-dir <dir>` (`down` removes only that state dir's recorded container/network — no
label-wide sweep); the entrypoint uses kernel WireGuard with a `wireguard-go` fallback, and the
Dockerfile copies `wg` to `/usr/local/bin/wg` to avoid the host AppArmor profile.

**CA helper (`scripts/vpn-e2e/install-ca.sh <serial> <ca.crt>` + `lib/install-ca.py`).**
Installs the per-run lab CA as a **user CA** through automated Settings UI on the non-root API 37
Play Store image (direct CertInstaller install is blocked there) and verifies it by SHA-256 in
Trusted credentials; idempotent (~52 s fresh, ~15 s rerun). No test CA is committed and trust is
never weakened — only the ephemeral user-CA slot is used. The CA private key is ephemeral.
**Locale coverage is intentionally scoped, not full localization:** the flow forces the
Settings/DocumentsUI app locale to `en-US` via `cmd locale set-app-locales <pkg> --user 0 en-US`
(restoring it afterwards, important for `--serial`), navigating Settings by English text anchors
with a **best-effort resource-id fallback** and DocumentsUI by English labels (only the
certificate filename is locale-independent); the CA warning dialog positive button, Trusted
credentials User tab/dialog buttons and the Trusted credentials activity-class check are the only
guaranteed locale-independent anchors. If the app-locale override is unavailable, a non-English
device may not match the English menu labels (documented limitation; `lib/test_install_ca.py`
unit-tests the command building/parsing and node selection).

**Runner (`scripts/vpn-e2e/run-e2e.sh` + `lib/e2e_checks.py` + `lib/dns-port-redirect.c` +
`lib/events.sh`).**
Same script for local dev and CI. Flags: `--apk`, `--test-apk`, `--serial`, `--logs-dir`
(default `build/vpn-e2e-logs`), `--state-dir`, `--avd-image` (default
`system-images;android-37.0;google_apis_playstore_ps16k;x86_64`), `--keep-avd`, `--keep-state`,
`--skip-16kb-check`, `--build`, **`--pcap PATH`**, **`--no-pcap`**, **`--dry-run`** (`--pcap` and
`--no-pcap` are mutually exclusive; `--dry-run` parses/prints the resolved configuration without
touching logs/state/device). It starts the lab, creates/boots a disposable AVD (never modifies
existing AVDs), installs the debug + androidTest APK fresh, verifies `ACCESS_LOCAL_NETWORK` is
initially ungranted, runs static 16 KB checks (`zipalign -c -P 16 -v 4`, APK contains stored
`lib/x86_64/libam-go.so`, device `PAGE_SIZE=16384`), the cold-launch check (no FATAL/linker
errors, `libam-go.so` mapped from `base.apk` at a 16 KB-aligned offset via `run-as`), installs
the CA, runs phases A–G via `am instrument -w -r` with base64 config args and host-side
sentinel/DNS/DoH/WG assertions **plus the emulator underlay capture**, prints a PASS/FAIL
checklist + `summary.txt`, and exits non-zero on any failure. It cleans the
lab/container/network/AVD/state on EXIT/INT/TERM; the logs dir is kept. **Instrumentation events**
are delivered file-backed (`emitE2eEvent` appends to the app's private
`files/e2e_events.log`, polled over `adb shell run-as`, with the `am instrument -r` stream as a
fallback via `lib/events.sh`) so events like `RELAY_READY`/`AWAITING_GRANT`/`TUNNEL_UP` are not
lost to adb output buffering. **Underlay capture:** the disposable emulator boots with `-tcpdump
<pcap>` (default `<logs-dir>/emulator-underlay.pcap`) and the host parses it with Python's stdlib:
positive controls on the same capture (direct sentinel TCP, WireGuard UDP, a DNS query),
`underlay-pcap-no-appdoh-dns` (no app-DoH DNS on the underlay), `underlay-pcap-no-provider-packets`
/`no-provider-tcp443` (no packet to the DoH provider bootstrap IPs), a truncated/unreadable pcap
fails (never vacuous PASS), and `--serial` without `--pcap` or `--no-pcap` records the pcap checks
SKIP. **Self-tests** run before the checks: `lib/test_e2e_checks.py` (host-check mutation tests —
leak trap, header strip, DoH full-path/dial-only, pcap parse; non-vacuous min-count/positive-control
guards so empty phase logs fail; records PASS with summary),
`lib/test_install_ca.py` (locale command planning + UI node selection), and `lib/test-runner.sh`
(option parsing/`--dry-run`/no-side-effect contract, DoH bootstrap guard). Helper hardening:
`run_checks_py` records a FAIL and returns non-zero if `e2e_checks.py` crashes (even with
output), the expected instrumentation test count is enforced per class (`OK (8 tests)`,
`OK (14 tests)`, `OK (19 tests)`, etc.), `--skip-16kb-check` records SKIP (not PASS) for the
16 KB gates, and assertion messages/logs never include raw `/wg` output or keys. The offline
self-tests report 26 `e2e-checks` cases, 8 `install-ca` cases and 59 `runner` cases; the full run
summary has 133 checks (self-test checks + host/device/static/CA/cold-launch/DoH/pcap checks). `--serial` uses
an already-running emulator that must have been booted with the lab DNS address; its cleanup
uninstalls the app/test APK and removes the pushed `/sdcard/Download/vpn-e2e-ca.crt`, but the
user-installed lab CA remains in Settings on that external device unless removed manually.

DNS plumbing: the lab selects a free bridge subnet per run (see above) and passes its chosen
container IP to `server.py` as the system DNS listener; on rootful Docker the runner boots the
emulator with `-dns-server` set to that dynamic container IP (no shim); on rootless Docker
(container IP unreachable, unprivileged port 53 unbindable) it uses
the published loopback UDP DNS port plus an `LD_PRELOAD` shim compiled by `cc` from
`lib/dns-port-redirect.c` and applied **only** to the emulator/qemu process (no host changes or
preferences). The runner self-checks the system DNS (`direct.test -> 10.0.2.2`) before booting.

Local prerequisites: Linux, Docker (rootful or rootless), KVM, Android SDK with the API 37 16 KB
image (`google_apis_playstore_ps16k;x86_64`), `wg`/`openssl`/`python3`/`adb`/`emulator`,
`zipalign`; `cc` (+ libc headers) only for the rootless DNS shim. Build the APKs first with
submodules initialized (`./gradlew :app:assembleDebug :app:assembleDebugAndroidTest`, or pass
`--build`), then `scripts/vpn-e2e/run-e2e.sh`. Wall time is ~2.5 min of E2E after the APK builds.
Logs land in `build/vpn-e2e-logs` (`summary.txt`, per-phase instrumentation logs, host check
outputs, fetched logcat). Lab keys/CA live only in the ephemeral state dir and are never printed;
`wg.txt` redacts the interface private key, configs cross as base64 instrumentation arguments
never echoed, and the test CA private key is ephemeral.

**Instrumented suite (`app/src/androidTestDebug/java/komikun/vpn/e2e/`).** Moved to the
`androidTestDebug` source set so non-debug androidTest variants do not compile against the
debug-only `VpnE2eWebViewActivity`; `OcrBakeArchiveTest` remains in `app/src/androidTest`.
`VpnE2eSupport.kt` plus
`VpnE2eUngrantedTest` (8 tests), `VpnE2eTunnelTest` (14), `VpnE2eWebViewTest` (19),
`VpnE2eOnDemandTest` (1), `VpnE2eRevokeHoldTest` (1), `VpnE2eAfterRevokeTest` (1),
`VpnE2eRegrantTest` (1) = **45 tests** (8+14+19+4; the 2027-01-02 run added 7 WebView tests, and
the runner enforces each class's count). There are two debug-only non-exported WebView hosts in
`app/src/debug/java/komikun/vpn/e2e/` (declared in `app/src/debug/AndroidManifest.xml`, inside
`<!-- KUN -->` markers; no main/nightly surface): `VpnE2eWebViewActivity` hosts the **production**
Compose gate (`rememberVpnWebViewGate`/`VpnWebViewGate`) and production mitigation setting, uses
`KunNetworkRouting.acquireWebViewSession` and `applyVpnWebRtcMitigation`; `VpnE2eRawWebViewActivity`
hosts a plain **unmanaged extension-style** `WebView(context)` with no gate/session/lease and no
mitigation, mirroring extension-created WebViews that only follow the process-wide override.
Tunnel-test coverage includes `appDohDialsAndResolvesThroughTunnel` (selects the lab app DoH
provider, asserts only tunnel-sentinel resolution or emits `APP_DOH_DIAL_ONLY` for the host to
treat as limited) and `bareOkHttpExtensionClientFollowsFeatureState` (bare `OkHttpClient()`: off →
direct sentinel, armed-not-ready → dead fail-closed/no auto-start, UP → extension relay HTTP/HTTPS
with caller header strip, disconnect → fail closed, disable → direct). WebView-test coverage
includes production-gate block/stay-blocked/Retry, cross-origin/sandboxed/srcdoc iframe
mitigation, live mitigation change applying only to a new WebView, direct WebView never injected,
dead-tunnel fail-closed, global proxy↔direct transition without `WEBVIEW_BUSY` (confirmed clear
required before direct sessions), raw extension WebView tunneling without an app session and
surviving app session open/close, raw WebView fail-closed while tunnel down then recovering only
on explicit connect (no auto-start), raw WebView fail-closed with no active profile (gated path
`NO_ACTIVE_PROFILE`), raw WebView direct when tunneling/feature off then re-enabled, per-source
`DIRECT` keeping OkHttp direct while the WebView still tunnels through the global route, upstream
direct-alignment coordinator with global VPN on (preempted/deferred) and off (active), and
`cronetGuardDerivedSourceClientTunnelsViaOkHttp` (unique selector identity → Cronet guard rejects
derived/source/direct clients; derived source client tunnels, fails closed down/FAIL, directs when
feature off; real Cronet runtime not loaded in the lab).

**Phases A–G (runner).** A = `VpnE2eUngrantedTest` (LNP ungranted fail-closed: manual, on-demand,
routed OkHttp, WebView acquire, `.local` pre-DNS, loopback OK, public TEST-NET not gated, and the
platform blocking ungranted direct local TCP to `10.0.2.2` while DNS resolves — asserted as
resolved + blocked + no sentinel hit). B = `VpnE2eTunnelTest` (tunnel UP/handshake, routed
HTTP/HTTPS hostname/IP-literal on shared ports P/Q, direct sentinel (HTTP + HTTPS), stale-client
fail-closed, proxy 407/auth + credential rotation, source/master/target route toggles, profile
import/encrypt/select/switch/abort/delete, `NO_DNS` fail-closed + override, direct hostnames via
system DNS, **app DoH full-path/dial-only** with host checks `B-host-appdoh-full-path` (PASS only
on real tunnel-side full path; explicit SKIP with detail on dial-only) and
`B-host-appdoh-tunnel-side-dial-no-underlay-leak`, `B-host-appdoh-no-system-dns`/
`no-profile-dns`, and **extension bare-client** path checks `B-host-extension-bare-tunnel-remotes`,
`B-host-extension-bare-header-strip-observed` (origin logs booleans only, never header values),
`B-host-extension-bare-fail-closed-absent`; the suite also asserts an in-flight slow request did
not succeed, with the host check `B-host-profile-switch-inflight-reached-lab` requiring exactly
one `/tt/slow` sentinel entry with `cid=profile-switch-inflight` — the test waits 1200 ms before
switching so the request reaches the lab before the profile switch aborts it, with no replay;
host also checks the relay's own header-strip booleans `B-host-proxy-header-strip-observed` (no
`Proxy-Authorization`/`Proxy-Connection`/hop-by-hop reaches origins)). C =
`VpnE2eWebViewTest` (HTTP/HTTPS hostname + IP-literal through relay on shared ports P/Q, relay
shell-UID exposure while global mode is active and refusal only after deactivation, relay
header-strip check `C-host-relay-header-strip-observed` (booleans only), mitigation ON/OFF +
per-source tri-state, per-frame mitigation in cross-origin/sandboxed/srcdoc iframes, production
`VpnWebViewGate` block/stay-blocked/Retry path, global proxy↔direct transition without
`WEBVIEW_BUSY` (confirmed clear; replay), live mitigation change applying only to a newly created
WebView, direct WebView never injected, dead-tunnel fail-closed with relay kept bound and failing
502, raw unmanaged extension-WebView matrix (tunnel without session / survive app session;
fail-closed down+recover on explicit connect; fail-closed no profile; direct on global
tunneling/feature off then re-enable; never mitigated), per-source `DIRECT` OkHttp-only for
WebViews, upstream direct-alignment coordinator with VPN on/off, and Cronet guard/derived-source
OkHttp path) with host-side concurrent sentinel/DNS checks. Current host checks include
`C-host-raw-down-tunnel-absent`, `C-host-no-profile-webview-absent`,
`C-host-fail-closed-cronet-absent`, `C-host-direct-webview-observed` (raw direct/tunnel-off, raw
feature-off, Cronet direct-off, direct alignment, per-source direct OkHttp, direct WebView) and
the expanded `C-host-tunnel-webview-paths` (raw tunnel HTTP/HTTPS, raw recovered/re-enabled, raw
after app session, direct-align VPN on/after, per-source WebView, Cronet derived, frames/gate/
mitigation paths).
D = `VpnE2eOnDemandTest` (on-demand start via lease, user-disconnect latch blocks typed, explicit
connect, on-demand-disabled gate, idle timeout clamp + 15 s idle close). E =
`VpnE2eRevokeHoldTest` + host `pm revoke ACCESS_LOCAL_NETWORK` (process death / fail-closed, no
leak). F = `VpnE2eAfterRevokeTest` (fresh process after real `pm revoke`: IDLE/no auto-resume,
profiles persist, connect fails typed `LOCAL_NETWORK_PERMISSION_REQUIRED`; emits `AWAITING_GRANT`,
the host runner runs/validates `pm grant` while the process stays alive; `refreshLocalNetworkPermission()`
clears `ERROR`→`IDLE`/null; retry UP; traffic `/tt/regrant` remote `10.88.0.2`; disconnect → DOWN).
G = `VpnE2eRegrantTest` (`grantedProcessRefreshIsNonDisruptive`; fresh process after the host
grant: IDLE/no failure, tunnel UP traffic `/tt/regrant-fresh`, refresh with granted permission is
non-disruptive (`/tt/regrant-after-refresh`), disconnect → DOWN). Every phase also runs
`lib/e2e_checks.py` host
assertions over the lab's sentinel/DNS/WG logs.

**Real bug found and fixed by the device suite.** `core/vpn/src/main/java/komikun/vpn/android/VpnHost.kt`
tracked created connection pools in `Collections.newSetFromMap(WeakHashMap())`; GC clearing the
single entry between `size()` and iteration made `.toList()` throw `NoSuchElementException`
during pool eviction (crashed E2E phases; also a latent production bug). `VpnHost` now tracks
pools in `WeakConnectionPoolRegistry` (weak references, serialized/pruned under one lock, evicted
outside it), which also avoids pinning pools.

**Local validation.** The committed suite was originally validated twice consecutively against a
fresh rootless Docker lab + fresh disposable API 37 16 KB AVD (the then-current 32-test suite;
evidence `/tmp/opencode/vpn-e2e-validation/fix-run1.txt`, `fix-run2.txt`, temporary, not
committed). The current expanded suite is **45 tests / 133 checks**; after the global-WebView/
relay/Cronet fixes, **two consecutive fresh runs passed 133/133 checks**
(`/tmp/opencode/vpn-e2e-final2-run1/summary.txt` and
`/tmp/opencode/vpn-e2e-final2-run2/summary.txt`; wall 191 s / 190 s). Each run uses fresh WG keys/CA/ports;
cleanup confirms no leftover AVD/container/network/state. A concurrent E2E validation worker may
be running; treat only its recorded evidence as current.

**CI (`.github/workflows/vpn_e2e.yml`).** Advisory (not a required status). Triggers:
`pull_request` to `master` path-filtered on `core/vpn`, the `core/common` komikun + network
seams, `core/dictionary`, `core/ocr`, `source-api`, `app`, `buildSrc`, `gradle`,
`settings.gradle.kts`, `scripts/vpn-e2e`, the workflow itself, `LICENSES`/`NOTICE`; a
path-filtered `push` to `master`; and `workflow_dispatch`. Jobs: `build` (`Build debug and test
APKs`, ubuntu-24.04, NDK/CMake provisioning like the PR build, `./gradlew :app:assembleDebug
:app:assembleDebugAndroidTest`, uploads `vpn-e2e-apks` x86_64 debug + androidTest APK); `e2e`
(`VPN E2E (API 37 16 KB emulator)`, needs build, ubuntu-24.04) downloads the artifacts, frees
disk, installs `wireguard-tools` (+ `gcc`/`libc6-dev` for the rootless fallback), provisions
Android SDK `platform-tools`, `emulator`,
`system-images;android-37.0;google_apis_playstore_ps16k;x86_64`, `build-tools;35.0.0`, enables
KVM, ensures the kernel WireGuard module (advisory: `modprobe wireguard` with
`linux-modules-extra-$(uname -r)` fallback and an `ip link add wg-probe type wireguard` probe),
runs `scripts/vpn-e2e/run-e2e.sh --apk ...
--test-apk ... --logs-dir build/vpn-e2e-logs`, uploads logs `if: always()`
(`vpn-e2e-logs-<run_id>-<attempt>`, 14 days) and cleans up `if: always()`. No AVD caching (cold
boot); the runner boots its own disposable AVD so it controls `-dns-server`. The workflow's
rootful-Docker path has not been validated locally (local validation used rootless Docker + the
DNS shim).

**Coverage matrix for §16 (committed harness, 2026-12-31; global-WebView/Cronet update 2027-01-02):**

| §16 item | Harness coverage | What is missing / manual |
|---|---|---|
| 1 DNS / Private DNS / DoH | **PARTIAL (app DoH added)** — tunnel hostname resolution via profile DNS (`10.88.0.53`), explicit numeric DNS override priority over missing profile DNS, `NO_DNS` fail-closed typed, direct traffic uses system DNS; app DoH via the lab's DNSPod subset (`PREF_DOH_DNSPOD`, `doh.pub`, IPv4 bootstrap `1.12.12.12`/`120.53.53.53`): `B-host-appdoh-full-path` PASS only on tunnel-side full-path resolution (explicit SKIP with detail on dial-only, because Go backend TLS may not trust the lab user CA), `B-host-appdoh-tunnel-side-dial-no-underlay-leak`, no system/profile DNS for `appdoh.test`, and underlay pcap checks assert no packet to the provider bootstrap IPs. | Strict Private DNS on/off, non-lab DoH providers, DoQ, multiple resolvers; full app-DoH TLS resolution may be dial-only until verified on device (user-CA trust unvalidated). |
| 2 Cloudflare POST/XHR/cookie | **NOT COVERED** | Real Cloudflare; hidden WebView flow not driven. |
| 3 Wi-Fi↔cellular handover / hostname endpoint | **NOT COVERED** | — |
| 4 DNS/MTU edit or profile switch with keep-alive | **PARTIAL** — profile switch aborts an in-flight slow request (test waits 1.2 s; host check `B-host-profile-switch-inflight-reached-lab` proves exactly one `/tt/slow` `cid=profile-switch-inflight` entry reached the lab, request did not succeed and is not replayed) and changes egress IP `10.88.0.2`→`0.3`; credentials rotate. | HTTP/2 keep-alive, request-lease invalidation, pool-eviction specifics, DNS/MTU-edit live restart. |
| 5 External app / relay / HTTP port | **PARTIAL** — host shell UID 2000 reaches the live WebView relay unauthenticated and loads the tunnel marker while global mode is active (whole enabled period; not tied to a WebView session); relay stays bound and fails closed 502 while tunnel down/no profile (raw + gated WebViews never direct); relay closes/refuses on global-mode deactivation (feature/tunneling off); header-strip booleans (`C-host-relay-header-strip-observed`, no header values); extension relay exposure/lifecycle covered by item 21 (`bareOkHttpExtensionClientFollowsFeatureState` + host checks), not by an external-UID probe. | Separate external app, third-party WG HTTP credential checks (407/auth covered directly on the loopback proxy in item 8), no SOCKS listener check, local DoS within caps/timeouts. |
| 6 WebRTC/WebTransport/QUIC/SW leaks | **PARTIAL** — mitigation ON shadows `RTCPeerConnection`/`webkitRTCPeerConnection`/`RTCDataChannel`/`WebTransport` (undefined, non-writable/non-configurable) in the main frame, same-origin + cross-origin/sandboxed/srcdoc iframes on strict-TLS HTTPS while fetch/XHR/WebSocket stay functions and fetch still tunnels; OFF restores functions while proxying; per-source tri-state override both directions; direct-route WebView never injected; raw unmanaged extension WebView never mitigated; live mitigation change applies only to a newly created WebView; documented worker/SW gap. | ServiceWorker HTTPS registration, actual WebTransport/QUIC/UDP traffic, MediaStream/getUserMedia, old sockets. |
| 7 Single tunnel / on-demand / notification / FGS / port-probe | **PARTIAL** — on-demand start via session lease, user-disconnect latch blocks routed requests typed, explicit connect, on-demand-disabled gate, idle timeout clamp + 15 s idle close, FGS notification not asserted (only tunnel works), real revoke. | Background/swiped on-demand, notification permission/DND, Android 14/15/16 FGS restrictions, port conflict/probe rotation. |
| 8 Profile switch & credential rotation | **PARTIAL/COVERED core** — profile import/encrypted blob/list/select/delete, active profile switch while live restarts and changes tunnel source IP (`10.88.0.2`↔`0.3`), stale in-flight request aborted, unauthenticated proxy 407 + Basic challenge, authenticated 200, credentials rotate on restart and old creds get 407. | Port perturbation/rotation/probe failure. |
| 9 Source/global Direct↔tunnel regeneration / cached clients | **PARTIAL** — master switch off→DIRECT + generation bumps/on→no auto-start/explicit connect; source `USE_VPN`→`DIRECT`→`USE_VPN` with `sourceRouteGeneration` bumps, hostname leak-trap, per-target defaults/toggles (SyncYomi direct, ExtensionUpdates proxy, GoogleDrive inert), stale client built before enabling fails closed `ROUTE_CHANGED` (no leak) and fresh client tunnels. | Every egress site (trackers/paging/Coil/audio/OCR/installer/EHConfigurator), extension map reload. |
| 10 Sync targets fail closed / background | **NOT COVERED** | Only target route policy/defaults in item 9. |
| 11 Google Drive direct | **NOT COVERED** beyond the route-policy/UI-inert check. | — |
| 12 System VPN coexistence / double tunnel | **NOT COVERED** | — |
| 13 `http://` WebView ProxyController / hostname + IP literal | **COVERED runtime (current global mode)** — real WebView loads HTTP/HTTPS hostname and IP-literal through the global loopback relay (server observes `10.88.0.2`), relay stays bound and fails closed 502 while tunnel down/no profile (`USER_DISCONNECTED` acquire), production gate block/Retry, global proxy↔direct transition requires confirmed clear (no `WEBVIEW_BUSY` in normal mode), upstream direct alignment through the shared coordinator with VPN on/off, coordinator serializes both owners (JVM `KunWebViewProxyCoordinatorTest`). | Old-WebView unsupported-feature fallback (`WEBVIEW_PROXY_UNAVAILABLE`/`FAILED`), cold-start async apply race (unmanaged extension WebView may load direct; app-gated waits/fails closed), apply/clear failure on device. |
| 14 16 KB page loading | **PARTIAL/COVERED x86_64** — `zipalign -c -P 16 -v 4` passes, `lib/x86_64/libam-go.so` stored/uncompressed, device `PAGE_SIZE=16384` on API 37 ps16k, cold launch has no FATAL/linker errors and `libam-go.so` mapped from `base.apk` at a 16 KB-aligned offset. | arm64/physical device; runtime mapping of `libam.so`/`libam-quick.so`/`libhev-socks5-tunnel.so` (not mapped in proxy mode). |
| 15 Profile import/paste/encryption/undecryptable | **PARTIAL** — import valid configs, encrypted blobs contain no `[Interface]`/`PrivateKey`/raw key, list/select/delete/active, persistence across process death. | SAF/paste/256 KiB cap, malformed/warning matrix, rename/keystore-loss undecryptable, backup/SyncYomi exclusion (JVM tests cover some). |
| 16 Process death | **COVERED** — real `pm revoke` kills the app process; fresh process IDLE, no auto-resume, profiles persist, no FATAL (explicit force-stop not separately tested). F = `VpnE2eAfterRevokeTest`: fresh process after revoke → typed permission failure, emits `AWAITING_GRANT`, host `pm grant`, refresh clears `ERROR`→`IDLE` → retry UP → `/tt/regrant` traffic; explicit disconnect latches DOWN. G = `VpnE2eRegrantTest`: fresh process after the grant → IDLE, UP `/tt/regrant-fresh`, non-disruptive refresh `/tt/regrant-after-refresh`, DOWN. | Explicit `am force-stop` not separately tested. |
| 17 Notification permission / FGS Android 14/15/16 | **NOT COVERED** | Disconnect broadcast action not driven either (disconnect via controller covered). |
| 18 Secondary process caveat | **NOT COVERED** | — |
| 19 WebView relay + local/private ranges + override lifecycle | **COVERED runtime (current global mode)** — loopback relay reachable while global mode is active (whole enabled period, shell UID), stays bound and fails closed 502 while tunnel down/no profile, closes/refuses on global deactivation; WebView hostname + IP-literal HTTP/HTTPS through the relay; raw unmanaged extension WebView tunnels without session/lease, survives app session open/close, fails closed down/no-profile then recovers on explicit connect (no auto-start), direct when global tunneling/feature off then re-enabled; per-source `DIRECT` OkHttp-only for WebViews; direct WebView uses direct sentinel (not injected); app session close/background grace leaves relay/override active. | Pre-existing sockets, localhost/private-range destination matrix, background-grace UI lifecycle on device (JVM unit + wiring). |
| 20 API 37 LNP | **COVERED core** — enforced + ungranted fresh install; manual connect, on-demand lease, routed OkHttp and WebView acquire all fail typed `LOCAL_NETWORK_PERMISSION_REQUIRED` with the static message and no direct/tunnel traffic; `.local` fails pre-DNS (no `peer.local` DNS query); loopback `ServerSocket` works ungranted; public TEST-NET endpoint fails `TUNNEL_ERROR`/`ENGINE_START_TIMEOUT` not permission; ungranted app direct local-network TCP (`10.0.2.2`) blocked by the platform (DNS resolves, no sentinel hit); granted tunnel UP + traffic + handshake; real `pm revoke` kills process / fail-closed no leak; regrant + refresh + retry UP. | Granted `.local` end-to-end (resolver timing blocker), OS permission dialog/Settings UI flows, Play Console declaration (out-of-repo, deadline August 2027), physical arm64. |
| 21 Extension HTTP clients (ProxySelector + unique selector/Cronet) | **COVERED core (+ current E2E)** — `bareOkHttpExtensionClientFollowsFeatureState` (off → direct + delegate; armed-not-ready → dead fail-closed/no auto-start/relay unbound; UP → extension relay HTTP/HTTPS remote `10.88.0.2`; disconnect → fail-closed + relay closed; disable → direct), host checks (extension remotes, caller header strip booleans, fail-closed-absent); `cronetGuardDerivedSourceClientTunnelsViaOkHttp` (fresh unique selector identity → guard rejects source/derived/direct; derived source client tunnels, fails closed down/FAIL, directs off). | Real Cronet runtime (guard + OkHttp path only), non-bare clients (explicit proxy/selector, raw sockets/SMB/native/bundled stacks), custom LAN `Dns` inside extensions, per-source Direct inference, external-app/UID probe of the extension relay, pooled/cached connections; extension relay whole-tunnel-ready exposure documented. |
| 22 Global WebView routing (extension-created WebViews) | **COVERED by current E2E** — raw unmanaged WebView tunnels without a session/lease and survives app session close; fails closed 502 down/no profile, recovers only on explicit connect (no auto-start, gated path `USER_DISCONNECTED`/`NO_ACTIVE_PROFILE`); direct on global tunneling/feature off, tunnels again on re-enable; per-source `DIRECT` leaves OkHttp direct while WebView tunnels; never mitigated; upstream direct alignment via coordinator on/off VPN; global proxy↔direct transition input. | Unsupported `PROXY_OVERRIDE`/cold-start async apply race; real Eh/Discord login screens driven on device; real extension APK; real Cloudflare challenge. |

**Remaining manual / physical gaps (not covered by the committed harness):** system-VPN
coexistence/double tunnel (item 12), real Cloudflare challenge + real extension flows (items 2,
9), Android 14/15/16 FGS/DND/notification permission/Disconnect-broadcast (item 17), actual
WebTransport/QUIC/STUN/UDP traffic and ServiceWorker HTTPS registration (item 6; the
worker/ServiceWorker `WebTransport` constructor gap remains documented), physical arm64/16 KB and
non-emulator devices (item 14), granted `.local` endpoint (item 20), the real `SettingsVpnScreen`
Compose UI and OS permission dialog/Settings-link flows (item 20; source wiring tests only in the
harness), the hidden Cloudflare WebView and real login flows driven on a device (synthetic/host
checks only; the shared gated `sourceId=null` production gate path is exercised, not the actual
Eh/Discord screens), app app-DoH full-path TLS resolution (dial-only possible; user-CA trust
unvalidated; tunnel-side dial + no-underlay-leak proven), **real Cronet runtime** (the guard
condition + actual OkHttp proxy path are proven; no extension APK loads Cronet in the lab),
unmanaged extension WebView direct-load risk if `PROXY_OVERRIDE` is unsupported or before the
cold-start async apply completes (app-gated WebViews wait/fail closed; documented residual),
real raw SMB/CIFS network-share extension, custom LAN `Dns` inside extensions, non-bare extension
clients and an external-UID probe of the extension relay (item 21), the Play Console Local
Network declaration (out-of-repo, deadline August 2027), the
secondary process caveat (item 18), backup/SyncYomi exclusions (partly JVM-only), port rotation on
API 37 (item 7/8), the workflow's rootful-Docker path (local runs used rootless Docker), and the
**minified (R8) nightly runtime** — the `consumer-rules.pro` keep set and `verifyVpnR8` gate are
static build/mapping checks, not device validation of the minified APK.

## 17. Threat and leak model (honest)

- This is an **app-level fail-closed proxy**, not an OS-wide kill switch. Other apps keep using
  the system network; komi-kun's own direct-designated traffic (sources set `DIRECT`, sync
  targets left default, Google Drive, WebView tunneling off, app-default when feature off) uses
  the normal system path by design. WebViews whose route is direct are direct; a system VPN, if
  present, still owns the OS default route (the proxy's engine runs above it under
  `ALLOW_WITH_WARNING`, so double tunneling is possible).
- **Localhost exposure**: the authenticated WG Tunnel HTTP proxy is bound to `127.0.0.1` and
  requires the rotating credentials. All WebViews reach it through the app-owned
  `LoopbackHttpRelay` (WebView relay), also bound to `127.0.0.1`, which is **unauthenticated**
  for the **whole enabled period** once global WebView mode is applied (it strips caller proxy
  auth/hop-by-hop headers and injects the tunnel's Basic credentials). Any app on the device with
  network permission can reach that relay and proxy through the tunnel during that entire window;
  the relay stays bound and fails closed 502 while the tunnel is down/no profile/etc., is **not**
  closed by the last app WebView session closing or by the 5 s background grace (those release only
  the app session lease), and closes only when global WebView mode is deactivated (feature off or
  WebView tunneling off, after the override clear is confirmed) or the host closes. Connections
  are capped and excess connections rejected fail-closed, request heads/body idle/spliced tunnels
  are bounded, but a local app can still contend for slots (local DoS residual). There is no SOCKS
  listener. This is documented honestly and accepted for v1.
- **Extension relay exposure is wider.** The separate extension relay that backs the process-default
  `ProxySelector` is the same unauthenticated loopback HTTP relay but starts eagerly whenever the
  feature is enabled, a profile is active and the tunnel is UP, and stays open for the **whole
  tunnel-ready period** (not just while a WebView is open). Any local app with network permission
  can proxy through the tunnel during that entire period; it closes on tunnel stop/failure,
  feature disable, profile change or route fail (snapshot published fail-closed/delegated before
  stop), and a bind failure fails closed (no relay). Relay hardening (direct `SocketChannel`
  streams avoiding the splice `blockingLock` deadlock, one request per plain connection, forced
  `Connection: close`, total request-head deadline, body idle timeout, full-duplex splice idle
  watchdog closing both sides, immediate upstream-EOF close, half-close, connection cap,
  bounded stop, fail-closed 400/502) applies to both relays. This wider exposure is an
  accepted trade-off of covering extension-created clients and is stated in the settings copy
  (`vpn_limitation_extension_clients`).
- **Bootstrap DNS underlay**: hostname peer endpoints are resolved on the host/underlying network
  before the engine starts (visible to the system resolver/ISP); numeric endpoints avoid this.
  A network change re-resolves hostname endpoints through the old network's result until the
  debounced restart completes. App DoH is different: WG Tunnel 1.14.9's DoH transport dials
  through the gVisor netstack inside the tunnel, using literal bootstrap upstream URLs, so the
  DoH query does not hit host DNS or the underlay (§9); the tunnel-side truth is validated by the
  lab DoH listener + underlay pcap checks, not by assuming the host stack.
- **In-flight/old surfaces**: sockets opened before a route/override change, an override that
  failed to apply or clear (kept fail-closed, bounded retry), **unmanaged extension WebViews that
  load directly when `PROXY_OVERRIDE` is unsupported or on a cold start before the asynchronous
  apply completes** (app-gated WebViews wait and fail closed), WebRTC/UDP and QUIC fallback, and
  WebView engine behavior are not perfectly enforceable by a userspace proxy; the device matrix
  covers them. Per-source `DIRECT` never makes WebViews direct (global-only routing). The
  document-start WebRTC/WebTransport mitigation applies only to **app-owned** tunneled WebViews
  and is setting-controlled
  (global default ON, per-source tri-state override) and best-effort: it only covers pages whose
  main frame/iframes receive the script (and a live setting change applies only to newly created
  WebViews), is skipped when disabled or when `WebViewFeature.DOCUMENT_START_SCRIPT` is
  unsupported, does not run in Service Worker or dedicated/shared worker globals (so a
  `WebTransport` constructor remains there), and does not disable JavaScript; direct UDP/TCP may
  still be reachable through other engine APIs or pages whose WebView route is direct by design.
  Extension-created WebViews cannot be injected and are unaffected by the mitigation setting.
  The earlier SOCKS5 override IP-literal failure was fixed by the HTTP relay (historical
  device-validated 2026-12-20 runs; current committed E2E also loads hostname/IP-literal
  HTTP/HTTPS through the global relay); IP-literal HTTP/HTTPS destinations now load
  through the tunnel with no `ERR_SOCKS_CONNECTION_FAILED`/`ERR_PROXY_CONNECTION_FAILED`.
- **Secrets**: configs, private keys, preshared keys, credentials and ciphertext never appear in
  prefs/plain files/logs/notifications/backups; parse/cipher/resolver exceptions are never
  chained into user-visible messages; the routing/auth/probe classes never stringify credentials.
  `NetworkHelper`'s debug `HEADERS` logging redacts `Authorization`, `Auth`, `Proxy-Authorization`
  and `Proxy-Authenticate` when `redactSensitiveHeaders` is on (`SensitiveHeaderRedactionTest`,
  real 407 retry), so proxy credentials added on the 407 path never reach that log. **Residual
  logging path (honest):** `EHNetworkLogging.maybeInjectEHLogger()` adds an extra
  `HttpLoggingInterceptor.Level.BODY` logger (only when `EHLogLevel.isExtremeLogging()` is on)
  that is **not** run through those header/body redactions; if extreme E-H logging is enabled it
  can log headers/bodies (potentially including proxy/auth headers) to xLog. This is a known
  residual path, not covered by the redaction fix; credentials are never logged by the VPN's own
  classes.
- **Extension clients and the selector**: the `ProxySelector` wrapper is the only process-default
  mutation (`KunDefaultProxySelector.kt`), and app-owned clients get a fresh unique
  `KunFixedRouteProxySelector` per generation (DIRECT delegating to the underlying system selector),
  so a process default is never a silent direct fallback for app traffic. Every routed client's
  distinct selector identity forces Keiyoushi's Cronet guard to fall back to OkHttp (the audited
  extensions otherwise use the host-provided OkHttp 5.5.1; real Cronet runtime not device-tested).
  The selector cannot cover explicit per-client proxies/selectors, raw sockets (including raw
  SMB/CIFS TCP/445 modules)/native/bundled HTTP stacks, pre-install clients, external intents,
  per-source `DIRECT` inference, custom LAN `Dns` (ignored on proxied HTTP/CONNECT — a LAN/private
  host needs a source `DIRECT` route or a public host), or pooled/cached connections before enable.
  Extension WebViews are covered by the global WebView override (not the selector) with no
  gate/session/lease/mitigation and the unmanaged cold-start/unsupported direct-load residual.
  Google Drive stays explicitly direct (`NetHttpTransport.Builder().setProxy(Proxy.NO_PROXY)`), and
  `Proxy.NO_PROXY` bypasses the OS proxy too — documented trade-off.
- **Backup/SyncYomi**: all `pref_vpn_` keys and all profile blobs are excluded from backup
  creation, restore and cloud sync (`PreferenceBackupCreator`, `PreferenceRestorer`,
  `VpnBackupExclusionTest`, `noBackupFilesDir`).
- **No OS kill switch / no TUN**: raw sockets of other apps, OS-level routing, and the system VPN
  slot are outside this feature's control; `VpnService`, `bindProcessToNetwork`, `allowBypass`
  and `GoBackend` are deliberately absent and pinned out by tests. `ProxySelector.setDefault` is
  not absent: it exists **only** in the GPL-free `KunDefaultProxySelector.kt` seam (for unscoped
  extension clients, §4.1) and every other production site is banned by
  `NetworkEgressWiringTest`.
