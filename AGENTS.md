# komi-kun – AI Agent Guide

**komi-kun** is a personal vendoring fork of **Komikku** (app name "Komikun"; `applicationId`: `app.komikun`, debug `app.komikun.dev`). Komikku is itself an Android manga reader (min SDK 26, target SDK 37, JVM target 17 / Kotlin) forked from **Mihon** + **TachiyomiSY**. Komikku is the project this fork was forked from and one of its three upstreams: it is cherry-picked from like Mihon and TachiyomiSY, not tracked forward. Mihon and TachiyomiSY are Komikku's upstreams (and therefore also reachable from here).

Features: configurable reader, downloads/offline reading, trackers (MyAnimeList, AniList, Kitsu, MangaUpdates, Bangumi, Comick, Hikka, Kavita, Komga, MangaBaka, MangaDex, Shikimori, Suwayomi), recommendations, metadata editing, library categories/tags/filters, multi-source browsing and feed tabs.

### Upstreams

| Upstream | Code marker | Strings |
|----------|-------------|---------|
| Mihon | none (base code) | `MR` (`i18n/`) |
| TachiyomiSY | `// SY -->` … `// SY <--` (legacy `// EXH` blocks also come from SY) | `SYMR` (`i18n-sy/`) |
| Komikku (the fork's origin, ported from like the others) | `// KMK -->` … `// KMK <--` | `KMR` (`i18n-kmk/`) |
| **komi-kun** (this repo) | `// KUN -->` … `// KUN <--` | `KUNMR` (`i18n-kun/`) |

Markers record **divergence from upstream**, never upstream code itself: Mihon is the base (unmarked); `// KMK` / `// SY` mark code inherited from the Komikku / TachiyomiSY upstreams; `// KUN` marks this fork's own code.

---

## Mandatory rules for AI agents

**Read this section before every change.** These rules override shortcuts (e.g. copying nearby `MR` imports or only running `compileDebugKotlin`).

### Keep this guide current

`AGENTS.md` documents the repo **as it is right now** (the tip of `master`). It is living documentation: whenever a change makes any statement here false — architecture, DI, module layout, markers, i18n, build flags, key files, workflows — update this file in the **same** change/PR. If you are on a feature branch that diverges from `master`, describe the branch's state (it is the future `master`). Prefer the current state over history, and delete guidance that no longer applies instead of leaving it stale.

### Git

| Rule | Required behavior |
|------|-------------------|
| Branch | Create a **feature branch** for the task (`git checkout -b <type>/<short-description>`, e.g. `feat/manga-recommendations`). |
| Commit | **OK** on a feature branch when work is ready. **Never** commit directly to `master` / `main` unless the user explicitly asks. |
| Push | **OK** to push the **current feature branch** when work is ready. **Never** push to `master` / `main` unless the user explicitly asks. |
| Merge | Into **`master` / `main`**: **squash-merge** with `gh pr merge --squash --delete-branch` (GitHub's tooling, via `gh`) — **never** a merge commit. Into a **feature branch** (rare): a merge commit is fine, and is how the per-commit signatures are preserved. |

Before `git push`, confirm the current branch is not `master` or `main` (`git branch --show-current`).

### Fork markers

Markers record **what diverges from upstream** — they never mark upstream code itself. Every komi-kun addition or modification to existing code **must** be wrapped:

```kotlin
// KUN -->
// your code here
// KUN <--
```

| Code origin | Marker |
|-------------|--------|
| komi-kun's own code (this repo) | `// KUN -->` … `// KUN <--` |
| Komikku upstream | `// KMK -->` … `// KMK <--` |
| TachiyomiSY upstream | `// SY -->` … `// SY <--` (legacy `// EXH` blocks also come from SY) |
| Mihon (base upstream) | none |

- Use `// KUN` for this fork's own new code. **Never** reuse `// KMK` for komi-kun code: `// KMK` means the code came from the **Komikku** upstream.
- Never label code that is not from TachiyomiSY as `// SY` (or its legacy `// EXH` form), and never label code that is not from Komikku as `// KMK`.
- Keep existing upstream `// KMK` / `// SY` / `// EXH` blocks intact; when changing code inside one, wrap your change in a nested `// KUN` block.
- Markers apply to `.sq` queries and mappers too (use `-- KUN -->` / `-- KUN <--`).
- **The one exception is the import list**: ktlint's `import-ordering` rejects any comment between
  imports (`spotlessApply` fails with "no autocorrection due to comments in the import list", and in
  earlier runs silently dropped them), so an added import stays unmarked and the marker goes on the
  statement that uses it instead. Do not add markers to import lists.
- Wholly-new Kotlin files under the top-level `komikun.*` package are fork-only by construction and need no `// KUN` wrapper; markers are still required for edits to existing files and for SQL.
- A file that is entirely the fork's own code belongs in a fork-created namespace (`komikun.<area>`, or an existing fork-created one like `data/ocr` / `core/ocr`); `// KUN` fencing is for edits to files that also exist upstream, never a way to place a new file in an upstream package.

### Network egress & VPN routing

The in-app VPN (`:core:vpn`) is an **app-local userspace WireGuard localhost proxy** over stock
**WG Tunnel 1.14.9** Maven artifacts — **no `VpnService`, no TUN, no system VPN slot**, no
`bindProcessToNetwork`. App-owned routed clients never use a live `ProxySelector`; they install a
fresh immutable `KunFixedRouteProxySelector` per built client/scope/generation (unique identity
also forces Keiyoushi's Cronet guard to fall back to OkHttp). The **one** process-default
`ProxySelector` wrapper (`komikun.network.KunDefaultProxySelector`) remains a compatibility net
for the remaining unscoped/legacy/sideloaded extension-created clients (see below). It routes only tunnel-designated traffic
through the GPL-free seam `komikun.network.KunNetworkRouting`
(`core/common/src/main/kotlin/komikun/network/KunNetworkRouting.kt`). Hard rules:

- **Classify every client before you create it.** App HTTP goes through `NetworkHelper`/`HttpSource`
  (auto-scoped) or an explicit `KunNetworkRouting.scopeClient(builder, scope)` call with the
  correct scope:

  | Scope | For | Examples |
  |-------|-----|----------|
  | `KunRouteScope.AppDefault` | app-wide egress | trackers, updater, Coil (dynamic `Call.Factory`), EHConfigurator, paging sources, default `NetworkHelper.client` |
  | `KunRouteScope.Source(() -> Long)` | catalogue sources — **only** via `HttpSource`'s lazy source scope (never read `Source.id` during construction) | extension HTTP (`HttpSource`) |
  | `KunRouteScope.Target(KunRouteTarget)` | named feature targets | `SYNC_YOMI`, `SYNC_WEBDAV`, `SYNC_GOOGLE_DRIVE` (unavailable/direct-only), `OCR_MODELS`, `DICTIONARY_AUDIO`, `EXTENSION_UPDATES`, `APP_UPDATES` (declared, no separate client site), `DISCORD_RPC` |

  Target defaults when feature on + active profile: sync/OCR models/dictionary audio **direct**
  (see `SettingsVpnScreen` toggles); extension updates, app updates and Discord RPC **proxy**;
  Google Drive **unavailable/direct-only** (`RoutePolicy.isTargetAvailable == false`, toggle
  inert). A target toggled on fails closed when it cannot use the tunnel — including background
  starts. Per-source mode is `USE_VPN` (default) or `DIRECT` only — **no per-source profile
  override**. Feature off → everything direct/inert.
- **Unique fixed route selector per client generation (no live selector for app clients).** `VpnHost.configureClient`
  takes one consistent route/endpoint/token snapshot (`ClientRouteSnapshotPolicy.take`, bounded
  retries; an unsettled snapshot is a fail-closed `FAIL(ROUTE_CHANGED)` with `UNSTABLE_TOKEN`)
  and passes it to `KunRoutedClientFactory.configureClient` as the optional `route`/`tokenAtConfig`
  snapshot params beside `builder`, `scope`, `gateway`, `endpoint`, `liveAuthenticator` and
  `onPoolCreated`. The factory binds a client-generation transport once by clearing any explicit
  proxy (`builder.proxy(null)` — an explicit OkHttp proxy would make OkHttp replace the selector
  with the shared `NullProxySelector`) and installing a **new immutable**
  `KunFixedRouteProxySelector` on every call: **DIRECT** delegates live to the real system
  selector (`KunDefaultProxySelector.systemProxySelector()`, **not** `Proxy.NO_PROXY`; forwards
  `connectFailed`) + `Authenticator.NONE` + fresh `ConnectionPool` + caller cache preserved +
  `KunDirectRouteGuardInterceptor`; **PROXY/FAIL** selects exactly one fixed loopback HTTP proxy
  (`endpoint.httpHost:endpoint.httpPort`) or the dead placeholder `127.0.0.1:1` (invalid/absent
  endpoint normalizes to fail closed) + the host's single shared live
  `LoopbackProxyAuthenticator` + fresh `ConnectionPool` + `cache(null)` + `KunTunnelLeaseInterceptor`
  at application-interceptor index 0 (101 releases the request lease and wraps `response.socket` to
  release the tracked handle once when the upgraded stream ends). Every call returns a fresh
  selector object, so source vs app-default, scopes and route/token rebuilds differ, while a
  `newBuilder()` copy keeps the source client's identity; Keiyoushi's Cronet guard
  (`client.proxySelector !== app.proxySelector`, `proxyAuthenticator !== Authenticator.NONE`,
  `authenticator !== Authenticator.NONE`) therefore falls back to OkHttp on every route. The
  KeiSource pattern is preserved: `HttpSource.network.client` is an anonymous `NetworkHelper` with
  a lazy `KunRouteScope.Source { id }`; `network.client.newBuilder()...configureClient()` clients
  inherit the source scope. `ProxySelector.setDefault` is allowed **only** in the GPL-free seam
  `core/common/src/main/kotlin/komikun/network/KunDefaultProxySelector.kt` (installed once by
  `VpnHost.installRouting()` from `App.onCreate` in the main process before extensions load); every
  other production `ProxySelector.setDefault` call, per-call
  `Chain.withConnectionPool`, `bindProcessToNetwork`, `VpnService`/`VpnService.prepare`,
  `allowBypass`, TUN, and a raw `OkHttpClient()`/`HttpURLConnection`/ungated WebView load remain
  banned (`NetworkEgressWiringTest` pins both; `CronetFallbackWiringTest` pins the clear-proxy +
  fresh-selector and `HttpSource` scoping rules).
- **Extension clients: Keiyoushi audit, unique-selector Cronet fix, and the process-default `ProxySelector` compatibility net.** A survey of the Keiyoushi extension repository (**1,842 modules**) found extension HTTP goes through the host-provided OkHttp 5.5.1 (`KeiSource` `network.client.newBuilder()...configureClient()`, source-scoped via `HttpSource`/`NetworkHelper`), with **0** direct `OkHttpClient`/`HttpURLConnection`/raw-socket clients in extension Kotlin except **Cronet** (6 modules), raw SMB/CIFS TCP/445 (1 module, network share), **~279 WebView/Turnstile modules** (covered by the global WebView proxy override below — NOT the selector — with no app gate/session/lease/mitigation; unmanaged extension WebViews may load directly if `PROXY_OVERRIDE` is unsupported or before the cold-start async apply completes) and **7 LAN custom-`Dns` modules**. The unique `KunFixedRouteProxySelector` identity (`client.proxySelector !== app.proxySelector` for an `OkHttpClient` whose `proxy` is cleared, authenticator default, `newBuilder()` copying the source identity) forces the Keiyoushi Cronet guard to fall back to OkHttp on every route (proven by `CronetFallbackWiringTest`, `KunRoutedClientFactoryTest`, `KunFixedRouteProxySelectorTest` and instrumentation `cronetGuardDerivedSourceClientTunnelsViaOkHttp`; the real Cronet runtime is not loaded in the lab). Custom `Dns` for LAN hostnames inside extensions is ignored on proxied HTTP (the proxy/CONNECT resolves inside the tunnel/relay; a LAN/private host needs a source `DIRECT` route or a public host). For the remaining unscoped legacy/sideloaded clients that construct their own `OkHttpClient()`/`HttpURLConnection`:
  `KunDefaultProxySelector` (`core/common/.../komikun/network/KunDefaultProxySelector.kt`, GPL-free,
  in `scripts/verify-gpl-free.sh`) installs **one stable wrapper** as the process default (captures
  the previous selector once, repeated install only swaps the provider, uninstall restores only if
  the default is still the wrapper; `systemProxySelector()`/`selectSystemProxies(uri)` expose the
  real underlying selector). The provider is `ExtensionProxyRelayManager.decide` →
  `DefaultProxyRoutePolicy`: unknown-source clients follow the AppDefault route — feature off /
  `Direct` → delegate to the real system selector; armed with no active profile / `Fail` → dead
  loopback `127.0.0.1:1` fail closed (never `NO_PROXY` fallback); `Proxy` requires feature on +
  active profile + tunnel **UP for that profile** + a bound relay endpoint, else fail closed;
  loopback/local-literal/`.local`/`localhost` destinations delegate **without DNS**; nothing in
  `select` does I/O/DNS/locking or starts the tunnel. The extension relay is a **separate**
  `LoopbackHttpRelay` owned by `VpnHost` (`ExtensionProxyRelayManager`, not the WebView relay):
  starts eagerly when the tunnel is UP/ready, publishes a delegated/fail-closed snapshot **before**
  stopping on tunnel stop/disable/profile change/route fail, bind failure = dead fail-closed, and
  injects WG Basic auth (strips caller `Proxy-Authorization`/`Proxy-Connection`/hop-by-hop
  `Connection`/`Keep-Alive`). Its unauthenticated loopback listener is exposed for the **whole
  tunnel-ready period** (not just while a WebView is open) — settings copy
  `vpn_limitation_extension_clients` says so. Limits: explicit `.proxy(...)`/`.proxySelector(...)`,
  pre-install clients, raw sockets (including raw SMB/CIFS)/native/bundled HTTP stacks, external
  intents, per-source `DIRECT` inference, pooled/cached connections before enable, arbitrary
  `HttpURLConnection` selector usage. Google Drive stays explicitly direct
  (`NetHttpTransport.Builder().setProxy(Proxy.NO_PROXY)`), which also bypasses the OS proxy.
- **Fail closed, never fall back direct.** `RoutePolicy` returns `Direct`/`Proxy(activeProfile)`/
  `Fail(code)`; a missing active profile on a proxy-designated route is `FAIL(NO_ACTIVE_PROFILE)`,
  not direct. Tokens (`RoutingTokenPolicy`) derive **only** from the endpoint `portGeneration`
  (0 for DIRECT, `portGeneration * 2 + 1` for PROXY/FAIL); a stale client or moved route throws
  `ROUTE_CHANGED`, never silently downgrades. Endpoint credentials are 32-char CSPRNG values
  rotated on every start behind the live authenticator (no client rebuild for credential
  rotation); ports stay fixed per process and rotate only on bind/probe failure, which bumps both
  `routeGeneration` and `sourceRouteGeneration`. `HttpProxyProbe` must see a real `407` + Basic
  challenge and an authenticated non-407 answer before a tunnel is ready.
- **DNS and endpoints.** Tunnel DNS precedence: numeric `pref_vpn_dns_override` > app
  `NetworkPreferences.dohProvider` (mapped in `DohProviderCatalog` to WG Tunnel
  `TunnelDnsConfig` DoH with hardcoded literal bootstrap IPs, literal upstream URLs and
  `serverName`; profile search domains are **not** forwarded with app DoH; **no DoQ**) > profile
  numeric `[Interface] DNS` (search domains kept) > `NO_DNS` fail closed — never fall back to
  system DNS. Direct traffic keeps OkHttp DoH/system behaviour. Peer endpoint hostnames are
  resolved on the underlying network and rewritten numeric in the config before start
  (`ENDPOINT_RESOLUTION_FAILED` if not); a hostname-endpoint tunnel restarts once after a
  debounced network change (`EndpointNetworkRestartPolicy`), numeric endpoints never auto-restart.
- **WebView is global-only behind the Option-C gates.** `ProxyController` (AndroidX WebKit
  `PROXY_OVERRIDE`) may be touched **only** in `core/common/.../network/KunWebViewProxyController.kt`
  (GPL-free, in `scripts/verify-gpl-free.sh`) — both upstream `WebViewProxy` (direct-flow
  Cloudflare address-alignment proxy, acquired by `WebViewScreenContent` only when the VPN session
  is direct and by `CloudflareInterceptor` only when `session.usesProxy` is false) and
  `AndroidWebViewProxyDriver` (the VPN relay) call the shared serialized
  `KunWebViewProxyCoordinator` instead. Coordinator ordering: one platform set/clear in flight;
  owner priority `VPN_RELAY` > `DIRECT_ALIGNMENT` > clear (a direct clear is dropped and a direct
  apply deferred while the VPN owns the override, resuming after VPN release; a pending direct
  clear completes before a VPN apply); per-op callback tokens; failure/timeout marks `UNKNOWN`
  fail-closed, fails waiting requests, never auto-retries the same target, drops that owner's
  desired state and falls back to `CLEAR` (a failed direct apply recovers this way);
  `isOwnerActive` lets the driver verify/re-apply. **Global-only routing:** while the feature is
  enabled AND global `pref_vpn_webview_tunneling` is on, **all** WebViews in the process — app
  screens, login screens, hidden Cloudflare challenge and extension-created unmanaged WebViews —
  follow the global AppDefault route through the app-owned loopback `LoopbackHttpRelay`; per-source
  `DIRECT` is OkHttp/source-only for WebViews. The rule uses `http://127.0.0.1:<relayPort>`,
  `removeImplicitRules()`, no `addDirect()`. The process-wide override + one stable relay port are
  installed once for the **whole enabled period** after a successful apply; the relay stays bound
  and fails closed HTTP 502 while the tunnel is DOWN/STARTING/DRAINING/ERROR, has no active
  profile/DNS, is LNP-blocked, has not started on demand or after disconnect — never direct fallback,
  no clear between tunnel states, no port change. Startup restore runs from
  `VpnHost.installRouting()`; `VpnController.setEnabled` and suspend `setWebViewTunneling` await
  `syncWebViewGlobalMode()`; disable/global-off confirms the override clear before returning and
  stops the relay. `WebViewGlobalModeRetryPolicy` retries a FAILED activation with bounded backoff
  (2 s initial, ×2 capped 30 s, max 6 attempts; triggers startup/routing-policy/live-tunnel/app
  refresh; cancelled when active/disabled/closed; only re-applies relay/override, never starts the
  tunnel). Unsupported `PROXY_OVERRIDE`/apply/clear failure fails closed
  (`WEBVIEW_PROXY_UNAVAILABLE`/`FAILED`), and an uncertain state blocks direct WebViews until a
  confirmed clear; direct sessions open only when global mode is confirmed cleared, and the
  legacy upstream direct path works then. A direct/proxy `WEBVIEW_BUSY` conflict applies only to
  the transition edge (bounded 2000 ms wait, never a silent switch); normal global mode has no
  per-session conflict. `LoopbackHttpRelay` binds only `127.0.0.1` on an ephemeral port via a
  blocking NIO channel with **direct `SocketChannel` read/write streams** (avoiding
  `SocketAdaptor`/`Channels` streams whose shared `blockingLock` deadlocks a bidirectional splice);
  `stop()` closes the channel/sockets and waits bounded for an in-flight `accept()` to close the
  listening fd (never joins a stalled accept loop or the pools); accepts
  unauthenticated WebView proxy requests, strips caller `Proxy-Authorization`/`Proxy-Connection`/
  hop-by-hop `Connection`/`Keep-Alive`, injects Basic auth for WG Tunnel's authenticated HTTP
  listener (never logs credentials), forwards CONNECT (IPv4/bracketed IPv6/hostnames) and plain
  absolute-form HTTP with streaming bodies/forced `Connection: close`/Upgrade-101 splice; a
  per-session scheduler/watchdog enforces the **whole** request-head deadline, request-body idle
  timeout, full-duplex splice idle watchdog (closes both sides when neither direction progresses),
  immediate upstream-EOF close, half-close preservation, connection/splice caps and fail-closed
  400/502; excess connections rejected. App WebViews acquire gated `WEBVIEW` sessions/leases via
  `VpnWebViewGate`; extension WebViews have no gate/session/lease (and are never mitigated) and
  only follow the installed override; closing the last app session or the 5 s background grace
  (`VpnWebViewBackgroundReleasePolicy`) releases only the app session lease — **not** the relay or
  override. The WebView relay is an unauthenticated loopback listener for the **whole enabled
  period** (any local app can proxy through the tunnel; local DoS within caps/timeouts), closing
  only on global-mode deactivation or host close; the separate extension relay is exposed for the
  whole tunnel-ready period. Screens acquire a `KunWebViewSession` via `VpnWebViewGate` **before**
  creating/loading any WebView and stop/destroy retained WebViews when the session is invalid; the
  hidden Cloudflare WebView reads the request's `KunRequestRouteTag`
  (`WebViewInterceptor.acquireWebViewRouteSession`) and fails closed on a `FAIL` tag. Production
  WebView creation is audited by `VpnWebViewAuditWiringTest`: every creation path is VPN-gated or
  network-blocked (dictionary shell `blockNetworkLoads = true`; clear-data helper `blockNetworkLoads
  = true`; never-loading UA probe). Tunneled WebViews (`session.usesProxy`) get an optional
  best-effort WebRTC/WebTransport mitigation before loading via
  `komikun.webview.applyVpnWebRtcMitigation(tunnelRequired)` in `:core:common`
  (`KunWebViewDocumentMitigation.kt`): `WebViewCompat.addDocumentStartJavaScript(webView, script,
  setOf("*"))` guarded by `WebViewFeature.DOCUMENT_START_SCRIPT`, shadowing `RTCPeerConnection`,
  `webkitRTCPeerConnection`, `RTCDataChannel` and `WebTransport` on `globalThis` as `undefined`
  non-writable non-configurable (per-target try/catch + `delete` fallback). It records an honest
  outcome (`VpnWebRtcMitigationState`/`VpnWebRtcMitigationStatus`: `NOT_REPORTED`/`APPLIED`/
  `UNSUPPORTED`/`FAILED`) shown as a settings status row, and the setting copy no longer guarantees
  the mitigation applies. The setting is global
  `pref_vpn_webview_webrtc_mitigation` (default **ON**, `VpnPreferences.isWebRtcMitigationEnabled()`)
  plus per-source tri-state `SourceWebRtcMitigation { INHERIT, ENABLED, DISABLED }`
  (`pref_vpn_source_<id>_webrtc_mitigation`, default `INHERIT`), resolved by
  `isWebRtcMitigationEnabled(sourceId)` with source override winning both ways and null/INHERIT
  using the global value (no source context — EH/Discord login WebViews, app-wide Cloudflare
  without a request source tag — uses global); routing is unchanged. Direct-route WebViews are
  never injected; extension-created WebViews cannot be gated/injected and are unaffected by the
  global/per-source setting; disabled skips `addDocumentStartJavaScript` entirely while proxying
  continues;
  a live change is observed via `webRtcMitigationRevision` and applies to newly created WebViews
  (existing not retroactively updated). JavaScript stays enabled, and
  `MediaStream`/media/`fetch`/XHR/POST/cookie/`WebSocket`/ServiceWorker are untouched. Injection
  points: `WebViewScreenContent` factory (before popup wiring), `EhLoginWebViewScreen`/
  `DiscordLoginScreen` `onCreated`, and `CloudflareInterceptor` after `createWebView` before
  `loadUrl` (source id from request tag when present, else global). Unsupported
  `DOCUMENT_START_SCRIPT` skips gracefully (no crash; page loads with WebRTC possibly remaining);
  wildcard covers main frame/iframes (device tests cover cross-origin/sandboxed/srcdoc iframes),
  document-start does **not** run in Service Worker or dedicated/shared worker globals (worker/SW
  `WebTransport` constructor remains; network WebTransport still blocked by the HTTP-only proxy) —
  mitigation, not a guarantee. The setting copy warns it modifies page JS globals and may affect
  fingerprinting/bot checks; disabling is advanced compatibility. Caveats are documented, not
  faked: the WebView relay is an unauthenticated loopback listener for the **whole enabled period**
  once global mode is applied (other local apps can proxy through the tunnel during that entire
  window; no SOCKS listener exists, WG Tunnel's HTTP listener needs rotating credentials; local
  DoS residual within connection caps/timeouts), WebRTC/UDP not proxied,
  QUIC/HTTP3/WebTransport do not bypass the HTTP proxy (QUIC disabled or falls back), WebSockets
  are proxied, implicit bypass removed, old sockets may survive, and unmanaged extension WebViews
  may load directly if `PROXY_OVERRIDE` is unsupported or before the cold-start async apply
  completes (app-gated WebViews wait for the apply and fail closed; a `FAILED` activation retries
  with bounded backoff). `WebViewProxy.hasSystemProxy()`
  ignores the VPN wrapper by consulting `KunDefaultProxySelector.selectSystemProxies`. IP-literal
  WebView URLs work through the HTTP relay (the first-run SOCKS5 failure was fixed and is
  superseded). `pref_vpn_webview_tunneling=false` makes WebViews direct (legacy upstream direct
  path via the shared coordinator).
- **Secrets and profiles never leave the device.** Encrypted profile blobs use AndroidKeyStore
  AES-256-GCM (alias `komikun_vpn_profiles_v1`, randomized IV prefixed) under
  `noBackupFilesDir/vpn/profiles/`; metadata lives in `pref_vpn_profiles` (repository mutations
  serialized on one lock; first-time key creation serialized under one shared lock with a
  testable `ProfileKeyProvider` seam). Every key starts `pref_vpn_` (including
  `pref_vpn_source_<id>_mode`, `pref_vpn_target_<name>`) and every one is excluded from backup
  creation/restore/SyncYomi (`PreferenceBackupCreator`, `PreferenceRestorer`,
  `VpnBackupExclusionTest`). Never log configs/keys/credentials; never stringify credentials;
  parse/resolver/cipher causes are never chained into user-visible text. Warnings echo only a
  short safe token (`ConfigProcessor.safeWarningToken`; otherwise `redacted` — never key material).
  `NetworkHelper`'s debug `HEADERS` logging redacts `Authorization`/`Auth`/`Proxy-Authorization`/
  `Proxy-Authenticate` (`SensitiveHeaderRedactionTest`). **Residual known path:**
  `EHNetworkLogging.maybeInjectEHLogger` adds an `HttpLoggingInterceptor.Level.BODY` logger when
  `EHLogLevel.isExtremeLogging()` is on, and that logger is not run through the header/body
  redactions — it can log headers/bodies to xLog if extreme E-H logging is enabled; do not claim
  credentials are never logged absolutely.
- **Single tunnel lifecycle.** One active profile/tunnel (`TUNNEL_ID = 1`), manual switching, no
  auto-start on enable, no auto-reconnect after a manual disconnect latch, no auto-resume after
  process death, no automatic rollback/profile switch; a runtime loss goes to `ERROR` + backoff
  with no auto-restart. Phases `IDLE`/`STARTING`/`UP`/`DRAINING`/`DOWN`/`ERROR`; `REQUEST` leases
  are generation-bound (invalidated on retire), `SESSION` and `KEEP_ALIVE` survive profile/config
  switches; profile/config/network switch aborts in-flight tunnel calls via tracked handles,
  evicts tunnel pools and starts fresh credentials. **Control intents/supersession:** control ops
  record a `SupersedeKind` intent against the in-flight start under the state lock and cancel its
  job; the post-start re-check runs atomically with UP publication (a superseded start never
  publishes UP and settles to the intent's state). `runControlTransition` never drops a control op
  with `TUNNEL_SWITCHING` (only request waiters still fail closed on timeout).
  `preparingStart(profileId)` preserves a profile switch during the pre-STARTING config load, and
  `ensureTunnelUpLocked` retires a stale live generation whose active profile no longer matches
  before starting (single live tunnel invariant). Notification carries no secrets; the WG
  Tunnel `TunnelService` is the only remaining `specialUse` foreground service (the app manifest
  removes the AAR's `VpnService`/`VpnCompanionService`; no `BIND_VPN_SERVICE`). System-VPN
  coexistence is a warning (`ALLOW_WITH_WARNING` default) or `BLOCK_WHEN_VPN_ACTIVE` pause — no
  foreign-VPN replace policy/consent flow.
- **Local Network Protection (API 37 LNP).** The app targets SDK 37 (`AndroidConfig.TARGET_SDK = 37`)
  and explicitly declares `ACCESS_LOCAL_NETWORK` in `app/src/main/AndroidManifest.xml` (the WG
  Tunnel AAR also merges it; declared explicitly so the app manifest owns the requirement). It has
  **no `USE_LOOPBACK_INTERFACE`** permission — loopback is exempt from LNP and never gated. Enforcement
  requires **both** `platformSdk >= 37` and `targetSdk >= 37`
  (`LocalNetworkPolicy.isEnforced`); on an older OS or target the permission is never queried and
  access is always allowed. The pure policy `core/vpn/.../policy/LocalNetworkPolicy.kt`
  (`LocalNetworkPermissionState`, `LocalNetworkAccess`, `classifyHost`, `isLoopbackHost`,
  `isLocalNetworkLiteral`, `hostRequiresPreResolutionPermission`, `endpointRequiresLocalNetwork`,
  `decide`, `isBlocked`) classifies hosts without DNS: loopback (`127/8`, `::1`, IPv4-mapped
  loopback, `localhost`, `*.localhost`) and public literals are **never** gated; local literals
  (RFC1918, `169.254/16`, `100.64/10`, `224/4`, `255.255.255.255`, `0.0.0.0`/`::`, IPv6
  `fe80::/10`, `fc00::/7`, `ff00::/8`, IPv4-mapped) require permission; `.local` mDNS hostnames
  require it **before any resolver call**; any other hostname is deferred to post-resolution
  classification (a resolved local literal requires permission; a public result does not).
  Malformed IP-like literals never throw and never classify public/loopback (deferred hostname
  path); ambiguous leading-zero dotted-quads (`012.0.0.1`) are conservatively `LOCAL_LITERAL`
  requiring permission. The separate pure `LocalNetworkRuntimePolicy` maps resolver/backend-start/
  attempt/awaitReady/runtime-loss failures (loopback first, probe failures never mapped, only when
  enforced and ungranted) and is unit-tested (`LocalNetworkRuntimePolicyTest`).
  `AndroidLocalNetworkPermission` checks `ACCESS_LOCAL_NETWORK` via
  `ContextCompat.checkSelfPermission`, returns `enforced=false` on API/target < 37 without querying,
  and fails closed (`granted=false`) on a probe exception; `VpnEnvironment`/
  `AndroidVpnEnvironment` expose `localNetworkPermissionState()`. The manager gates a prepared
  endpoint **before** `STARTING`/`runtime.start` (`VpnTunnelManager` pre-start check after
  `loadPreparedConfig`), and `WgTunnelRuntime` gates `.local` pre-resolution before the resolver and
  any post-resolution local literal before attempts; engine-start/handshake/timeout/runtime-loss
  failures for a local target with missing permission map to the non-retryable typed
  `VpnFailure.LOCAL_NETWORK_PERMISSION_REQUIRED` (static secret-free message; loopback probe/proxy
  errors unchanged). That failure records `ERROR` + `lastFailureCode` **without** charging
  backoff/circuit counters, so a grant allows an immediate retry. `refreshLocalNetworkPermission()`
  (manager/host/controller) re-evaluates on resume/grant/revoke: a revoked permission retires a live
  local-network tunnel fail-closed to `ERROR`/`LOCAL_NETWORK_PERMISSION_REQUIRED` (no direct
  fallback, no auto-restart), while a grant clears that prior permission error to `IDLE`/null.
  Background/on-demand starts fail closed with no prompt. The only OS prompt is user-initiated from
  `SettingsVpnScreen` via `ActivityResultContracts.RequestPermission(ACCESS_LOCAL_NETWORK)`: a user
  Connect that hits the typed failure, or the Request button, launches it; the pending Connect is
  `rememberSaveable` and a grant replays it exactly once (`connectNow(allowPermissionRequest =
  false)`), so a still-failing replay does not re-prompt and keeps the localized failure + Settings
  link visible; a denial clears it and shows the localized failure. The always-visible network
  section (independent of the VPN master switch, since the permission is app-wide for direct LAN
  source URLs too) shows not-required/granted/not-granted status, a hint, a Request button and an
  `ACTION_APPLICATION_DETAILS_SETTINGS` app-details link; `onResume`/launcher refresh is
  best-effort (`VpnController` swallows `VpnException`/other failures; UI wraps it in
  `runCatching` and still re-reads state) so a long transition (`TUNNEL_SWITCHING`) never crashes
  Compose. Strings are `KUNMR` in `i18n-kun` base + ja/ko/zh-rCN/zh-rTW
  (`vpn_failure_local_network_permission_required`, `vpn_local_network_permission_*`).
  **Play Console:** apps targeting API 37+ that use `ACCESS_LOCAL_NETWORK` must complete the Play
  Console Local Network declaration (deadline **August 2027**); this is an out-of-repo console
  action for the release owner. Tests: `LocalNetworkPolicyTest`,
  `LocalNetworkRuntimePolicyTest`, `AndroidLocalNetworkPermissionTest`,
  `LocalNetworkProtectionWiringTest` (canonical core call-site/order invariants), `VpnTunnelManagerTest`
  LNP cases, app-specific `VpnLocalNetworkWiringTest` and extended
  `VpnAppWiringTest`/`VpnUiWiringTest` (app).
- **Cached clients must be generation-aware.** `NetworkHelper.client` is a getter over
  `KunScopedClientCache(AppDefault)`; `targetClient` has a per-target cache; `scopedClient` builds
  fresh; `HttpSource` caches per `routingToken`; trackers use `ClientBoundApi`; Coil uses a dynamic
  `Call.Factory`; `SyncHttp`/`SyncYomiSyncService`/`WebDavSyncService`/`DiscordWebsocket`/
  `OkHttpAudioHttp`/`ModelDownloader`/`ExtensionInstaller`/`EHConfigurator` use token-keyed
  caches/getters. `ExtensionManager` observes `VpnController.sourceRouteGeneration` and force
  reloads (`alreadyLoaded = emptyMap()` → `AndroidSourceManager` rebuild). Never capture one
  client in a `by lazy` that outlives a route token.
- **Installation and upstream ports.** The routing provider **and** the default `ProxySelector`
  provider are installed once, main process only, from `App.onCreate` — after `graph.inject(this)`
  (the graph must exist; pinned by `VpnAppWiringTest`) and before the Injekt interop module imports;
  `MainProcessDetector.isMainProcess(packageName)` resolves the real process name on every
  supported API (API 28+ `Application.getProcessName()`, API 26/27 `ActivityThread` reflection
  then `/proc/self/cmdline`) and fails closed (not main) on any missing/blank/throwing probe
  (`MainProcessDetectorTest`), so a secondary process (`:error_handler`) never builds
  `VpnHost`/`WgTunnelRuntime` or installs routing/selector; constructing `VpnHost` builds
  `WgTunnelRuntime`/`TunnelBackend` so WG Tunnel's `BackendRuntime` exists before any sticky service.
  Preserve the seam and its agreed scope at every egress site; re-run/add
  `NetworkEgressWiringTest` (pins egress sites, the single `ProxyController` and
  `ProxySelector.setDefault` sites, and bans the removed TUN-era APIs),
  `VpnTargetsAndClientsWiringTest`, `VpnWebViewAuditWiringTest` and the
  `app/src/test/java/komikun/vpn/` guards; new komi-kun strings go to `i18n-kun` only (`KUNMR`).
  R8: `core/vpn/consumer-rules.pro` keeps the WG Tunnel serializers/bridges and `komikun.vpn`
  persisted/state types; `./gradlew :app:verifyVpnR8` (`scripts/verify-vpn-r8.sh`, skipped with
  `-Pdisable-code-shrink`) is a gate in `build_pull_request.yml`, `build_push.yml` and
  `build_nightly.yml` after `assembleNightly` (static mapping/APK check; minified runtime remains
  device-unvalidated).
- **Device validation status (2026-12-20 historical pre-global-WebView runs; committed E2E 2027-01-02).** Host JVM tests do not load the WG Tunnel `.so`s or
  run a WebView/engine. Four device-validation runs on disposable emulators with temporary
  (uncommitted, deleted) instrumentation harnesses: an API 35 x86_64 first run (historical), an
  API 35 x86_64 second run plus post-fix re-run of the second-run harness after the
  relay/manager review fixes, an API 37 / 16 KB x86_64 third run (app targetSdk 36, historical),
  and an API 37 / 16 KB x86_64 fourth run with the targetSdk 37 LNP build. **These four runs
  predate the global-only WebView routing/relay model; their per-session relay lifecycle
  observations (relay closing on last session/tunnel stop) are historical and superseded by the
  committed E2E harness (45 tests / 133 checks, two consecutive 133/133 local runs, see the
  committed-harness paragraph below), which validates current global-mode/extension-WebView/
  Cronet/per-source/raw-WebView behaviour.** The first
  (9/9 + 1/1 tests + live force-stop) covered egress/DNS/NO_DNS, DoH, profile cipher, loopback
  probes, rotation/switch/MTU abort, hostname endpoint handover, idle/latch/notification/process
  death, source/target policies and WebRTC/STUN/QUIC captures; it fixed the AndroidKeyStore cipher
  (`KeyGenerator.getInstance(KEY_ALGORITHM_AES, ANDROID_KEYSTORE)`) and found the IP-literal
  WebView SOCKS5 failure (since fixed by the HTTP relay; superseded). The second run
  (`vpn-lab-sw` incus WireGuard lab, **79/79 checks PASS**) and the post-fix re-run (**79/79 checks
  PASS**, same checks/values; evidence logs
  `/tmp/opencode/vpn-lab-sw/logs/rerun-result.txt`, `rerun-http-excerpt.jsonl`,
  `rerun-sentinel-excerpt.jsonl`; prior second-run logs `final-result.txt`,
  `final-http-excerpt.jsonl`, `final-sentinel-excerpt.jsonl` and archived lab server logs under
  `archive-before-rerun/`) validated the HTTP-only tunnel + loopback HTTP relay: tunnel UP
  and all 31 WebView/SW server requests remote `10.66.0.2`; hostname and IP-literal HTTP/HTTPS
  (`http(s)://10.66.0.81/page`, `http(s)://webview.test/page`) loaded markers with no
  `ERR_SOCKS_CONNECTION_FAILED`/`ERR_PROXY_CONNECTION_FAILED`; ServiceWorker over HTTPS with a
  locally generated user-trusted CA (`isSecureContext`, available/registered/ready/controller,
  SW intercept/network fetch, page fetch, XHR POST, cookies through tunnel, no 407; CA findings:
  10-year leaf failed TLS validation, regenerated 365-day leaf + user-only trusted CA — system CA
  and Conscrypt APEX bind mount removed, final `TRUST_DIAG` `userCA=true apexCA=false sysCA=false`
  — fixed HTTPS page + SW registration); mitigation
  ON/OFF and per-source resolver matched with prefs persisted; relay lifecycle/security (external
  UID 2000 reached relay unauth while a session lived, relay closed in 1 ms after last session
  and 16 ms after `disconnect()` in the pre-fix second run, 0 ms and 14 ms in the post-fix re-run,
  sentinel saw no direct request with tunnel down/dead relay → `ERR_PROXY_CONNECTION_FAILED`,
  `acquireWebViewSession` after disconnect `USER_DISCONNECTED`). The third run
  (`vpn-lab-api37` lab, **61/61 checks PASS** in harness run 2; run 1 had 42 pass / 18
  harness-script failures fixed in the harness, no production changes) used a disposable API 37
  (Android 17) `google_apis_playstore_ps16k` x86_64 AVD `vpnlab-api37` (build
  `CE2A.260420.050`, non-root Play Store image, `getconf PAGE_SIZE=16384`, props 16384/16384,
  `page_shift=14`; WebView 145.0.7632.218): `zipalign -c -P 16 -v 4` Verification successful,
  all x86_64/arm64-v8a APK native libs Stored/uncompressed, every `PT_LOAD` `p_align=0x4000`,
  `extractNativeLibs=false` (final-APK static evidence `lnp-static-16kb.txt`: x86_64 and
  arm64-v8a APKs, all 20 `.so` per ABI stored, 16 KB-aligned data offsets, `PT_LOAD`
  `p_align=0x4000`); cold install/launch pass with no FATAL/UnsatisfiedLink/dlopen/
  CANNOT LINK/linker errors and `libam-go.so` mapped from `base.apk` at a 16 KB-aligned offset
  (runtime logcat maps only `libam-go.so` on the x86_64 emulator; `libam.so`/`libam-quick.so`/
  `libhev-socks5-tunnel.so` are statically packaged/aligned but not mapped in proxy mode);
  tunnel UP, raw proxy 200 remote `10.77.0.2`/unauth 407, HTTP/HTTPS hostname+IP-literal markers
  (strict TLS on HTTPS) and ServiceWorker `https://sw.test/` (strict TLS, `sslBypassed=false`) /
  `http://sw.localhost/` (secure context, plain HTTP, no TLS claim) with a lab CA installed via
  Settings UI as user CA (non-root API 37 blocks direct CertInstaller CA install), all 68
  post-setup server requests remote `{10.77.0.2: 65, 10.77.0.3: 3}` with sentinel unchanged,
  mitigation ON/OFF main-frame matrix matched (blob worker `WebTransport` undefined ON/function
  OFF, SharedWorker unavailable in WebView 145), relay exposure/lifecycle, reconnect credGen 1→2
  with old creds 407, profile switch LabA→LabB left the raw held WebView session's loads failing
  closed (relay stopped, `ERR_PROXY_CONNECTION_FAILED`) until a fresh session was acquired
  (production gate close/block/Retry path not device-exercised; JVM/UI wiring covers it), switch
  back, Disconnect broadcast → DOWN; FGS notification proxy id `0x5611` (`22033`, API 35
  observed `0x5610`), channel `komikun_vpn`, title `Local tunnel`, `POST_NOTIFICATIONS` denied on
  fresh install/granted for the check; merged manifest has `FOREGROUND_SERVICE_SPECIAL_USE`,
  `ACCESS_LOCAL_NETWORK` (from AAR, declared but `granted=false`/appop `ignore`, no prompt/denial
  observed; app targetSdk 36) and no `VpnService`/`BIND_VPN_SERVICE`. Evidence logs:
  `/tmp/opencode/vpn-lab-api37/logs/api37-*` (`api37-summary.txt`, `api37-result-run2.txt`,
  `api37-harness-run2.txt`, `api37-logcat-run2.txt`, `api37-cold-launch-logcat.txt`,
  `api37-device-info.txt`, `api37-merged-manifest-snippet.txt`, `api37-ca-trust-notes.txt`,
  `api37-http-summary.txt`, `api37-sentinel-summary.txt`).
  The fourth run (targetSdk 37 LNP build on the API 37 / Android 17 16 KB x86_64 emulator plus a
  disposable WireGuard lab; host-side gates passed in `lnp-host-gates.txt`, separate from device
  logs) validated the LNP path: fresh install reports
  `versionCode=83 minSdk=26 targetSdk=37`, `ACCESS_LOCAL_NETWORK` as a `dangerous` runtime
  permission `granted=false`, **no `USE_LOOPBACK_INTERFACE`**, no `VpnService`/`BIND_VPN_SERVICE`,
  APK manifest `targetSdkVersion=37` + `ACCESS_LOCAL_NETWORK`, `FOREGROUND_SERVICE_SPECIAL_USE`
  granted, and only `TunnelService` `specialUse` (`0x40000000`); cold launch MainActivity ~2.5 s
  with no FATAL/linker/16 KB errors, `libam-go.so` mapped from `base.apk` at a 16 KB offset
  (runtime logcat maps only `libam-go.so` on x86_64; `libam.so`/`libam-quick.so`/
  `libhev-socks5-tunnel.so` are statically packaged/16 KB-aligned but not mapped in proxy mode;
  final-APK static evidence `lnp-static-16kb.txt`); no permission prompt at launch; FGS
  specialUse notification active
  (id `22033`/`0x5611`, channel `komikun_vpn`, types `0x40000000`). Ungranted
  (`LocalNetworkPermissionState(enforced=true, granted=false)`): manual connect to LAN endpoint
  `10.55.6.158` failed `VpnRouteException LOCAL_NETWORK_PERMISSION_REQUIRED` with
  `ERROR`/`lastFailureCode` same and the static secret-free message `Local network permission is
  required to reach this VPN peer endpoint` (no endpoint/key/credential leak, no WG handshake, no
  sentinel/direct hit); on-demand `acquireSessionLease` failed
  `KunRouteException LOCAL_NETWORK_PERMISSION_REQUIRED`; routed OkHttp failed the same before
  connect with no sentinel hit; `.local` (`peer.local`) failed the same typed failure **before any
  DNS query**; loopback `127.0.0.1` IPv4/IPv6 `ServerSocket`/`Socket` worked ungranted; public
  endpoint `192.0.2.1:51820` (TEST-NET) ungranted failed `TUNNEL_ERROR` handshake timeout (~5.3 s),
  **not** a permission error; no permission dialog during connect/on-demand. Permission flow
  (temporary test Activity using `ActivityResultContracts.RequestPermission`, removed): API 37
  `com.google.android.permissioncontroller` dialog "Allow app.komikun.dev.test to find, connect to,
  and determine the relative position of nearby devices?" — Deny left the test package
  `app.komikun.dev.test` permission `granted=false`, Allow set it `granted=true` (the dialog run
  did not attempt or observe a tunnel start; app ungranted fail-closed is verified separately in
  the ungranted harness); Settings link `ACTION_APPLICATION_DETAILS_SETTINGS` with
  `package:app.komikun.dev` resolved to `com.android.settings/.applications.InstalledAppDetails`.
  The real `SettingsVpnScreen` Compose UI navigation was **not** driven on device (source wiring
  tests + standalone test Activity for the OS dialog + device intent resolution). Granted: LabA
  connect reached `TunnelPhase.UP` generation 1 with nonzero WG latest-handshake; tunneled OkHttp
  `http://10.88.0.81/echo` and `http://webview.test/echo` returned 200 remote `10.88.0.2` (WG proxy
  DNS resolved `webview.test` via `10.88.0.53`); WebView session `usesProxy`/`isValid`, loopback
  relay `127.0.0.1:43209` raw proxy request returned 200 remote `10.88.0.2` and the relay closed;
  no sentinel leak. **`.local` granted remains partial/lab blocker:** it failed before the tunnel
  with `ENDPOINT_RESOLUTION_FAILED: Timed out resolving the peer endpoint hostname` (not LNP);
  direct harness resolution was `peer.ddns.test` 19 ms / `public.test` 15 ms but `peer.local`
  21425 ms (Android mDNS attempts + repeated AAAA forwarding with no NODATA) against the app's 10 s
  `HOST_RESOLVE_TIMEOUT_MS`; the pre-resolution LNP gate was verified ungranted (no DNS query), so
  granted `.local` end-to-end is unvalidated for lab DNS/Android-resolver timing reasons, not a
  permission failure. Revocation: real `adb shell pm revoke ... ACCESS_LOCAL_NETWORK` while UP made
  Android kill the app process (`ActivityManager: Killing ... permissions revoked`; no app
  FATAL/SecurityException, no sentinel hit, tunnel/relay died with the process — fail-closed);
  in-process revocation (probe-swap harness) retired to `ERROR`/`LOCAL_NETWORK_PERMISSION_REQUIRED`
  with the exact message, relay null, session invalid, old relay port refused, routed request and
  new WebView acquire failing typed, no sentinel hit; restoring the grant cleared to `IDLE`/
  `lastFailureCode=null`, reconnect reached `UP`, traffic `10.88.0.2`. After a real revoke a fresh
  process was `IDLE`, connect failed permission `ERROR`, `pm grant` + refresh cleared to `IDLE`/
  null, and retry connect reached `UP` (`echo?lnp=after-regrant` 200 remote `10.88.0.2`, no
  sentinel leak). Host unit tests all passed (`lnp-host-gates.txt`, separate from device logs).
  Post-review-fix device rerun on the final APK repeated the key LNP checks identically (fresh
  install `targetSdk=37`/`granted=false`; ungranted manual/on-demand/OkHttp/WebView typed
  fail-closed, `.local` before DNS with no `peer.local` query, loopback OK; public `192.0.2.1`
  `TUNNEL_ERROR` 5.46 s; dialog Deny/Allow test-package state; granted `UP` gen 1 traffic
  `10.88.0.2`, relay `127.0.0.1:41901` closed; probe-swap revocation fail-closed then restore
  `IDLE`→retry `UP` gen 2 traffic `10.88.0.2`; sentinel unchanged; `lnp-rerun-*`); granted
  `.local` was not rechecked. Evidence logs:
  `/tmp/opencode/vpn-lab-lnp/logs/lnp-*` (`lnp-dumpsys-package-fresh.txt`,
  `lnp-manifest-xmltree.txt`, `lnp-access-local-net-permission-properties.txt`,
  `lnp-coldlaunch-*.log/txt`, `lnp-harness-ungranted.txt`, `lnp-harness-public.txt`,
  `lnp-harness-permission-flow.txt`, `lnp-harness-granted.txt`, `lnp-harness-real-revoke.txt`,
  `lnp-harness-revocation-sim.txt`, `lnp-harness-after-revoke.txt`,
  `lnp-harness-resolve-local.txt`, `lnp-harness-fgs.txt`, `lnp-http-excerpts.txt`,
  `lnp-sentinel-excerpts.txt`, `lnp-dns-excerpts.txt`,
  `lnp-static-16kb.txt`, `lnp-host-gates.txt`, `lnp-rerun-*`).
  **Not validated:** arm64/physical device (x86_64 emulators only; arm64/physical 16 KB still
  unvalidated), runtime loading of `libam.so`/`libam-quick.so`/`libhev-socks5-tunnel.so` (static
  16 KB alignment verified for x86_64+arm64-v8a APKs in `lnp-static-16kb.txt`; not mapped in
  proxy mode — only `libam-go.so` mapped), Play Console
  Local Network declaration (out-of-repo console action required for API 37+ apps using
  `ACCESS_LOCAL_NETWORK`; deadline August 2027), granted `.local` endpoint end-to-end (lab/Android
  resolver timing blocker described above; not rechecked in rerun), public endpoint device test is
  a TEST-NET handshake timeout (not gated), real `SettingsVpnScreen` Compose UI navigation on a
  device (source wiring tests + test-Activity dialog + Settings intent resolution only), real
  `pm revoke` in-process graceful retire (Android kills the process; graceful retire observed only
  via the probe-swap in-process path), CA install on non-root API 37 requiring Settings UI, real
  Cloudflare + real extension + **real Cronet runtime** (Cronet guard + OkHttp path proven; no
  extension APK loads Cronet in the lab), unmanaged extension-WebView direct-load residual
  (`PROXY_OVERRIDE` unsupported or cold-start async apply race; app-gated WebViews wait/fail
  closed), actual Eh/Discord login screens on device (shared gated `sourceId=null` path only),
  raw SMB/CIFS network-share extension and custom LAN `Dns` in extensions, local DoS on the
  whole-enabled-period unauthenticated WebView relay within its caps/timeouts, SW-global
  `WebTransport` constructor shadowing (document-start does
  not run in SW globals; blob worker matched ON undefined/OFF function on API 37; network
  WebTransport still blocked by HTTP-only proxy), SharedWorker (absent in WebView 124/145),
  system-VPN coexistence, full sync/background, Android 14/16 FGS/DND, secondary process, app UI
  screens driven by the device harness (underlying seams validated), actual WebTransport traffic
  beyond constructor probing, STUN/QUIC/UDP captures beyond the first run, port rotation on API 37,
  unsupported WebView feature fallbacks on device.
  **Committed reproducible harness (2026-12-31; global-WebView/Cronet update 2027-01-02).** A committed real-device E2E harness
  exists: `scripts/vpn-e2e/` (`lab.sh`, `install-ca.sh`, `run-e2e.sh`, `lab/`, `lib/` incl.
  `e2e_checks.py`, `events.sh`, self-tests `test-runner.sh`/`test_e2e_checks.py`/`test_install_ca.py`),
  `app/src/androidTestDebug/java/komikun/vpn/e2e/` (**45 tests** — `VpnE2eUngrantedTest` 8,
  `VpnE2eTunnelTest` 14, `VpnE2eWebViewTest` 19, `VpnE2eOnDemandTest`/`VpnE2eRevokeHoldTest`/
  `VpnE2eAfterRevokeTest`/`VpnE2eRegrantTest` 1 each; debug-only variant so non-debug androidTest
  builds do not compile against the debug-only `VpnE2eWebViewActivity`/`VpnE2eRawWebViewActivity`),
  and `.github/workflows/vpn_e2e.yml` (advisory). A full run is **133 checks** (self-tests 26
  e2e-checks/8 install-ca/59 runner cases + static/CA/cold-launch/host/DoH/pcap checks); the runner
  enforces expected per-class test counts (`OK (8 tests)`, `OK (14 tests)`, `OK (19 tests)`).
  The original 32-test suite passed twice on a fresh rootless Docker lab + fresh API 37 / 16 KB
  AVD (temporary evidence `/tmp/opencode/vpn-e2e-validation/fix-run1.txt`, `fix-run2.txt`). The
  current expanded suite adds app-DoH (`PREF_DOH_DNSPOD`/`doh.pub` bootstrap
  `1.12.12.12`/`120.53.53.53`; `B-host-appdoh-full-path` PASS only on tunnel-side full path, else
  explicit dial-only SKIP + `B-host-appdoh-tunnel-side-dial-no-underlay-leak`), underlay pcap
  (`-tcpdump`, `--pcap`/`--no-pcap`; no provider-bootstrap-IP packets), header-strip booleans,
  bare-extension-client E2E, production WebView gate/iframe/live-mitigation cases, raw
  extension-style WebView matrix (tunnels without session/lease, survives app session close,
  fail-closed while tunnel down/no profile then recovers only on explicit connect and never
  auto-starts, direct when global tunneling/feature off then re-enables, never mitigated),
  per-source `DIRECT` OkHttp-only for WebViews, global proxy↔direct transition without
  `WEBVIEW_BUSY`, upstream direct-alignment coordinator with VPN on/off, and Cronet guard
  derived-source OkHttp path (`cronetGuardDerivedSourceClientTunnelsViaOkHttp`), runner
  `--dry-run`/self-tests, and file-backed event delivery. **Two consecutive final local runs
  passed 133/133 checks** (`/tmp/opencode/vpn-e2e-final2-run1/summary.txt`,
  `/tmp/opencode/vpn-e2e-final2-run2/summary.txt`; wall 191 s / 190 s). The device suite found and
  fixed a latent `VpnHost` pool-tracking race
  (`Collections.newSetFromMap(WeakHashMap())` iterated during GC → `NoSuchElementException`; now
  `WeakConnectionPoolRegistry`). `docs/design/vpn.md` §16.1 maps which §16 items are CI/local-runner
  covered vs still manual/physical. The app-level fail-closed behavior is **not** an OS-wide kill
  switch; the remaining matrix in `docs/design/vpn.md` §16 stays the merge-blocker list. Never
  claim full device-tested.

### Internationalization (strings)

| String kind | Module | Resource class | Base folder only |
|-------------|--------|----------------|------------------|
| **komi-kun** new features (Yomitan, dictionaries, OCR, Anki, etc.) | `i18n-kun/` | **`KUNMR`** | `i18n-kun/src/commonMain/moko-resources/base/` |
| Komikku upstream (library-update errors, WebDAV, Discord, etc.) | `i18n-kmk/` | `KMR` | `i18n-kmk/src/commonMain/moko-resources/base/` |
| Mihon upstream | `i18n/` | `MR` | `i18n/src/commonMain/moko-resources/base/` |
| TachiyomiSY upstream | `i18n-sy/` | `SYMR` | `i18n-sy/src/commonMain/moko-resources/base/` |

**Hard rules:**

- **All new komi-kun strings go to `i18n-kun/`** (`import tachiyomi.i18n.kun.KUNMR`). `KMR`, `MR`, and `SYMR` are upstream-owned; reuse existing entries, but add new strings to `i18n-kun/` so upstream merges never conflict.
- Translations in `i18n-kun/` can be added directly for supported locales. Upstream `i18n/`, `i18n-sy/`, and `i18n-kmk/` remain upstream-owned.
- Inside a `// KUN` block, default to **`KUNMR`** even if nearby code imports `KMR` or `MR`.
- **Weblate is not connected to this repo.** Translation content is maintained here, not generated: non-`base` locale files in `i18n-kmk/`, `i18n/`, and `i18n-sy/` are normal source files.
  - **Port upstream translation commits** (“Translations update from Hosted Weblate” from Mihon/TachiyomiSY/Komikku) like any other upstream commit. Never skip them or mark them `X` — they are the only source of refreshed translations.
  - **Translate new strings yourself**: when you add a `base` string, add its translation to the non-`base` locales you can translate confidently (missing keys fall back to the base language, so skipping a locale is safe). Do this as part of the feature, not as a follow-up.
  - Hand-edit an existing translation only to fix an obvious error.

**Porting translation commits:** upstream locale files and this fork's have diverged in both directions (the fork still has Komikku-era keys that Mihon removed, and is missing newer upstream keys). Resolve conflicts per file by keeping upstream's values for the keys it has, dropping entries whose string no longer exists in the module's `base/`, and re-appending fork-only entries that still exist in `base/` — `scripts/resolve_i18n_union.py` in the `upstream-port` skill automates this. Never drop a translation for a string that still exists in `base/`. Validate that the XML is well-formed and that no key from the fork's `base` lost its translation.

**Examples (→ `i18n-kun`, not `i18n-kmk` or `i18n`):** dictionary settings & management, OCR settings/actions, AnkiDroid integration, Yomitan backup import.

**Self-check before finishing:** `git diff` must not hand-add `<string name="…">` / `<plurals name="…">` entries under non-`base` locales, **except** translations that accompany a new base string or a ported upstream translation commit. New base strings should ship with translations where you can provide them.

### Formatting & build verification

**“Build passes” is not enough.** After Kotlin/XML edits, run **in this order** before marking work complete:

```bash
./gradlew spotlessApply    # fix formatting
./gradlew spotlessCheck    # must pass (CI gate)
./gradlew assembleDebug    # or :app:compileDebugKotlin for a faster compile-only check
```

- **Do not** skip `spotlessCheck`. If it fails, run `spotlessApply` and re-run `spotlessCheck`.
- Use `compileDebugKotlin` instead of `assembleDebug` only if the user asked for a quick compile check — Spotless still applies.
- Spotless + ktlint config: `buildSrc/src/main/kotlin/mihon.code.lint.gradle.kts` (trim trailing whitespace, end with newline; non-base i18n locales and `**/build/**` excluded).

---

## Tech stack

- **UI:** Jetpack Compose + Material 3, [Navigation 3](https://developer.android.com/guide/navigation/navigation-3) (`androidx.navigation3`, wrapped by `:core:navigation`), Coil 3 for images
- **DI:** [Metro](https://zacsweers.github.io/metro/) (`dev.zacsweers.metro`) — compile-time DI (`@Inject`, `@AssistedInject`, `@DependencyGraph`, `@ContributesIntoMap` / `@ContributesIntoSet`); an **Injekt** (`uy.kohesive.injekt`) interop bridge survives for extension-facing code (`mihon/app/di/injekt/`)
- **Database:** SQLDelight, SQLCipher encryption
- **Network:** OkHttp 5 with DNS-over-HTTPS
- **Serialization:** Kotlinx Serialization (JSON/Protobuf)
- **JS engine:** QuickJS (used by sources)
- **Concurrency:** Kotlin coroutines + Flow for new code; RxJava 1 remains in `source-api` for extension compatibility
- **Toolchain:** JDK 21 to build (matches `.github/.java-version`), bytecode targets Java 17, Gradle 9.9.2 (`gradle/wrapper/gradle-wrapper.properties`), compileSdk 37.2

Version catalogs in `gradle/`: `libs.versions.toml`, `kotlinx.versions.toml`, `androidx.versions.toml`, `compose.versions.toml`, `sy.versions.toml`.

---

## Module layout

| Module | Purpose |
|--------|---------|
| `app/` | UI (`eu.kanade.*`, `exh/`, `mihon/`), Metro ViewModels, the DI graph, workers, build variants |
| `domain/` | Use cases in `…/interactor/` (e.g. `GetManga`), models, repo interfaces |
| `data/` | SQLDelight DB, `*RepositoryImpl` (`tachiyomi.data.*`) |
| `core:common/` | Network (OkHttp), security, storage, shared utils |
| `core:metro/` | Shared Metro helpers (`mihon.core.metro`: `GraphProvider`, `AppCoroutineScope`, `IsDebugBuild`) |
| `core:navigation/` | Navigation 3 wrapper (`mihon.core.navigation`): the `Navigator`/`NavigatorDisplay` API, upstream routes (`AppRoutes.kt`), the two-pane settings and overlay-sheet scene strategies, the assist-content registry |
| `core:archive/` | CBZ/archive reading with optional encryption |
| `core:dictionary/` | **GPL-3.0-or-later** — vendored `hoshidicts` engine (nested git submodule + NDK/CMake + JNI) and the Kotlin dictionary facade (`mihon.core.dictionary`) |
| `core:ocr/` | **GPL-3.0-or-later** — PaddleOCR models on an ONNX Runtime backend + `.mokuro` OCR pipeline, box merge and overlay math (`mihon.core.ocr`); its native `.so`s are fetched, not built (see [Licensing & native modules](#licensing--native-modules)) |
| `core:vpn/` | **Apache-2.0** — in-app userspace WireGuard VPN (`komikun.vpn`): profile import/encrypted storage, config sanitizing/DNS, loopback HTTP proxy endpoint store + loopback HTTP relays (WebView and extension clients) and tunnel lifecycle, OkHttp/WebView routing, process-default `ProxySelector` routing policy for extension clients; built on stock **WG Tunnel 1.14.9** Maven Central artifacts (MIT, no native build/fetch, no `VpnService`/TUN; independent of `:core:dictionary`/`:core:ocr`; see [Licensing & native modules](#licensing--native-modules), `docs/design/vpn.md`) |
| `core-metadata/` | Comic-info metadata parsing |
| `source-api/` / `source-local/` | Extension `Source` API + local source |
| `presentation-core/` | Shared Compose components |
| `presentation-widget/` | Home-screen Glance widget |
| `i18n/` / `i18n-sy/` / `i18n-kmk/` / `i18n-kun/` | Strings → `MR` / `SYMR` / `KMR` / `KUNMR` (see [Internationalization](#internationalization-strings)) |
| `flagkit/` | Country-flag drawables |
| `icons:material-symbols/`, `icons:custom-material-symbols/`, `icons:simple-icons/` | Generated icon packs (`MaterialSymbols`, custom Material Symbols, Simple Icons) |
| `icons-sy/` | Generated icon packs for TachiyomiSY sources (`SYMaterialSymbols`, `SYCustomMaterialSymbols`, `SYBrands`) — kept as SY ships them so upstream code needs no import rewrite |
| `telemetry/` | Firebase/Crashlytics (noop unless `-Pinclude-telemetry`) |
| `baseline-profile/` | Baseline profile and startup benchmark generation (CI-only) |
| `buildSrc/` | Convention plugins and build logic |

Dependency flow: `app` → `domain` → `source-api`; `data` implements `domain` repos. `:app` also depends on `:core:navigation` (the Navigation 3 wrapper), which depends on `:presentation-core` for shared Compose pieces (e.g. `isTabletUi()`); `:app` also depends on `:core:vpn` (the in-app VPN, Apache-2.0) and on the two **GPL-3.0** modules `:core:dictionary` and `:core:ocr`; the three feature modules are independent and must **never** depend on each other (see [Licensing & native modules](#licensing--native-modules)).

Package roots: `eu.kanade.tachiyomi.*` (legacy UI), `tachiyomi.*` (domain/data), `mihon.*` (Mihon's newer package root — also used by komi-kun code, e.g. `mihon.feature.*`, `mihon.core.navigation.*`, `mihon.core.dictionary.*`, `mihon.core.ocr.*`), `exh.*` (enhanced sources, SY), `komikun.*` (fork-only code).

---

## Architecture

**DI** – [Metro](https://zacsweers.github.io/metro/), not Hilt/Injekt. The graph is `mihon/app/di/AppGraph.kt` (`@DependencyGraph`) with providers/bindings in `mihon/app/di/AppBindings.kt`; it is built in `App.kt` (`createGraphFactory<AppGraph.Factory>().create(...)`) and reached as `context.appGraph` or by injecting `AppGraph`. Most classes need only `@Inject` on the constructor (interactors, repositories, services); use `@Provides`/`@Binds` in `AppBindings` for third-party or interface types, and `@ContributesIntoMap` / `@ContributesIntoSet` for maps/sets. Parameterised types use `@AssistedInject` + `@AssistedFactory`. Feature bindings live in per-feature Metro `@BindingContainer` objects registered once in `AppGraph.bindingContainers` (`DictionaryBindings`, `OcrBindings`, `DictionaryHostBindings`, `OcrHostBindings`), and feature impls are contributed with `@ContributesBinding(AppScope::class)` — this keeps the GPL modules' wiring out of the shared `AppBindings`. Extension-facing code still resolves through the Injekt interop bridge (`mihon/app/di/injekt/`).

**UI & navigation** – Navigation 3. A screen is a `@Composable fun` taking its arguments; the *route* is a `@Serializable` `NavKey` in `:core:navigation` (`AppRoutes.kt`, upstream chains) or `app/src/main/java/mihon/core/navigation/KunRoutes.kt` (this fork's screens), and it is dispatched by the single registry `mihon.core.navigation.AppNavGraph.appEntries()`. Navigate with `LocalNavigator.current.push(Route)` / `.pop()` / `.popTo { … }`; the wrapper (`mihon.core.navigation.Navigator`) exposes `routes`/`current`/`previous`/`canPop` and nothing else. `MainActivity` hosts the root `NavigatorDisplay` (two-pane settings + overlay-sheet scene strategies, per-entry `ViewModelStore`, result-event bus); `HomeScreen` hosts a second `Navigator` for the tabs (`TopLevelRoute`). Screens report a share URL through `LocalAssistUrl`; tab switches and other cross-screen requests go through `LocalResultEventBus`. State lives in **Metro ViewModels** obtained with `metroViewModel<VM>()` or `assistedMetroViewModel<VM, Factory> { create(...) }`; they extend `androidx.lifecycle.ViewModel`, expose a `StateFlow` / `MutableStateFlow` (often a `State` data class) and run work in `viewModelScope`. Example: `NewUpdateScreen` + `NewUpdateViewModel` in `app/src/main/java/eu/kanade/tachiyomi/ui/more/`.

**Coroutines** – In ViewModels use `viewModelScope`. Helpers in `tachiyomi.core.common.util.lang`: `withIOContext`, `withUIContext`, `CoroutineScope.launchIO` (on a given scope). The top-level `launchIO` / `launchNow` run on **GlobalScope** — avoid them for lifecycle-bound work. `rememberCoroutineScope()` is fine in Compose; long-lived services may own their own scope (`AppCoroutineScope` in `mihon.core.metro`).

**Activities (not Compose navigation)** – `MainActivity` (shell / Navigation 3 host), `ReaderActivity` + `ReaderViewModel`, `WebViewActivity`, `UnlockActivity`, OAuth login activities, `DeepLinkActivity`. Reader: `ReaderActivity.newIntent(context, mangaId, chapterId)`. Web: `WebViewScreen` (route `WebViewRoute`) is also hosted by `WebViewActivity`, which decodes the same route from its intent.

The reader's OCR overlay is per-activity, not app-wide: `ReaderActivity.onCreate` asks the DI-injected `ReaderOcrHost` for a `ReaderOcrSession` (`newSession()`) and `onDestroy` closes it with `close(recreating = isChangingConfigurations && !isFinishing)`. The session owns everything that belongs to that one reader — the viewport the overlay was composed with, the block currently looked up, the popup anchor and the page work it started — so none of it can outlive the reader; the app-scoped pieces (engine, caches, download queue, dictionary popup host) stay behind the host/services. A configuration change closes the session too, but hands its state, and the open lookup, to the session the recreated reader creates — a reader that is *finishing* never does, even when a configuration change lands before destroy, because no successor would consume the handover; `reset()` is the narrower release the same activity calls when it opens another chapter (`onNewIntent`) and stays alive (a no-op once the session is closed).

**Domain / data** – One class per operation under `domain/src/main/java/tachiyomi/domain/*/interactor/` (verb names like `GetTracksPerManga`, `HideCategory`; no `*Interactor` suffix), annotated `@Inject` so Metro resolves it directly — no module registration. App-specific cases go in `app/src/main/java/eu/kanade/domain/…/interactor/`. `Manga` / `Chapter` are domain models; `SManga` / `SChapter` are source-layer types — convert at the boundary (`SManga.toDomainManga()`, `Manga.toSManga()`, `Chapter.toSChapter()`).

**Database** – SQLDelight in `data/src/main/sqldelight/tachiyomi/`. For schema changes:
1. Add a new `migrations/*.sqm` file
2. Update the `.sq` queries
3. Update the `*RepositoryImpl` mapper
4. Regenerate: `./gradlew :data:generateSqlDelightInterface` (or any compile that touches `:data`)

**Preferences** – `eu.kanade.domain.*.service.*Preferences` (e.g. `SourcePreferences.relatedMangas()`). App preference migrations: `app/src/main/java/mihon/core/migration/migrations/` (`mihon.core.migration.Migration`).

**In-app VPN (userspace local proxy, `:core:vpn`)** – opt-in, default-off feature; the hard rules are in [Network egress & VPN routing](#network-egress--vpn-routing) and the full design, leak model and device-validation matrix live in `docs/design/vpn.md`. This is the map:

- **Module split and stack.** `:core:vpn` (Apache-2.0) is a pure core (`komikun.vpn.{model,prefs,config,profile,policy,tunnel,routing,relay}`, including pure `LocalNetworkPolicy` (Android 17 API 37 Local Network Protection classification/gating) plus an Android layer (`komikun.vpn.android`: `VpnHost` — the feature graph and process-wide `KunNetworkRoutingProvider`, `WgTunnelRuntime` over WG Tunnel's `Backend`/`TunnelBackend`, `WgApplicationProvider`, `AndroidVpnEnvironment`/`AndroidNetworkMonitor`, `AndroidLocalNetworkPermission`, `AndroidKeyStoreProfileCipher`, `AndroidProfileBlobStorage`, `AndroidWebViewProxyDriver`, `VpnActionReceiver`/`VpnRuntimeHolder`, `VpnNotificationStrings`). WG Tunnel 1.14.9 (`com.wgtunnel:parser/backend/backend-android-jni`, stock Maven artifacts; `hevtunnel`/`backend-android` transitive) runs a **userspace WireGuard engine** (`libam-go.so`, `libam-quick.so`, `libam.so`, `libhev-socks5-tunnel.so`) that exposes **only** an **authenticated HTTP proxy** listener (rotating CSPRNG Basic credentials; shared live `LoopbackProxyAuthenticator`) — used directly by OkHttp, for **every WebView** via the app-owned `komikun.vpn.relay.LoopbackHttpRelay` (global process-wide override on one stable loopback `http://127.0.0.1:<relayPort>`, injects Basic auth, installed for the whole `featureEnabled && webViewTunneling` enabled period after a successful apply and failing closed HTTP 502 while the tunnel is down/no profile/etc.; restored at `VpnHost.installRouting()` and retried with bounded backoff by `WebViewGlobalModeRetryPolicy`; extension WebViews have no gate/session/lease/mitigation), and for unscoped extension clients via a **separate** instance owned by `ExtensionProxyRelayManager` for the whole tunnel-ready period; no SOCKS listener). App-routed clients get a fresh immutable `KunFixedRouteProxySelector` per built client/scope/generation (unique identity forces Keiyoushi's Cronet guard to OkHttp). No `VpnService`, no TUN, no system VPN slot, no consent, no native fetch/build. The app side is `komikun.vpn.{VpnController, MainProcessDetector, AndroidVpnNotificationStrings, webview.VpnWebViewGate, webview.VpnWebViewBackgroundReleasePolicy, ui.SettingsVpnScreen, ui.VpnSourceSection, ui.VpnUiStrings}`. The bridges to the rest of the app are GPL-free seams in `:core:common`: `komikun.network.KunNetworkRouting` (`KunRouteScope.{Source,AppDefault,Target}`, `KunRouteTarget`, `KunLease`, `KunRequestRouteTag`, `KunWebViewSession`, `KunScopedClientCache`), the shared WebView proxy coordinator/binding (`KunWebViewProxyCoordinator`/`KunWebViewProxyController` — the only `ProxyController` caller) and the process-default selector seam `KunDefaultProxySelector` (the only `ProxySelector.setDefault` site) — installed once from `App.onCreate` (main process only, after `graph.inject(this)`, before Injekt imports; pinned by `VpnAppWiringTest`); controller reached as `AppGraph.vpnController`. Constructing `VpnHost` initializes WG Tunnel's `BackendRuntime` early.
- **Authorization, profiles and import.** Master switch `pref_vpn_enabled` default `false`; enabling never auto-connects. Profiles are imported via SAF or paste (UTF-8 size cap `VpnProfileRepository.MAX_IMPORT_BYTES` = 256 KiB, checked before parsing) and sanitized by `ConfigProcessor` using the WG Tunnel parser: wg-quick hooks (`PreUp`/`PostUp`/`PreDown`/`PostDown`/`SaveConfig`/`Table`/`FwMark`), `Included`/`ExcludedApplications`, `Reserved`/`DisallowedIPs`, unknown keys/sections and malformed lines are stripped with warnings (echoed tokens pass `safeWarningToken`: ≤ 32-char safe token, else `redacted` — never base64 key material); WireGuard + AmneziaWG Interface/Peer keys are preserved; hostname DNS tokens (search domains), missing numeric DNS, hostname endpoints and split tunnels warn. Parse errors surface only error type/field, never raw config values or key material. Canonical config is encrypted with AndroidKeyStore AES-256-GCM (alias `komikun_vpn_profiles_v1`, non-exportable, random IV, framed `[version][ivLen][iv][ciphertext+tag]`; first-time key creation under one shared lock with a `ProfileKeyProvider` seam) under `noBackupFilesDir/vpn/profiles/<uuid>.bin`; metadata JSON in `pref_vpn_profiles` (repository mutations under one lock). Import never activates/connects; an undecryptable blob fails `PROFILE_UNDECRYPTABLE` but stays listed/deletable. Per-source mode `pref_vpn_source_<id>_mode` is `USE_VPN` (default) or `DIRECT` only — no per-source profile selector. WebRTC mitigation setting keys: global `pref_vpn_webview_webrtc_mitigation` (default **ON**; `VpnPreferences.isWebRtcMitigationEnabled()`) and per-source tri-state `SourceWebRtcMitigation { INHERIT, ENABLED, DISABLED }` under `pref_vpn_source_<id>_webrtc_mitigation` (default `INHERIT`), resolved by `isWebRtcMitigationEnabled(sourceId)` (source override wins both directions, null/INHERIT follows global; routing unchanged; corrupt value falls back to INHERIT). Per-target keys `pref_vpn_target_<lowercase>` exist for `SYNC_YOMI`, `SYNC_WEBDAV`, `OCR_MODELS`, `DICTIONARY_AUDIO` (default direct, toggles in `SettingsVpnScreen`), `EXTENSION_UPDATES`/`APP_UPDATES`/`DISCORD_RPC` (default proxy, no UI toggle; `APP_UPDATES` is declared but has no separate production client site), and `SYNC_GOOGLE_DRIVE` (unavailable/direct-only, toggle inert). DNS precedence: numeric override (`INVALID_DNS_OVERRIDE`) > app `NetworkPreferences.dohProvider` via `DohProviderCatalog` (`TunnelDnsConfig` DoH with hardcoded literal bootstrap IPs, literal upstream URLs, `serverName`; profile search domains not forwarded; no DoQ; unknown id falls through) > profile numeric `[Interface] DNS` (search domains kept) > `NO_DNS` fail closed; MTU override (0 or 576..9000) > profile MTU. Peer endpoint hostnames are resolved on the underlying network before start and rewritten numeric (`EndpointNetworkRestartPolicy` restarts once after a 1.5 s-debounced network-key change; numeric endpoints never auto-restart).
- **Routing and clients.** `ProxyEndpointStore` allocates one fixed loopback HTTP listener port once (1024..65535; the WebView relay binds its own stable ephemeral loopback port once per enabled period and the extension relay its own on tunnel readiness) and rotates credentials on every start, port+credentials on bind/probe failure (`portGeneration` gates tokens/source regeneration; credentials rotate behind the live authenticator without client rebuild). `KunRoutedClientFactory` clears any explicit proxy (`builder.proxy(null)`) and installs a fresh immutable `KunFixedRouteProxySelector` per configure call: DIRECT delegates live to the real system selector (`KunDefaultProxySelector.systemProxySelector()`, not `Proxy.NO_PROXY`; `connectFailed` forwarded) + `Authenticator.NONE`; PROXY/FAIL selects one fixed loopback HTTP proxy or the dead `127.0.0.1:1` placeholder + shared live `LoopbackProxyAuthenticator` + cache off; fresh `ConnectionPool`, routing interceptor at application-interceptor index 0 (`KunTunnelLeaseInterceptor` for proxy: token/route/tag/main-thread/lease(35 s)/tracked-handle checks, 101 releases the lease and wraps `response.socket` to release the tracked handle once when the upgraded stream ends, once-only body lease release; `KunDirectRouteGuardInterceptor` for direct with direct-call tracking). Unique selector identities make source/app-default/rebuilds differ (newBuilder keeps identity), forcing the Keiyoushi Cronet guard to OkHttp on every route; `HttpSource.network.client` stays an anonymous `NetworkHelper` with lazy `KunRouteScope.Source { id }`. Remaining unscoped legacy/sideloaded extension clients follow the process-default `KunDefaultProxySelector` wrapper → `DefaultProxyRoutePolicy` (AppDefault route; off/direct → system selector, armed-no-profile/fail → dead `127.0.0.1:1`, proxy only feature on + active profile + tunnel UP + bound extension relay; local/loopback delegate without DNS; never starts tunnel). `VpnHost` owns a separate extension `LoopbackHttpRelay`/`ExtensionProxyRelayManager` (snapshot published before stop, exposed whole tunnel-ready period), restores the global WebView mode at `installRouting()` (retry on failure), and `VpnController.setEnabled`/suspend `setWebViewTunneling` await `syncWebViewGlobalMode()`. Extension WebViews follow the global WebView proxy override (no gate/session/lease/mitigation). `RoutingTokenPolicy` = 0 for DIRECT, `portGeneration * 2 + 1` for PROXY/FAIL (stale token/route → `ROUTE_CHANGED`). `RoutePolicy` resolves: feature off → Direct; source DIRECT → Direct; source USE_VPN/app-default with no active profile → Fail `NO_ACTIVE_PROFILE`; else Proxy(activeProfile); target Direct if off/unavailable/untoggled else Proxy/Fail. `WgTunnelRuntime.start`: resolve hostname endpoints (10 s, `ENDPOINT_RESOLUTION_FAILED`), up to 3 attempts (rotate creds then ports), stop stale id 1, `backend.start(Proxy.Standard)` wrapping engine/FGS errors as `TUNNEL_ERROR`, wait `TunnelReadinessPolicy.isReady` (`Up.Healthy`, 15 s, post-probe re-check), run real `HttpProxyProbe` (unauthenticated 407 + Basic challenge, authenticated non-407; 5 s retry; failures rotate ports → `PROXY_PROBE_FAILED`); observer reports unexpected death once per generation (`onRuntimeLost`). `VpnHost` observes endpoint port generation (both route generations + tunnel pool eviction), new live tunnel generations (evict tunnel pools), and routing-policy changes (`notifyRoutingPolicyChanged`: cancel direct calls, evict both pool sets, bump `routeGeneration` and `sourceRouteGeneration`). `ExtensionManager` observes `sourceRouteGeneration` and force-reloads extensions (`alreadyLoaded = emptyMap()`) so `AndroidSourceManager` rebuilds sources; cached clients are generation-aware (`NetworkHelper.client` getter/`KunScopedClientCache`, `targetClient`, `scopedClient`, `HttpSource` token cache, trackers `ClientBoundApi`, paging sources, `OkHttpAudioHttp`, `ModelDownloader` provider, `ExtensionInstaller`, `DiscordWebsocket`/`DiscordRPCService`, Coil dynamic `Call.Factory` in `App.kt`, `EHConfigurator`, sync caches). Fail-closed direct transports: Google Drive is direct-only/unavailable, not a proxy target (`GoogleDriveSyncService` stays plain upstream direct — no app-side block in v1; the UI copy says direct only / not routed through the tunnel, see `docs/design/vpn.md` §4/§16).
- **Lifecycle, leases and manager.** One tunnel (`TUNNEL_ID = 1`), phases `IDLE`/`STARTING`/`UP`/`DRAINING`/`DOWN`/`ERROR` (`TunnelPhase`), monotonic generation; `transitionMutex` (30 s wait → `TUNNEL_SWITCHING`) + fast `stateLock`. Gates: `ON_DEMAND_DISABLED`, circuit breaker (3 failures; `CIRCUIT_OPEN`, reset only by explicit connect), backoff (2 s × 2^(n−1), cap 60 s; `BACKOFF`), system-VPN policy (`BLOCK_WHEN_VPN_ACTIVE` → `SYSTEM_VPN_ACTIVE`; default `ALLOW_WITH_WARNING` warns only), `NETWORK_UNAVAILABLE`, `USER_DISCONNECTED` latch. Explicit `connect()` clears latch/counters and starts; `disconnect()` latches `DOWN` and releases all leases; `onFeatureDisabled()` retires; `onFeatureEnabled()` no-op (no auto-start); control ops record a `SupersedeKind` intent against the in-flight start and cancel it; the post-start recheck runs atomically with UP publication (never publishes UP after a control intent) and control transitions (`runControlTransition`) never drop with `TUNNEL_SWITCHING`; `preparingStart` preserves a profile switch during the pre-STARTING load and a stale live generation of another profile is fully retired before a new start; profile switch / in-place config change (DNS/MTU/DoH/re-import) / network change: stop old generation, cancel tracked handles, invalidate REQUEST leases (SESSION/KEEP_ALIVE survive), reset counters and restart same/new profile once (no loop; failures stay `ERROR` + backoff); `onRuntimeLost` → `ERROR` + backoff, no auto-restart (for a local-network tunnel with LNP enforced and missing permission it instead records `ERROR`/`LOCAL_NETWORK_PERMISSION_REQUIRED` without charging backoff/circuit); `refreshLocalNetworkPermission()` retires a live local-network tunnel fail-closed on revocation and clears a prior permission `ERROR` to `IDLE`/null on grant (never prompts; UI calls it on resume/grant); `onSystemVpnChanged(true)` retires under block policy; idle close after `max(idleTimeout, minHold)` seconds at zero leases (defaults 90 s/15 s; ranges 15–3600 s/0–300 s). Leases: `REQUEST` generation-bound, `SESSION` long-lived, `KEEP_ALIVE` never starts the tunnel; Downloader holds `DOWNLOAD_BATCH` keep-alive; Reader holds `READER` session lease only for online (`isLocal == false`), non-downloaded/non-local content whose source route needs the tunnel; Discord websocket opens only under a `WEBSOCKET` session lease; app WebView sessions hold a `WEBVIEW` session lease (extension WebViews hold none and never start the tunnel). No `REVOKED` phase, no consent/foreign-VPN replace flow, no auto rollback/profile switch, no process-death resume. `WgApplicationProvider` builds the persistent notification (channel `komikun_vpn`, ids `0x5610`/`0x5611` — API 35 observed `0x5610`, API 37 proxy run observed `0x5611` — static strings, Disconnect action → `VpnActionReceiver`/`VpnRuntimeHolder`, no secrets/failure detail); the WG Tunnel `TunnelService` is the only special-use FGS left (app manifest removes `VpnService`/`VpnCompanionService`; no `BIND_VPN_SERVICE`).
- **WebView (Option C; global loopback HTTP relay).** Process-wide AndroidX WebKit `PROXY_OVERRIDE` at `http://127.0.0.1:<relayPort>` (the app-owned `LoopbackHttpRelay`), `removeImplicitRules()`, no `addDirect()`. **Global-only routing:** while the feature is enabled AND global `pref_vpn_webview_tunneling` is on, every WebView in the process — app screens, login screens, hidden Cloudflare, extension-created unmanaged WebViews — follows the global AppDefault route through the relay; per-source `DIRECT` is OkHttp/source-only for WebViews. The override and one stable relay port are installed for the whole enabled period after an apply (startup restore in `VpnHost.installRouting()`; `VpnController.setEnabled`/suspend `setWebViewTunneling` await `syncWebViewGlobalMode()`; disable/global-off confirms the clear then stops the relay); while tunnel down/starting/draining/error/no profile/no DNS/LNP-blocked/on-demand-not-started/disconnected the relay stays bound and fails closed 502. A `FAILED` activation (unsupported/apply failure) is retried by `WebViewGlobalModeRetryPolicy` (2 s→30 s capped, max 6 attempts; triggers startup/routing-policy/live-tunnel/app refresh; cancelled when active/disabled/closed; never starts the tunnel); uncertain state blocks direct WebViews until a confirmed clear, direct sessions open only when global mode is confirmed cleared. `ProxyController` is touched **only** in `core/common/.../network/KunWebViewProxyController.kt` (shared serialized `KunWebViewProxyCoordinator`; owner priority `VPN_RELAY` > `DIRECT_ALIGNMENT` > clear; pending-clear sequencing; stale callback tokens; `UNKNOWN` fail-closed + clear fallback; failed SET drops owner desired + CLEAR fallback; deferred direct apply resumes after VPN release; `isOwnerActive` verify/re-apply). Both the VPN driver (`AndroidWebViewProxyDriver`) and upstream `WebViewProxy` (direct-flow only; skipped while the VPN session uses the proxy) call the coordinator; unsupported/failure throws. `LoopbackHttpRelay` binds only `127.0.0.1` ephemeral via a blocking NIO channel with direct `SocketChannel` read/write streams (no `SocketAdaptor`/`Channels` blockingLock splice deadlock), `stop()` waits bounded for an in-flight `accept()` to close the listening fd (never joins a stalled accept loop or the pools), accepts unauthenticated WebView proxy requests, strips caller `Proxy-Authorization`/`Proxy-Connection`/hop-by-hop `Connection`/`Keep-Alive`, injects Basic auth for WG Tunnel's authenticated HTTP listener (never logs credentials), forwards CONNECT (IPv4/bracketed IPv6/hostnames) and plain absolute-form HTTP (streaming bodies, forced `Connection: close`, Upgrade/101 splice), and has a per-session watchdog for the whole request-head deadline + request-body idle timeout + full-duplex splice idle watchdog (closes both sides; immediate upstream-EOF close; half-close preserved) + connection/splice caps, failing closed 400/502 (excess connections rejected). `WebViewProxySessionManager` is the global-mode machine: `setGlobalMode(active)` binds/verifies or confirms-clear/stops; app `acquire` holds a `WEBVIEW` lease and requires confirmed global mode/tunnel UP; closing an app session or the 5 s background grace releases only its lease (never the relay/override); direct sessions require a confirmed clear; `isValid` follows route/port-generation/tunnel-UP/global-ready; `FAIL` route throws; `close()` closes/deactivates/stops. `WEBVIEW_BUSY` applies only to the transition edge (stale direct session across activation; bounded 2000 ms wait, never a silent switch); a tunnel stop does **not** stop the relay/clear the override (no `onTunnelStopped` relay close). Extension WebViews hold no gate/session/lease and are never mitigated. `VpnWebViewGate` acquires the session on IO before any WebView mount/load, blocks and destroys/stops retained WebViews when invalid, re-acquires on policy change (not on tunnel drop; Retry is explicit); `WebViewScreenContent`, `EhLoginWebViewScreen`, `DiscordLoginScreen`, `WebViewScreen` gate before `rememberWebViewState` and swallow navigation when invalid; the hidden Cloudflare WebView reads `KunRequestRouteTag` (`WebViewInterceptor.acquireWebViewRouteSession`) and fails closed on `FAIL` (session closed on every path; uses the global VPN relay in global mode). Production WebView creation is audited (`VpnWebViewAuditWiringTest`: gated screens or network-blocked dictionary/clear-data shells, never a bare loading WebView). Tunneled app WebViews (`usesProxy`) get the setting-controlled document-start WebRTC/WebTransport mitigation (`komikun.webview.applyVpnWebRtcMitigation` in `:core:common`: guarded `WebViewCompat.addDocumentStartJavaScript(..., setOf("*"))` shadowing `RTCPeerConnection`/`webkitRTCPeerConnection`/`RTCDataChannel`/`WebTransport`; global `pref_vpn_webview_webrtc_mitigation` default ON + per-source `SourceWebRtcMitigation` tri-state with source override winning both directions, resolved via `isWebRtcMitigationEnabled(sourceId)`, live via `webRtcMitigationRevision`; honest `VpnWebRtcMitigationState`/`VpnWebRtcMitigationStatus` status row in settings; direct-route and extension-created WebViews never injected; disabled skips `addDocumentStartJavaScript` while proxying continues; best-effort, unsupported feature skips gracefully; document-start does not run in SW/worker globals so worker/SW `WebTransport` constructor remains though network WebTransport is still blocked by the HTTP-only proxy; live change applies to newly created WebViews only; JS stays enabled; setting copy warns it modifies JS globals/may affect fingerprinting/bot checks and no longer guarantees mitigation). `pref_vpn_webview_tunneling` off makes WebViews direct (legacy upstream direct path via coordinator). Caveats: the WebView relay is an unauthenticated loopback listener for the **whole enabled period** (other local apps can proxy through the tunnel during that entire window; local DoS within caps/timeouts; relay stops only on global-mode deactivation or host close; no SOCKS listener exists), unmanaged extension WebViews may load directly if `PROXY_OVERRIDE` is unsupported or before the cold-start async apply completes (app-gated WebViews wait/fail closed), WebRTC/UDP not proxied (mitigation is not a guarantee), QUIC/HTTP3/WebTransport do not bypass the HTTP proxy and WebSockets are proxied, QUIC disabled/fallback, implicit bypass removed, old sockets may survive. IP-literal WebView URLs work through the relay (first-run SOCKS5 failure fixed/superseded; current E2E validates HTTP/HTTPS hostname/IP-literal).
- **UI, strings and runtime gates.** `SettingsVpnScreen` (a `SearchableSettings`, in `SettingsMainScreen`, `SettingsSearchScreen`, `AppNavGraph`) exposes master switch, status/Connect/Disconnect, profile import (SAF/paste)/rename/delete/active/warnings, DNS/MTU override, an always-visible local-network access group independent of the VPN master switch (the permission is app-wide for direct LAN source URLs too: status not-required/granted/not-granted, summary/hint, `Request permission` button, `Open app settings` `ACTION_APPLICATION_DETAILS_SETTINGS` link; `ActivityResultContracts.RequestPermission` for `ACCESS_LOCAL_NETWORK` launched only from a user Connect that hits `LOCAL_NETWORK_PERMISSION_REQUIRED` or the Request action; pending Connect is `rememberSaveable` and replayed once on grant — a still-failing replay does not re-prompt and keeps the localized failure/Settings link visible; denial clears it and shows the localized failure; `onResume`/launcher refresh is best-effort so a long transition never crashes Compose; never prompts from background/on-demand), system-VPN warning + `BLOCK_WHEN_VPN_ACTIVE`, per-target toggles (four configurable + Google Drive disabled), WebView tunneling + caveats, on-demand, idle/min-hold, a Compatibility group with the global WebRTC mitigation switch (`vpn_webview_webrtc_mitigation`/`_summary`, default ON, fingerprinting/bot-check warning, no longer guaranteeing the mitigation applies, plus the honest status row `vpn_webview_webrtc_mitigation_status_*` from `VpnWebRtcMitigationStatus.state`) and limitations (incl. `vpn_limitation_extension_clients` for the process-default `ProxySelector` route/exposure/bypass limits). `VpnSourceSection` in `SourcePreferencesScreen` offers `USE_VPN`/`DIRECT` only plus the per-source WebRTC mitigation tri-state (`INHERIT`/`ENABLED`/`DISABLED`, `vpn_source_webrtc_mitigation`) and the accurate `vpn_source_webview_note` (per-source Direct applies only to the source's OkHttp/source requests; WebViews are routed globally and never follow the per-source setting — while global WebView tunneling is on every WebView including extension-created follows the global AppDefault route through the relay, or fail-closed when the tunnel/profile is unavailable; an extension-created WebView may load directly if `PROXY_OVERRIDE` is unsupported or before the cold-start apply completes; global tunneling off makes all WebViews direct), hidden while off. Settings copy (`vpn_webview_tunneling_summary`, `vpn_webview_caveats`, `vpn_limitation_local_proxy`, `vpn_limitation_extension_clients`) describes the whole-enabled-period global relay, extension WebView limits/no-mitigation/unmanaged cold-start caveat, raw sockets/SMB and custom LAN DNS limits, and the local exposure/DoS residual. Strings are `KUNMR` in `i18n-kun` (base + ja/ko/zh-rCN/zh-rTW, including mitigation global/source/status keys, `vpn_limitation_extension_clients`, `vpn_source_webview_note`, `vpn_compatibility_title` and `vpn_failure_local_network_permission_required`/`vpn_local_network_permission_*`); `VpnUiStrings` exhaustively maps `VpnFailure` to localized text and never shows raw `e.message`. Feature off → inert (direct routes, no listener/profile/service action; the default selector still delegates to the system path); on + active profile → proxy routes fail closed until UP/ready; sync targets default direct but fail closed when toggled on; Google Drive is direct-only/unavailable (not routed through the tunnel, no block guard; `NetHttpTransport.Builder().setProxy(Proxy.NO_PROXY)`); backup/SyncYomi never create, restore or merge `pref_vpn_*`.
- **Tests and device status.** JVM suites: `:core:vpn` (config/DoH catalog/profile incl. `AndroidKeyStoreProfileCipherTest` (key-creation lock via `ProfileKeyProvider`)/preferences incl. global+per-source WebRTC mitigation resolver (`webRtcMitigationRevision`)/route policy incl. `DefaultProxyRoutePolicyTest`/manager incl. LNP pre-start/refresh/revocation and new control-intent/supersession/pre-STARTING/stale-live cases/leases/readiness/single-HTTP-endpoint/probe/client snapshot+factory/authenticator/token/interceptor/`LoopbackHttpRelayTest` (34 cases: direct `SocketChannel` streams, full-duplex splice watchdog, body idle, immediate EOF close, half-close, cap, fail-closed 400/502)/`KunFixedRouteProxySelectorTest`/`WebViewGlobalModeRetryPolicyTest`/global WebView manager (setGlobalMode relay/override lifecycle, relay stays bound while tunnel down, app session lease only, confirmed-clear direct mode, bounded opposite-route transition wait, `isProxyActive` verify/re-apply)/`ExtensionProxyRelayManagerTest`/`ExtensionProxyWiringTest`/`WeakConnectionPoolRegistryTest`/`LocalNetworkPolicyTest`/`LocalNetworkRuntimePolicyTest`/`AndroidLocalNetworkPermissionTest`/`LocalNetworkProtectionWiringTest` (canonical core call-site/order invariants)), `:core:common` (`KunNetworkRoutingTest`, `KunScopedClientCacheTest`, `KunDefaultProxySelectorTest`, `KunWebViewProxyCoordinatorTest`, `KunWebViewDocumentMitigationStatusTest`, `SensitiveHeaderRedactionTest`, `NetworkHelperDohProxyTest` aligned to unique-selector shape, plus existing core tests), `app/src/test/java/komikun/vpn/` 13 guard/helper classes (`NetworkEgressWiringTest`, `VpnAppWiringTest`, `VpnTargetsAndClientsWiringTest`, `VpnBackupExclusionTest`, `VpnUiWiringTest`, `VpnWebRtcMitigationTest`, app-specific `VpnLocalNetworkWiringTest`, `VpnWebViewAuditWiringTest`, `VpnWebViewBackgroundReleasePolicyTest`, `MainProcessDetectorTest`, `VpnStringCopyTest`, `CronetFallbackWiringTest`, `WebViewGlobalModeRetryWiringTest`), covering UI/search/nav, backup exclusion of mitigation keys, mitigation setting/status wiring and relay rule, production WebView audit/background release, process detection, per-locale copy (global-only `vpn_source_webview_note`), single `ProxyController`/`ProxySelector.setDefault` sites, Cronet clear-proxy/fresh-selector + `HttpSource` scoping, global-mode retry wiring, and LNP policy/manifest/targetSdk/controller/UI wiring. Current committed E2E (2027-01-02): 45 tests / 133 checks, two consecutive 133/133 local runs (`/tmp/opencode/vpn-e2e-final2-run1/summary.txt`, `/tmp/opencode/vpn-e2e-final2-run2/summary.txt`; wall 191 s / 190 s); the 2026-12-20 temporary-harness runs below are historical pre-global-WebView code. **Device validation (2026-12-20, four runs + post-fix re-run + post-review LNP rerun; final host-gate evidence `/tmp/opencode/vpn-lab-lnp/logs/lnp-host-gates.txt` (BUILD SUCCESSFUL, separate from device logs; `:core:vpn` 336, `:core:common` 62, `:app` 1675/1 skipped, compileDebugKotlin, assembleDebug, `spotlessCheck`, `verifyGplFree`, clean `git diff --check`), final static 16 KB evidence `/tmp/opencode/vpn-lab-lnp/logs/lnp-static-16kb.txt`; current device evidence: API 35 `/tmp/opencode/vpn-lab-sw/logs/rerun-result.txt`, `rerun-http-excerpt.jsonl`, `rerun-sentinel-excerpt.jsonl` (prior logs `final-*` and `archive-before-rerun/`); API 37/16 KB targetSdk 36 third run `/tmp/opencode/vpn-lab-api37/logs/api37-*` (`api37-summary.txt`, `api37-result-run2.txt`, `api37-harness-run2.txt`, `api37-logcat-run2.txt`, `api37-cold-launch-logcat.txt`, `api37-device-info.txt`, `api37-merged-manifest-snippet.txt`, `api37-ca-trust-notes.txt`, `api37-http-summary.txt`, `api37-sentinel-summary.txt`); API 37/16 KB targetSdk 37 LNP fourth run + post-review rerun `/tmp/opencode/vpn-lab-lnp/logs/lnp-*` (`lnp-dumpsys-package-fresh.txt`, `lnp-manifest-xmltree.txt`, `lnp-access-local-net-permission-properties.txt`, `lnp-coldlaunch-*.log/txt`, `lnp-harness-ungranted.txt`, `lnp-harness-public.txt`, `lnp-harness-permission-flow.txt`, `lnp-harness-granted.txt`, `lnp-harness-real-revoke.txt`, `lnp-harness-revocation-sim.txt`, `lnp-harness-after-revoke.txt`, `lnp-harness-resolve-local.txt`, `lnp-harness-fgs.txt`, `lnp-http-excerpts.txt`, `lnp-sentinel-excerpts.txt`, `lnp-dns-excerpts.txt`, `lnp-static-16kb.txt`, `lnp-host-gates.txt`, `lnp-rerun-*`))** — first
API 35 x86_64 emulator + WireGuard container lab run (temporary harness, deleted) passed 9/9 + 1/1
and fixed the AndroidKeyStore cipher, and found the IP-literal WebView SOCKS5 failure (since fixed
by the HTTP relay); second run (`vpn-lab-sw` lab, **79/79 checks PASS**) and post-fix re-run of the
same harness (**79/79 checks PASS**, identical results; relay close 0 ms last-session/14 ms
disconnect vs 1 ms/16 ms) validated HTTP-only tunnel + loopback HTTP relay (all 31 WebView/SW
requests remote `10.66.0.2`), hostname/IP-literal HTTP/HTTPS loading, ServiceWorker over HTTPS with
a user-trusted CA, per-source mitigation matrix and relay exposure/lifecycle; third run (API 37 /
Android 17 16 KB-page `google_apis_playstore_ps16k` x86_64 emulator + `vpn-lab-api37` lab,
**61/61 checks PASS** in harness run 2, run 1 harness-script failures fixed in the harness, no
production changes) validated static 16 KB alignment (`zipalign -P 16`, stored/uncompressed libs,
`PT_LOAD` `p_align=0x4000`), cold install/launch (no FATAL/UnsatisfiedLink/dlopen/linker errors,
`libam-go.so` mapped from `base.apk` at a 16 KB offset), HTTP/HTTPS hostname/IP-literal markers
(strict TLS on HTTPS) and ServiceWorker `https://sw.test/` (strict TLS, `sslBypassed=false`) /
`http://sw.localhost/` (secure context, plain HTTP, no TLS claim) with a lab CA installed as user
CA via Settings UI (non-root API 37 blocks direct CertInstaller CA install), all 68
post-setup requests remote `{10.77.0.2: 65, 10.77.0.3: 3}` with sentinel unchanged, mitigation
ON/OFF matrix (blob worker `WebTransport` ON undefined/OFF function, SharedWorker absent in
WebView 145), relay exposure/lifecycle, reconnect credGen 1→2, profile switch left raw held
WebView session failing closed until re-acquired (production gate path not device-exercised),
Disconnect broadcast → DOWN, FGS proxy notification id `0x5611` (`22033`,
API 35 observed `0x5610`) and `ACCESS_LOCAL_NETWORK` declared but `granted=false`/appop `ignore`
with no prompt/denial (app targetSdk 36, historical third run; static 16 KB check re-verified on the
final APK in `lnp-static-16kb.txt`: x86_64+arm64-v8a APKs, 20 `.so` per ABI, 16 KB-aligned data
offsets, `PT_LOAD` `p_align=0x4000`, while runtime logcat maps only `libam-go.so`). Fourth run
(API 37 / Android 17 16 KB x86_64 emulator + disposable WireGuard lab, targetSdk 37 LNP build;
host-side gates passed in `lnp-host-gates.txt`, separate from device logs) validated
fresh-install `versionCode=83 minSdk=26 targetSdk=37` with `ACCESS_LOCAL_NETWORK` a
`dangerous` runtime permission `granted=false`, no `USE_LOOPBACK_INTERFACE`, no
`VpnService`/`BIND_VPN_SERVICE`, only `TunnelService` `specialUse` (`0x40000000`), no launch
prompt, cold launch ~2.5 s with no FATAL/linker/16 KB errors, `libam-go.so` mapped from
`base.apk` at a 16 KB offset (runtime logcat maps only `libam-go.so` on x86_64;
`libam.so`/`libam-quick.so`/`libhev-socks5-tunnel.so` statically packaged/aligned but not mapped
in proxy mode), FGS notification `22033`/`0x5611`; ungranted connect/on-demand/routed
OkHttp failed typed `LOCAL_NETWORK_PERMISSION_REQUIRED` before handshake with no sentinel/direct
hit and no endpoint/key/credential leak, `.local` failed typed before any DNS query, loopback
`127.0.0.1` IPv4/IPv6 worked ungranted, public endpoint `192.0.2.1:51820` (TEST-NET) gave
`TUNNEL_ERROR` handshake timeout (~5.3 s) not a permission error, no dialog during
connect/on-demand; OS permission dialog via temporary test Activity left the test package
(`app.komikun.dev.test`) permission false on Deny / true on Allow (the dialog run did not attempt
or observe a tunnel start; app ungranted fail-closed is verified in the ungranted harness) and
Settings link resolution to `InstalledAppDetails` passed (real `SettingsVpnScreen` Compose UI
navigation not device-driven); granted LabA reached `UP` gen 1 with handshake, tunneled OkHttp
`10.88.0.2` (proxy DNS), WebView relay raw request 200 remote `10.88.0.2` and relay closed, no
sentinel leak; real `pm revoke`
killed the app process fail-closed (no app FATAL, no sentinel hit) and in-process probe-swap
revocation retired to `ERROR`/`LOCAL_NETWORK_PERMISSION_REQUIRED` (relay null, session invalid,
routed/WebView typed failures) then restored/regranted (`IDLE`/null, reconnect `UP`, traffic
`10.88.0.2`); granted `.local` remains **partial/lab blocker** (`ENDPOINT_RESOLUTION_FAILED`
timeout, not LNP: direct `peer.local` resolution 21425 ms vs app 10 s timeout; pre-resolution LNP
gate verified ungranted). **Post-review-fix device rerun on the final APK** repeated the key LNP
checks identically (fresh install `targetSdk=37`/`granted=false`; ungranted manual/on-demand/
OkHttp/WebView typed fail-closed, `.local` before DNS with no `peer.local` query, loopback OK;
public `192.0.2.1` `TUNNEL_ERROR` 5.46 s; dialog Deny/Allow test-package state; granted `UP` gen 1
traffic `10.88.0.2`, relay `127.0.0.1:41901` closed; probe-swap revocation fail-closed then
restore `IDLE`→retry `UP` gen 2 traffic `10.88.0.2`; sentinel unchanged; evidence
`lnp-rerun-*`); granted `.local` was not rechecked. Host unit tests all pass
(`lnp-host-gates.txt`). Still unvalidated: arm64/physical device (x86_64
emulators only; arm64/physical 16 KB unvalidated), runtime loading of
`libam.so`/`libam-quick.so`/`libhev-socks5-tunnel.so` (static 16 KB alignment verified for
x86_64+arm64-v8a APKs in `lnp-static-16kb.txt`; not mapped in proxy mode — only `libam-go.so`
mapped), Play Console Local Network declaration (out-of-repo
console action required for API 37+ apps using `ACCESS_LOCAL_NETWORK`; deadline August 2027),
granted `.local` endpoint end-to-end (lab/Android resolver timing blocker), real
`SettingsVpnScreen` Compose UI navigation on device (source wiring tests + test-Activity dialog +
Settings intent resolution only), real `pm revoke` in-process graceful retire (Android kills the
process; graceful retire observed only via probe-swap), CA install on non-root API 37 requiring
Settings UI, real Cloudflare + real extension, SW-global `WebTransport` constructor shadowing
(document-start does not run in SW globals; blob worker matched ON undefined/OFF function on API
37; network WebTransport still blocked by HTTP-only proxy), SharedWorker (absent in WebView
124/145), system-VPN coexistence, full sync/background, Android 14/16 FGS/DND, secondary process,
app UI screens driven by device harness, actual WebTransport traffic and unsupported WebView
feature fallbacks on device, STUN/QUIC/UDP captures beyond the first run, port rotation on API 37
(see `docs/design/vpn.md` §16 and the device-validation status bullet above);
`OcrBakeArchiveTest` remains the only committed instrumented test.

**Images** – Coil 3 (`coil3.*`, `context.imageLoader`), configured in `App.kt`. No Glide/Picasso.

**Logging** – komi-kun / Komikku code: `xLogE()` / `xLog()` from `exh.log`. Mihon code: `logcat { }` from `tachiyomi.core.common.util.system`. Avoid raw `android.util.Log`.

---

## Licensing & native modules

komi-kun's upstream-derived code keeps its Apache-2.0 headers, but the Yomitan/dictionary/OCR port is **GPL-3.0-or-later** — the two GPL modules *and* every new app-level helper/test for the port — so the combined distribution is **GPL-3.0-or-later**. See `NOTICE` and `LICENSES/GPL-3.0-or-later.txt`; the top-level `LICENSE` states this in a short note above the retained Apache-2.0 text. The GPL-free seam files (listed in the implementation contract §1.3 and in `scripts/verify-gpl-free.sh`) are the only new files that stay Apache-2.0 — they must also *not reference* GPL code — so they can be contributed back to Komikku.

- **`:core:dictionary`** — the vendored `hoshidicts` C++ engine, added as a nested git submodule (`.gitmodules`; pin recorded in `core/dictionary/README.md`) and built with NDK/CMake behind a JNI bridge.
- **`:core:ocr`** — the OCR pipeline, running PaddleOCR **PP-OCRv6 small** models through an **ONNX Runtime** backend (MIT). `libpaddle_ocr.so` (our own Apache-2.0 JNI shim over ORT's C API) and its `libonnxruntime.so` / `libomp.so` runtime deps are **fetched, not built**: `./gradlew :core:ocr:fetchPaddleNativeLibs` reads `core/ocr/paddle-manifest.json`, verifies each file's SHA-256 and writes it into `core/ocr/src/main/jniLibs/<abi>/` (git-ignored). Models (`.onnx` + dict) download at runtime, opt-in and checksum-verified. Because ORT publishes `x86_64` and the ONNX graphs are architecture-independent, **OCR now works on `arm64-v8a`, `armeabi-v7a` and `x86_64`** — the old "OCR unavailable on x86_64" limitation is gone.
- **`:core:vpn`** — the in-app userspace WireGuard **localhost proxy** (`:core:vpn`, **Apache-2.0** — not a GPL module; it adds no stricter obligation to the combined distribution). It has **no native build, fetch task or checksum manifest**; the WireGuard stack is stock Maven Central artifacts from **WG Tunnel 1.14.9** (`com.wgtunnel:parser:1.14.9` jar `b3d9eaf5…7c5a8`, `com.wgtunnel:backend:1.14.9` jar `245602ab…6e35e`, `com.wgtunnel:backend-android-jni:1.14.9` AAR `3e950d9e…ca57`, plus transitive `backend-android` AAR `bf9419d7…99b7` and `hevtunnel` AAR `97e19bb5…097a`), resolved from Maven Central and unmodified (full hashes/provenance in `core/vpn/NOTICE`, root `NOTICE`). Their AARs ship the native libs `libam-go.so`, `libam-quick.so`, `libam.so`, `libhev-socks5-tunnel.so` (WG Tunnel MIT; embedded amneziawg-go MIT Copyright WireGuard LLC/AmneziaVPN, wireproxy-awg ISC Copyright Wind Wong, hev-socks5-tunnel MIT, Tailscale-derived BSD-3-Clause, Curve25519 Apache-2.0; license texts `LICENSES/MIT.txt`, `LICENSES/ISC.txt`, `LICENSES/BSD-3-Clause.txt`). The app removes the AAR's `VpnService`/`VpnCompanionService` from the merged manifest; the AAR's `TunnelService` (specialUse foreground service) remains; no `BIND_VPN_SERVICE`, no GoBackend, no vendored WireGuard Java, no WireGuard Android AAR or `libwg-go.so`/`libwg-quick.so`. The app targets SDK 37 (`AndroidConfig.TARGET_SDK = 37`) and explicitly declares `ACCESS_LOCAL_NETWORK` in its manifest (the AAR also merges it; declared explicitly so the app owns the API 37 Local Network Protection requirement; no `USE_LOOPBACK_INTERFACE` — loopback is exempt).
- **ABIs** — one set for every native artifact: `arm64-v8a`, `armeabi-v7a`, `x86_64`; 32-bit `x86` is dropped. `:core:dictionary` and `:core:ocr` declare it in their `ndk.abiFilters`; `:core:vpn` has no native build, and the WG Tunnel/hevtunnel AARs' own `x86` libraries are filtered out by `app`'s `ndk.abiFilters` and `app/build.gradle.kts` `splits.abi`. The universal APK still carries all three ABIs; `splits.abi.include` alone is not enough — it only picks which split APKs exist, while the universal APK would still package every ABI a dependency ships (the AARs bring an `x86` set of their own).
- **`maven/`** — an in-repo Maven repository declared in `settings.gradle.kts` and holding the vendored `komi-kun/webgpuviewer` fork AAR (tag `ocr-accessors-4`, base upstream 61, MIT). It exists because JitPack cannot build that AGP 9.x fork; delete `maven/` and its repository line once the accessors land upstream.
- **JNI symbols** — neither native bridge uses `RegisterNatives`: the JVM resolves `Java_<package>_<Class>_<method>` by name, so `./gradlew verifyJniSymbols` wraps `scripts/verify-jni-symbols.sh`, which derives that symbol for every `external fun` under `core/dictionary/src/main/java` and `core/ocr/src/main/java` and looks it up in the *exported* symbols of each module's `.so` (NDK `llvm-nm`, GNU `nm` fallback). The derived name escapes both parts — `_` → `_1`, `.` → `_`, `$` → `_00024` (a nested class *and* a `companion object`), `native_open` → `native_1open` — plus the `__<signature>` suffix for an overloaded native. The symbol must be exported in **every** ABI the module's `abiFilters` declares: the check is per ABI, and the failure names the ABI(s) that are short. A declared-but-not-exported native fails the gate, naming the declaration site; an export with no declaration is a warning. A missing library **fails** rather than skipping, and only the **Debug** artifact the task depends on (`externalNativeBuildDebug`, `fetchPaddleNativeLibs`) is read — a tree with only another variant is an error, not a fallback. An `external fun` the parser cannot read fails the gate instead of dropping out of it, and a modifier list split across lines (`external` on one line, `fun …` on the next) is refused too — it leaves no `external fun` token for the coverage count, so it is rejected rather than silently skipped. `@JvmName` (which renames the JVM entry point) is rejected, not honoured: the remediation is to remove the annotation (it cannot apply to a member function anyway) or to teach `declarations_in()` to derive the symbol from it — the allow-list cannot clear it, because it is consulted only after that exit. The ABI list is the **union** of every `abiFilters += listOf(…)` in the module file (a second, per-variant list can only widen the checked set), and an `abiFilters` shape the script cannot read is an error rather than a guess — a module that declares no `abiFilters` at all included. The newest Debug candidate is picked with GNU `find -printf`, so the gate exits 2 up front (naming the requirement) when `find` is not GNU — on macOS, `gnu-find`/`gfind` first on `PATH`, or run on Linux — instead of reporting a misleading missing library. **Signature drift is out of scope**: JNI binds a non-overloaded native by name alone, so a changed parameter list or return type keeps the name and passes — and nothing on the host covers it, because the module unit tests never load these Android-ABI `.so`s; the mitigation is device-side only (`-Xcheck:jni`, or a behavioural test running on a device). A deliberate forward declaration (a stub that catches `UnsatisfiedLinkError` itself) is recorded with a reason in `scripts/jni-symbol-allowlist.txt` and printed as a warning on every run; the script's self-test (`scripts/test-verify-jni-symbols.sh`, fixtures in `scripts/test-fixtures/jni-symbols/`) runs right after the real-tree pass, and CI runs both (`.github/workflows/build_pull_request.yml`, `build_push.yml`). The gate only scans those two directories: `:core:vpn`'s JNI surface is WG Tunnel's vendored Java/Kotlin `com.wgtunnel.backend` AAR (not Kotlin `external fun` in this repo), protected by the AARs' own consumer/ProGuard keep rules (e.g. native-method keeps and `hevtunnel`'s `TproxyService`), not this gate; `app/proguard-rules.pro` has no WireGuard keep rule.
- **GPL boundary** — `./gradlew verifyGplFree` wraps `scripts/verify-gpl-free.sh` and then runs the guard's self-test `scripts/test-verify-gpl-free.sh`. The §1.3 seam list is hand-maintained in the script; the *deny* side is derived from the tree: every `.kt`/`.kts` under the scanned roots whose header carries `SPDX-License-Identifier: …GPL…` contributes its package and the fully qualified name of each of its **top-level** declarations and callables (`class`/`interface`/`object`/`typealias`, `fun`, `val`/`var` — nothing nested, no members). A seam file fails on an **import** of one, on spelling such a **same-package** name with no import and no qualifier, on a **star import of a mixed package** plus one of that package's top-level GPL names, and on a **fully qualified use** in the body; the two name passes match identifiers textually (not a Kotlin resolution). Keep it green whenever you touch a seam file; a new violation shape — or a false positive — gets a case in the self-test's fixture tree (`scripts/test-fixtures/gpl-free-guard/`).
- **Maintenance skills** — the recurring upkeep for this port and dependency forks is scripted under `.agents/skills/`: `immersion-deps-sync` (bump the `hoshidicts` submodule, rebuild the `webgpuviewer` fork AAR in `maven/`, track Chimahon), `unifile-sync` (sync `komi-kun/UniFile` fork from upstream `mihonapp/unifile`), `ocr-model-release` (build/publish the OCR native artifact), `yomitan-corpus-sync` (refresh the conformance corpus), and `gpl-boundary` (this boundary + the licensing artifacts).

---

## Immersion opt-in (dictionaries + OCR)

Dictionaries and OCR are **one feature behind one explicit, default-off switch**. Nothing about them runs — engine, model download, import, overlay, tab — until the user has answered for it.

**The switch.** `DictionaryOcrPreferences` (`core/common/.../preference/DictionaryOcrPreferences.kt`, Apache-2.0 `:core:common`, so both GPL modules and the GPL-free seam files can read it) owns the only key: `pref_dictionary_ocr_enabled`, default `false`, exposed on `AppGraph.dictionaryOcrPreferences`. It is both the master state and the explicit-choice flag:

| stored value | meaning |
|---|---|
| unset | never asked — the setup surface may still appear |
| `false` (set) | declined — an answer; never asked again |
| `true` (set) | accepted |

`isEnabled()` gates everything, `hasChosen()` is `isSet()`, `choose(value)` stores an answer, and `recordCurrentChoice()` writes the current value **only when unset** — so finishing onboarding turns "left off" into an explicit decline, and no launch ever rewrites an accept or a decline.

**Where the question is asked.** `DictionaryOcrSetupPolicy` (`app/.../ui/more/setup/`) is the single, pure decision, with `BasePreferences.shownOnboardingFlow` as the fresh-vs-upgraded discriminator:

| onboarding complete | chosen | surface |
|---|---|---|
| no | no | `DictionaryOcrStep` inside the existing onboarding flow |
| yes (pre-feature upgrade) | no | `DictionaryOcrSetupScreen`, a one-time standalone screen on the first launch |
| yes | yes | none, ever again |

Both surfaces render the same `DictionaryOcrSetupContent` (the onboarding step with the switch, the upgrade screen without it), so the copy is identical. The upgrade screen answers with two equally weighted buttons — **Turn on** (`choose(true)`) and **Keep off** (`choose(false)`) — each storing the answer and dismissing in one tap, an equal-width pair from `InfoScreen(equalActionButtons = true)`; there is no disabled accept and no in-content switch, and the screen cannot be dismissed without an answer (`BackHandler` swallowed). `MainActivity.ShowOnboarding()` pushes `DictionaryOcrSetupRoute` once — guarded by the policy, a `rememberSaveable` flag and a `route in navigator.routes` check — and only after onboarding is complete. A fresh install can never reach it: finishing onboarding goes through one policy call, `DictionaryOcrSetupPolicy.finishOnboarding`, which stores the answer *before* setting `shownOnboardingFlow`, so the policy already resolves `NONE` when the flag flips. **There is no versionCode migration**: the nightly `versionCode` is pinned at 83, so an `oldVersion < newVersion` migration would no-op for every existing install; the existing runtime preference architecture carries the one-time prompt instead.

**Runtime gates** (all read `isEnabled()`; off means inert, not just invisible):

- Navigation: When the feature is enabled, the Dictionary is accessed via the More ("その他") screen by default. An option (`UiPreferences.showNavDictionary`, configurable in Appearance or Dictionary settings) allows displaying it in the bottom navigation bar and rail instead. `HomeScreen`'s tab filter and `DictionaryTabNavigationPolicy` govern tab visibility (the tab itself is `TopLevelRoute.Dictionary`) and the library fallbacks when the feature is turned off or removed from the navigation bar.
- Settings: `SettingsDictionaryScreen` and `SettingsOcrScreen` stay reachable and each owns a master switch; while off, every actionable item/group in them (`visible = featureEnabled`) is hidden — import, model download, cache clearing, engine tuning. The secondary feature screens (`SettingsDictionaryPopupScreen`, `SettingsAnkiScreen`) are themselves `SearchableSettings.isEnabled()`-gated on the switch, so they are hidden from Settings *and* search — which is what keeps the Anki screen from migrating preferences or talking to AnkiDroid while off. The master switch lives on the two **ungated** screens (Dictionary and OCR), so hiding the secondary screens can never strand re-enable.
- Reader (`ReaderActivity`, `ReaderViewModel`): overlay composition, dictionary popup composition, single/long tap hit-testing, outside-tap block test, the two-finger toggle, the bottom-bar OCR button (removed from `enabledButtons`) and its long-press redo dialog, and `toggleOcrOverlay()` (via `ReaderOcrTogglePolicy`: off means no write).
- Data layer: `ReaderOcrBlockLoader.ensureLoaded()`/`redoOcr()` (no sidecar, cache or engine read) and `OcrWorker.doWork()` (returns success and leaves the persisted queue untouched). A forced redo writes the **internal cache only**, never a baked `.mokuro` — so clearing the cache, or an external `.mokuro` consumer, still sees the pre-redo volume; a re-download replaces it.
- Download pipeline: `Downloader` **always** maintains the queue metadata (`markChapterReadyForOcr` runs even while off, so an earlier queued chapter is promoted instead of stranded at `WAITING_DOWNLOAD`), while `OcrRuntimePolicy.downloadActions` gates the actions — off means no auto-queue and no `OcrWorker.start`, and promotion alone never starts a run. `MainActivity.ResumeOcrQueue()` starts the worker only when the switch is on **and** `OcrQueueWorkProbe` finds runnable (`PENDING`/`PROCESSING`) work, so a cold start or rotation with an empty, error-only or waiting-download queue starts nothing — which is how promoted tasks drain after a re-enable. `OcrWorker.doWork` applies the same two checks.
- Inline OCR while downloading (opt-in): `OcrRuntimePolicy.shouldOcrInline` opens an `InlineChapterOcr` session only with the switch on, `pref_ocr_auto_on_download` set, a per-manga source that both persists results **and** reads a `.mokuro`, the selected release installed and the engine available — the last two are suppliers, asked only once every cheap input holds. Each page is recognised from the temp file it just landed in (`OcrManager.recognizeDownloadedPage`: cache first, then engine, same cache key/variant as the queue and the reader; an empty recognition is not cached but still bakes as `"blocks": []`), on the session's own scope and never holding a download slot. The permit pool (`parallelOcrLimit`) is **app-wide** and covers inline sessions only — the queue caps its own chapters with the same preference and the reader takes no permit — while `PaddleOcrEngine.inferPermits` is the only process-wide inference cap. A page's recognition is bounded at 60 s **starting when it holds a permit**, so time queued behind other chapters of the batch is never charged; a page that blows it fails alone and the chapter is simply not baked, and `bake` keeps a `pages × 60 s × 6` (max 2 h) net for a native call that never returns. A chapter bakes `<chapterDirName>.mokuro` into its temp dir — so it ships inside the CBZ (or the chapter folder), where the reader finds it **inside** the artifact — only when every page was recognised **and** the artifact holds exactly that many images; the promoted queue task is then dropped instead of re-run. From the last page until the archive, `Download.postProcessing` makes the notification indeterminate and `Downloader.stopLocked` re-queues (never errors) the chapter; the flag clears in a `finally`. The volume declares `komi_cache_generation`/`komi_cache_signature`/`komi_model_identity` (`OcrManager.currentProvenance()`); the reader ignores one whose declared values differ and accepts one that declares nothing. `title_uuid` is per manga, `volume_uuid` per chapter. Anything short of a complete run leaves the pre-existing pipeline untouched and never fails the download — mechanics in `03-ocr.md` §5.4.
- Model selection (detector × recogniser): `OcrPreferences` (`pref_ocr_det_model` — default `DIALOGUE` — × `pref_ocr_rec_model`) resolves to one **release** tag (`ModelRelease`), and every release publishes identically named files, so `ModelDownloader` records the installed tag in `paddle_ocr/installed-release.txt` and nothing treats "the file exists" as "the selected weights are installed". `PaddleOcrEngine` keys its reload on that marker **plus the model files' own length/mtime** (`installedModelIdentity`), never on the selection — so a replaced file always forces a reload and the engine can never report a release for bytes it did not load. A trigger whose pass finished on a superseded selection keeps going (bounded) until the selected release is installed. `MainActivity.MigrateOcrModels()` is the one-shot upgrade migration: switch on **and** a marker naming another release, or model files with no marker at all, → one download per process off the main thread; a fresh install (no files) still uses the manual download, and a failed migration toasts the existing `ocr_not_ready` string. OCR result caches are keyed by `ENGINE_CACHE_GENERATION` **and** an always-non-empty release-derived `OcrPreferences.cacheSignature()`, so SFX-detector pages are never served as dialogue.
- The GPL services (`:core:dictionary`, `:core:ocr`) additionally gate their own public entry points, so the app gates are defence in depth rather than the only gate.

Enabling later is always discoverable: the Dictionary entry returns in More as soon as the switch is on (or in the navigation bar if enabled), and both settings screens keep the master visible while the feature is off.

---

## Backup protobuf field numbers

Backup and sync payloads are protobuf (`app/src/main/java/eu/kanade/tachiyomi/data/backup/models/`). A `@ProtoNumber` is a **permanent wire identifier**: changing it makes existing backups and peers decode the field as a different type or lose it entirely. Renumbering a field that has ever shipped is forbidden.

### Upstream ownership

| Range | Owner |
|-------|-------|
| `1-25`, `100-128` | Mihon |
| `600-603` | TachiyomiSY |
| `610` | Komikku |
| `800-805` | J2K, via SY (`803` is skipped: earlier builds used a duplicate) |
| `900` | Komikku |

`BackupManga` `114-127`, `BackupChapter` `14-25` (extending the shared low range from `1-18` to
`1-25`), `BackupSource` `3` and the new `BackupExternalLink`/`BackupExtraInfo` models were added by
Mihon's tachiyomix 1.7 source API commit; they belong to Mihon's ownership.

Open upstream claims also count as taken: TachiyomiSY `604` (`List<BackupSortedScanlator>`, SY PR #1420); Komikku `611`, `650`, `900`, `901`; Mihon `806`, `807`.

### komi-kun reserved range: `10000-10999`

komi-kun owns this block. No upstream uses `>= 1000`, so a collision can be avoided by construction. Per-model blocks:

| Range | Model |
|-------|-------|
| `10000-10099` | `BackupManga` |
| `10100-10199` | `BackupChapter` |
| `10200-10299` | `BackupCategory` |
| `10300-10399` | `BackupTracking` |
| `10400-10499` | `BackupHistory` |
| `10500-10599` | `Backup` root |
| `10600-10699` | `BackupMergedEntry` / `BackupMergeSettings` |
| `10700-10799` | `BackupFlatMetadata` / metadata |
| `10800-10899` | Saved search / feed / extension store / source / preference |
| `10900-10999` | New models / overflow |

Current komi-kun allocations:

- `BackupManga.customInfoIncluded` = `10000`
- `BackupManga.mergedMangaReferencesIncluded` = `10001`
- `BackupManga.mergeSettings` = `10002` (upstream's `604` is claimed by an open SY PR for a different wire type)

Rules:

- Never allocate a KUN field below `10000`; use the reserved block.
- Never allocate an upstream/shared number inside `10000-10999`.
- If an upstream number ever collides with a KUN allocation, **upstream wins**: renumber the KUN field only if it has never shipped; otherwise retire it and allocate a new number.
- Never renumber a shipped field. Never reuse a retired number: leave a `// retired: ProtoNumber(<n>)` comment instead.
- `19000-19999` is reserved by the protobuf specification; never use it.
- A field number in the 10000 range costs a 3-byte tag instead of 1-2, which is negligible next to the payload, and backups are gzipped.

### SyncYomi range: `11000-11099`

SyncYomi reserves this band for root-envelope fields of its own protocol. It is **not** a komi-kun block: a komi-kun field may not take a number in it, and nothing in `10000-10999` moves or gets reused because of it. `BackupProtoNumberTest` allows it as a documented exception to the fork block instead of widening `10000-10999`.

Current SyncYomi allocation: `Backup.deletions` = `11000` (`List<BackupDeletedItem>`), the explicit tombstone list of a v2 delta.

---
## Extensions & sources

- Catalog sources: installable APK extensions (not in this repo).
- In-repo: delegated sources and metadata in `exh/` (E-Hentai, NHentai, MangaDex, `exh/recs/`).
- `source-api`: `eu.kanade.tachiyomi.source.*` — **avoid breaking extension ABI**.

---

## Adding a komi-kun feature

1. **Interactor:** `domain/src/main/java/tachiyomi/domain/<area>/interactor/MyFeature.kt`, annotated `@Inject` (Metro resolves it; add a `@Provides` / `@Binds` to `mihon/app/di/AppBindings.kt` — or a feature `@BindingContainer`, as the GPL dictionary/OCR modules do — only if it needs manual wiring)
2. **UI:** Metro ViewModel + `@Composable` screen + a `@Serializable` route in `app/src/main/java/mihon/core/navigation/KunRoutes.kt`, registered as an `entry<…>` in `AppNavGraph.appEntries()`, under `app/src/main/java/eu/kanade/tachiyomi/ui/` (see [Architecture](#architecture))
3. **Strings:** `i18n-kun/src/commonMain/moko-resources/base/strings.xml`, referenced via `KUNMR`
4. **Markers:** wrap edits to existing files in `// KUN -->` / `// KUN <--`
5. **Backup/sync fields:** new `@ProtoNumber`s must use the fork-reserved `10000-10999` block (see [Backup protobuf field numbers](#backup-protobuf-field-numbers)); never take an upstream number.

Reference: `domain/src/main/java/tachiyomi/domain/category/interactor/HideCategory.kt` (an `@Inject` interactor) and `app/src/main/java/eu/kanade/tachiyomi/ui/more/NewUpdateScreen.kt` + `NewUpdateViewModel.kt` (ViewModel + `@Composable` screen).

---

## Build & CI

Build types (`applicationIdSuffix`): `debug` (`.dev`), `release`, `releaseTest` (`.rt`), `foss` (`.foss`), `nightly` (`.beta`, CI default), `benchmark` (`.benchmark`).

Gradle `-P` flags (`buildSrc/src/main/kotlin/mihon/buildlogic/BuildConfig.kt`):

| Flag | Effect |
|------|--------|
| `include-telemetry` | Firebase Analytics + Crashlytics |
| `enable-updater` | In-app update checker |
| `disable-code-shrink` | Skip R8 minification |
| `include-dependency-info` | Dependency metadata in APK |

```bash
./gradlew spotlessApply                    # format
./gradlew spotlessCheck                    # CI gate
./gradlew :app:compileDebugKotlin          # compile-only check
./gradlew assembleDebug                    # debug APK
./gradlew assembleNightly                  # nightly (beta) APK, CI equivalent
./gradlew assembleNightly -Pinclude-telemetry -Penable-updater  # full CI build
./gradlew assembleRelease                  # release APK
./gradlew testDebugUnitTest              # CI unit tests
./gradlew test                             # all unit tests
./gradlew installDebug                     # install to device/emulator
./gradlew :data:generateSqlDelightInterface  # after .sq / .sqm changes
./gradlew verifyGplFree                    # GPL-free boundary check (scripts/verify-gpl-free.sh)
./gradlew verifyJniSymbols                 # every `external fun` has an exported JNI symbol per ABI
./gradlew :core:ocr:fetchPaddleNativeLibs  # fetch + verify the OCR native libs (auto-invoked by assemble*)
```

There is **no** VPN native fetch/build task: `:core:vpn` uses the WG Tunnel Maven artifacts and their
prebuilt `.so`s directly (`app`'s ABI filters drop `x86`). `verifyJniSymbols` still covers only
`:core:dictionary`/`:core:ocr`; the WG Tunnel AAR/manifest/native checks are described in
[Licensing & native modules](#licensing--native-modules).

**Parallel builds.** When more than one build/agent runs in the same project directory, serialise Gradle with a shared lock so the daemon and the git index never race: `flock /tmp/opencode/gradle.lock ./gradlew <tasks>`. The Yomitan/OCR port follows this convention (`docs/design/implementation/AGENT-RUNBOOK.md`).

**Workflows** (`.github/workflows/`):
- `build_pull_request.yml` – PR validation: dependency review → wrapper validation → `spotlessCheck` → `assembleNightly` → `testDebugUnitTest` → APK signing (authorized forks)
- `build_push.yml` – push to `master`: full build + signing
- `build_nightly.yml` – **the release path**: manual dispatch on `master` → signed `assembleNightly -Pdist=ci` → a prerelease tagged `r<commit-count>` (4 APKs). See the `nightly-release` skill.
- `build_release.yml` – optional `v*`-tag stable build; **dormant** (this fork ships nightlies only)
- `build_benchmark.yml` – manual benchmark builder
- `vpn_e2e.yml` – **advisory** VPN device E2E: path-filtered `pull_request` to `master`, path-filtered `push` to `master`, and `workflow_dispatch`. Job `build` builds the x86_64 debug + androidTest APKs and uploads them (`vpn-e2e-apks`); job `e2e` boots a disposable API 37 16 KB emulator, runs a Docker WireGuard lab via `scripts/vpn-e2e/run-e2e.sh` (same runner as local dev), uploads logs `if: always()` (`vpn-e2e-logs-<run_id>-<attempt>`, 14 days), and cleans up. Not a required status; no AVD caching.
- `opencode_review.yml` – OpenCode automated PR review: runs on non-draft same-repo PR open / ready-for-review and on `/oc review` or `/opencode review` comments (no run on `synchronize`). It installs a **pinned OpenCode v2 CLI** (version + npm sha512, no `@latest` action) and runs `opencode run --format json` with the read-only `opencode-review` agent, so the model output is captured by the step and **no issue comment is created**. `.github/scripts/post_opencode_review.py` parses the JSONL stream and posts one `github-actions[bot]` review with a summary body (optionally Mermaid) and inline diff threads, falling back to the `opencode-repair` agent if the final message is malformed. The agent reads `build/opencode-review/pr.diff`; its step budget scales with PR size (50–120). Tooling PRs need the `review-tooling` label to self-review, and their parser tests run in a separate secret-free job. Agent definitions live in `.github/opencode-review/*.md`.

**Releases are nightlies.** There is no stable channel and the version numbers carry no meaning: the nightly `versionName` is `1.14.1-<commit-count>` (the commit count is the version), `versionCode` stays `83`, and the in-app updater matches the `r<count>` tags and offers an update when the release count exceeds the installed build's `COMMIT_COUNT`. `CI_SETUP.md` documents the setup and the `nightly-release` skill documents cutting one.

---

## Tests

- **Framework:** JUnit (Jupiter) + Kotest assertions + MockK
- **Locations:** `domain/src/test/`, `app/src/test/` (e.g. `app/src/test/java/mihon/core/migration/MigratorTest.kt`). No broad UI test suite — focus on domain and critical logic.
- **VPN suites:** `core/vpn/src/test/` (incl. `DohProviderCatalogTest`, `ClientRouteSnapshotPolicyTest`, `TunnelReadinessPolicyTest`, `LoopbackHttpRelayTest` (34 cases: direct `SocketChannel` streams, full-duplex splice watchdog, body idle, immediate EOF close, half-close, cap, fail-closed 400/502), `KunFixedRouteProxySelectorTest`, `WebViewGlobalModeRetryPolicyTest`, `LocalNetworkPolicyTest`, `LocalNetworkRuntimePolicyTest`, `AndroidLocalNetworkPermissionTest`, canonical `LocalNetworkProtectionWiringTest`, and expanded `VpnPreferencesTest`/`VpnTunnelManagerTest`/`WebViewProxySessionManagerTest`: pure foundation, single HTTP endpoint/probe, relay forwarding/auth/lifecycle, unique-selector routing/client snapshot+factory/authenticator/WebView global mode (setGlobalMode relay/override lifecycle, relay stays bound while tunnel down, app session lease only, confirmed-clear direct mode, bounded opposite-route transition wait, `isProxyActive` verify/re-apply)/manager incl. LNP pre-start/refresh/revocation/leases/readiness/config/DNS/profile, global+per-source mitigation settings, LNP policy (incl. malformed/leading-zero literals)/runtime mapping/call-site+order wiring), `core/common/src/test/kotlin/komikun/network/` (`KunNetworkRoutingTest`, `KunScopedClientCacheTest`, `KunDefaultProxySelectorTest`, `KunWebViewProxyCoordinatorTest`, `NetworkHelperDohProxyTest` aligned to unique-selector shape, plus existing core tests) and `app/src/test/java/komikun/vpn/` (`NetworkEgressWiringTest`, `VpnAppWiringTest`, `VpnTargetsAndClientsWiringTest`, `VpnBackupExclusionTest`, `VpnUiWiringTest`, `VpnWebRtcMitigationTest`, `CronetFallbackWiringTest`, `WebViewGlobalModeRetryWiringTest`, app-specific `VpnLocalNetworkWiringTest`, `VpnWebViewAuditWiringTest`, `VpnWebViewBackgroundReleasePolicyTest`, `MainProcessDetectorTest`, `VpnStringCopyTest`) — wiring + backup-exclusion guards; `NetworkEgressWiringTest` pins every egress site's `KunNetworkRouting` call/scope and bans TUN-era APIs at source level. Run e.g. `./gradlew :core:vpn:testDebugUnitTest :core:common:testDebugUnitTest :app:testDebugUnitTest --tests "komikun.vpn.*"` (or the specific `--tests`). Current committed E2E (2027-01-02): 45 tests / 133 checks, two consecutive 133/133 local runs (`/tmp/opencode/vpn-e2e-final2-run1/summary.txt`, `/tmp/opencode/vpn-e2e-final2-run2/summary.txt`). Historical device validation (2026-12-20, pre-global-WebView code): API 35 x86_64 WireGuard labs (second run + post-fix rerun, 79/79 checks PASS, logs `/tmp/opencode/vpn-lab-sw/logs/rerun-result.txt`), an API 37 / 16 KB x86_64 emulator + `vpn-lab-api37` lab (2026-12-20 third run, app targetSdk 36 historical; logs `/tmp/opencode/vpn-lab-api37/logs/api37-*`, `api37-result-run2.txt` 61/61 checks PASS; static 16 KB alignment re-verified on the final APK in `lnp-static-16kb.txt`, runtime logcat maps only `libam-go.so`; `ACCESS_LOCAL_NETWORK` declared, `granted=false`/appop `ignore` with no prompt/denial while app targetSdk 36) and a targetSdk 37 LNP fourth run on the same API 37 / 16 KB x86_64 emulator + disposable WireGuard lab (2026-12-20; host-side gates in `/tmp/opencode/vpn-lab-lnp/logs/lnp-host-gates.txt` — `:core:vpn` 336, `:core:common` 62, `:app` 1675/1 skipped, `BUILD SUCCESSFUL`, separate from device logs; device logs `/tmp/opencode/vpn-lab-lnp/logs/lnp-*`: fresh install `targetSdk=37`/`ACCESS_LOCAL_NETWORK` dangerous `granted=false`/no `USE_LOOPBACK_INTERFACE`/no `VpnService`/`BIND_VPN_SERVICE`; ungranted typed `LOCAL_NETWORK_PERMISSION_REQUIRED` fail-closed for manual/on-demand/OkHttp/WebView and `.local` before DNS, loopback ungranted works, public endpoint (TEST-NET) handshake timeout not gated, OS dialog via test package (`app.komikun.dev.test`) left its permission false/true with no tunnel start in that run, Settings intent; granted tunnel/WebView traffic `10.88.0.2`; real `pm revoke` kills process, in-process probe-swap retires fail-closed, regrant recovers; granted `.local` partial/lab resolver timing blocker) plus its **post-review-fix device rerun on the final APK** (`lnp-rerun-*`: identical key LNP checks — ungranted fail-closed, `.local` before DNS with no `peer.local` query, loopback OK, public 5.46 s `TUNNEL_ERROR`, dialog test-package Deny/Allow, granted `UP` gen 1 traffic `10.88.0.2`/relay closed, probe-swap revocation/restore-retry `UP` gen 2, sentinel unchanged; granted `.local` not rechecked) still leaves the gaps in `docs/design/vpn.md` §16 as merge blockers (the JVM suites are host-only); the Play Console Local Network declaration is an out-of-repo console action (API 37+ apps using `ACCESS_LOCAL_NETWORK`, deadline August 2027).
- **Single class:** `./gradlew :domain:testDebugUnitTest --tests "*.ClassName"`
- **Instrumented (device) tests:** two suites now exist: `OcrBakeArchiveTest` under `app/src/androidTest/`, the VPN E2E suite under `app/src/androidTestDebug/`:
  - `OcrBakeArchiveTest` — a baked `.mokuro` survives the archive round trip (plain/encrypted CBZ through `ZipWriter`, read back through `archiveReader`/`ArchiveChapterAccess`, plus the folder-mode rename). It cannot run on the JVM: libarchive, the AndroidKeyStore-backed `CbzCrypto` password and `UniFile` need a device. It needs `androidx.test:runner`/`:core`/ext:junit (`androidTestImplementation` in `app/build.gradle.kts`) and is run **locally only**; `build_pull_request.yml` still dispatches no emulator (boot a headless AVD with `emulator -avd <x86_64 AVD> -no-window -no-audio -gpu swiftshader_indirect`, wait for `sys.boot_completed`, then `./gradlew :app:connectedDebugAndroidTest`).
  - **VPN E2E suite** (`app/src/androidTestDebug/java/komikun/vpn/e2e/`; `OcrBakeArchiveTest` stays in `app/src/androidTest`): `VpnE2eSupport.kt` plus `VpnE2eUngrantedTest` (8), `VpnE2eTunnelTest` (14), `VpnE2eWebViewTest` (19), `VpnE2eOnDemandTest` (1), `VpnE2eRevokeHoldTest` (1), `VpnE2eAfterRevokeTest` (1), `VpnE2eRegrantTest` (1) = **45 tests** (8+14+19+4); a full run is **133 checks** (self-tests 26 e2e-checks/8 install-ca/59 runner cases + static/CA/cold-launch/host/DoH/pcap checks); the runner enforces expected per-class counts (`OK (8 tests)`, `OK (14 tests)`, `OK (19 tests)`) and fails on a helper crash; `--skip-16kb-check`/`--no-pcap` record SKIP, not PASS; two consecutive final local runs passed 133/133 (`/tmp/opencode/vpn-e2e-final2-run1/summary.txt`, `/tmp/opencode/vpn-e2e-final2-run2/summary.txt`). The debug-only non-exported WebView hosts are `VpnE2eWebViewActivity.kt` (production Compose gate `rememberVpnWebViewGate`/`VpnWebViewGate` + production mitigation setting) and `VpnE2eRawWebViewActivity.kt` (unmanaged extension-style plain `WebView`: no gate/session/lease/mitigation), both under `app/src/debug/java/komikun/vpn/e2e/` (`app/src/debug/AndroidManifest.xml`, `<!-- KUN -->`; no main/nightly surface). WebView coverage includes production gate block/retry, cross-origin/sandboxed/srcdoc iframes, live mitigation change, global proxy↔direct transition without `WEBVIEW_BUSY`, raw extension-WebView tunnel/fail-closed/direct/per-source matrix, upstream direct-alignment coordinator, and Cronet guard derived-source OkHttp path (`cronetGuardDerivedSourceClientTunnelsViaOkHttp`; real Cronet runtime not loaded). The separate `.github/workflows/vpn_e2e.yml` workflow runs this suite on an API 37 16 KB emulator (advisory), and the same runner is used locally: `scripts/vpn-e2e/run-e2e.sh`. Coverage/gaps per §16 item: `docs/design/vpn.md` §16.1. **Local prerequisites:** Linux with Docker (rootful or rootless), KVM, Android SDK with `system-images;android-37.0;google_apis_playstore_ps16k;x86_64`, and `wg`/`openssl`/`python3`/`adb`/`emulator`/`zipalign` (`cc` only for the rootless DNS shim). Build the APKs first with submodules initialized (`./gradlew :app:assembleDebug :app:assembleDebugAndroidTest`, or pass `--build`), then `scripts/vpn-e2e/run-e2e.sh` (flags: `--apk`, `--test-apk`, `--serial`, `--logs-dir`, `--state-dir`, `--avd-image`, `--keep-avd`, `--keep-state`, `--skip-16kb-check`, `--build`, `--pcap PATH`, `--no-pcap`, `--dry-run`; `--pcap`/`--no-pcap` are mutually exclusive). It starts the Docker WireGuard lab (`scripts/vpn-e2e/lab.sh` + `lab/`), boots a fresh disposable AVD (never touches existing AVDs), installs the APKs, verifies the ungranted `ACCESS_LOCAL_NETWORK` state and static 16 KB checks, installs the per-run lab CA as a user CA via Settings UI automation (`scripts/vpn-e2e/install-ca.sh`), runs phases A–G and host assertions (`lib/e2e_checks.py`) plus the emulator underlay pcap checks (`-tcpdump`; `--pcap`/`--no-pcap`), runs the offline self-tests (`lib/test-runner.sh`, `lib/test_e2e_checks.py`, `lib/test_install_ca.py`), delivers instrumentation events file-backed via `lib/events.sh`, prints PASS/FAIL + `summary.txt`, exits non-zero on failure, and cleans up on exit; logs stay in `build/vpn-e2e-logs`. ~2.5 min of E2E after the APK builds. Lab keys/CA are generated fresh per run into an ephemeral state dir and never committed. The lab uses shared per-run HTTP port P and HTTPS port Q for direct + tunnel sentinels (both paths on the same numeric port; direct HTTPS sentinel), a system DNS zone (`direct.test -> 10.0.2.2`), a tunnel zone (incl. `direct.test -> 10.88.0.81`) and an in-tunnel app-DoH listener (`PREF_DOH_DNSPOD`/`doh.pub`, IPv4 bootstrap `1.12.12.12`/`120.53.53.53`, `appdoh.test` NODATA AAAA). The lab picks a free bridge subnet per run (`172.30.N.0/24` or `172.31.N.0/24`, container `.2`, passed to `server.py` as `VPN_E2E_SYSTEM_DNS_IP`), and `lab.sh down` removes only that state dir's recorded container/network. Rootful Docker boots the emulator with `-dns-server` set to the lab's chosen container IP; rootless Docker publishes a loopback UDP DNS port and applies an `LD_PRELOAD` shim compiled from `lib/dns-port-redirect.c` **only** to the emulator/qemu process (no host changes). CA installer locale coverage is intentionally scoped (forced `en-US` via `cmd locale set-app-locales` best-effort, Settings English text anchors + best-effort rid fallback, DocumentsUI English labels; only the CA warning dialog/Trusted credentials buttons/activity-class are locale-independent). `--serial` cleanup uninstalls the app/test APK and removes the pushed `/sdcard/Download/vpn-e2e-ca.crt`, but the user-installed lab CA remains in Settings on that external device unless removed manually. The original 32-test suite was validated twice on API 37 16 KB (`/tmp/opencode/vpn-e2e-validation/fix-run1.txt`, `fix-run2.txt`); the current expanded suite is 45 tests / 133 checks, with two consecutive final local runs at 133/133 (`/tmp/opencode/vpn-e2e-final2-run1/summary.txt`, `/tmp/opencode/vpn-e2e-final2-run2/summary.txt`).

---

## Key files

- `App.kt` – Metro graph bootstrap, logging setup, Coil initialization
- `MainActivity.kt` – Navigation 3 host (`NavigatorDisplay`, scene strategies, assist content)
- `app/src/main/java/mihon/core/navigation/AppNavGraph.kt` – the single entry registry (`appEntries()`): every route in the app is dispatched from here
- `app/src/main/java/mihon/core/navigation/KunRoutes.kt` – this fork's `@Serializable` routes (upstream's live in `:core:navigation`)
- `core/navigation/src/main/kotlin/mihon/core/navigation/` – the Navigation 3 wrapper: `Navigator.kt` (`Navigator` / `NavigatorDisplay` / `LocalNavigator` / `rememberNavigator`), `AppRoutes.kt`, `AssistContentManager.kt`, `LeavingEntryInputNavEntryDecorator.kt`, `TwoPaneSettingsScene.kt`, `OverlaySheetScene.kt`
- `app/src/main/java/mihon/app/di/AppGraph.kt` – Metro `@DependencyGraph` (the DI graph)
- `app/src/main/java/mihon/app/di/AppBindings.kt` – `@Provides` / `@Binds` / contributed bindings
- `buildSrc/src/main/kotlin/mihon/buildlogic/BuildConfig.kt`, `AndroidConfig.kt` – flags, SDK versions
- `app/build.gradle.kts`, `settings.gradle.kts`
- `NOTICE`, `LICENSES/GPL-3.0-or-later.txt`, `LICENSES/MIT.txt`, `LICENSES/BSD-3-Clause.txt`, `LICENSES/ISC.txt` – licensing artifacts (GPL dictionary/OCR port; WG Tunnel MIT/ISC/BSD-3 embedded components; Apache-2.0 is the top-level `LICENSE`)
- `scripts/verify-gpl-free.sh` – `verifyGplFree` GPL-free boundary check
- `scripts/verify-jni-symbols.sh` – `verifyJniSymbols` JNI symbol/ABI drift check (+ `scripts/jni-symbol-allowlist.txt`, self-test `scripts/test-verify-jni-symbols.sh` with fixtures in `scripts/test-fixtures/jni-symbols/`)
- `core/dictionary/README.md`, `core/ocr/README.md` – pins, layout and provenance for the GPL native modules
- `core/common/src/main/kotlin/komikun/network/KunNetworkRouting.kt`, `KunScopedClientCache.kt` – the GPL-free OkHttp routing seam (in-app VPN): every client-creation site calls it; no-op until a provider is installed; token-keyed client cache
- `core/vpn/src/main/java/komikun/vpn/android/VpnHost.kt`, `WgTunnelRuntime.kt`, `AndroidLocalNetworkPermission.kt`, `AndroidWebViewProxyDriver.kt`; `core/vpn/src/main/java/komikun/vpn/policy/LocalNetworkPolicy.kt`; `core/vpn/src/main/java/komikun/vpn/relay/LoopbackHttpRelay.kt`; `core/vpn/src/main/java/komikun/vpn/routing/WebViewProxySessionManager.kt`, `WebViewGlobalModeRetryPolicy.kt`, `KunRoutedClientFactory.kt`, `KunFixedRouteProxySelector.kt`, `LoopbackProxyAuthenticator.kt`; `core/vpn/src/main/java/komikun/vpn/tunnel/VpnTunnelManager.kt`, `ProxyEndpointStore.kt`, `HttpProxyProbe.kt`; `core/vpn/src/main/java/komikun/vpn/config/ConfigProcessor.kt`, `DohProviderCatalog.kt`; `core/vpn/src/main/java/komikun/vpn/prefs/VpnPreferences.kt` – in-app VPN core/runtime/routing/WebView relay/proxy/manager/prefs/LNP
- `app/src/main/java/komikun/vpn/VpnController.kt`, `ui/SettingsVpnScreen.kt`, `ui/VpnSourceSection.kt`, `webview/VpnWebViewGate.kt` – app-side controller, settings (incl. local-network status/Request/Settings-link permission flow), source section and WebView gate
- `core/vpn/README.md`, `core/vpn/NOTICE`, `docs/design/vpn.md` – in-app VPN module internals/provenance, third-party attributions (WG Tunnel 1.14.9), feature design/device-validation matrix
- `scripts/vpn-e2e/{lab.sh,install-ca.sh,run-e2e.sh,lab/,lib/}` and `app/src/androidTestDebug/java/komikun/vpn/e2e/` – committed real-device VPN E2E harness (isolated Docker WireGuard lab, Settings-UI user-CA installer, runner + host assertions + self-tests + underlay pcap, 45 instrumentation tests / 133 checks; debug-only `VpnE2eWebViewActivity` + `VpnE2eRawWebViewActivity` in `app/src/debug/`) — see `docs/design/vpn.md` §16.1
- `core/common/src/main/kotlin/komikun/network/KunWebViewProxyCoordinator.kt`, `KunWebViewProxyController.kt`, `KunDefaultProxySelector.kt` – GPL-free WebView proxy-override coordinator/binding (only `ProxyController` caller) and process-default `ProxySelector` seam (only `ProxySelector.setDefault` site); `core/vpn/src/main/java/komikun/vpn/routing/ExtensionProxyRelayManager.kt`, `ExtensionProxyWiring.kt`, `WeakConnectionPoolRegistry.kt`; `core/vpn/src/main/java/komikun/vpn/policy/DefaultProxyRoutePolicy.kt`; `app/src/main/java/komikun/vpn/MainProcessDetector.kt`
- `CONTRIBUTING.md` – prerequisites and contribution process

---

## Upstream cherry-pick log

`cherrypick_log.md` (repo root) lists upstream commits since 2024-01-01 with their cherry-pick status on `master`. The main upstream is `mihon/main`, the additional upstreams are `tachiyomiSY/master` and `komikku/master`, and Renovate commits are excluded. All of these are set in `.agents/skills/cherrypick-log/config.json`, and `--since` overrides the start date.

- The list is generated by `.agents/skills/cherrypick-log/update_cherrypick_log.py`.
- `?` rows are reviewed with the `cherrypick-log` skill.
- `X` means "won't pick". The maintainer sets it by hand, and the skill sets it for version-bump-only commits.
- Commits that cancel each other out (revert chains the fork has none of) are flagged `?` by the script with a `Cancels out (script):` note, for review.
- A `cherry picked from commit` marker only counts as `O` when the citing commits carry all of the upstream commit's files that apply here (mihon's `CHANGELOG.md` and SQLDelight migrations are ignored); otherwise the row is a partial pick (`?`). A hand-set `?` with a `Partial <date>:` / `Folded <date>:` note is kept on reruns.
- Pre-2024 rows at the end come from a one-off pass and may be deleted by hand.
- Never hand-edit columns other than Status and Notes; use the script's `mark` command.
- **A blank or `?` status is not proof of absence**: a squash-merged port keeps the `(cherry picked from commit <sha>)` trailer only when its message carried one (67 of the 77 commits above the Komikku base do), and `mihon/main` is not an ancestor of `master`, so detection is partial; the current position and the open work are in [`docs/upstream/state.md`](docs/upstream/state.md), and presence must be adjudicated by content (see the `upstream-port` skill).

Rules, commands and the porting guide: `.agents/skills/cherrypick-log/README.md`.

---

## Common issues

- **Gradle OOM** – the daemon uses `-Xmx4g` (`gradle.properties`); run `./gradlew --stop` and retry.
- **Spotless failures** – run `spotlessApply`, then `spotlessCheck`.
- **App migrations** – `versionCode` is pinned at 83 (see [Build & CI](#build--ci)), so `Migrator` is driven by the highest *migration* version instead: `App.initializeMigrator()` seeds `eh_last_migration_version` from the stored version code and targets `nextMigrationTarget(...)`. Add a `mihon.core.migration.Migration` with the next free `version` and it runs exactly once on upgrade; do not tie migrations to `versionCode`.
- **SQLDelight errors** – run `./gradlew :data:generateSqlDelightInterface` after schema changes (see [Database](#architecture)).
- **Missing `google-services.json` / `client_secrets.json`** – these are CI secrets; builds without `-Pinclude-telemetry` don't need them.
- **VPN uses WG Tunnel Maven deps (no native build/fetch task)** – `:core:vpn` has no `fetchWireGuardNativeLibs` and no manifest; bump `wgtunnel` in `gradle/libs.versions.toml`, update the hashes in `core/vpn/NOTICE`/`NOTICE`, re-check the AAR's merged services (`VpnService`/`VpnCompanionService` removals) and consumer ProGuard rules, and re-run the VPN tests/`verifyGplFree`. A SHA-256 in docs is a provenance record, not a build gate.
- **VPN R8 / minified build gate** – `core/vpn/consumer-rules.pro` keeps the WG Tunnel parser/backend serializers/bridges and `komikun.vpn` persisted/state types; `./gradlew :app:verifyVpnR8` runs `scripts/verify-vpn-r8.sh` against the nightly APK/mapping (skipped with `-Pdisable-code-shrink`) and is wired into `build_pull_request.yml`, `build_push.yml` and `build_nightly.yml` after `assembleNightly`. It is a static mapping/APK check, not device validation of the minified runtime.
- **VPN app DoH** – WG Tunnel 1.14.9 `TunnelDnsConfig(defaultTransport="doh")` dials through the gVisor netstack (literal bootstrap URLs, fake DNS `198.18.0.2`/`2001:db8::53`); no production fix is needed. The E2E lab uses `PREF_DOH_DNSPOD` (`doh.pub`, IPv4 bootstrap `1.12.12.12`/`120.53.53.53`), and the host accepts full-path only when the lab DoH listener sees the query from a tunnel remote + the tunnel sentinel marker, else records an explicit dial-only SKIP (the Go backend may not trust the Android user CA); `B-host-appdoh-tunnel-side-dial-no-underlay-leak` requires no system/profile DNS and no underlay packet to the provider IPs.
- **VPN extension clients (`ProxySelector`) + Cronet fix** – Keiyoushi audit (1,842 modules): host OkHttp 5.5.1 via `KeiSource` `network.client.newBuilder()...configureClient()` (source-scoped via `HttpSource`/`NetworkHelper`); 0 direct OkHttpClient/HttpURLConnection/raw-socket clients except Cronet 6 modules, raw SMB/CIFS TCP/445 1 module, ~279 WebView/Turnstile modules (covered by the global WebView override, no gate/session/lease/mitigation, unmanaged cold-start/unsupported direct-load residual), 7 LAN custom-`Dns` modules. Every routed client gets a fresh immutable `KunFixedRouteProxySelector` identity (`builder.proxy(null)` then selector; source vs app-default/rebuilds differ; `newBuilder()` keeps identity), forcing the Cronet guard (`client.proxySelector !== app.proxySelector`, `authenticator !== Authenticator.NONE`) to fall back to OkHttp on every route (`CronetFallbackWiringTest`, `KunFixedRouteProxySelectorTest`, `cronetGuardDerivedSourceClientTunnelsViaOkHttp`; real Cronet runtime not device-tested). Remaining unscoped/legacy/sideloaded bare `OkHttpClient()`/`HttpURLConnection` follow the process-default `KunDefaultProxySelector` wrapper → `DefaultProxyRoutePolicy` (AppDefault route; off/direct → system selector; armed-not-ready/fail → dead `127.0.0.1:1`; proxy only feature on + active profile + tunnel UP + bound extension relay; local/loopback no-DNS delegate). The separate extension relay is exposed for the whole tunnel-ready period; explicit `.proxy(...)`/`.proxySelector(...)`, pre-install clients, raw sockets (incl. SMB)/native/bundled stacks, external intents, custom LAN `Dns` (ignored on proxied HTTP/CONNECT — needs source `DIRECT` or public host), per-source `DIRECT` inference and pooled/cached connections before enable bypass it. Google Drive stays direct via `NetHttpTransport.Builder().setProxy(Proxy.NO_PROXY)`.
- **VPN secrets/logging residual** – `ConfigProcessor.safeWarningToken` redacts unsafe warning tokens; `NetworkHelper` debug HEADERS logs redact `Authorization`/`Auth`/`Proxy-Authorization`/`Proxy-Authenticate`; `EHNetworkLogging.maybeInjectEHLogger` adds an unredacted `HttpLoggingInterceptor.Level.BODY` logger when extreme E-H logging is enabled (known residual — don't claim credentials are never logged absolutely).
- **VPN E2E harness flags/self-tests** – `scripts/vpn-e2e/run-e2e.sh` supports `--pcap PATH`/`--no-pcap`/`--dry-run` (plus the build/logs/state/AVD/skip flags); pcap checks fail on a truncated/unreadable capture, `--serial` without `--pcap` or `--no-pcap` records SKIP; offline self-tests `lib/test-runner.sh` (59 cases), `lib/test_e2e_checks.py` (26) and `lib/test_install_ca.py` (8) run before the device checks; a full run is 133 checks; CA-installer locale forcing (`cmd locale set-app-locales`) is best-effort with narrow locale-independent anchors.
- **VPN profile import warnings** – wg-quick hooks/app lists/Reserved/DisallowedIPs/unknown keys/sections are stripped with `ignored_*` warnings (unsafe tokens become `redacted`, never key material); hostname DNS = search-domain warning, missing numeric DNS = `missing_dns`, hostname endpoint and split tunnel warn; parse errors show only error type/field (never key material). A profile with no numeric DNS, override or app DoH refuses to start (`NO_DNS`).
- **WebView `PROXY_OVERRIDE` unsupported / apply-clear failure** – fails closed (`WEBVIEW_PROXY_UNAVAILABLE`/`WEBVIEW_PROXY_FAILED`); global-only routing installs one process-wide override + one stable relay port for the whole enabled period after apply, relay stays bound and fails closed 502 while the tunnel is down/starting/draining/error/no profile/no DNS/LNP-blocked/on-demand-not-started/disconnected; disable/global-off confirms the clear before returning and stops the relay; a FAILED activation retries with `WebViewGlobalModeRetryPolicy` (2 s→30 s capped, max 6, triggers startup/routing-policy/live-tunnel/refresh, never starts the tunnel); `WEBVIEW_BUSY` only on the transition edge (stale direct session across activation, bounded 2000 ms wait, never a silent switch); both owners (`AndroidWebViewProxyDriver`, upstream `WebViewProxy`) go through the shared serialized `KunWebViewProxyController`/`KunWebViewProxyCoordinator` (only `ProxyController` caller; VPN over direct; pending-clear sequencing; failed SET drops owner desired + CLEAR fallback; deferred direct resumes after VPN release); a failed/uncertain clear blocks direct WebViews until a confirmed clear; the `http://` rule points at the loopback `LoopbackHttpRelay` (direct `SocketChannel` streams, non-blocking NIO stop, total request-head deadline, body idle timeout, full-duplex splice idle watchdog closing both sides, immediate EOF close, half-close, connection cap, fail-closed 400/502); the WebView relay is an unauthenticated loopback listener for the **whole enabled period** (local exposure/DoS residual within caps/timeouts), while extension WebViews have no gate/session/lease/mitigation and may load directly if `PROXY_OVERRIDE` is unsupported or before the cold-start apply completes (app-gated WebViews wait/fail closed); no SOCKS listener; the separate extension relay is exposed the whole tunnel-ready period. The production WebView audit pins every creation path as gated or network-blocked (`blockNetworkLoads`). The WebRTC mitigation setting (global default ON + per-source `INHERIT`/`ENABLED`/`DISABLED`, live via `webRtcMitigationRevision`) only controls the document-start script for app-owned tunneled WebViews (extension WebViews never injected); the settings status row reports applied/unsupported/failed honestly, the copy no longer guarantees mitigation, disabling keeps proxying active and may affect fingerprinting/bot checks, and the script does not run in Service Worker/worker globals.
- **VPN notification/background** – the WG Tunnel `TunnelService` is the only remaining special-use FGS; Android 13+ notification denial or DND can hide the persistent status notification (settings still shows state); background FGS-start restrictions surface as typed `TUNNEL_ERROR`; there is no `VpnService`/consent/`onRevoke`, and no auto-start after process death.
- **VPN Local Network Protection (API 37)** – the app targets SDK 37 and declares `ACCESS_LOCAL_NETWORK` (no `USE_LOOPBACK_INTERFACE`); LNP is enforced only when both platform and targetSdk are >= 37. Loopback (`127/8`, `::1`, `localhost`/`*.localhost`) and public endpoints are never gated; local literals (malformed literals rejected safely; ambiguous leading-zero dotted-quads conservatively local) and `.local` hostnames are, and normal hostnames after resolution. Without the grant, a local endpoint fails closed with typed `LOCAL_NETWORK_PERMISSION_REQUIRED` (manual, on-demand, OkHttp, WebView, `.local` before DNS) via the pure `LocalNetworkRuntimePolicy` mapping, records `ERROR` without backoff/circuit, and never prompts from background/on-demand; granting allows an immediate retry, revoking retires a live local tunnel fail-closed (`refreshLocalNetworkPermission` on resume/grant, best-effort so a refused transition never crashes Compose; real `pm revoke` kills the process). The OS prompt is launched only from user Connect hitting the failure or the Request button in `SettingsVpnScreen`'s always-visible local-network group (shown even while the VPN master switch is off, because the permission is app-wide for direct LAN source URLs); the pending Connect is `rememberSaveable` and replayed once after a grant (a still-failing replay does not re-prompt); the app-details Settings link is provided for denial. Play Console requires a Local Network declaration for API 37+ apps using `ACCESS_LOCAL_NETWORK` (out-of-repo console action; deadline August 2027).
- **VPN keys are device-local** – every `pref_vpn_` key is dropped from backup creation/restore and SyncYomi (`PreferenceBackupCreator`/`PreferenceRestorer`/`VpnBackupExclusionTest`); profile blobs live under `noBackupFilesDir/vpn/profiles`. Never add a VPN preference without the `pref_vpn_` prefix.
- **VPN E2E pool-eviction race** – `VpnHost` tracks created direct/tunnel `ConnectionPool`s in `WeakConnectionPoolRegistry` (weak references, serialized/pruned under one lock, evicted outside it; not a `WeakHashMap`-backed collection, whose GC-clearing iterator crashed `.toList()` during pool eviction — found by the committed device E2E suite). Do not reintroduce a `WeakHashMap`-backed collection there.
- **VPN E2E harness** – local runs need Docker (rootful or rootless), KVM, the API 37 16 KB Play Store x86_64 system image, `wg`/`openssl`/`python3`/`adb`/`emulator`/`zipalign` (`cc` only for the rootless DNS shim); build the APKs first then `scripts/vpn-e2e/run-e2e.sh` (logs in `build/vpn-e2e-logs`, ~2.5 min E2E after the builds). The same runner runs in the advisory `.github/workflows/vpn_e2e.yml` workflow. See `docs/design/vpn.md` §16.1.
- **First build is slow** – it downloads ~1 GB of dependencies; later builds use the Gradle cache.
