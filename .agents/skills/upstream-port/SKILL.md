---
name: upstream-port
description: Port one or more upstream commits (Mihon / TachiyomiSY / Komikku) into komi-kun on a feature branch — decide whether a commit is worth picking, cherry-pick it, adapt it to the fork, apply the correct provenance markers, verify the build, and open the PR. Use when asked to pull in / port / cherry-pick upstream changes, act on cherrypick_log.md rows, or bring a Mihon/TachiyomiSY/Komikku feature or fix into this fork.
---

# Porting upstream commits into komi-kun

The `cherrypick-log` skill answers *"which upstream commits are not in the fork yet?"*; this skill is
the other half: *"take the ones that make sense and bring them in."* Read `FORK.md` ("Porting
workflow", "Provenance markers") and `AGENTS.md` ("Fork markers", "Internationalization") first —
they are the rulebook.

Upstreams (see `FORK.md`): `mihon` (`mihon/main`), `tachiyomiSY` (`tachiyomiSY/master`) and `komikku`
(`komikku/master`). All three are cherry-pick sources: Komikku is the project this fork was forked from,
but it is ported from commit by commit like the other two, never fast-forwarded or merged wholesale —
see [§7](#7-komikku-a-third-upstream-ported-not-merged) for what is specific to it.

## 1. Decide what to pick

```bash
python3 .agents/skills/cherrypick-log/update_cherrypick_log.py          # refresh the log
python3 .agents/skills/cherrypick-log/update_cherrypick_log.py uncertain --json   # the '?' rows
```

- Review the `?` rows with the `cherrypick-log` skill; a row already `O` is in the fork — skip it.
- **Prefer the TachiyomiSY copy** of a Mihon commit when one exists (the `↳ tachiyomiSY` row):
  Komikku descends from SY, so the SY-adapted version conflicts far less.
- Skip commits whose feature already exists (the fork ports Mihon directly, so a Komikku/SY commit
  that copies a Mihon commit may already be present under another hash).
- **Translation commits are in scope.** “Translations update from Hosted Weblate” commits are ported
  like any other commit — Weblate is not connected to this repo, so skipping them (`X`) would freeze
  the fork's translations. Only Renovate/version-bump bookkeeping is excluded.

## Verify presence by content, not by the log

The Status column is **not** a presence check in this fork. Reading it as one invents a phantom
backlog: hundreds of blank rows in `cherrypick_log.md` against a fork that is days behind upstream.

- **Ports land as squash merges.** A squashed port keeps a `cherry picked from commit <sha>` trailer only
  when the port message carried it, so `hash of` sees some picks and not others — `git cherry-pick -x`
  output does not survive a squash that drops it.
- **`mihon/main` is not an ancestor.** The history was vendored, so `git rev-list master` reaches no
  `mihon/main` commit and `in history as mihon` never fires; the vendored base's own SY commits are
  reachable, so `in history as tachiyomiSY` does fire for those.
- The rest (`owner/repo#N` in a commit line, `title+author`) only match a pick whose message quoted the
  PR or kept the title. A squash with a rewritten title is invisible to all of them.

So adjudicate by content:

```bash
git show <sha> -U0 --format=          # added lines only
git grep -F -q -e '<line>' master     # verbatim, indentation included
```

Keep added lines of at least 28 characters, drop `import` / `package` / comment-only lines (they
collide across files and prove nothing), and grep them against the target branch. The score is a lead,
not a verdict:

- **Open the target file before writing ABSENT.** Hunks get relocated between modules: upstream puts
  `WindowSize` at `presentation-core/src/main/java/mihon/presentation/core/util/WindowSize.kt`, this fork
  keeps it at `app/src/main/java/eu/kanade/presentation/util/WindowSize.kt`. A path-based grep misses
  changes the fork has.
- **A low score never proves absence for code written 1–2 years ago.** Those files have been rewritten
  (Compose migrations, package moves, SY cleanups), so the same behaviour sits on different lines now.
  Check behaviour and symbols instead — the symbol name, the preference key, the SQL view, the string,
  and the call path that reads it.
- **A line absent from upstream HEAD too means do not port the old diff.** Upstream superseded it: e.g.
  `02c9191525` "Make source download folder name case-insensitive" is in neither tree. Porting the
  historical hunk would re-add code upstream has since removed.
- **A one-line commit on a diverged file is undecidable without reading it.** A single changed line in a
  file this fork has adapted matches neither tree; open the file.
- Never decide from the Status column alone, and never re-adjudicate a row that already carries an
  `AI checked` note.

The rule that follows: **mark the ported rows with the script's `mark` command after the port, not
later** (step 6). A squash-merged port left blank is exactly what makes the next reader of the log
believe it was never done.

## 2. Port on a feature branch

```bash
git checkout -b chore/upstream-<what> master
git cherry-pick -x <sha>        # chronological order; earlier commits unblock later ones
```

- Keep the `(cherry picked from commit <sha>)` trailer. It is the pick evidence in the commit message, but a
  squash merge keeps it only when the squash message carries it, so the log still needs a manual `mark`.
- Resolve conflicts by adapting to the fork — **never revert Komikku/SY features**.
- If a port needs local changes, wrap the delta (step 3).

## 3. Markers (mandatory — `AGENTS.md`)

| Code origin | Marker |
|---|---|
| komi-kun's own code (this fork) | `// KUN -->` … `// KUN <--` |
| Komikku upstream | `// KMK -->` … `// KMK <--` |
| TachiyomiSY upstream | `// SY -->` … `// SY <--` (legacy `// EXH` too) |
| Mihon (base upstream) | none |

- Wrap every local addition/change in `// KUN`; when you change code inside an inherited `// KMK` /
  `// SY` block, nest a `// KUN` block inside it.
- Never label non-SY code `// SY`, or non-Komikku code `// KMK`.
- `.sq` / `.sqm` use SQL comments: `-- KUN -->` / `-- KUN <--`.

## 4. Strings and translations

All new komi-kun strings go to `i18n-kun/src/commonMain/moko-resources/base/strings.xml` and are referenced
via `KUNMR` (`AGENTS.md`). Upstream Komikku strings belong in `i18n-kmk/` (`KMR`), while ported Mihon/SY
strings stay in `i18n/` (`MR`) and `i18n-sy/` (`SYMR`).

**Translate them yourself.** Weblate is not connected to this repo, so a new base string would stay
English forever unless you translate it. Add the string to the non-`base` locales you can translate
confidently, as part of the feature. Missing keys fall back to the base language, so skipping a locale
you are unsure about is safe; never machine-translate into a language you cannot check.

**Upstream translation commits** are ports like any other:

```bash
git cherry-pick -x <translation-commit>
```

The fork's locale files diverge from upstream's in both directions (Komikku kept keys Mihon removed,
and the files are missing newer upstream keys). Run the helper after the cherry-pick stops with
conflicts, or right after a `--no-commit` pick before adding — in that case name the picked commit with
`--theirs`, because `git cherry-pick -n` records no `CHERRY_PICK_HEAD` and the helper exits 2 without
one. It rewrites every moko-resources file the commit touches — including ones git merged without a
conflict — keeping upstream's values, dropping entries for strings removed from the fork's `base/`,
re-appending the fork-only entries that still exist in `base/` (including `plurals`), and keeping
hand-corrected entries framed with `<!-- KUN -->` … `<!-- KUN -->` at HEAD's value:

```bash
python3 .agents/skills/upstream-port/scripts/resolve_i18n_union.py                 # conflicted pick: reads CHERRY_PICK_HEAD
python3 .agents/skills/upstream-port/scripts/resolve_i18n_union.py --theirs <sha>  # after a `git cherry-pick -n`
```

Then check that nothing was lost: every key in the fork's `base` that was translated before must still
be translated, and no file may have duplicate keys or invalid XML. Never drop an existing translation.
Hand-corrected translations in an upstream-owned locale must be framed with the `<!-- KUN -->` markers
(see the `recent_manga_time` / `chapter_progress` entries in `i18n/.../ja/strings.xml`); the script
preserves the whole frame, including its explanatory comment, instead of taking upstream's value.

Strings for a ported Mihon/SY feature stay in their upstream module (`MR`/`SYMR`): that is an upstream
sync, not new fork code.

**Network-egress ports** (`HttpSource`, `NetworkHelper`, the sync services, OkHttp client creation,
Discord websocket, Coil, OCR/audio/extension clients): the fork routes every client through the
`KunNetworkRouting` seam (`core/common/.../komikun/network/KunNetworkRouting.kt`, wired per the
`// KUN` blocks at each call site) — `KunRouteScope.Source` for sources via `HttpSource.scopedClient`,
`AppDefault` for app-wide clients, and `KunRouteScope.Target(KunRouteTarget)` for the named targets
(`SYNC_YOMI`, `SYNC_WEBDAV`, `OCR_MODELS`, `DICTIONARY_AUDIO`, `EXTENSION_UPDATES`, `DISCORD_RPC`;
`SYNC_GOOGLE_DRIVE` is unavailable/direct-only); see `docs/design/vpn.md`. The current design is an
**app-local userspace WireGuard localhost proxy** (WG Tunnel Maven artifacts): no `VpnService`, TUN,
`allowBypass`, `bindProcessToNetwork`, live `ProxySelector`/`setDefault`, or per-call
`withConnectionPool`. When a conflict resolution or adaptation touches one of these sites, keep
the seam call **and its agreed scope** — never drop it to the raw upstream client — keep cached
clients generation-aware (token-keyed `KunScopedClientCache`/dynamic getters, not a `by lazy`
client; `ExtensionManager` observes `sourceRouteGeneration` and force reloads sources), and keep
WebViews behind the `VpnWebViewGate`/`AndroidWebViewProxyDriver` Option-C path (hidden Cloudflare
WebView uses `KunRequestRouteTag`; only the driver may touch `ProxyController`). Never add a bare
`OkHttpClient()`/`HttpURLConnection`/ungated WebView. Re-run the wiring guards
`./gradlew :app:testDebugUnitTest --tests "*NetworkEgressWiringTest" --tests "*VpnTargetsAndClientsWiringTest" --tests "*VpnAppWiringTest"`
(and `VpnBackupExclusionTest`/`VpnUiWiringTest` if the port touches prefs, UI or the manifest), which
pin every site's hook/scope and ban the removed TUN-era APIs at source level. VPN preferences stay
`pref_vpn_`-prefixed and excluded from backup/restore/SyncYomi.

## 5. Verify

```bash
./gradlew spotlessApply spotlessCheck          # CI gate
./gradlew :app:compileDebugKotlin              # or assembleDebug for a full check
./gradlew :data:verifyDebugDatabaseMigration   # if .sq / .sqm changed
./gradlew :app:testDebugUnitTest --tests "*NetworkEgressWiringTest"  # if a network-egress site changed
```

## 6. Log + PR

- Open a PR from the feature branch to `master` (**never** push `master`).
- After the port is merged, mark its rows with the script's `mark` command (`cherrypick-log` README) —
  never hand-edit the table. Refreshing the log is **not** enough: the squash merge can drop the
  trailer, so the rows stay blank and the next reader mistakes them for a backlog.
- If a whole class of markers was wrong, fix it in the same PR rather than leaving it stale.

## 7. Komikku: a third upstream, ported not merged

Komikku (`komikku`, `komikku-app/komikku`) is the project this fork was forked from, and the fork no longer
tracks it forward: it is a third cherry-pick source, configured as an `additional_upstreams` entry in
`.agents/skills/cherrypick-log/config.json` alongside `tachiyomiSY`. Do **not** fast-forward or merge
`komikku/master` into `master` — pick the commits that are worth having, exactly as for Mihon and SY.

### See what is pending

```bash
git fetch komikku master
git rev-list --count master..komikku/master        # how far behind the fork is
git log --oneline --no-merges master..komikku/master
```

The graph query is the reliable source: a date filter misses a Komikku commit whose committer date is old
(a pick that was merged late). Komikku's rows are in `cherrypick_log.md` like any other upstream's, and
`uncertain --repo komikku` filters to them. Its `since` is per-upstream and is kept close to the Komikku
commit the fork last took, so a commit older than `since` has no row — decide those by content (see
"Verify presence by content, not by the log").

### Assess a Komikku commit

Use the content rules above, plus three Komikku-specific ones:

- **It is often already here.** The fork ports Mihon directly, so a Komikku commit that cherry-picks a
  Mihon commit is frequently already present under another hash — open the fork's file before picking.
- **Metro DI.** Komikku's `AppModule.kt` / `*DomainModule.kt` do not exist here: the wiring lives in
  `mihon/app/di/AppBindings.kt` (+ `AppGraph.kt`) and
  `data/src/main/java/tachiyomi/data/DatabaseBindings.kt`. Adapt such commits instead of copying them.
- **SQLDelight.** `*.sq` and `migrations/*.sqm` carry SyncYomi deltas here — reconcile, don't clobber, and
  append a **new** migration at the next number rather than editing an existing one (§5 gates it).

### Pull them in

```bash
git checkout -b chore/komikku-<what> master
git cherry-pick -x <sha>        # chronological order, same as any port
```

- A whole batch is fine — a Komikku window is usually dozens of commits — but keep it cherry-picks, so
  every commit keeps its `(cherry picked from commit <sha>)` trailer and the log stays honest. The one
  exception is a commit that has no single upstream commit to cite (a PR-merge commit): record the prose
  provenance in the message instead.
- Conflict? Resolve by adapting to the fork — **never** revert a Komikku/SY feature to make a pick apply.
- Markers (§3): Komikku code is `// KMK` (`-- KMK -->` / `-- KMK <--` in `.sq` / `.sqm`), and anything the
  fork adapts inside it is a nested `// KUN` block. Komikku strings stay in `i18n-kmk/` (`KMR`).
- A Komikku commit that itself picks a TachiyomiSY or Mihon commit keeps that upstream's provenance; when
  the underlying commit is listed on its own too, prefer its own row and let the copy share the status.

### Verify and log

Verification is §5, plus `:data:verifyDebugDatabaseMigration` whenever a `.sq` / `.sqm` came with the pick,
and §6 for the log: mark the ported Komikku rows with the script's `mark` command — Komikku rows are `O`
through `hash of komikku` or a hand mark, never for free, so a blank row after a port is a missing mark,
not evidence the change is absent.
