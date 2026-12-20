# `:core:vpn` — in-app userspace VPN proxy (Apache-2.0)

The in-app VPN feature: WireGuard profile management, config sanitizing/parsing, DNS resolution,
routing policy, a loopback HTTP proxy endpoint store, the app-owned loopback HTTP relay for
WebViews, the tunnel lifecycle state machine and the Android runtime over **WG Tunnel**'s
userspace backend. The WireGuard protocol stack runs inside the app process and terminates in a
single authenticated **loopback HTTP proxy** that the app's own OkHttp clients use directly and
WebViews reach through the loopback HTTP relay. There is **no OS-level VPN slot of any kind**: no
Android `VpnService`, no TUN interface, no `bindProcessToNetwork`, no system VPN consent and no
root.

This module is **Apache-2.0** (see `NOTICE` in this directory for the third-party split and
`docs/design/vpn.md` for the feature-level design). It must never depend on `:core:ocr` or
`:core:dictionary`.

## Dependencies

The WireGuard stack comes from [WG Tunnel](https://github.com/wgtunnel/core) (MIT), resolved as
plain Maven dependencies from Maven Central — no vendored sources, no native fetch task, no
checksum manifest, no NDK/Go build:

| Artifact | Role | Recorded SHA-256 (provenance, not a build gate) |
|----------|------|---------------|
| `com.wgtunnel:parser:1.14.9` | Authoritative wg-quick / Amnezia config model (`Config`, sections, `Config.parseQuickString`). JVM jar. | `b3d9eaf5…7c5a8` |
| `com.wgtunnel:backend:1.14.9` | Core KMP userspace backend (tunnel state machine; transitively pulls `backend-android` and `hevtunnel`). | `245602ab…6e35e` |
| `com.wgtunnel:backend-android-jni:1.14.9` | Android JNI backend (AAR): the Go-based userspace engine (`libam-go.so`, `libam-quick.so`, `libam.so`). | `3e950d9e…ca57` |
| `com.wgtunnel:backend-android:1.14.9` (transitive) | Core Android library wrapper (its AAR carries the WG Tunnel `TunnelService`, `VpnService` and `VpnCompanionService`; the app manifest removes the two `VpnService` components). | `bf9419d7…99b7` |
| `com.wgtunnel:hevtunnel:1.14.9` (transitive) | hev-socks5-tunnel JNI bindings (AAR ships `libhev-socks5-tunnel.so`). | `97e19bb5…097a` |

The exact values are in `gradle/libs.versions.toml` (`wgtunnel = "1.14.9"`; that version pin is
what Gradle enforces); full un-truncated hashes (provenance records, not checked by the build) and
embedded-library notices are in `NOTICE`. The AARs publish `arm64-v8a`, `armeabi-v7a`,
`x86` and `x86_64`; the app filters `x86` out (repo-wide ABI set), so the APK ships only the first
three.

## Layout

| Path | Contents |
|------|----------|
| `src/main/java/komikun/vpn/{model,prefs,config,profile,policy}/` | Pure Kotlin foundation (no Android classes): typed `VpnFailure` codes/exceptions, `VpnPreferences` + `SourceVpnMode` (`USE_VPN`/`DIRECT`) + `SourceWebRtcMitigation` (`INHERIT`/`ENABLED`/`DISABLED`), `ConfigProcessor`/`PreparedTunnelSpec`/`TunnelDnsResolution`, `DohProviderCatalog`, `VpnProfileRepository` + `ProfilePayloadFraming`, `RoutePolicy`/`RouteDecision`/`SystemVpnPolicy`. |
| `src/main/java/komikun/vpn/tunnel/` | Pure tunnel core: `TunnelPhase`/`VpnTunnelState`, `TunnelRuntime`/`VpnEnvironment`, `VpnTunnelManager` (single-tunnel state machine, leases, backoff/circuit/idle), `LeaseRegistry`, `TunnelReadinessPolicy`, `ProxyEndpoint`/`ProxyEndpointStore`, `HttpProxyProbe`, `HostResolver`. |
| `src/main/java/komikun/vpn/routing/` | Pure routing layer: `KunRoutingGateway`, `KunRoutedClientFactory`, `ClientRouteSnapshotPolicy`, `KunTunnelLeaseInterceptor`, `KunDirectRouteGuardInterceptor`, `LoopbackProxyAuthenticator`, `RoutingTokenPolicy`, `RequestRouteTag`, `ResponseBodyRelease`, `EndpointNetworkRestartPolicy`, `WebViewProxySessionManager` (owns the relay lifecycle). |
| `src/main/java/komikun/vpn/relay/` | `LoopbackHttpRelay`: app-owned loopback-only HTTP relay for tunneled WebViews (`WebViewProxyRelay`): ephemeral `127.0.0.1` bind, strips caller proxy auth/injects tunnel Basic credentials, forwards CONNECT and absolute-form HTTP with streaming/Upgrade splice, fails closed 502. |
| `src/main/java/komikun/vpn/android/` | Android layer: `VpnHost` (feature graph + process-wide `KunNetworkRoutingProvider`, owns `LoopbackHttpRelay`), `WgTunnelRuntime` (`TunnelRuntime` over `com.wgtunnel.backend.Backend`/`TunnelBackend`, HTTP-only `ProxyConfig`), `WgApplicationProvider`, `AndroidVpnEnvironment` + `AndroidNetworkMonitor`, `AndroidKeyStoreProfileCipher`, `AndroidProfileBlobStorage`, `AndroidWebViewProxyDriver` (the only `ProxyController` caller), `VpnNotificationStrings`, `VpnRuntimeHolder`, `VpnActionReceiver`. |
| `src/test/kotlin/komikun/vpn/**` | JVM unit tests for the pure layers. |

The only bridge to the rest of the app is `komikun.network.KunNetworkRouting` in `:core:common`
(a GPL-free seam file, Apache-2.0): scopes `Source(sourceId)`, `AppDefault` and
`Target(KunRouteTarget)`; route actions `DIRECT`/`PROXY`/`FAIL`; the `KunRequestRouteTag`; and
the `KunWebViewSession` API. It is a no-op until the app installs the `VpnHost` provider from
`App.onCreate` (main process only). `KunNetworkRouting` imports nothing from `:core:vpn`.

## Config handling

- The WG Tunnel parser is the **authoritative** config model. `ConfigProcessor.sanitizeAndParse`
  strips everything the proxy backend does not support *before* parsing, with a warning token:
  wg-quick hook keys (`PreUp`/`PostUp`/`PreDown`/`PostDown`/`SaveConfig`/`Table`/`FwMark` →
  `ignored_wg_quick:*`), app-list keys (`Included`/`ExcludedApplications` →
  `ignored_app_list:*`), unsupported keys (`Reserved`, `DisallowedIPs`, unknown keys →
  `ignored_unsupported:*`) and unknown sections (`ignored_section:*`). Supported Interface keys
  include the WireGuard + AmneziaWG fields; peer keys are `PublicKey`, `PresharedKey`,
  `AllowedIPs`, `Endpoint`, `PersistentKeepalive`.
- Structural invariants: `[Interface]` with an `Address`, at least one `[Peer]` with `AllowedIPs`.
  A parse failure is translated to `VpnConfigException(INVALID_CONFIG, errorType at Field)` —
  the parser's message/cause (which can contain key material) is never surfaced or chained.
- DNS precedence at start (`buildPreparedTunnelSpec`, fail-closed):
  1. non-blank numeric `pref_vpn_dns_override` (`INVALID_DNS_OVERRIDE` if not numeric);
  2. the app's `NetworkPreferences.dohProvider` when it names a known provider —
     `DohProviderCatalog` maps the ids to WG Tunnel `TunnelDnsConfig` DoH with **literal
     bootstrap IPs**, the provider hostname as `serverName`, and literal upstream URLs; the
     backend's fake-DNS resolves through it. Profile search domains are **not forwarded** in this
     mode; DoQ is not supported; an unknown/stale provider id falls through;
  3. the profile's numeric `[Interface] DNS` entries (hostname tokens are wg-quick search
     domains, preserved in numeric-DNS mode, never servers);
  4. none of the above → `NO_DNS` (the tunnel refuses to start; no system DNS fallback).
  Direct traffic keeps the app's normal OkHttp DoH/system DNS behaviour.
- MTU: `pref_vpn_mtu_override` (0 = use profile/default, else 576..9000; `INVALID_MTU`) beats the
  profile MTU; otherwise the engine default applies.
- Peer endpoint hostnames: `hasHostnameEndpoints`/`rewritePeerEndpoints` resolve every hostname on
  the **underlying network** before start (bounded via `HostResolver`, first IPv4 else IPv6,
  bracketed for IPv6), rewriting the config to literal addresses so the engine never needs its own
  bootstrap resolver. Empty/junk/throwing resolution → `ENDPOINT_RESOLUTION_FAILED`; the resolver
  exception is never chained. Endpoint hosts are warned on import.
- Import never activates or connects a profile; activation is an explicit `setActive` call.
  `VpnProfileRepository.MAX_IMPORT_BYTES` caps UTF-8 input at 256 KiB before parsing.
- **At rest.** `AndroidKeyStoreProfileCipher` uses an AndroidKeyStore AES-256-GCM key (alias
  `komikun_vpn_profiles_v1`, non-exportable, randomized IV); blobs are framed
  `[version=1][ivLen][iv][ciphertext+tag]` (`ProfilePayloadFraming`) and stored at
  `noBackupFilesDir/vpn/profiles/<uuid>.bin` through `AndroidProfileBlobStorage` (atomic temp+
  rename, id regex, no backup). Metadata JSON lives in `pref_vpn_profiles`. An undecryptable blob
  fails `PROFILE_UNDECRYPTABLE` / `isReadable=false` but stays listed and deletable.

## Routing model (OkHttp)

- `ProxyEndpointStore` allocates one loopback HTTP port once (`127.0.0.1`, port in 1024..65535;
  default allocator binds one probe `ServerSocket`, bounded retries) plus CSPRNG credentials (32
  chars from `[A-Za-z0-9_-]`): the authenticated **HTTP** proxy used by OkHttp directly and by
  the WebView relay. There is no unauthenticated SOCKS5 listener.
  `portGeneration` bumps only when the port rotates or the endpoint is first allocated;
  `credentialGeneration` bumps on every credential rotation. Every tunnel start rotates
  credentials (port stays stable); bind/probe failures rotate the port **and** credentials. The
  WebView relay binds its own ephemeral loopback relay port separately and resolves the tunnel
  endpoint per connection/request, so credential rotation needs no relay restart.
- `KunRoutedClientFactory.configureClient` fixes each client's transport **for its generation**
  (never a live `ProxySelector`): `DIRECT` → `Proxy.NO_PROXY`, `Authenticator.NONE`, fresh
  `ConnectionPool`, `KunDirectRouteGuardInterceptor`; `PROXY`/`FAIL` → explicit fixed
  `Proxy(Type.HTTP, endpoint.httpHost:endpoint.httpPort)` (or a dead `127.0.0.1:1` placeholder for
  `FAIL`), the host's single shared live `LoopbackProxyAuthenticator`, a fresh `ConnectionPool`,
  `cache(null)`, and `KunTunnelLeaseInterceptor` at application-interceptor index 0. The
  interceptors are idempotent: reconfiguring removes any prior routing interceptor. Its full
  signature is `(builder, scope, gateway, endpoint, liveAuthenticator, onPoolCreated,
  route: KunRouteInfo? = null, tokenAtConfig: Long? = null)`: `VpnHost.configureClient` takes one
  consistent route/endpoint/token snapshot via `ClientRouteSnapshotPolicy.take` (bounded
  `MAX_ATTEMPTS = 4`, retrying when route or endpoint port generation moves; credential rotation
  on the same ports stays stable) and passes `route`/`tokenAtConfig`, so the initial transport,
  proxy binding and token come from that snapshot instead of re-reading the gateway for them (the
  attached interceptor still consults the gateway per request). An unsettled snapshot is a
  fail-closed `FAIL(ROUTE_CHANGED)` with `UNSTABLE_TOKEN` (`Long.MAX_VALUE`).
- `LoopbackProxyAuthenticator` answers only `407` challenges on `Proxy.Type.HTTP` whose address
  matches the **current** endpoint host/port; it recomputes `Basic` credentials from the live
  endpoint, refuses stale/foreign `Proxy-Authorization` values (no replay), caps prior attempts at
  2, and never stringifies credentials.
- `KunTunnelLeaseInterceptor` order: token check (`ROUTE_CHANGED` if stale), `FAIL` route code,
  forced `PROXY_PORT_UNAVAILABLE`, moved-direct (`ROUTE_CHANGED`), request route tag (lazy source
  id resolution; throws `ROUTE_CHANGED`), main-thread refusal (`MAIN_THREAD_BLOCKED`), bounded
  `acquireLease` (35 s, `ENGINE_START_TIMEOUT` on timeout), tracked handle (retire cancels the
  call). Response: `101` releases the request lease but keeps the handle; zero-length body
  releases all; otherwise the body wrapper releases exactly once at EOF/error/close.
  `KunDirectRouteGuardInterceptor` mirrors the route checks for direct clients and registers the
  call in the host's direct-call set (`trackDirectCall`) so a policy change can cancel it.
- `RoutingTokenPolicy`: `DIRECT` = token 0; `PROXY`/`FAIL` = `portGeneration * 2 + 1` (never 0);
  no endpoint = `FAILED_ENDPOINT_TOKEN`. Credential rotation and profile switches keep the token
  stable; port rotation or route-class change moves it. Cached clients built through
  `KunScopedClientCache` (GPL-free seam; `NetworkHelper.client` getter, `targetClient`,
  `scopedClient`; `HttpSource`'s token-keyed cache; `ClientBoundApi` trackers; `SyncHttp`/
  `SyncYomiSyncService`/`WebDavSyncService`/`DiscordWebsocket`/`ExtensionInstaller`/
  `OkHttpAudioHttp`/`ModelDownloader`/EHConfigurator/Coil's dynamic `Call.Factory`) rebuild on
  token change; the stale client fails closed with `ROUTE_CHANGED` in the meantime.
- Host observations (`VpnHost`): `notifyRoutingPolicyChanged(affectsSources)` bumps
  `routeGeneration` (and `sourceRouteGeneration`), cancels direct calls, evicts direct + tunnel
  pools; a port-generation change bumps both generations, evicts tunnel pools only; a new live
  tunnel generation evicts tunnel pools only. `ExtensionManager` observes
  `sourceRouteGeneration` and force-reloads extensions (`alreadyLoaded = emptyMap()`) so
  `AndroidSourceManager` rebuilds sources.

## Tunnel runtime and readiness

- One tunnel slot, fixed id `TUNNEL_ID = 1`. `WgTunnelRuntime.start`:
  1. resolves hostname peer endpoints (bounded 10 s `HostResolver`, rewritten config);
  2. up to 3 attempts: attempt 1 calls `ProxyEndpointStore.rotateCredentials()`, retries call
     `rotatePorts()`; stops any stale tunnel id first; builds
     `BackendMode.Proxy.Standard(config, ProxyConfig(socks5 = null,
     http = ProxyConfig.Http(endpoint.httpHost, endpoint.httpPort, username, password)))` plus
     `TunnelDnsConfig` for app DoH; `backend.start(...)` (WG Tunnel exposes only the
     authenticated HTTP listener, no unauthenticated SOCKS listener);
     wraps engine/FGS/service exceptions in secret-free `VpnRouteException(TUNNEL_ERROR)`; a
     port-bind conflict (`Socks5PortUnavailable`/`HttpPortUnavailable`/`ListenPortUnavailable`/
     `InternalError`) or a mismatched active proxy config is retried after stopping the
     half-started tunnel;
  3. waits for `TunnelReadinessPolicy.isReady` (only `Up.Healthy` counts; 15 s, a `TUNNEL_ERROR`
     after the probe re-check if the engine died in between; `Up.HandshakeFailure`/missing
     entry/timeout fail closed);
  4. runs the real `HttpProxyProbe` (5 s retry window): unauthenticated `GET http://probe.invalid/`
     must return `407` with a `Basic` `Proxy-Authenticate`, then the same request with
     `Proxy-Authorization: Basic <creds>` must return a non-407 status; `AUTH_REJECTED`/
     `INVALID_ENDPOINT`/deadline fail the attempt and rotate ports; final failure is
     `PROXY_PROBE_FAILED`/`PROXY_PORT_UNAVAILABLE`.
  5. A status observer reports an unexpected engine death to `onRuntimeLost(generation)` once per
     generation (`TunnelReadinessPolicy.isReady` false: active entry missing or transport no longer
     `Up.Healthy`, never during our own `stop`). `stop` is idempotent/bounded (5 s).
- `WgApplicationProvider` supplies the WG Tunnel `AndroidApplicationProvider` ids and the
  persistent notification (channel `komikun_vpn`, ids `0x5610`/`0x5611` — API 35 observed `0x5610`,
  API 37 proxy run observed `0x5611` — static phase strings
  from `VpnNotificationStrings` + a Disconnect action via `VpnActionReceiver` →
  `VpnRuntimeHolder`); failure details never reach the notification. The backend's
  `TunnelService` is the only foreground service that remains after the app manifest removes
  `VpnService` and `VpnCompanionService`; there is no `BIND_VPN_SERVICE`.

## Manager, leases and lifecycle

- `VpnTunnelManager` is one serialized transition lock (`transitionMutex`, 30 s wait →
  `TUNNEL_SWITCHING`) + a fast state lock. Phases `IDLE`/`STARTING`/`UP`/`DRAINING`/`DOWN`/`ERROR`
  (`TunnelPhase`); monotonic `generation`; `VpnTunnelState(activeProfileId, profileName,
  connectedAtMillis, lastFailureCode/Message)`.
- Gates for a non-explicit (on-demand) start: `onDemand` (`ON_DEMAND_DISABLED`), circuit breaker
  (3 consecutive failures → `CIRCUIT_OPEN`, only explicit connect resets), backoff
  (`2 s × 2^(n-1)`, cap 60 s; `BACKOFF`), system-VPN policy (`BLOCK_WHEN_VPN_ACTIVE` →
  `SYSTEM_VPN_ACTIVE`, default `ALLOW_WITH_WARNING`), network availability
  (`NETWORK_UNAVAILABLE`); the latches `USER_DISCONNECTED` (explicit disconnect) are checked for
  every path; a profile hint mismatch is `PROFILE_MISMATCH`.
- `connect()` clears the user-disconnect latch, resets failure/backoff counters and starts the
  active profile; `disconnect()` latches `DOWN` and releases every lease. `onFeatureDisabled()`
  retires immediately; `onFeatureEnabled()` does nothing (no auto-start). Profile switch / in-place
  config change / network change: stop the old generation, cancel tracked handles, invalidate the
  old generation's `REQUEST` leases (SESSION/KEEP_ALIVE survive), then restart once when the
  feature is on with an active profile and the latch clear; failures stay `ERROR` + backoff (no
  auto-restart loop). `onRuntimeLost` → `ERROR` + backoff, no auto-restart. Idle close after
  `max(idleTimeout, minHold)` seconds with zero leases (`idleClose`, `IDLE`, no latch).
  `onSystemVpnChanged(true)` retires a live tunnel under `BLOCK_WHEN_VPN_ACTIVE` with
  `SYSTEM_VPN_ACTIVE`.
- Leases (`LeaseRegistry`): `REQUEST` (generation-bound, invalidated on retire), `SESSION`
  (survives profile switch, counted for idle), `KEEP_ALIVE` (never starts the tunnel).
  `VpnHost` exposes `acquireSessionLease` / `acquireKeepAliveLease`; Release order guarantees the
  registry never fires under its own lock.
- Host-level hostname-endpoint restart: `AndroidNetworkMonitor` snapshots the default network;
  `VpnHost` debounces 1.5 s after a change, reloads the active config and calls
  `manager.onNetworkChanged()` only when `EndpointNetworkRestartPolicy.shouldRestart` says the
  feature is enabled, not latched, a tunnel is live and the config has a hostname endpoint.
  Numeric endpoints do not trigger a restart.
- System VPN coexistence: `AndroidVpnEnvironment` reports any network with `TRANSPORT_VPN` from
  the active network and a conservative `allNetworks` probe (no own-uid/package exception because
  the proxy owns no network). `SystemVpnPolicy`: `ALLOW_WITH_WARNING` (default; the proxy rides
  above the OS TUN — double tunneling possible) or `BLOCK_WHEN_VPN_ACTIVE` (refuse start, retire
  live tunnel).

## WebView (Option C; loopback HTTP relay)

- Stock Android WebView + AndroidX WebKit `PROXY_OVERRIDE`, pointed at `LoopbackHttpRelay` over
  `http://127.0.0.1:<relayPort>`. `AndroidWebViewProxyDriver` is the **only** file allowed to
  touch `ProxyController`/`androidx.webkit.ProxyController`; it accepts only loopback literals,
  builds `ProxyConfig.Builder().addProxyRule("http://<host>:<port>").removeImplicitRules().build()`
  (IPv6 bracketed; no `addDirect()`), runs `setProxyOverride`/`clearProxyOverride` on a dedicated
  daemon executor with callback generation tokens and a 5 s timeout, and wraps every platform
  failure in `WebViewProxyDriverException`. Unsupported `WebViewFeature.PROXY_OVERRIDE` returns
  false and the manager fails closed `WEBVIEW_PROXY_UNAVAILABLE`.
- `LoopbackHttpRelay` (`komikun.vpn.relay`) is the app-owned JVM relay behind that rule:
  - binds **only** `127.0.0.1` on an ephemeral OS-assigned port (`start()` idempotent, `stop()`
    closes the listener and every active connection immediately);
  - accepts unauthenticated WebView proxy requests, strips caller `Proxy-Authorization` and
    `Proxy-Connection`, injects Basic auth for the current tunnel HTTP listener (endpoint and
    credentials resolved per connection/request so rotation needs no relay restart), never logs
    or stringifies credentials;
  - forwards `CONNECT` (IPv4, bracketed IPv6, hostnames; buffered bytes; bidirectional splice with
    half-close) and plain absolute-form HTTP (streaming Content-Length/chunked/EOF bodies, forced
    `Connection: close` one request per connection, preserves Upgrade/101/WebSocket splice, no
    full buffering, bounded connect/handshake/stream-idle timeouts);
  - fails closed (502, no direct connection) if the endpoint/tunnel is unavailable or the upstream
    connect fails.
  - is an **unauthenticated loopback listener while a tunneled WebView is alive**: another local
    app with network permission can proxy through the tunnel during that exposure window; the
    relay starts only with the first proxy session and closes immediately on the last session
    close or tunnel stop. WG Tunnel's HTTP listener itself requires the rotating credentials and
    there is no SOCKS listener.
- `WebViewProxySessionManager` is the pure state machine and owns the relay lifecycle: DIRECT
  route opens a proxy-free session (no lease, no relay, multiple allowed); PROXY route acquires a
  `WEBVIEW` session lease first, requires a valid loopback endpoint, an up tunnel and driver
  support, starts the relay and applies the process-wide override on the first proxy session (or
  after a port-generation change / when the override is not active / relay was stopped),
  refcounts proxy sessions and stops the relay synchronously when the last closes or the tunnel
  stops/fails (`onTunnelStopped`), clearing the override asynchronously (a pending cleanup is
  awaited before any next acquire starts a relay or calls the driver, and a race re-checks under
  the operation lock); direct and proxy sessions conflict (`WEBVIEW_BUSY`); a clear/apply/cancel
  failure leaves the state uncertain, stops the relay and blocks direct sessions
  (`WEBVIEW_PROXY_FAILED`); `FAIL` routes throw their failure without touching relay/driver/lease;
  `KunWebViewSession.isValid` turns false when the route leaves the expected mode, the endpoint
  port generation moves, or (for proxy sessions) the tunnel is not `UP` for the active profile.
  `close()` closes sessions, stops the relay, clears the override and is idempotent.
- App side: `VpnWebViewGate` (`rememberVpnWebViewGate`) acquires the session on IO before any
  WebView exists, renders loading/blocked states, destroys/stops retained WebViews when invalid,
  and re-acquires on policy changes. `WebViewScreenContent`, `EhLoginWebViewScreen`,
  `DiscordLoginScreen`, `WebViewScreen` and `CloudflareInterceptor` are gated; the hidden
  Cloudflare WebView reads the request's `KunRequestRouteTag` (via `WebViewInterceptor`'s
  `acquireWebViewRouteSession`) and fails closed on a `FAIL` tag, holding the session until the
  hidden WebView is destroyed.
- WebRTC/WebTransport mitigation (setting-controlled, best-effort): global
  `pref_vpn_webview_webrtc_mitigation` defaults **ON** (`VpnPreferences.isWebRtcMitigationEnabled()`);
  per-source tri-state `SourceWebRtcMitigation { INHERIT, ENABLED, DISABLED }` under
  `pref_vpn_source_<id>_webrtc_mitigation` (default `INHERIT`) is resolved by
  `isWebRtcMitigationEnabled(sourceId)` — source override wins in both directions, null/INHERIT
  uses the global setting (EH/Discord login WebViews and an app-wide Cloudflare request without a
  source tag have no source context and use global), routing is unchanged. UI: global switch in
  the Compatibility group of
  `SettingsVpnScreen`, per-source widget in `VpnSourceSection`; `KUNMR` strings in `i18n-kun`
  (base + ja/ko/zh-rCN/zh-rTW) warn that it modifies page JS globals and may affect
  fingerprinting/bot checks, with disabling presented as advanced compatibility. Tunneled WebViews
  only (`session.usesProxy && mitigationSetting`) call `komikun.webview.applyVpnWebRtcMitigation(
  tunnelRequired)` in `:core:common` before loading; direct-route WebViews are never injected, and
  when disabled `addDocumentStartJavaScript` is skipped entirely while proxying continues. The
  script (`WebViewCompat.addDocumentStartJavaScript(..., setOf("*"))`, guarded by
  `WebViewFeature.DOCUMENT_START_SCRIPT`) shadows `RTCPeerConnection`, `webkitRTCPeerConnection`,
  `RTCDataChannel` and `WebTransport` on `globalThis` as `undefined`, non-writable and
  non-configurable (per-target try/catch with `delete` fallback), leaves `MediaStream`/normal
  media/`fetch`/XHR/POST/cookies/`WebSocket`/ServiceWorker and JavaScript enabled alone. A live
  setting change applies to newly created WebViews (existing WebViews are not retroactively
  updated). Injection points: `WebViewScreenContent` factory (before popup wiring),
  `EhLoginWebViewScreen`/`DiscordLoginScreen` `onCreated`, and `CloudflareInterceptor` after
  `createWebView` before `loadUrl` (source id from the request's `KunRequestRouteTag` when
  present, else global). Limitations: unsupported `DOCUMENT_START_SCRIPT` skips gracefully (page
  loads; WebRTC may remain); the wildcard covers main frame/iframes per WebKit; document-start
  does **not** run in Service Worker or dedicated/shared worker globals (SW/worker `WebTransport`
  constructor remains; network WebTransport is still blocked by the HTTP-only proxy);
  QUIC/HTTP3/WebTransport do not bypass the HTTP proxy and WebSockets are proxied, but this
  remains a mitigation, not a guarantee (ordinary WebRTC can still use direct UDP/TCP).
- IP-literal WebView URLs work through the HTTP relay (WG Tunnel's HTTP proxy accepts literal
  IPv4/IPv6 and hostnames). The earlier SOCKS5-override failure (Chromium sent literals as SOCKS5
  DOMAINNAME → tunnel DNS NXDOMAIN → `net::ERR_SOCKS_CONNECTION_FAILED`) was fixed by replacing
  SOCKS5 with this HTTP relay and is device-validated (2026-12-20 second run + post-fix re-run and
  API 37 third run, §16 of the design).

## Security notes

- Profile blobs: AndroidKeyStore AES-GCM (non-exportable key, random IV) under
  `noBackupFilesDir/vpn/profiles/`; metadata keys start `pref_vpn_` and every one is excluded from
  backup creation, restore and SyncYomi (`PreferenceBackupCreator`, `PreferenceRestorer`,
  `VpnBackupExclusionTest`).
- No logging of configs, keys, credentials, endpoints or profile contents; `VpnRouteException`
  messages are static/secret-free; `ConfigParseException`/cipher/resolver cause chains are never
  surfaced. `ProxyEndpointStore` and `HttpProxyProbe` never include credentials in messages or
  `toString`.
- Fail closed everywhere: a proxy-designated route with no profile/tunnel/endpoint/port/WebView
  support throws a typed `KunRouteException`/`VpnRouteException` (stable `VpnFailure` code); no
  downgrade to direct; sync targets are direct by default but fail closed when toggled on and the
  tunnel cannot start; Google Drive is direct-only and its transport is untouched (upstream).
- Localhost exposure is accepted and documented: the authenticated HTTP proxy is loopback-only
  with rotating CSPRNG credentials; `LoopbackHttpRelay` is an unauthenticated loopback-only HTTP
  relay that exists only while a tunneled WebView session is alive, so during that window any
  other app with network permission on the device can proxy through the tunnel. The relay closes
  immediately on the last session close or tunnel stop; there is no SOCKS listener.
- Profile credentials/configs are never written to prefs/plain files/logs/notifications/backups.

## Tests

```bash
./gradlew :core:vpn:testDebugUnitTest
```

The JVM suites cover `ConfigProcessorTest`, `DohProviderCatalogTest`, `VpnProfileRepositoryTest`,
`ProfilePayloadFramingTest`, `VpnPreferencesTest` (incl. global/per-source WebRTC mitigation
defaults and override resolution), `RoutePolicyTest`, `VpnTunnelManagerTest`,
`LeaseRegistryTest`, `TunnelReadinessPolicyTest`, `ProxyEndpointStoreTest` (single HTTP port),
`HttpProxyProbeTest`, `LoopbackHttpRelayTest`, `KunRoutedClientFactoryTest`,
`ClientRouteSnapshotPolicyTest`, `LoopbackProxyAuthenticatorTest`, `RoutingTokenPolicyTest`,
`KunTunnelLeaseInterceptorTest`, `EndpointNetworkRestartPolicyTest` and
`WebViewProxySessionManagerTest` (refcount + relay lifecycle). Seam/app wiring and backup
exclusion live in `:core:common` (`KunNetworkRoutingTest`, `KunScopedClientCacheTest`) and
`app/src/test/java/komikun/vpn/` (`NetworkEgressWiringTest`, `VpnAppWiringTest`,
`VpnTargetsAndClientsWiringTest`, `VpnBackupExclusionTest`, `VpnUiWiringTest`,
`VpnWebRtcMitigationTest`).

**Device validation (2026-12-20, three runs + post-fix re-run):** the first run on a disposable API
35 x86_64 emulator plus a WireGuard container lab (temporary uncommitted instrumentation harness,
deleted) passed 9/9 + 1/1 tests plus a live `am force-stop` check, fixed the AndroidKeyStore cipher
(`KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)`), and found the
IP-literal WebView SOCKS5 failure (now fixed and superseded by the HTTP relay). The second run
(`vpn-lab-sw` lab, 79/79 checks PASS) and the post-fix re-run of the same harness after the
relay/manager review fixes (79/79 checks PASS, identical results) validated tunnel routing through
the single authenticated HTTP listener + loopback HTTP relay (all 31 WebView/SW server requests
remote `10.66.0.2`), IP-literal and hostname HTTP/HTTPS loading with no
`ERR_SOCKS_CONNECTION_FAILED`/`ERR_PROXY_CONNECTION_FAILED`, ServiceWorker over HTTPS with a
user CA (`isSecureContext`, registration/controller, intercept/network/echo/XHR POST/cookie, no
407), mitigation ON/OFF and per-source resolver matrix, and relay lifecycle/security (local app
reached the relay while a session was alive; relay closed in 1 ms after last session and 16 ms
after `disconnect()` in the pre-fix second run, 0 ms and 14 ms in the post-fix re-run; sentinel
saw no direct request with tunnel down/dead relay; `acquireWebViewSession` after disconnect failed
`USER_DISCONNECTED`). Current evidence logs:
`/tmp/opencode/vpn-lab-sw/logs/rerun-result.txt`, `rerun-http-excerpt.jsonl`,
`rerun-sentinel-excerpt.jsonl`; prior second-run logs remain as `final-result.txt`,
`final-http-excerpt.jsonl`, `final-sentinel-excerpt.jsonl` and the pre-rerun lab server logs are
archived under `archive-before-rerun/` (`http.log.before-rerun`, `sentinel.log.before-rerun`).
Third run (API 37 / Android 17 16 KB-page `google_apis_playstore_ps16k` x86_64 AVD
`vpnlab-api37`, build `CE2A.260420.050`, non-root Play Store image; `getconf PAGE_SIZE=16384`,
props 16384/16384, cmdline `page_shift=14`; WebView `145.0.7632.218`; `vpn-lab-api37` lab tunnel
client `10.77.0.2`, server `10.77.0.1`, tunnel-only endpoints `10.77.0.81`, sentinel
`10.55.6.93:8080`; temporary harness deleted, no production changes): harness run 2 **61/61
checks PASS** (run 1 had 42 pass / 18 harness-script failures fixed in the harness) and cold
install/launch passed with no FATAL/UnsatisfiedLink/dlopen/CANNOT LINK/linker errors;
`zipalign -c -P 16 -v 4` Verification successful, all x86_64/arm64-v8a native libs
Stored/uncompressed, every `PT_LOAD` `p_align=0x4000`, `extractNativeLibs=false`, and
`libam-go.so` mapped from `base.apk` at a 16 KB-aligned offset (`libam.so`/`libam-quick.so`/
`libhev-socks5-tunnel.so` are packaged/aligned but not loaded in proxy mode). Merged manifest has
`FOREGROUND_SERVICE_SPECIAL_USE`, `ACCESS_LOCAL_NETWORK` (from AAR) and no
`VpnService`/`BIND_VPN_SERVICE`. Tunnel UP; raw proxy 200 remote `10.77.0.2`/unauth 407;
HTTP/HTTPS hostname and IP-literal markers (strict TLS on HTTPS); ServiceWorker `https://sw.test/`
with strict TLS (`sslBypassed=false`), `isSecureContext=true`, registered/active/controller,
`/sw-echo`/`/sw-network`/`/sw-log`; `http://sw.localhost/` is a secure context (plain HTTP, no TLS
claim) with a working SW/controller; all worked with a lab CA installed as user CA via Settings UI
(non-root API 37 blocks direct CertInstaller CA install: `Install CA certificates in Settings`);
fetch/XHR POST/cookie through tunnel; all 68 post-setup server requests remote
`{10.77.0.2: 65, 10.77.0.3: 3}` with sentinel unchanged; mitigation ON/OFF matrix matched (ON
main-frame RTC/WebTransport undefined non-writable/non-configurable,
fetch/XHR/WS/MediaStream/getUserMedia functions; OFF all four functions; SW globals RTC undefined
but WebTransport function; blob worker WebTransport undefined ON/function OFF; SharedWorker
unavailable in WebView 145); relay loopback-only ephemeral, shell uid 2000 unauthenticated reach
while a session lived and refused after last session close/Disconnect broadcast, dead relay →
`ERR_PROXY_CONNECTION_FAILED`, `USER_DISCONNECTED`; reconnect credGen 1→2 (old creds 407),
profile switch LabA→LabB held raw WebView session fails closed until re-acquired, switch back,
Disconnect broadcast → DOWN; FGS notification proxy id `0x5611` (`22033`, API 35 observed
`0x5610`), channel `komikun_vpn`, title `Local tunnel`; `POST_NOTIFICATIONS` denied on fresh
install/granted for the check; `ACCESS_LOCAL_NETWORK` declared but `granted=false`/appop
`ignore`, no prompt/denial observed while app targetSdk 36 (targeting API 37 local-network
runtime flow not tested); API 37 differences: CertInstaller redirects CA install to Settings,
proxy-mode notification id `0x5611` (`22033`, API 35 observed `0x5610`).
Evidence logs: `/tmp/opencode/vpn-lab-api37/logs/api37-*` (`api37-summary.txt`,
`api37-result-run2.txt`, `api37-harness-run2.txt`, `api37-logcat-run2.txt`,
`api37-cold-launch-logcat.txt`, `api37-device-info.txt`, `api37-merged-manifest-snippet.txt`,
`api37-ca-trust-notes.txt`, `api37-http-summary.txt`, `api37-sentinel-summary.txt`).
Still unvalidated: arm64/physical device (x86_64 emulators only; arm64/physical 16 KB
unvalidated), runtime loading of `libam.so`/`libam-quick.so`/`libhev-socks5-tunnel.so` (static
16 KB alignment verified; only `libam-go.so` mapped in proxy mode), API 37 local-network runtime
protection when targeting API 37 (app targetSdk 36; permission declared, `granted=false`/appop
`ignore`, no prompt/denial observed), CA install on non-root API 37 requiring Settings UI, real
Cloudflare + real extension, SW-global `WebTransport` constructor shadowing (document-start does
not run in SW globals; blob worker matched ON undefined/OFF function on API 37; network
WebTransport still blocked by HTTP-only proxy), SharedWorker (absent in WebView 124/145),
system-VPN coexistence, full sync/background, Android 14/16 FGS/DND, secondary process, app UI
screens and actual WebTransport traffic beyond constructor probing, STUN/QUIC/UDP captures beyond
the first run, port rotation on API 37 (see `docs/design/vpn.md` §16). The unit tests are JVM-only
and never load the Android-ABI `.so`s or run a real WebView/engine on their own; the v1 matrix
remains the merge checklist, not a full device pass.

## Licensing & provenance

- Module and komi-kun code: Apache-2.0 (SPDX headers; repository root `LICENSE`).
- WG Tunnel: MIT (Copyright © 2023-2026 Zane Schepke); embedded components include MIT
  amneziawg-go (WireGuard LLC / AmneziaVPN), ISC wireproxy-awg (Wind Wong), MIT hev-socks5-tunnel
  (hev), BSD-3-Clause Tailscale-derived code, Apache-2.0 Curve25519 and Apache-2.0 Kotlin/Java
  runtime libraries. Full attribution: `NOTICE` in this directory; license texts
  `LICENSES/MIT.txt`, `LICENSES/BSD-3-Clause.txt`, `LICENSES/ISC.txt`.
- No WireGuard Android AAR or `libwg-go.so` is fetched, built or shipped; no GPL wireguard-tools
  (`libwg.so`/`libwg-quick.so`) is bundled.
- The GPL-free seam files under `:core:common/src/main/kotlin/komikun/network/`
  (`KunNetworkRouting.kt`, `KunScopedClientCache.kt`) stay Apache-2.0 and are enforced by
  `./gradlew verifyGplFree`. `:core:vpn` adds no stricter obligation to the combined
  GPL-3.0-or-later distribution and never depends on the GPL modules.
