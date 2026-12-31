# Design: in-app VPN (userspace WireGuard localhost proxy) for komi-kun

Status: **locked v1, implemented** · Branch: `feat/in-app-vpn` · Modules: `:core:vpn` (Apache-2.0)
+ the `komikun.network` seam in `:core:common` + app-side wiring in `:app` · Upstream reference:
none — a komi-kun feature, not a port.

This document is the feature-level design of the in-app VPN: an opt-in, app-local WireGuard
tunnel built on **WG Tunnel 1.14.9** (`com.wgtunnel:parser/backend/backend-android-jni`, stock
Maven Central artifacts). The tunnel runs **in userspace inside the app process** and terminates
in a single authenticated loopback **HTTP** proxy, used directly by OkHttp and through the
app-owned `LoopbackHttpRelay` (a loopback-only authenticated-injecting HTTP relay) for WebViews.
There is **no `VpnService`, no TUN interface, no system VPN slot and no consent dialog**, and no
native build/fetch task in this repository. It routes only tunnel-designated traffic from
komi-kun through a user-imported profile; the rest of the device is untouched. Module internals
live in [`core/vpn/README.md`](../../core/vpn/README.md).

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
  CSPRNG Basic credentials — used directly by OkHttp and by the app-owned `LoopbackHttpRelay` for
  WebView's process-wide `PROXY_OVERRIDE` (AndroidX WebKit Option C). The relay binds `127.0.0.1`
  on an ephemeral port, injects the tunnel's Basic credentials for unauthenticated WebView
  requests, and runs only while tunneled WebView sessions are alive. No SOCKS listener is exposed.
  Every OkHttp client gets an explicit, fixed proxy per generation — never a live
  `ProxySelector`.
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
- Route WebViews (main browser, login screens, hidden Cloudflare challenge) through the
  app-owned loopback HTTP relay (`LoopbackHttpRelay`) via AndroidX WebKit `PROXY_OVERRIDE`,
  fail-closed; the relay forwards to WG Tunnel's authenticated HTTP listener.
- Per-source override `USE_VPN`/`DIRECT` (no per-source profile), per-target route targets with
  defaults/toggles, system-VPN coexistence warning and an optional pause policy.
- Configurable DNS precedence (`override` > app DoH > profile numeric DNS > `NO_DNS`) and MTU.
- Source/client regeneration when the source route or the endpoint port generation changes.
- Keep the routing seam GPL-free (Apache-2.0) so every client-creation site calls it
  unconditionally.

**Non-goals / deferrals (explicitly not in v1)**

- OpenVPN or any protocol other than WireGuard/AmneziaWG.
- Multiple concurrent tunnels, multiple active profiles, or per-source profile selection
  (switching is manual; a profile switch retires the old tunnel).
- DoQ (DNS-over-QUIC); only plain numeric DNS or DoH through WG Tunnel's `TunnelDnsConfig`.
- A transport-level proxy for Google Drive's `NetHttpTransport` (raw `HttpURLConnection`); Google
  Drive is direct-only / unavailable as a proxy target and its target toggle is inert. There is no
  app-side block in v1: Drive sync is simply not routed through the tunnel and follows the system
  network (the UI copy says exactly that — see §11 and §16).
- Per-source WebView split: WebView proxy override is process-wide (Option C caveats in §2.1).
- Foreign-VPN owner/package exceptions; there is no replacement/foreign-VPN policy, only
  `ALLOW_WITH_WARNING` (default) vs `BLOCK_WHEN_VPN_ACTIVE` pause.
- Always-on VPN, auto-start on boot, auto-reconnect, auto-resume after process death, automatic
  rollback or automatic profile switching.
- A relay server, a Go fork, a patched AAR, or a vendored WireGuard/GoBackend implementation.
- Transparent local DoT/DoH/DoQ proxy, system-wide kill switch, root/wg-quick hooks, or running
  wg-quick scripts.
- Replacing or managing the OS system VPN slot (the app never requests `VpnService` consent).

**2.1 WebView Option C caveats (accepted v1 trade-offs)**

- AndroidX WebKit `ProxyController.setProxyOverride` is **process-wide**; all WebViews in the
  process share one proxy rule while any tunnel-required WebView is open. Direct and tunneled
  WebViews conflict and are blocked (`WEBVIEW_BUSY`), not silently mixed.
- The rule uses `http://127.0.0.1:<relayPort>` (the ephemeral port of `LoopbackHttpRelay`) with
  `removeImplicitRules()` and **no `addDirect()`**: loopback/private/link-local addresses are
  proxied too (no implicit bypass). The relay accepts unauthenticated WebView proxy requests,
  strips caller `Proxy-Authorization`/`Proxy-Connection`, injects Basic auth for WG Tunnel's HTTP
  listener and never logs credentials. It is loopback-only and starts only while tunneled WebView
  sessions are active; it closes immediately when the last such session closes or the tunnel stops.
  During that exposure window any other app on the device with network permission can reach the
  relay and proxy through the tunnel; outside it the relay port is closed. WG Tunnel's own HTTP
  listener still requires the rotating credentials; there is no unauthenticated SOCKS listener.
- IP-literal WebView destinations (e.g. `http://10.66.0.81/…`) work through the HTTP relay (WG
  Tunnel's HTTP proxy accepts IPv4/IPv6 literals and hostnames). The earlier first-run SOCKS5
  failure (`net::ERR_SOCKS_CONNECTION_FAILED`, Chromium sent literals as SOCKS5 DOMAINNAME) was
  fixed by replacing the SOCKS5 override with this HTTP relay and is superseded (§16).
- WebRTC/UDP is not proxied; QUIC/HTTP3/WebTransport do not bypass the HTTP proxy (QUIC is
  disabled or falls back to TCP depending on WebView), and WebSockets go through the proxy.
  Ordinary `RTCPeerConnection`/legacy `webkitRTCPeerConnection`/`RTCDataChannel` can still use
  direct UDP/TCP because no WebView setting disables them without disabling JavaScript.
  Tunneled WebViews therefore get an optional **document-start mitigation** (§10), controlled by a
  global setting (default ON) plus a per-source tri-state override. It shadows those names plus
  `WebTransport` as `undefined` non-writable non-configurable; wildcard origins cover the main
  frame and iframes. It is best-effort: unsupported `WebViewFeature.DOCUMENT_START_SCRIPT` skips
  it gracefully (page still loads, RTCPeerConnection may remain); the script does **not** run in
  Service Worker or worker globals; and it is a mitigation, not a guarantee. The setting text
  warns that it modifies page JavaScript globals and may affect fingerprinting/bot checks, and
  that disabling it is an advanced compatibility choice. Direct-route WebViews are never injected
  (regardless of the setting); JavaScript stays enabled and normal media/network APIs are not
  changed. When disabled, `addDocumentStartJavaScript` is skipped entirely while proxying
  continues; a live change applies to newly created WebViews (existing WebViews are not
  retroactively updated).
- Sockets/pages opened before the override or while it is unclear may survive; Service Worker and
  WebView engine details are device-dependent.
- Unsupported `WebViewFeature.PROXY_OVERRIDE`, apply/clear failure or timeout fails closed: no
  direct fallback. A stale override state blocks direct WebViews until a confirmed clear.

## 3. Architecture and module layout

| Path | Contents |
|------|----------|
| `core/common/src/main/kotlin/komikun/network/KunNetworkRouting.kt` | **The seam** (Apache-2.0, GPL-free): `KunNetworkRouting`, `KunNetworkRoutingProvider`, `KunRouteScope.{Source,AppDefault,Target}`, `KunRouteTarget`, `KunSessionLeaseType`, `KunLease`, `KunRouteAction`, `KunRouteInfo`, `KunRequestRouteTag`, `KunWebViewProxyEndpoint`, `KunWebViewSession`, `KunRouteException`. |
| `core/common/src/main/kotlin/komikun/network/KunScopedClientCache.kt` | Generation-aware OkHttp client cache (token-keyed; `get()` rebuilds through `builderFactory` + `scopeClient`). |
| `core/common/src/main/kotlin/komikun/webview/KunWebViewDocumentMitigation.kt` | GPL-free WebView follow-up: `KUN_VPN_WEBRTC_MITIGATION_JS` and `WebView.applyVpnWebRtcMitigation(tunnelRequired)` (guarded `addDocumentStartJavaScript` with `setOf("*")`; only tunnel-required WebViews). Used by the app WebView screens and the hidden Cloudflare WebView. |
| `core/vpn/src/main/java/komikun/vpn/{model,prefs,config,profile,policy}/` | Pure Kotlin: failure codes, `VpnPreferences`/`SourceVpnMode`/`SourceWebRtcMitigation`, `ConfigProcessor`/`PreparedTunnelSpec`/`TunnelDnsResolution`, `DohProviderCatalog`, `VpnProfileRepository`/`ProfilePayloadFraming`, `RoutePolicy`/`RouteDecision`/`SystemVpnPolicy`, `LocalNetworkPolicy` (`LocalNetworkPermissionState`/`LocalNetworkAccess`/`LocalNetworkHostKind`; pure Android 17 API 37 Local Network Protection classification, loopback exemption and enforcement decision), `LocalNetworkRuntimePolicy` (pure resolver/backend-start/attempt/awaitReady/runtime-loss permission-failure mapping). |
| `core/vpn/src/main/java/komikun/vpn/tunnel/` | Pure tunnel core: `TunnelPhase`/`VpnTunnelState`, `TunnelRuntime`/`VpnEnvironment`, `VpnTunnelManager`, `LeaseRegistry`, `TunnelReadinessPolicy`, `ProxyEndpointStore`, `HttpProxyProbe`, `HostResolver`. |
| `core/vpn/src/main/java/komikun/vpn/routing/` | Pure routing: `KunRoutingGateway`, `KunRoutedClientFactory`, `ClientRouteSnapshotPolicy`, `KunTunnelLeaseInterceptor`, `KunDirectRouteGuardInterceptor`, `LoopbackProxyAuthenticator`, `RoutingTokenPolicy`, `RequestRouteTag`, `ResponseBodyRelease`, `EndpointNetworkRestartPolicy`, `WebViewProxySessionManager` (owns the relay lifecycle). |
| `core/vpn/src/main/java/komikun/vpn/relay/` | App-owned loopback HTTP relay for tunneled WebViews: `LoopbackHttpRelay` (`WebViewProxyRelay`), binds `127.0.0.1` ephemeral, injects tunnel Basic credentials, forwards CONNECT/plain HTTP/Upgrade with streaming and fail-closed 502. |
| `core/vpn/src/main/java/komikun/vpn/android/` | Android layer: `VpnHost` (feature graph + `KunNetworkRoutingProvider`), `WgTunnelRuntime` (`TunnelRuntime` over WG Tunnel `Backend`/`TunnelBackend`, HTTP-only `ProxyConfig`), `WgApplicationProvider`, `AndroidVpnEnvironment` + `AndroidNetworkMonitor`, `AndroidLocalNetworkPermission` (`ACCESS_LOCAL_NETWORK` probe; API/target < 37 never gated), `AndroidKeyStoreProfileCipher`, `AndroidProfileBlobStorage`, `AndroidWebViewProxyDriver`, `VpnNotificationStrings`, `VpnRuntimeHolder`, `VpnActionReceiver`. |
| `app/src/main/java/komikun/vpn/` | App side: `VpnController` (`@SingleIn(AppScope)` entry point), `AndroidVpnNotificationStrings`, `webview/VpnWebViewGate` (including `rememberVpnWebRtcMitigationEnabled`), `ui/SettingsVpnScreen` (incl. local-network permission status/Request/Settings flow), `ui/VpnSourceSection`, `ui/VpnUiStrings`. |
| `app/src/main/AndroidManifest.xml` | Removes WG Tunnel's `com.wgtunnel.backend.service.VpnService` and `VpnCompanionService` with `tools:node="remove"`; keeps the AAR's special-use `TunnelService` (the persistent notification) and declares `FOREGROUND_SERVICE_SPECIAL_USE`; explicitly declares `ACCESS_LOCAL_NETWORK` (API 37 LNP; the AAR also merges it; no `USE_LOOPBACK_INTERFACE` because loopback is exempt). App targets SDK 37. Verified merged manifest: no `VpnService` / `BIND_VPN_SERVICE` declarations, `targetSdkVersion=37` + `ACCESS_LOCAL_NETWORK`, and only `TunnelService` special-use (`0x40000000`). |

Dependency flow: `app` → `:core:vpn` → `:core:common` (seam). `:core:vpn` must never depend on
`:core:ocr` or `:core:dictionary`; neither GPL module depends on it. `:core:vpn` depends on the
WG Tunnel Maven artifacts (MIT) and `androidx.webkit` (Apache-2.0).

**Wiring order.** `VpnController` is built by Metro; constructing `VpnHost` constructs
`WgTunnelRuntime` → `TunnelBackend(...)`, which initializes WG Tunnel's `BackendRuntime` early.
`App.onCreate` installs the routing provider once, main process only, **after**
`graph.inject(this)` and **before** the Injekt interop module imports:

```kotlin
if (isMainProcess) {
    graph.vpnController.installRouting()
}
```

(`VpnAppWiringTest` pins the order and the single reference; `NetworkEgressWiringTest` pins every
egress site at source level.)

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
- WebView route: `Direct` when `pref_vpn_webview_tunneling` is off; otherwise source route (for
  a source WebView) or app-default route (main/login WebViews), including fail-closed.
- There is **no per-source profile override** and no `PROFILE_MISMATCH` auto-switching path;
  the only profile resolution is the single active profile (a mismatched `profileId` hint to
  `acquireTunnelLease` still fails closed).

**Seam API surface**: `scopeClient(builder, scope)`, `routingToken(scope)`, `sourceRoute(id)`,
`appRoute()`, `targetRoute(target)`, `acquireSessionLease(type, sourceId?)`,
`acquireKeepAliveLease(type, sourceId?)`, `isTunnelRouteRequiredForSource(id)`,
`isSystemVpnActive()`, `acquireWebViewSession(sourceId?)`, `webViewRoute(sourceId?)`,
`isWebRtcMitigationEnabled(sourceId?)`.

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
  without restarting the relay.

### 5.2 Explicit proxy per client generation (never a live ProxySelector)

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
- **DIRECT**: `builder.proxy(Proxy.NO_PROXY)`, `builder.proxyAuthenticator(Authenticator.NONE)`,
  a fresh `ConnectionPool`, caller cache preserved; interceptor `KunDirectRouteGuardInterceptor`
  (token check, route check, lazy source-id tag, direct-call tracking).
- **PROXY / FAIL**: explicit `Proxy(Proxy.Type.HTTP, InetSocketAddress(endpoint.httpHost,
  endpoint.httpPort))` (or dead loopback `127.0.0.1:1` for a FAIL route with no endpoint),
  `builder.proxyAuthenticator(liveAuthenticator)`, fresh `ConnectionPool`, `builder.cache(null)`,
  interceptor `KunTunnelLeaseInterceptor`. A PROXY route whose endpoint is missing is normalized
  to `FAIL(PROXY_PORT_UNAVAILABLE)` in both factory and interceptor; nothing can fall back direct.
- Never uses a live `ProxySelector`, `ProxySelector.setDefault`, `bindProcessToNetwork`,
  `VpnService`, `allowBypass`, TUN, or per-call `Chain.withConnectionPool`. The forbidden list is
  pinned by `NetworkEgressWiringTest`.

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
- Response handling: `101` releases the request lease once but keeps the tracked handle (the
  upgraded call remains cancellable on retire); zero-length body releases immediately; otherwise
  a once-only response-body wrapper releases the lease + handle at EOF/error/close.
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
- `VpnHost` keeps created direct/tunnel `ConnectionPool`s in
  `MutableList<WeakReference<ConnectionPool>>` lists (formerly `WeakHashMap`-backed sets) pruned
  under `poolLock`; `network-changed` and `close` paths are idempotent. The weak-list form avoids
  both pinning old pools and the GC race in `WeakHashMap`'s iterator (see §16.1).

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
on reconnect; `VpnWebViewGate` holds `WEBVIEW` session leases.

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
   `TunnelReadinessPolicy.isReady` re-checked after the probe and after publication (a tunnel
   that died in between fails the start with `TUNNEL_ERROR`). A status observer reports an
   **unexpected** death (`TunnelReadinessPolicy.isReady` false: active entry missing or transport
   no longer `Up.Healthy`) to `onRuntimeLost(generation)` once per generation, never during our
   own `stopInProgress`; the manager moves to `ERROR` + backoff with no auto-restart.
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
- `disconnect()`: set latch → retire to `DOWN`, release all leases, cancel handles, stop runtime.
- `onFeatureDisabled()`: retire to `IDLE`, release everything, clear failure; `onFeatureEnabled()`
  does nothing (no auto-start).
- `onActiveProfileChanged(old, new)`: reset counters; if live, retire to `IDLE` with
  `releaseAllLeases=false` (REQUEST invalidated; SESSION/KEEP_ALIVE survive) then start the new
  profile once when enabled/non-blank/not latched. A profile mismatch never auto-switches.
- `onProfileConfigChanged()` (DNS/MTU/DoH/profile re-import), `onNetworkChanged()` (hostname
  endpoint only via `EndpointNetworkRestartPolicy`): if live, reset counters, retire with
  REQUEST invalidation, then `restartSameProfileOnceLocked()` (same enabled/non-blank/not-latched
  guard). A failed restart stays `ERROR` + backoff, no loop.
- `onRuntimeLost(generation)`: only for the live generation; retire to `ERROR` (release all
  leases, cancel handles, stop best-effort), record failure; no auto-restart.
- `onSystemVpnChanged(true)`: under `BLOCK_WHEN_VPN_ACTIVE` a live tunnel retires to `IDLE`
  with `SYSTEM_VPN_ACTIVE`, every lease released, no auto-restart.
- `refreshLocalNetworkPermission()`: re-evaluates LNP; a revoked permission retires a live
  local-network tunnel fail-closed to `ERROR` with `LOCAL_NETWORK_PERMISSION_REQUIRED` (handles
  cancelled, all leases released, runtime stopped, no direct fallback, no auto-restart), while a
  grant clears a prior permission-failure `ERROR` to `IDLE`/`lastFailureCode=null`; loopback/public
  tunnels and non-enforced API/target combinations are unaffected.
- `close()`: cancel timers/handles/leases, retire, stop runtime.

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
   interface DNS with fake-DNS. **Limitations**: profile search domains are **not** forwarded in
   DoH mode; **no DoQ**; unknown/stale provider id falls through to profile DNS (does not fail);
   an id is always a hardcoded catalog entry (no user URL input).
3. **Profile numeric `[Interface] DNS`**: numeric tokens are servers; hostname tokens are wg-quick
   search domains (warned `dns_hostname_as_search_domain:<token>` on import), preserved and
   comma-normalized in this mode. Hostname-only profile DNS never becomes a server.
4. **None → `NO_DNS`**: the tunnel refuses to start; never falls back to system DNS.

**Direct traffic** preserves the existing app OkHttp DoH configuration (`NetworkHelper`'s
`dohProvider` builder chain) and system DNS; the proxy route resolves names through the tunnel
engine, not the app's OkHttp DNS.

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

- **Stock WebView + AndroidX WebKit `PROXY_OVERRIDE`** pointed at the app-owned loopback HTTP
  relay (`LoopbackHttpRelay`, `komikun.vpn.relay`), which forwards to WG Tunnel's authenticated
  HTTP listener. Only `AndroidWebViewProxyDriver` and upstream `WebViewProxy` (the direct-flow
  Cloudflare address-alignment proxy, acquired only while the VPN WebView session is direct) touch
  `ProxyController` (pinned by `NetworkEgressWiringTest`).
  - `isSupported()` = `WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)`; any
    exception returns false.
  - `setProxy(host, port)` validates loopback literal/port range, brackets IPv6, builds
    `ProxyConfig.Builder().addProxyRule("http://<host>:<port>").removeImplicitRules().build()`
    (no `addDirect()`), and calls `ProxyController.getInstance().setProxyOverride(config,
    executor, callback)`. `clearProxy()` calls `clearProxyOverride(executor, callback)`. Both
    run on a single daemon executor (`komikun-webview-proxy`) with a 5 s timeout and callback
    generation tokens (stale callbacks ignored); failures throw `WebViewProxyDriverException`.
    A device whose WebView rejects `http://` throws and the manager fails closed
    (`WEBVIEW_PROXY_FAILED`).
- **`LoopbackHttpRelay`** (app-owned, pure JVM):
  - Binds **only** `127.0.0.1` on an OS-assigned ephemeral port (`start()` idempotent); `stop()`
    closes the listener and every active client/upstream socket immediately.
  - Accepts unauthenticated WebView proxy requests, strips caller `Proxy-Authorization` and
    `Proxy-Connection`, and injects `Basic` auth for the current tunnel HTTP listener (resolved
    per connection/request so credential rotation needs no relay restart). Never logs or
    stringifies credentials.
  - Forwards `CONNECT` (IPv4, bracketed IPv6, hostnames; buffered bytes; bidirectional splice with
    half-close) and plain absolute-form HTTP (streaming Content-Length/chunked/EOF bodies, forced
    `Connection: close` so one request per connection gets fresh credentials, preserves
    Upgrade/101/WebSocket splice, no full buffering, bounded connect/handshake/stream-idle
    timeouts).
  - Fails closed — 502 to the client, no direct connection — when no endpoint or tunnel is
    available or the upstream connect fails.
  - **Localhost exposure**: the relay is an unauthenticated loopback listener while a tunneled
    WebView session is alive (accepts arbitrary local proxy requests, injects tunnel auth). It
    starts only with the first proxy session and closes immediately on the last session close or
    tunnel stop, so the exposure window is limited to active tunneled WebViews; during that
    window another app with network permission can proxy through the tunnel. The WG Tunnel HTTP
    listener itself still requires the rotating credentials.
- **`WebViewProxySessionManager`**:
  - `acquire(sourceId)` serializes driver operations under `operationLock`; sessions are
    refcounted. The manager owns the relay lifecycle: on the first proxy session (or when the
    endpoint `portGeneration` changed, the override is not active or the relay was stopped) it
    starts the relay and applies the override to the relay's real bound endpoint. The relay is
    kept running while any proxy session is open and stopped synchronously when the last proxy
    session closes or the tunnel stops/fails (`onTunnelStopped`); cleanup of the override is
    scheduled asynchronously and awaited before any new acquire starts a relay or calls the
    driver. A cleanup that races a newly created session checks state under the operation lock.
  - `DIRECT` route: no proxy override, no tunnel lease, no relay; multiple direct sessions
    allowed; conflicts with active proxy sessions (`WEBVIEW_BUSY`); if an override is
    active/uncertain, drives a confirmed clear (otherwise `WEBVIEW_PROXY_FAILED`) and re-checks
    the route after the suspend.
  - `PROXY` route: requires driver support (`WEBVIEW_PROXY_UNAVAILABLE` otherwise), no direct
    session (`WEBVIEW_BUSY`), acquires a `WEBVIEW` session lease first (any failure releases it),
    re-checks route, requires a valid endpoint and an up tunnel, starts the relay and applies the
    override if needed, then registers a `ProxySession`. Apply failure/timeout/cancel sets
    `overrideClearFailed`/not-active state (uncertain), stops the relay and releases the lease
    with `WEBVIEW_PROXY_FAILED`.
  - `FAIL` route: throws its failure without touching driver/relay/lease.
  - `KunWebViewSession.isValid`: proxy sessions require route still PROXY, endpoint
    `portGeneration` unchanged, tunnel `UP` for the active profile; direct sessions require route
    still DIRECT; closed sessions are invalid. `close()` removes the session synchronously and
    stops the relay if it was the last, then schedules cleanup; `manager.close()` closes all
    sessions, awaits cleanup, clears override if still needed, stops the relay and closes driver
    (`closeDriver`). A tunnel stop also drives `onTunnelStopped()` (relay stopped immediately,
    fail-closed).
- **Host gates**: `VpnWebViewGate` (`rememberVpnWebViewGate(sourceId)`) acquires the session on
  `Dispatchers.IO` **before** any WebView is created; exposes `session`/`isLoading`/
  `failureCode`/`retry`; a validity watcher closes an invalidated session and transitions to
  Blocked, re-acquiring only on a policy change (master switch, `webViewTunneling`, source mode,
  port rotation); a tunnel drop without a policy change stays Blocked (no retry loop; Retry is
  explicit); `DisposableEffect` closes the session. `WebViewScreenContent` does not mount a
  WebView while loading/blocked, stops/destroys retained `windowStack` WebViews on block, and
  swallows `shouldOverrideUrlLoading` when the session is absent/invalid. `EhLoginWebViewScreen`,
  `DiscordLoginScreen` and `WebViewScreen` use the gate/blocked screen before
  `rememberWebViewState`; their WebView clients swallow navigation when invalid.
- **Hidden Cloudflare WebView**: `WebViewInterceptor.acquireWebViewRouteSession(request)` reads
  `KunRequestRouteTag` from the forwarded request: a `FAIL` tag throws
  `KunRouteException` before any WebView is created; otherwise it `runBlocking`s
  `KunNetworkRouting.acquireWebViewSession(tag?.sourceId)` (null = app-wide). The Cloudflare
  interceptor closes that session exactly once on every path (teardown, timeout, failure).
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
    checks; disabling is an advanced compatibility choice.
  - `komikun.webview.applyVpnWebRtcMitigation(tunnelRequired)` in `:core:common` registers
    `KUN_VPN_WEBRTC_MITIGATION_JS` with
    `WebViewCompat.addDocumentStartJavaScript(webView, script, setOf("*"))`, first guarded by
    `WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)`. Callers pass
    `session.usesProxy && mitigationSetting`, so direct-route WebViews are never injected even
    when the setting is on, and disabled tunneled WebViews skip `addDocumentStartJavaScript`
    entirely while proxying continues. It returns `false` without throwing when the feature is
    unsupported or registration fails (the page still loads, with the documented limitation that
    direct WebRTC/WebTransport may remain) and `false` untouched when not required.
  - The script shadows `RTCPeerConnection`, `webkitRTCPeerConnection`, `RTCDataChannel` and
    `WebTransport` on `globalThis` as `undefined`, non-writable and non-configurable, wrapping
    each target independently in `try`/`catch` with a `delete` fallback; it does **not** touch
    `MediaStream`/`getUserMedia`/media APIs, `fetch`/XHR/POST/cookies/WebSocket/ServiceWorker, and
    JavaScript stays enabled (no `javaScriptEnabled = false`).
  - The mitigation setting is resolved as a composition value:
    `rememberVpnWebRtcMitigationEnabled(sourceId)` reads `controller.isWebRtcMitigationEnabled`
    (`CloudflareInterceptor` reads `KunNetworkRouting.isWebRtcMitigationEnabled` with the
    request's `KunRequestRouteTag.sourceId` when present, else null/global). No source context —
    EH/Discord login WebViews and an app-wide Cloudflare request without a source tag — uses the
    global setting. A live change applies to newly created WebViews only; an existing WebView is
    not retroactively updated.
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
- **Leases**: WebView sessions set the session lease; while held, idle close is suppressed.
- **Service Worker / HTTPS notes (second run; revalidated on API 37 third run)**: ServiceWorker over HTTPS works through the relay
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
  id regex `[A-Za-z0-9_-]{1,128}`, `.bin`; directory outside backup). `importConfig`:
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
  `[0x01][ivLen:1][iv][ciphertext+GCM tag]` (128-bit tag). Decrypt validates version/ivLen/
  non-empty ciphertext; errors are static `ProfileCipherException`s.
- **Import UI**: `SettingsVpnScreen` SAF `OpenDocument` (`*/*`, reads at most `cap + 1` bytes and
  rejects oversize; only `.conf`/`.txt` display names) or paste (UTF-8 byte size checked against
  `VpnProfileRepository.MAX_IMPORT_BYTES` before `controller.importConfig`); neither activates or
  connects. Warnings shown per profile.
- **Sanitizer** (`ConfigProcessor`): strips wg-quick hooks (`postup`, `postdown`, `preup`,
  `predown`, `saveconfig`, `table`, `fwmark` → `ignored_wg_quick:*`), application lists
  (`includedapplications`, `excludedapplications` → `ignored_app_list:*`), unsupported keys
  (`reserved`, `disallowedips`, unknown keys → `ignored_unsupported:*`), unknown sections
  (`ignored_section:*`), outside-section/malformed lines (warned by key, never content). Keeps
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
  fingerprinting/bot-check warning and advanced-compatibility wording); limitations section.
  While the master switch is off, the actionable groups are hidden (`visible = featureEnabled`),
  except the local-network access group, which stays **always visible** (the permission is
  app-wide for direct LAN source URLs too, so a default-off VPN still needs an in-app grant path);
  the screen remains reachable.
- `VpnSourceSection` renders in the source preferences screen (`SourcePreferencesScreen`, inside
  a `// KUN` item after title-filter), hidden while the feature is off; it offers `USE_VPN` /
  `DIRECT` and **no per-source profile selector**, plus the per-source WebRTC mitigation
  tri-state (`INHERIT`/`ENABLED`/`DISABLED`, `vpn_source_webrtc_mitigation`), routing unchanged.
- The notification Disconnect action via `VpnActionReceiver` is non-exported and forwards only
  to `VpnRuntimeHolder` (no service start).
- All strings are `KUNMR` in `i18n-kun` base + ja/ko/zh-rCN/zh-rTW (including the WebRTC
  mitigation global/source keys, Compatibility group title and
  `vpn_failure_local_network_permission_required`/`vpn_local_network_permission_*`); no TUN-era
  keys (`vpn_foreign_*`, `vpn_failure_consent`, `vpn_failure_revoked`, `vpn_source_profile`,
  `vpn_source_no_profiles`) remain in the base. `VpnUiWiringTest` verifies placeholder parity, no
  obsolete keys, exhaustive failure mapping, the always-visible local-network group (not gated by
  `featureEnabled` and separate from the feature-gated network group), the `rememberSaveable`
  pending-Connect single post-grant replay, best-effort refresh call sites and no raw `e.message`/
  log in the UI; `VpnLocalNetworkWiringTest` covers the app-specific LNP wiring (manifest/
  `targetSdk`, app code never re-implements classification, no background/interceptor prompt,
  controller state/forwarding and the screen status/Request/Settings-link/launcher/refresh/retry,
  with no `LaunchedEffect`/`DisposableEffect` auto-prompt). Core call-site/order invariants are
  canonical in `:core:vpn`'s `LocalNetworkProtectionWiringTest` (see §15).

## 14. Licensing, provenance and upstream drift

- **komi-kun code**: `:core:vpn` and the `komikun.network` seam are Apache-2.0 (SPDX headers;
  root `LICENSE`). The seam is GPL-free and enforced by `./gradlew verifyGplFree` (seam list
  includes `KunNetworkRouting.kt` and `KunScopedClientCache.kt`; the guard checks
  imports/same-package/star-import/fully qualified references to GPL declarations; 19 seam files
  pass).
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
| `VpnTunnelManagerTest`, `LeaseRegistryTest`, `TunnelReadinessPolicyTest` | `core/vpn/.../tunnel` | phases/generations, join/waiter timeout, on-demand gates, backoff/circuit/reset, user disconnect latch, feature off/on no auto-start, system-VPN policies, profile switch/config/network one-shot restarts, runtime loss, idle close max(idle,minHold), lease kinds/invalidation/count callback ordering, tracked handles, DoH supplier at start; only `Up.Healthy` counts as ready (null/down/starting/stopping/handshake failure are not ready); LNP pre-start gate (`LOCAL_NETWORK_PERMISSION_REQUIRED`, `ERROR` without backoff/circuit), `refreshLocalNetworkPermission()` revocation retire and grant clears failure, runtime-loss permission mapping. |
| `AndroidLocalNetworkPermissionTest`, `LocalNetworkProtectionWiringTest` | `core/vpn/.../android` | platform/target/grant matrix (API/target < 37 never gated, probe exception fails closed), `ACCESS_LOCAL_NETWORK` probe and `ContextCompat.checkSelfPermission`; canonical core wiring guard for call sites/ordering (not declaration-only): manager pre-start gate after `loadPreparedConfig` before `STARTING`/`runtime.start` and runtime-loss mapping, `.local` pre-resolution gate before resolver, resolved-literal post-resolution gate before the attempt loop, backend/awaitReady/attempt mapping through the pure runtime policy before retry/generic errors (single `awaitReadyWithPermission` path; already-typed permission failure rethrown; probe failures untouched), loopback checked first and loopback relay/driver/endpoint/probe LNP-free, host/environment permission forwarding and refresh. |
| `ProxyEndpointStoreTest`, `HttpProxyProbeTest` | `core/vpn/.../{tunnel,routing}` | single HTTP port allocation/validation/rotation generations, credential contract/no leakage, 407+Basic challenge and authenticated non-407 probe, timeouts/failures. |
| `LoopbackHttpRelayTest` | `core/vpn/.../relay` | loopback-only ephemeral bind/stop idempotence, auth-header stripping + Basic injection, CONNECT (IPv4/bracketed IPv6/hostname, buffered bytes) and plain absolute-form streaming bodies, forced `Connection: close`, Upgrade/101 splice, fail-closed 502, credential rotation without restart, no credential leakage. |
| `KunRoutedClientFactoryTest`, `ClientRouteSnapshotPolicyTest`, `LoopbackProxyAuthenticatorTest`, `RoutingTokenPolicyTest`, `KunTunnelLeaseInterceptorTest`, `EndpointNetworkRestartPolicyTest` | `core/vpn/.../routing` | explicit fixed proxy per generation, explicit snapshot route/token overriding gateway reads, DIRECT/FAIL guards, pool/cache behavior, idempotent reconfiguration, token rules (portGeneration only), interceptor order/forced failures/101/body release/tracked-handle cancel, stale credential refusal/retry cap/endpoint match, hostname-endpoint restart predicate; snapshot bounded retry on route/port-generation change, credential-rotation stability, fail-closed `ROUTE_CHANGED`/`UNSTABLE_TOKEN` when unsettled. |
| `WebViewProxySessionManagerTest` | `core/vpn/.../routing` | Option C refcount, direct/proxy conflicts, relay lifecycle (start first session, stop on last close/tunnel stop, cleanup ordering), unsupported/apply/clear failures, port rotation re-apply, session validity, cleanup rendezvous, FAIL route, close. |
| `KunNetworkRoutingTest`, `KunScopedClientCacheTest` | `core/common/src/test/kotlin/komikun/network/` | seam install/uninstall/identity/no-op default, token-keyed cache rebuild/invalidate. |
| `NetworkEgressWiringTest`, `VpnAppWiringTest`, `VpnTargetsAndClientsWiringTest`, `VpnBackupExclusionTest`, `VpnUiWiringTest`, `VpnWebRtcMitigationTest`, `VpnLocalNetworkWiringTest` | `app/src/test/java/komikun/vpn/` | every egress site uses the seam/scopes, forbidden TUN-era APIs absent, only the driver and upstream direct-flow `WebViewProxy` touch `ProxyController` (`http://` relay rule, `removeImplicitRules()`, no `addDirect()`, upstream proxy skipped while the VPN session uses the proxy), install order/main process, manifest removals/permissions (explicit `ACCESS_LOCAL_NETWORK`, `targetSdk=37`, no `USE_LOOPBACK_INTERFACE`), controller API (global/per-source mitigation methods, LNP state/refresh without prompting), route generations, target/client wiring and `ClientBoundApi`, ExtensionManager force reload, reader/downloader leases, tracked handles, backup/restore prefix exclusion (including mitigation keys), UI/search/nav registration, failure mapping, import cap, only four toggles + disabled Drive, per-source `USE_VPN`/`DIRECT` and mitigation tri-state, WebView gates/hidden Cloudflare, document-start WebRTC/WebTransport mitigation script/helper/wiring (global/per-source setting, proxy-only, before load, direct untouched, disabled skips injection, JS enabled), app-specific LNP wiring (manifest/`targetSdk=37`, no app-side re-classification, no background/interceptor prompt, controller state/forwarding + best-effort refresh, `SettingsVpnScreen` always-visible group, status/Request/Settings-link/launcher, `rememberSaveable` pending-Connect single replay, user-initiated only — overlapping core call-site invariants are deduped to `LocalNetworkProtectionWiringTest`), notification/string/parity checks. |

**Committed device E2E suite (2026-12-31).** The committed instrumented classes
(`app/src/androidTestDebug/java/komikun/vpn/e2e/`, 32 tests) plus host-side checks are run against
a Docker WireGuard lab and a disposable API 37 16 KB emulator by `scripts/vpn-e2e/run-e2e.sh`
locally and by `.github/workflows/vpn_e2e.yml` (advisory). Currently **32 instrumentation tests /
62 checks PASS** on two consecutive fresh runs on API 37 / 16 KB (evidence
`/tmp/opencode/vpn-e2e-validation/fix-run1.txt`, `fix-run2.txt`); see §16.1 for the
components, coverage per §16 item, and remaining gaps.

Host JVM gates on this branch (the suites above cover the pure layers and wiring guards; re-run
`./gradlew spotlessApply spotlessCheck assembleDebug testDebugUnitTest verifyGplFree verifyJniSymbols`
after edits). Final host-gate run evidence is separate from the device logs:
`/tmp/opencode/vpn-lab-lnp/logs/lnp-host-gates.txt` — `BUILD SUCCESSFUL` with `spotlessApply`/
`spotlessCheck`, `:core:vpn` 336 tests, `:core:common` 62 tests, `:app` 1675 tests (1 skipped),
`:app:compileDebugKotlin`, `:app:assembleDebug` (x86_64/arm64-v8a/armeabi-v7a/universal APKs),
`verifyGplFree` (19 seam files; guard self-test 14 cases) and clean `git diff --check`:

- APK splits are `arm64-v8a`, `armeabi-v7a`, `x86_64`, `universal` with no `x86`; native libs
  `libam-go.so`, `libam-quick.so`, `libam.so`, `libhev-socks5-tunnel.so`; all x86_64/arm64-v8a
  libs stored uncompressed (`extractNativeLibs=false`), every `PT_LOAD` `p_align=0x4000`, and
  `zipalign -c -P 16 -v 4` successful (final-APK static evidence `lnp-static-16kb.txt`: both
  x86_64 and arm64-v8a APKs, 20 `.so` per ABI, 16 KB-aligned data offsets); runtime cold-launch
  logcat on the x86_64 emulator only maps `libam-go.so` from `base.apk` (the other WG Tunnel libs
  are statically aligned, not mapped in proxy mode; see §16 item 14); no `libwg-go` / `com.wireguard`.
- `verifyGplFree` covers 19 seam files; `verifyJniSymbols` covers 17 external functions; merged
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
instrumentation harnesses (**not committed**; deleted). They covered the matrix below against API
35 x86_64 and (third and fourth runs + rerun) API 37/16 KB x86_64; see §16 for exact
pass/partial/not-tested boundaries.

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
   bootstrap literals work, DoQ absent; direct traffic still uses OkHttp DoH/system DNS.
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
   network permission, attempt to connect to the relay and HTTP ports while a tunneled WebView is
   alive; confirm the relay is loopback-only/unauthenticated as documented (any local app can
   proxy through the tunnel during that window), the WG Tunnel HTTP port requires the rotating
   credentials, and both the relay and listener close on last session close/tunnel stop; confirm
   no SOCKS listener exists.
6. **WebRTC / WebTransport / QUIC / ServiceWorker leak checks**: on a tunnel-required WebView
   page with mitigation ON (global default or source `ENABLED`), verify
   `window.RTCPeerConnection`, `webkitRTCPeerConnection`, `RTCDataChannel` and `WebTransport` are
   `undefined` non-writable non-configurable in the main frame and iframes, while
   `MediaStream`/normal media APIs, `fetch`/XHR/POST/cookies/`WebSocket`/ServiceWorker keep
   working; with mitigation OFF (global off or source `DISABLED`) verify the script is skipped
   (types are functions) while routing/proxying continues; verify a direct-route WebView is never
   injected regardless of setting; verify source override wins in both directions and applies to
   newly created WebViews (existing not retroactively updated); verify a WebView without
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
    accepted and applied and hostname/IP-literal pages load through the relay, or the UI blocks
    with `WEBVIEW_PROXY_UNAVAILABLE`/`WEBVIEW_PROXY_FAILED` and never loads direct; verify
    process-wide override/refcount and direct/proxy conflict.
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
    failure); the relay starts only with tunneled WebView sessions and closes on last session
    close/tunnel stop; WebView sockets opened before a route change may survive (document/observe);
    process-wide override cleared after the last proxy WebView closes and direct WebViews open
    only after a confirmed clear.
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

### Validation run — 2026-12-20 (fourth run — targetSdk 37 LNP, API 37 / 16 KB, current)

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
| 5 External loopback probes | **PASS (second run + post-fix re-run; API 37 third run revalidated; first-run SOCKS5 observation superseded)** | Shell UID 2000 reached the loopback HTTP relay unauthenticated while a tunneled WebView session was alive and loaded the marker (expected exposure window); after the last session closed the relay endpoint was null/refused in 1 ms (0 ms in the post-fix re-run); after `disconnect()` the relay closed in 16 ms (14 ms in the post-fix re-run); no SOCKS listener exists. WG Tunnel's authenticated HTTP listener (`407` + Basic challenge, bogus-credential rejection) was **not re-probed in the API 35 runs** — that contract is covered by the first-run probe and the JVM `HttpProxyProbe` tests. First run had `127.0.0.1:46575` (HTTP) / `:37455` (SOCKS) with unauthenticated SOCKS greeting/CONNECT — superseded. API 37 third run revalidated the relay exposure/lifecycle (shell uid 2000 unauthenticated `nc` reached the relay and loaded the marker; endpoint null, listener gone, `nc` Connection refused after last session close and after Disconnect broadcast) and probed the raw WG Tunnel HTTP listener (unauthenticated `407`, old credentials `407` after reconnect). |
| 6 WebRTC/WebTransport/QUIC/ServiceWorker | **PASS (second run + post-fix re-run; API 37 third run revalidated; scope caveat)** | Mitigation ON main-frame `RTCPeerConnection`/`webkitRTCPeerConnection`/`RTCDataChannel`/`WebTransport` `undefined` non-writable/non-configurable, while `fetch`/XHR/WebSocket/`MediaStream`/`getUserMedia` remain functions; OFF main-frame types are functions and SW/tunnel still work; per-source resolver matched expected matrix and prefs persisted. Baseline STUN (`10.55.6.1`) and QUIC UDP/443 capture observations belong to the first run and were **not re-measured in these runs** (captures dir empty). **ServiceWorker over HTTPS PASS** with a locally generated CA trusted as **user CA** (same SWRESULT/CA results in the post-fix re-run): `https://sw.test/` `isSecureContext=true`, SW available/registered/ready/controller, SW-intercepted `/sw-echo`, SW network fetch `/sw-network`, page fetch `/echo`, XHR POST, cookie all through tunnel `10.66.0.2`, no 407/auth failures (relay injects auth; WebView never handles 407). CA findings (observed behaviour; no Chromium internal codes claimed): a 10-year leaf failed TLS/certificate validation, a regenerated 365-day leaf loaded HTTPS pages; with the CA in the **system** store HTTPS pages loaded but the SW script fetch failed TLS (`An SSL certificate error occurred when fetching the script`); moving the CA to the **user-only** store (system CA + Conscrypt APEX bind mount removed; final `TRUST_DIAG` `userCA=true apexCA=false sysCA=false`) fixed the HTTPS page and SW registration. `http://sw.localhost/` fallback not needed. **Scope caveat:** document-start does not run in SW/workers — SW `rtc:undefined` but `webTransport:function`, dedicated worker `hasRTCPeerConnection:false`/`hasWebTransport:true`, SharedWorker unavailable in WebView 124/145; worker/SW `WebTransport` constructor remains a residual gap (network WebTransport still blocked by HTTP-only proxy). Real Cloudflare not tested. API 37 third run: mitigation ON main-frame `RTCPeerConnection`/`webkitRTCPeerConnection`/`RTCDataChannel`/`WebTransport` `undefined` non-writable/non-configurable with `fetch`/XHR/WebSocket/`MediaStream`/`getUserMedia` functions; OFF all four are functions; strict TLS HTTPS pages and `https://sw.test/`/`http://sw.localhost/` ServiceWorker worked after the lab CA was installed as a user CA via Settings UI (non-root API 37 blocks direct CertInstaller CA install); SW globals RTC types `undefined` but `WebTransport` function, blob worker `WebTransport` `undefined` under mitigation ON / function OFF, SharedWorker unavailable in WebView 145; STUN/QUIC captures not re-measured in this run. |
| 7 Single tunnel / notification / FGS / port rotation | **PASS (API 35 subset; API 37 notification/FGS revalidated)** | `TunnelService` FGS notification after `POST_NOTIFICATIONS` grant (channel `komikun_vpn`, id `0x5610` on API 35); notification denied on fresh install leaves no record (documented caveat); binding the old HTTP port forced rotation `46575/37455`→`42775/44359`, `portGen 1→2`, route/source generations bump, stale client `ROUTE_CHANGED`; Disconnect broadcast → DOWN. API 37 third run: proxy-mode FGS notification id `0x5611` (`22033`), channel `komikun_vpn`, title `Local tunnel`, `POST_NOTIFICATIONS` denied on fresh install and granted for the check, `TunnelService isForeground=true foregroundId=22033 types=0x40000000`, Disconnect broadcast → DOWN; port rotation not re-exercised. DND, Android 14/16 FGS restrictions and background-start restrictions not tested. |
| 8 Profile switch / credential rotation | **PASS** | Same-profile reconnect keeps ports/portGen and bumps `credGen`; profile switch aborts old calls, rotates creds, new request uses new client IP/profile. |
| 9 Source/global Direct↔tunnel regeneration | **PASS (partial)** | Synthetic source 424242 `USE_VPN`↔`DIRECT`: generation bumps, old source client `ROUTE_CHANGED`, direct sentinel `10.55.6.1` vs tunnel `10.66.0.2`; target defaults (sync/Drive/OCR/dictionary direct), SYNC_YOMI toggle→proxy, extension updates/app updates/Discord proxy default, Google Drive toggle inert, disconnect latch `USER_DISCONNECTED`. **Partial:** ExtensionManager source reload not directly observed (no third-party extension fixture). |
| 10 Sync targets fail closed / background | **PARTIAL** | Target policy asserts fail closed under latch (`USER_DISCONNECTED`, no direct sentinel); no full sync/background run. |
| 11 Google Drive direct | **PASS (policy only)** | Drive target route stays DIRECT and toggle inert; no actual Drive sync executed. |
| 12 System VPN coexistence | **NOT TESTED** | No foreign `VpnService` test app in the lab. |
| 13 `http://` accepted by WebView `ProxyController` | **PASS (second run + post-fix re-run; API 37 third run revalidated)** | WebView 124 accepts `http://127.0.0.1:<relayPort>` (first-run `socks5://` observation superseded) and hostname/IP-literal HTTP/HTTPS pages load through the relay/tunnel with no `ERR_SOCKS_CONNECTION_FAILED`/`ERR_PROXY_CONNECTION_FAILED`; unsupported/old WebView and apply/clear failure-on-device not exercised (unit tests cover fail-closed). API 37 third run (WebView 145): `PROXY_OVERRIDE=true`, `DOCUMENT_START_SCRIPT=true`, hostname/IP-literal HTTP/HTTPS pages loaded through the relay with strict TLS on HTTPS and no `ERR_SOCKS_CONNECTION_FAILED`/`ERR_PROXY_CONNECTION_FAILED`. |
| 14 16 KB page loading | **PASS (API 37 16 KB x86_64 emulator; arm64/physical 16 KB still unvalidated)** | API 37 (Android 17) `google_apis_playstore_ps16k` x86_64 AVD `vpnlab-api37` (`getconf PAGE_SIZE=16384`, props `16384/16384`, cmdline `page_shift=14`, non-root Play Store image, shell uid 2000): cold install/launch passed with no `FATAL`/`UnsatisfiedLinkError`/`dlopen`/`CANNOT LINK`/linker errors; `libam-go.so` mapped from `base.apk` at a 16 KB-aligned offset (`0x3340000`, nativeloader ok); tunnel UP and WebView traffic worked. Static (final-APK evidence `/tmp/opencode/vpn-lab-lnp/logs/lnp-static-16kb.txt`): `zipalign -c -P 16 -v 4` OK for both x86_64 and arm64-v8a APKs; all 20 `.so` per ABI stored/uncompressed, local-header data offsets 16 KB-aligned, every `PT_LOAD` `p_align=0x4000`, `extractNativeLibs=false`. Boundary: runtime cold-launch logcat maps only `libam-go.so` on the x86_64 emulator; `libam.so`/`libam-quick.so`/`libhev-socks5-tunnel.so` are statically packaged and 16 KB-aligned but not mapped in proxy mode (WG Tunnel proxy backend loads only `libam-go.so`; `libhev-socks5-tunnel.so` belongs to the removed TUN path), so their runtime loading was not exercised; API 35 x86_64 4 KB image only previously. |
| 15 Profile import/paste/encryption/undecryptable | **PASS (partial; API 37 read/decrypt/switch subset)** | 5 profiles import/encrypt/decrypt on device and survive cold restart; `missing_dns` warning, NO_DNS failures; SAF/paste size cap, keystore loss/`PROFILE_UNDECRYPTABLE` and backup exclusion not exercised on device (JVM tests cover). API 37 third run: profiles LabA/LabB were read/decrypted and switched live (`LabA→LabB→LabA`). |
| 16 Process death | **PASS** | Live `am force-stop` while UP removed process, `TunnelService`, listeners and notification; cold start `IDLE gen0`, no auto-tunnel, profiles readable, explicit connect works. |
| 17 Notification permission / FGS | **PASS (API 35; API 37 revalidated)** | Denied install has no notification record; granted shows FGS notification; Disconnect action → DOWN. DND/Android 14/16 restrictions not tested. API 37 third run: `POST_NOTIFICATIONS` denied on fresh install, granted for the notification check; FGS notification id `0x5611` (`22033`), channel `komikun_vpn`, title `Local tunnel`, `TunnelService` specialUse (foregroundId `22033`), Disconnect broadcast → DOWN. |
| 18 Secondary process caveat | **NOT TESTED** | Host tests pin main-process installation only. |
| 19 Loopback/private ranges + relay/override lifecycle | **PASS (second run + post-fix re-run; API 37 third run revalidated; IP-literal fixed)** | Tunnel UP: all 31 WebView/SW server requests remote `10.66.0.2`; hostname `webview.test/page` and IP-literal `10.66.0.81/page` HTTP/HTTPS load markers (IP-literal SOCKS5 failure fixed by HTTP relay); process-wide override apply/clear is covered by JVM `WebViewProxySessionManagerTest` (not probed by the device harness in these runs); relay starts only with sessions, closes in 0 ms after last session and 14 ms after `disconnect()` (1 ms/16 ms in the pre-fix second run), endpoint null/refused; sentinel saw no direct request with tunnel down and dead relay configured (`net::ERR_PROXY_CONNECTION_FAILED`); `acquireWebViewSession` after disconnect `USER_DISCONNECTED`. Old-socket survival not tested. API 37 third run: all 68 post-setup server requests remote `{10.77.0.2: 65, 10.77.0.3: 3}`, no direct and sentinel unchanged; hostname/IP-literal HTTP/HTTPS markers loaded with strict TLS on HTTPS; relay started only with a session, closed on last session close and Disconnect broadcast (endpoint null, listener gone), dead relay → `ERR_PROXY_CONNECTION_FAILED` with no sentinel hit, `USER_DISCONNECTED` after disconnect; profile switch held raw WebView session failed closed (`ERR_PROXY_CONNECTION_FAILED`, relay stopped) until re-acquired; process-wide override apply/clear still not directly probed on device. |
| 20 API 37 Local Network Protection (LNP) | **PASS with `.local`-granted lab partial + Play Console out-of-repo action** | API 37/16 KB x86_64 emulator + disposable WireGuard lab, targetSdk 37 build: fresh install `versionCode=83 minSdk=26 targetSdk=37`, `ACCESS_LOCAL_NETWORK` `dangerous`/`granted=false`, no `USE_LOOPBACK_INTERFACE`, no `VpnService`/`BIND_VPN_SERVICE`, APK manifest `targetSdkVersion=37` + `ACCESS_LOCAL_NETWORK`, only `TunnelService` specialUse `0x40000000`, no launch prompt, cold launch ~2.5 s no FATAL/linker/16 KB errors, `libam-go.so` mapped from `base.apk` at a 16 KB offset (the only WG Tunnel lib mapped at runtime on x86_64; final-APK static check `/tmp/opencode/vpn-lab-lnp/logs/lnp-static-16kb.txt`: `zipalign -P 16` OK for x86_64+arm64-v8a, all 20 `.so` per ABI stored/16 KB-aligned, `PT_LOAD` `p_align=0x4000`), FGS notification `22033`/`0x5611`. Ungranted `LocalNetworkPermissionState(enforced=true, granted=false)`: manual connect LAN `10.55.6.158`, on-demand `acquireSessionLease`, routed OkHttp, new WebView acquire and `.local` all failed typed `LOCAL_NETWORK_PERMISSION_REQUIRED` before handshake/DNS (exact static message, no endpoint/key/credential leak, no sentinel/direct hit); loopback `127.0.0.1` IPv4/IPv6 worked ungranted; public endpoint `192.0.2.1:51820` (TEST-NET) gave `TUNNEL_ERROR` handshake timeout ~5.3 s (not gated); no dialog during connect/on-demand. OS dialog via temporary test Activity (removed): "Allow app.komikun.dev.test to find, connect to, and determine the relative position of nearby devices?" — Deny left the test-package permission `granted=false`, Allow set it `granted=true` (the dialog run did not attempt/observe a tunnel start; app ungranted fail-closed verified separately in the ungranted harness); `ACTION_APPLICATION_DETAILS_SETTINGS` package link resolved to `InstalledAppDetails`; real `SettingsVpnScreen` Compose navigation was not device-driven. Granted: LabA `UP` gen 1 with handshake; tunneled OkHttp `10.88.0.81/echo` and `webview.test/echo` 200 remote `10.88.0.2` (proxy DNS `10.88.0.53`); WebView session `usesProxy`/`isValid`, loopback relay `127.0.0.1:43209` raw proxy request 200 remote `10.88.0.2`, relay closed; no sentinel leak. `.local` granted **PARTIAL/lab blocker**: failed before tunnel with `ENDPOINT_RESOLUTION_FAILED` timeout (not LNP; direct `peer.local` resolution 21425 ms vs 10 s app timeout; pre-resolution gate verified ungranted with no DNS query), so granted `.local` end-to-end remains unvalidated. Revocation: real `pm revoke ... ACCESS_LOCAL_NETWORK` while UP made Android kill the process (`ActivityManager: Killing ... permissions revoked`, no app FATAL/SecurityException, no sentinel hit, tunnel/relay died — fail-closed); in-process probe-swap `refreshLocalNetworkPermission()` → `ERROR`/`LOCAL_NETWORK_PERMISSION_REQUIRED` exact message, relay null, session invalid, old relay port refuses, routed/WebView typed failures, no sentinel hit; restore → `IDLE`/null, reconnect `UP`, traffic `10.88.0.2`; after real revoke fresh process `IDLE`, failed permission `ERROR`, `pm grant` + refresh → `IDLE`/null, retry `UP` (`echo?lnp=after-regrant` 200 remote `10.88.0.2`, no sentinel leak). Host unit tests pass (host-gate evidence `lnp-host-gates.txt`, separate from device logs). **Post-review-fix rerun on the final APK** repeated the key ungranted/granted/revocation checks identically (fresh install targetSdk 37 `granted=false`; ungranted manual/on-demand/OkHttp/WebView typed fail-closed, `.local` before DNS, loopback OK; public `192.0.2.1` `TUNNEL_ERROR` 5.46 s; dialog Deny/Allow test-package state; granted `UP` gen 1 traffic `10.88.0.2`, relay `127.0.0.1:41901` closed; probe-swap revocation fail-closed then restore `IDLE`→retry `UP` gen 2 traffic `10.88.0.2`; sentinel unchanged; evidence `/tmp/opencode/vpn-lab-lnp/logs/lnp-rerun-*`); granted `.local` not rechecked. Boundary: x86_64/16 KB emulator only (arm64/physical unvalidated), real `pm revoke` kills process rather than in-process graceful retire, Play Console Local Network declaration is an out-of-repo console action (API 37+ apps using `ACCESS_LOCAL_NETWORK`; deadline August 2027). Evidence `/tmp/opencode/vpn-lab-lnp/logs/lnp-*` (`lnp-harness-*.txt`, `lnp-manifest-xmltree.txt`, `lnp-dumpsys-package-fresh.txt`, `lnp-access-local-net-permission-properties.txt`, `lnp-coldlaunch-*.log/txt`, `lnp-http-excerpts.txt`, `lnp-sentinel-excerpts.txt`, `lnp-dns-excerpts.txt`, `lnp-static-16kb.txt`, `lnp-host-gates.txt`, `lnp-rerun-*`). |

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

### Committed E2E harness (2026-12-31)

A committed, reproducible real-device harness now replaces the temporary uncommitted harnesses
above. Local dev and CI drive the same code; the coverage matrix at the end of this section is
the current truth for which §16 items are automated vs still manual/physical.

**Lab (`scripts/vpn-e2e/lab.sh` + `scripts/vpn-e2e/lab/{Dockerfile,entrypoint.sh,server.py}`).**
Isolated Docker WireGuard server on a per-run user-defined bridge chosen from a free subnet
(`172.30.N.0/24` or `172.31.N.0/24`, scanning existing Docker networks; container static IP `.2`):
tunnel `10.88.0.0/24`, server `10.88.0.1`, tunnel DNS `10.88.0.53`, HTTP/HTTPS
sentinel `10.88.0.81`, system DNS on the chosen container IP (passed to `server.py` as
`VPN_E2E_SYSTEM_DNS_IP`), direct HTTP sentinel
published on `127.0.0.1:<ephemeral>`, control `/health` + `/wg`. Fresh WireGuard keys/configs are
generated per run: labA `10.88.0.2`, labB `10.88.0.3`, labNoDns `10.88.0.4` (no DNS),
labLocalEndpoint `10.88.0.5` (`peer.local`), labPublicEndpoint `10.88.0.6` (`192.0.2.1`), plus a
fresh test CA and server cert, all into the ephemeral state dir (never committed; key files
0600). No host iptables/sysctl/route changes. `lab.sh up|down|status --state-dir <dir>` (`down`
removes only that state dir's recorded container/network — no label-wide sweep); the
entrypoint uses kernel WireGuard with a `wireguard-go` fallback, and the Dockerfile copies `wg`
to `/usr/local/bin/wg` to avoid the host AppArmor profile.

**CA helper (`scripts/vpn-e2e/install-ca.sh <serial> <ca.crt>` + `lib/install-ca.py`).**
Installs the per-run lab CA as a **user CA** through automated Settings UI on the non-root API 37
Play Store image (direct CertInstaller install is blocked there) and verifies it by SHA-256 in
Trusted credentials; idempotent (~52 s fresh, ~15 s rerun). No test CA is committed and trust is
never weakened — only the ephemeral user-CA slot is used. The CA private key is ephemeral.

**Runner (`scripts/vpn-e2e/run-e2e.sh` + `lib/e2e_checks.py` + `lib/dns-port-redirect.c`).**
Same script for local dev and CI. Flags: `--apk`, `--test-apk`, `--serial`, `--logs-dir`
(default `build/vpn-e2e-logs`), `--state-dir`, `--avd-image` (default
`system-images;android-37.0;google_apis_playstore_ps16k;x86_64`), `--keep-avd`, `--keep-state`,
`--skip-16kb-check`, `--build`. It starts the lab, creates/boots a disposable AVD (never modifies
existing AVDs), installs the debug + androidTest APK fresh, verifies `ACCESS_LOCAL_NETWORK` is
initially ungranted, runs static 16 KB checks (`zipalign -c -P 16 -v 4`, APK contains stored
`lib/x86_64/libam-go.so`, device `PAGE_SIZE=16384`), the cold-launch check (no FATAL/linker
errors, `libam-go.so` mapped from `base.apk` at a 16 KB-aligned offset via `run-as`), installs
the CA, runs phases A–G via `am instrument -w -r` with base64 config args and host-side
sentinel/DNS/WG assertions, prints a PASS/FAIL checklist + `summary.txt`, and exits non-zero on
any failure. It cleans the lab/container/network/AVD/state on EXIT/INT/TERM; the logs dir is
kept. Helper hardening: `run_checks_py` records a FAIL and returns non-zero if `e2e_checks.py`
crashes (even with output), the expected instrumentation test count is enforced per class
(`OK (8 tests)`, etc.), `--skip-16kb-check` records SKIP (not PASS) for the 16 KB gates, and
assertion messages/logs never include raw `/wg` output or keys. `--serial` uses an
already-running emulator that must have been booted with the lab DNS address; its cleanup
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
`VpnE2eUngrantedTest` (8 tests), `VpnE2eTunnelTest` (12), `VpnE2eWebViewTest` (8),
`VpnE2eOnDemandTest` (1), `VpnE2eRevokeHoldTest` (1), `VpnE2eAfterRevokeTest` (1),
`VpnE2eRegrantTest` (1) = **32 tests**. The real-WebView host is the debug-only, non-exported
`app/src/debug/java/komikun/vpn/e2e/VpnE2eWebViewActivity.kt` (declared in
`app/src/debug/AndroidManifest.xml` inside `<!-- KUN -->` markers); it uses
`KunNetworkRouting.acquireWebViewSession` and `applyVpnWebRtcMitigation` and adds no
main/nightly surface.

**Phases A–G (runner).** A = `VpnE2eUngrantedTest` (LNP ungranted fail-closed: manual, on-demand,
routed OkHttp, WebView acquire, `.local` pre-DNS, loopback OK, public TEST-NET not gated, and the
platform blocking ungranted direct local TCP to `10.0.2.2` while DNS resolves — asserted as
resolved + blocked + no sentinel hit). B = `VpnE2eTunnelTest` (tunnel UP/handshake, routed
HTTP/HTTPS hostname/IP-literal, direct sentinel, stale-client fail-closed, proxy 407/auth +
credential rotation, source/master/target route toggles, profile import/encrypt/select/switch/
abort/delete, `NO_DNS` fail-closed + override, direct hostnames via system DNS; the suite also
asserts an in-flight slow request did not succeed, with the host check
`B-host-profile-switch-inflight-reached-lab` requiring exactly one `/tt/slow` sentinel entry with
`cid=profile-switch-inflight` — the test waits 1200 ms before switching so the request reaches
the lab before the profile switch aborts it, with no replay). C =
`VpnE2eWebViewTest` (HTTP/HTTPS hostname + IP-literal through relay, relay shell-UID exposure
while a session is alive and closed after, mitigation ON/OFF + per-source tri-state, direct
WebView never injected, dead-tunnel fail-closed) with host-side concurrent sentinel/DNS checks.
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
during pool eviction (crashed E2E phases; also a latent production bug). `VpnHost` now keeps
`MutableList<WeakReference<ConnectionPool>>` lists pruned under `poolLock`, which also avoids
pinning pools.

**Local validation.** `scripts/vpn-e2e/run-e2e.sh` passed twice consecutively against a fresh
rootless Docker lab + fresh disposable API 37 16 KB AVD: **62 PASS / 0 FAIL / 0 SKIP** checks
each (32 instrumentation tests + host/static/CA/cold-launch/revoke checks, including
`B-host-profile-switch-inflight-reached-lab`), 151 s and 156 s. Evidence
summaries `/tmp/opencode/vpn-e2e-validation/fix-run1.txt`, `fix-run2.txt` (temporary, not committed).
Each run used fresh WG keys/CA/ports; cleanup confirmed no leftover AVD/container/network/state.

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

**Coverage matrix for §16 (committed harness, 2026-12-31):**

| §16 item | Harness coverage | What is missing / manual |
|---|---|---|
| 1 DNS / Private DNS / DoH | **PARTIAL** — tunnel hostname resolution via profile DNS (`10.88.0.53`), explicit numeric DNS override priority over missing profile DNS, `NO_DNS` fail-closed typed, direct traffic uses system DNS. | Strict Private DNS on/off, app DoH providers, DoQ, multiple resolvers. |
| 2 Cloudflare POST/XHR/cookie | **NOT COVERED** | Real Cloudflare; hidden WebView flow not driven. |
| 3 Wi-Fi↔cellular handover / hostname endpoint | **NOT COVERED** | — |
| 4 DNS/MTU edit or profile switch with keep-alive | **PARTIAL** — profile switch aborts an in-flight slow request (test waits 1.2 s; host check `B-host-profile-switch-inflight-reached-lab` proves exactly one `/tt/slow` `cid=profile-switch-inflight` entry reached the lab, request did not succeed and is not replayed) and changes egress IP `10.88.0.2`→`0.3`; credentials rotate. | HTTP/2 keep-alive, request-lease invalidation, pool-eviction specifics, DNS/MTU-edit live restart. |
| 5 External app / relay / HTTP port | **PARTIAL** — host shell UID 2000 reaches the live relay unauthenticated and loads the tunnel marker while a WebView session is alive; relay closed/refused after the last session. | Separate external app, third-party WG HTTP credential checks (407/auth covered directly on the loopback proxy in item 8), no SOCKS listener check. |
| 6 WebRTC/WebTransport/QUIC/SW leaks | **PARTIAL** — mitigation ON shadows `RTCPeerConnection`/`webkitRTCPeerConnection`/`RTCDataChannel`/`WebTransport` (undefined, non-writable/non-configurable) in main frame and iframe on strict-TLS HTTPS while fetch/XHR/WebSocket stay functions and fetch still tunnels; OFF restores functions while proxying; per-source tri-state override both directions; direct-route WebView never injected; documented worker/SW gap. | ServiceWorker HTTPS registration, actual WebTransport/QUIC/UDP traffic, MediaStream/getUserMedia, old sockets. |
| 7 Single tunnel / on-demand / notification / FGS / port-probe | **PARTIAL** — on-demand start via session lease, user-disconnect latch blocks routed requests typed, explicit connect, on-demand-disabled gate, idle timeout clamp + 15 s idle close, FGS notification not asserted (only tunnel works), real revoke. | Background/swiped on-demand, notification permission/DND, Android 14/15/16 FGS restrictions, port conflict/probe rotation. |
| 8 Profile switch & credential rotation | **PARTIAL/COVERED core** — profile import/encrypted blob/list/select/delete, active profile switch while live restarts and changes tunnel source IP (`10.88.0.2`↔`0.3`), stale in-flight request aborted, unauthenticated proxy 407 + Basic challenge, authenticated 200, credentials rotate on restart and old creds get 407. | Port perturbation/rotation/probe failure. |
| 9 Source/global Direct↔tunnel regeneration / cached clients | **PARTIAL** — master switch off→DIRECT + generation bumps/on→no auto-start/explicit connect; source `USE_VPN`→`DIRECT`→`USE_VPN` with `sourceRouteGeneration` bumps, hostname leak-trap, per-target defaults/toggles (SyncYomi direct, ExtensionUpdates proxy, GoogleDrive inert), stale client built before enabling fails closed `ROUTE_CHANGED` (no leak) and fresh client tunnels. | Every egress site (trackers/paging/Coil/audio/OCR/installer/EHConfigurator), extension map reload. |
| 10 Sync targets fail closed / background | **NOT COVERED** | Only target route policy/defaults in item 9. |
| 11 Google Drive direct | **NOT COVERED** beyond the route-policy/UI-inert check. | — |
| 12 System VPN coexistence / double tunnel | **NOT COVERED** | — |
| 13 `http://` WebView ProxyController / hostname + IP literal | **PARTIAL/COVERED runtime** — real WebView loads HTTP/HTTPS hostname and IP-literal through the loopback relay (server observes `10.88.0.2`), stale/dead relay fails closed, `USER_DISCONNECTED` after disconnect. | Old-WebView unsupported-feature fallback (`WEBVIEW_PROXY_UNAVAILABLE`/`FAILED`), process-wide override clear/direct-conflict flows. |
| 14 16 KB page loading | **PARTIAL/COVERED x86_64** — `zipalign -c -P 16 -v 4` passes, `lib/x86_64/libam-go.so` stored/uncompressed, device `PAGE_SIZE=16384` on API 37 ps16k, cold launch has no FATAL/linker errors and `libam-go.so` mapped from `base.apk` at a 16 KB-aligned offset. | arm64/physical device; runtime mapping of `libam.so`/`libam-quick.so`/`libhev-socks5-tunnel.so` (not mapped in proxy mode). |
| 15 Profile import/paste/encryption/undecryptable | **PARTIAL** — import valid configs, encrypted blobs contain no `[Interface]`/`PrivateKey`/raw key, list/select/delete/active, persistence across process death. | SAF/paste/256 KiB cap, malformed/warning matrix, rename/keystore-loss undecryptable, backup/SyncYomi exclusion (JVM tests cover some). |
| 16 Process death | **COVERED** — real `pm revoke` kills the app process; fresh process IDLE, no auto-resume, profiles persist, no FATAL (explicit force-stop not separately tested). F = `VpnE2eAfterRevokeTest`: fresh process after revoke → typed permission failure, emits `AWAITING_GRANT`, host `pm grant`, refresh clears `ERROR`→`IDLE` → retry UP → `/tt/regrant` traffic; explicit disconnect latches DOWN. G = `VpnE2eRegrantTest`: fresh process after the grant → IDLE, UP `/tt/regrant-fresh`, non-disruptive refresh `/tt/regrant-after-refresh`, DOWN. | Explicit `am force-stop` not separately tested. |
| 17 Notification permission / FGS Android 14/15/16 | **NOT COVERED** | Disconnect broadcast action not driven either (disconnect via controller covered). |
| 18 Secondary process caveat | **NOT COVERED** | — |
| 19 WebView relay + local/private ranges + override lifecycle | **PARTIAL** — loopback relay reachable only while a tunneled session is alive (shell UID), closed/refused after the last session, dead relay/disconnect fails closed with no direct load; WebView hostname + IP-literal HTTP/HTTPS through the relay; direct WebView uses the direct sentinel (not injected). | Pre-existing sockets, override-clear-after-last-proxy details, localhost/private-range destination matrix. |
| 20 API 37 LNP | **COVERED core** — enforced + ungranted fresh install; manual connect, on-demand lease, routed OkHttp and WebView acquire all fail typed `LOCAL_NETWORK_PERMISSION_REQUIRED` with the static message and no direct/tunnel traffic; `.local` fails pre-DNS (no `peer.local` DNS query); loopback `ServerSocket` works ungranted; public TEST-NET endpoint fails `TUNNEL_ERROR`/`ENGINE_START_TIMEOUT` not permission; ungranted app direct local-network TCP (`10.0.2.2`) blocked by the platform (DNS resolves, no sentinel hit); granted tunnel UP + traffic + handshake; real `pm revoke` kills process / fail-closed no leak; regrant + refresh + retry UP. | Granted `.local` end-to-end (resolver timing blocker), OS permission dialog/Settings UI flows, Play Console declaration (out-of-repo, deadline August 2027), physical arm64. |

**Remaining manual / physical gaps (not covered by the committed harness):** system-VPN
coexistence/double tunnel (item 12), real Cloudflare challenge + real extension flows (items 2,
9), Android 14/15/16 FGS/DND/notification permission/Disconnect-broadcast (item 17), actual
WebTransport/QUIC/STUN/UDP traffic and ServiceWorker HTTPS registration (item 6), physical
arm64/16 KB and non-emulator devices (item 14), granted `.local` endpoint (item 20), the real
`SettingsVpnScreen` Compose UI and OS permission dialog/Settings-link flows (item 20; source
wiring tests only in the harness), the Play Console Local Network declaration (out-of-repo,
deadline August 2027), the secondary process caveat (item 18), backup/SyncYomi exclusions (partly
JVM-only), port rotation on API 37 (item 7/8), and the workflow's rootful-Docker path (local runs
used rootless Docker).

## 17. Threat and leak model (honest)

- This is an **app-level fail-closed proxy**, not an OS-wide kill switch. Other apps keep using
  the system network; komi-kun's own direct-designated traffic (sources set `DIRECT`, sync
  targets left default, Google Drive, WebView tunneling off, app-default when feature off) uses
  the normal system path by design. WebViews whose route is direct are direct; a system VPN, if
  present, still owns the OS default route (the proxy's engine runs above it under
  `ALLOW_WITH_WARNING`, so double tunneling is possible).
- **Localhost exposure**: the authenticated WG Tunnel HTTP proxy is bound to `127.0.0.1` and
  requires the rotating credentials. Tunneled WebViews reach it through the app-owned
  `LoopbackHttpRelay`, also bound to `127.0.0.1`, which is **unauthenticated** while at least one
  tunneled WebView session is alive (it strips caller proxy auth and injects the tunnel's
  Basic credentials). Any app on the device with network permission can reach that relay and
  proxy through the tunnel during that window; the relay starts with the first proxy session and
  closes immediately on the last session close or tunnel stop, so the window is limited to active
  tunneled WebViews. There is no SOCKS listener. This is documented honestly and accepted for v1.
- **Bootstrap DNS underlay**: hostname peer endpoints are resolved on the host/underlying network
  before the engine starts (visible to the system resolver/ISP); numeric endpoints avoid this.
  A network change re-resolves hostname endpoints through the old network's result until the
  debounced restart completes.
- **In-flight/old surfaces**: sockets opened before a route/override change, an override that
  failed to apply or clear (kept fail-closed), WebRTC/UDP and QUIC fallback, and WebView engine
  behavior are not perfectly enforceable by a userspace proxy; the device matrix covers them.
  The document-start WebRTC/WebTransport mitigation on tunneled WebViews is setting-controlled
  (global default ON, per-source tri-state override) and best-effort: it only covers pages whose
  main frame/iframes receive the script (and a live setting change applies only to newly created
  WebViews), is skipped when disabled or when `WebViewFeature.DOCUMENT_START_SCRIPT` is
  unsupported, does not run in Service Worker or dedicated/shared worker globals (so a
  `WebTransport` constructor remains there), and does not disable JavaScript; direct UDP/TCP may
  still be reachable through other engine APIs or pages whose WebView route is direct by design.
  The earlier SOCKS5 override IP-literal failure was fixed by the HTTP relay (device-validated
  2026-12-20, second run and API 37 third run); IP-literal HTTP/HTTPS destinations now load
  through the tunnel with no `ERR_SOCKS_CONNECTION_FAILED`/`ERR_PROXY_CONNECTION_FAILED`.
- **Secrets**: configs, private keys, preshared keys, credentials and ciphertext never appear in
  prefs/plain files/logs/notifications/backups; parse/cipher/resolver exceptions are never
  chained into user-visible messages; the routing/auth/probe classes never stringify credentials.
- **Backup/SyncYomi**: all `pref_vpn_` keys and all profile blobs are excluded from backup
  creation, restore and cloud sync (`PreferenceBackupCreator`, `PreferenceRestorer`,
  `VpnBackupExclusionTest`, `noBackupFilesDir`).
- **No OS kill switch / no TUN**: raw sockets of other apps, OS-level routing, and the system VPN
  slot are outside this feature's control; `VpnService`, `bindProcessToNetwork`,
  `ProxySelector.setDefault`, `allowBypass` and `GoBackend` are deliberately absent and pinned
  out by tests.
