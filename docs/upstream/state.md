# Upstream state

Where the upstream work stands, what is open, and what is deliberately not coming. Resumable state, not
history: update it when the position or the outstanding item changes, and keep
[`cherrypick_log.md`](../../cherrypick_log.md) as the per-commit table.

## 1. Position

Verified against the remotes on **2026-12-30** (each head recorded as of that date):

| Ref | Commit | Committer date |
|---|---|---|
| fork `master` | `bf877d6461` (contains #120–#124, plus #125–#132) | 2026-12-24 |
| `mihon/main` | `762f71d4db` | 2026-12-30 |
| `tachiyomiSY/master` | `0f979d59a5` | 2026-12-18 |
| `komikku/master` | `1c6d17b6fa` | 2026-12-28 |

**The 2026-11 sync has landed.** `chore/upstream-sync-2026-11` was **squash-merged** into `master` as
`34ad08dc14` ("chore: forward the upstream chain and port Navigation 3 (#116)", 2026-11-29), on top of
`74ab61d574`; it is an ancestor of `master` `2d0595bff8`. Only the squash is in `master` — the branch's
individual commits are not ancestors, so their rows are `O` in `cherrypick_log.md` by content, not by
ancestry.

**The 2026-12 sync has landed.** `chore/upstream-sync-2026-12` was **squash-merged** into `master` as
`a51b9a6543` ("chore: upstream sync 2026-12 (#120)", 2026-12-09), on top of `79689c92c4`. It moved the
ported heads from baseline mihon `f8e30a8608` → `0ea2a8a7f9`, tachiyomiSY `5c77cad303` → `012985ecf9`
and komikku `15610e67e4` → `a4e8a62831`. Same-day follow-ups on `master` were PR #121 `bbf8e94bbe`
(deferred items, including komikku `e1622b99af` as a `Partial` port and `b32a72ab35` as `O`), PR #122
`d5a3d8585a` (immersion deps sync) and PR #123 `2d0595bff8` (SY metadata→memo `dc7fe8dedb` as `O`,
migration `71.sqm`).

**The 2026-12b sync has landed.** `chore/upstream-sync-2026-12b` was **squash-merged** into `master` as
`46676d973c` ("chore: upstream sync 2026-12b (#124)", 2026-12-17).

The open work is the branch `chore/upstream-sync-2026-12c`, based on `master` `bf877d6461` (§2.4).
`cherrypick_log.md` is generated with `--target chore/upstream-sync-2026-12c` for this branch: the
window is not in `master` yet, so the script cannot see the picks against `master`, while on the branch
its `hash of` detector sees the picks whose commits carry the `(cherry picked from commit <sha>)`
trailer. `in history as mihon` cannot fire either way, because `mihon/main` is not an ancestor of
`master` (vendored history). What does fire for a merged port is `hash of`: its trailer reaches `master`
when the port message carried it (the #120 squash carries its 117 upstream trailers). A blank row is
therefore never evidence that a change is missing — adjudicate presence by content, per "Verify presence
by content, not by the log" in the `upstream-port` skill, and never from the Status column alone.

## 2. Windows — 2026-11, 2026-12 and 2026-12b

### 2.1 The 2026-11-27 window — landed as `34ad08dc14`

Against `master` `74ab61d574`: the Komikku base forward to `15610e67e4`, the Mihon picks the fork
wanted, and the dependency landing. It landed as **one squash commit**, `34ad08dc14` ("chore: forward
the upstream chain and port Navigation 3 (#116)", 2026-11-29) — 70 commits of sync work (51 base-forward
picks, 3 Mihon picks (4 commits), 7 dependency commits and 8 fork-only commits that adapt the result,
plus the documentation change that recorded it) compressed into it. The individual branch commits are
not ancestors of `master`; only the squash is, so presence is by content, not ancestry.

- Komikku base forward: **cherry-picked, not merged** (`15610e67e4` is not an ancestor of the branch), so
  each of the 51 keeps its `(cherry picked from commit <sha>)` trailer. 36 name a Komikku commit first, 3
  a TachiyomiSY one, and 12 a Mihon one because the Komikku commit they came from was itself a pick of
  that Mihon commit — the Weblate translation series, `mihonapp/mihon#3497`/`#325`, the `navigationevent`
  fix and the WebView spoofing rework among them.
- Mihon picks: `994a095397` → `992ba736d5` (the private extension uninstall prompt, matched to Android
  17's), `f64d82b942` → `a56f39e8e0` (the shared `WebViewScreen` hosted by `WebViewActivity`) and
  `c0d3aeaeb5` — the **Navigation 3 port** — → `b71eda1d3a` (the `:core:navigation` module and the
  `androidx.navigation3` catalog) plus `7c99da2b04` (upstream's Voyager removal, applied by hand: the
  intermediate series `mihon-pr/3984` was not used). `androidx.navigation3` is pinned at 1.2.2
  (`c12c31031d`).
- Navigation 3 in the fork: `presentation/util/Navigator.kt` (`LocalBackPress`, `interface Tab`,
  `abstract class Screen`, `AssistContentScreen`), `ui/setting/SettingsScreen.kt` and
  `ScreenSerializationTest` are deleted and the Voyager dependency is gone from the catalog.
  `:core:navigation` (`mihon.core.navigation`) holds the wrapper, upstream's routes (`AppRoutes.kt`) and
  the two scene strategies; `app/src/main/java/mihon/core/navigation/` holds the fork's routes
  (`KunRoutes.kt`) and the single entry registry (`AppNavGraph.appEntries()`). The dictionary tab is
  `TopLevelRoute.Dictionary`, decided by `DictionaryTabNavigationPolicy`, and is no longer a `Tab` — as
  `AGENTS.md` now documents.
- Dependencies: one commit each for Gradle 9.9.2 (`885aa72dc5`), spotless 8.12.0 (`2be219bee6`), AGP
  9.5.2 (`f8e30a8608`), metro 1.6.0 (`f42d08a23e`), lifecycle 2.11.1 (`a608ed2dde`),
  `compose-bom` switched off the beta train to the stable 2026.11.01 (`1ed58f5e27`) and
  `actions/dependency-review-action@v5.0.1` (`845f662a3e`); `navigation3` 1.2.2 (`c12c31031d`) rides in
  the Nav3 port. All eight are Renovate rows on `mihon/main`, so `config.json`'s identity filter keeps
  them out of `cherrypick_log.md`.
- Fork-only commits (no trailer): `f17af5321c` and `eb7996d436` (adapt the ported code and tests to the
  fork's APIs), `755e504fd7` and `b06a38ab30` (spotless passes), `680d954dca` (drop the duplicate
  `navigationevent` catalog entry), `0e3226f0aa` and `0408eafd7c` (make the fork's remaining settings
  routes serializable, keep the updates/history nav-button preferences), and `0da59f17d4` (document the
  new architecture in `AGENTS.md`).

**The earlier window has landed.** `chore/upstream-window-and-deps` (based on `9624dc3187`) and the
stacked `agent/stacked-deferrals` (`eea356c883`) exist only as squashes in `master`: the 2026-11-18
window is `fd572f012a` (PR #102), and the three rows it deferred landed in `29d651b880` (PR #105) —
`9c955b5b1e`'s `ExtensionMatching` half (`domain/.../extension/model/ExtensionMatching.kt` and its test),
`9079ad8c9a`'s activity-owned reader input (`ReaderActivity.moveForward()`/`moveBackward()`) and
`e588e04359`'s `PagerItems` page logic. The stacked branch's own commits `161196d446`, `14046736ef` and
`219fcf5bbf` are **not** ancestors of `master`, so those rows are `O` in `cherrypick_log.md` by content,
not by ancestry, and nothing in them is reopened here.

### 2.2 The 2026-12 window — landed as `a51b9a6543`

Based on `master` `79689c92c4`: **100+ upstream commits** — the Mihon, TachiyomiSY and Komikku picks
since the last sync, each with its `(cherry picked from commit …)` trailer — interleaved with fork-native
adaptation, spotless and log commits (114 commits over `79689c92c4` before the documentation change;
115 including it, per `git rev-list --count 79689c92c4..HEAD`), squash-merged into `master` as
`a51b9a6543` ("chore: upstream sync 2026-12 (#120)", 2026-12-09). `cherrypick_log.md`'s new window (the
210 upstream commits surfaced since the 2026-11-29 snapshot) is fully audited — every new row carries a
status and an `AI checked 2026-12-09` note:

| Upstream | rows | `O` | `?` | `X` |
|---|--:|--:|--:|--:|
| mihon | 44 | 38 | 3 | 3 |
| tachiyomiSY | 100 | 83 | 9 | 8 |
| komikku | 66 | 38 | 3 | 25 |
| **total** | **210** | **159** | **15** | **36** |

(`O` includes commits already present and Mihon rows whose content landed via the named TachiyomiSY copy;
§5.1 groups the deferrals. A further 25 hashes the review lists are Renovate commits, which `config.json`'s
identity filter keeps out of `cherrypick_log.md`, so they have no row.)

- SQLDelight migrations: `67.sqm` (normalises `chapter.remote_scanlator`), `68.sqm`
  (`extension_store.icon_url`), `69.sqm` (saved searches identified by `(source, name)` plus a
  `search_order`), `70.sqm` (SY's `source_category` / `source_category_assignment` tables and triggers).
  App migrations: `88f` (`MoveAutoScrollSettingsMigration`) and `89f` (`SourceCategoriesToDatabaseMigration`).
- Backup protobuf: `Backup.backupSourceCategories` = `@ProtoNumber(602)` (upstream SY's source
  categories), `Backup.deletions` = `@ProtoNumber(11000)` and `Backup.syncItems` =
  `@ProtoNumber(11001)` (upstream SY's `items`) — upstream TachiyomiSY's own numbers, kept so a
  SyncYomi server that implements SY's schema sees all three (see `AGENTS.md` → "Backup protobuf
  field numbers").

The `dc7fe8dedb` deferral in §5.1 was later resolved by PR #123 `2d0595bff8`, which ported it as `O`
(SY metadata folded into the memo, migration `71.sqm`).

### 2.3 The 2026-12b window — `chore/upstream-sync-2026-12b`

Based on `master` `2d0595bff8`: **68 new upstream rows** — mihon 32, tachiyomiSY 15, komikku 21,
after the Renovate filter excludes 15 Renovate-authored commits in the same ranges (mihon 3,
komikku 12, including komikku `3c20b27c2e`). All are audited with an `AI checked 2026-12-17` note:
**41 ported** as 41 upstream picks (each with its `(cherry picked from commit …)` trailer) plus 2
formatting follow-ups (`59d4f9f988`, `47b79514bc`) — the upstream-sync branch tip `03a936670a`
(before the later integration merge) has **47** commits over `2d0595bff8`: 41 upstream picks,
2 formatting follow-ups, 2 review-fix commits and 2 docs commits —
**24 already present** in the fork, and **3 `X`** (`e432937015`, `01ef70abfd`, `d8119342ea`, §5). No
new row is `?` or blank, and there are no substantive deferrals.

- SQLDelight migrations: `72.sqm` is the tachiyomix 1.7 schema rebuild (mihon `f8d0357e2b`, upstream
  `22.sqm` renumbered), preserving the fork's SY/KUN columns, triggers and views; `73.sqm` adds the
  merged `copy_read_state` column and index (SY `23cdd4381d`, upstream `54.sqm`); `74.sqm` adds the
  chapter-update indexes (SY `17fc66c7b8`, upstream `54.sqm`).
- Backup protobuf: Mihon's new fields are `BackupManga` `114-127`, `BackupChapter` `14-25`,
  `BackupSource` `3`, plus the new `BackupExternalLink` / `BackupExtraInfo` models (tachiyomix 1.7;
  `AGENTS.md` now records Mihon ownership as `1-25`, `100-127`). SY's `BackupSavedSearch.order` = `5`
  and `BackupMergeSettings.copyReadState` = `4` keep their own SY model numbering.
- `source-api`: the old online `ResolvableSource` is kept alongside the new root-level API so existing
  extensions keep compiling.
- Adaptations: the SyncYomi known-fields/categories port is merged into the fork's
  `CapabilityProbe`/`SyncManager`; Lanraragi TANK native previews are merged with the KMK delegation;
  global search is adapted to the fork's ViewModels; `AdaptiveSheet` switches to `ModalBottomSheet`
  with the tablet sheet follow-ups (`29947eb09a`, `41b409b3ac`, `8fe05991c8`); chapter thumbnails are
  adapted to the fork's `MangaCoverFetcher`; the failing-extension `Throwable` handling is adapted
  across the fork ViewModels; the komikku state-based text fields / `SliderState` page preview changes
  are picked as `91f2daaccf` (with `47b79514bc`) and `20c7af75dd`.

### 2.4 The 2026-12c window — `chore/upstream-sync-2026-12c`

Based on `master` `bf877d6461`: **90 new upstream rows** (mihon 38, tachiyomiSY 12, komikku 40;
1 Renovate commit `7404278940` excluded by identity filter). All new rows carry an
`AI checked 2026-12-30` note or auto-detected `O` status:

- **mihon (38):** 36 ported (including Weblate `#4408` union-resolved with 0 lost keys,
  `kotlinx-datetime` 0.9.1 with `acd97b6d72` folded in directly via `TimeZoneContext.System.currentTimeZone()`,
  `TrackDate` reading dates, `nextUpdate` `LocalDate`, `ComicInfo` source metadata, tracker ID lookup,
  Hikka/MAL/MangaBaka/Kitsu/Anilist updates, migration/duplicate alt-titles, `okio` 3.19.0,
  `kotest-assertions` 6.3.0, `activity-compose` 1.13.1, `androidx-webkit` 1.18.0, `image-decoder` 19,
  `webgpuviewer` `ocr-accessors-4` on upstream tag `61`, and GitHub Actions v6.5.0/v3.1.1), 1 `X`
  (`b4d94e8a09`, fork does not pin `androidx.core:core` separately), 1 `?` deferred (`ee45b2efdb`,
  fork already has sync-aware chapter restore and the `NOT EXISTS` excluded-scanlator short-circuit
  in `chapter.sq:118-120`, and still uses `Chapter.copyFrom`).
- **tachiyomiSY (12):** 11 ported (FavoriteSync, `EHentaiUpdateHelper` perf, `ImageDecoder` EHentai
  thumbnails, unclosed OkHttp response, iterative `EHentai.getPageList`, data saver rewrite + Imagor
  + 1%–9% quality, MergedSource thumbnails & page previews, invalid EHentai cookies, custom manga info
  migration), 1 `?` deferred (`4076cba5d4`, 62 conflict blocks across 12 MangaDex files vs already-ported
  Komikku MangaDex delegation fixes — needs a dedicated PR).
- **komikku (40):** 20 ported (including `GoogleDriveSyncService` name-only/modifiedTime, `WebViewProxy`
  and Cloudflare fixes, `DiscordLoginScreen` Nav3 renderer-gone guard, non-Chrome/iOS/CrOS client hints
  merged with Mihon `f6e7317777`, incognito merged entries, logging/export/local-source fixes, `UniFile`
  `1f4cfeb6f2` cherry-picking `komikku-app/UniFile` #1–#3, Weblate `#2136` union-resolved with 0 lost
  keys), 4 already present (`dfe898ffb3`, `b70e394a6e`, `3ec545b9b5`, `96011a9120`), 14 `X`
  (`069a7e98ae`, `0429094e74` — clearing `favorite_modified_at` would break removal sync per §6 —
  `1cda457c90`, `31dec0f68d`, `1c6d17b6fa`, and the 9 Discord commits `4ad29ead71`..`e1120b494f`
  marked out of scope), 2 `?` deferred (`5322fabdee` — already handled by `RestoreRepositoryImpl.kt:402-409`,
  `453f06e76f`).
- **SQLDelight migrations:** **78** (`TrackDate` reading dates — Mihon `23.sqm` renumbered, preserving
  the fork's 3 `KUN` version-bump triggers on `manga_track`), **79** (`state_chapter_next_update` as day —
  Mihon `24.sqm` renumbered).
- **Backup protobuf:** `BackupManga.nextUpdate` = `@ProtoNumber(128)` (`LocalDate?`; legacy `113`
  commented out); `BackupTracking.startDate`/`finishDate` = `@ProtoNumber(101)`/`(102)` (`TrackDate?`).
- **Dependency forks:** `komi-kun/UniFile` `main` updated to `1f4cfeb6f2` (`komikku-app/UniFile` #1–#3 + AGP 9 proguard fix);
  `komi-kun/webgpuviewer` tagged `ocr-accessors-4` (`29f5435250`, upstream tag `61`) and vendored in
  `maven/`; `komi-kun/hoshidicts` left at `067ca9d` (upstream's 2 new GCC 16 include commits are
  already covered by our guard commit).

## 3. PR #80 — `chore/upstream-port-2026-10` (landed)

The sync that closed the two-year gap into `85d7d1fade`: the Mihon and SY commits since 2024-01-01 that a
content audit found genuinely missing, the Weblate translation commits in that window, and the fixes the port
needed to stay coherent (chapter-cache TTL rewrite, duplicate-download cleanup, updater and telemetry fixes,
the merge and backup repair). `ui/reader/**` was deliberately excluded and left to the reader stream, which
landed later as `29d651b880` (PR #105, §2).

- Migrations: `59.sqm` (SY's `library_removal` table, renumbered from SY's `48.sqm`), `60.sqm` (KUN:
  the library/updates feed views dedupe a merged entry's chapters by its chapter-sort mode), `61.sqm`
  (KUN: split `merged` into `merge` + `merged_entry`).
- Backup: `BackupManga.mergeSettings` = `@ProtoNumber(10002)` (upstream's `604` is claimed by an open SY
  PR for a different wire type), see `AGENTS.md` → "Backup protobuf field numbers".
- Gate: `./gradlew testDebugUnitTest` green — 530 tests across 63 suites, 0 failures, 1 skipped — plus
  the CI `spotlessCheck` / `assembleNightly` steps.

## 4. Open work

- **Injekt removal** — `524fa53043` (Mihon #4179, and its TachiyomiSY copy `468ecb9c23`) is **deferred**:
  `.kt` files outside `source-api/` still import `uy.kohesive.injekt` through the interop bridge in
  `mihon/app/di/injekt/`, so the commit's premise does not hold in this tree yet. The exact figure
  (**56** at the 2026-12-09 pass: 53 under `app/`, 1 each under `core/`, `presentation-widget/` and
  `source-local/`) is recorded in `cherrypick_log.md`'s note on those rows — treat that note as
  authoritative rather than this prose; the earlier "53"/"50" disagreement came from counting only
  `app/` versus a stale total.
- **Dependency rows still behind `mihon/main` `e432937015`.** Every one is Renovate-authored, so
  `config.json`'s identity filter keeps them out of the log — they have to be read from the catalogs, not
  from `cherrypick_log.md`. The fork pins its own versions and is deliberately behind the current
  `mihon/main` on: Gradle 9.9.2 (mihon 9.9.4), AGP 9.5.2 (9.5.3), Kotlin 2.4.21 (2.5.0), metro 1.6.0
  (1.6.1), `compose-bom` 2026.11.01 (2026.12.00), `conscrypt-android` 2.5.3 (2.10.0), `firebase-bom`
  34.15.0 (35.3.0), `google-services` 4.5.0 (4.6.0), `jsoup` 1.23.2 (1.24.1), `androidx-webkit` 1.16.0
  (1.18.0), `coil` 3.5.0 (3.7.0), `aboutLibraries` 15.0.3 (15.3.0), `image-decoder` 17 (18),
  `materialKolor` 5.0.0-alpha07 (5.0.1) and `markdown` 0.39.2 (0.46.0). `spotless` 8.12.0,
  `navigation3` 1.2.2, `lifecycle` 2.11.1, `okhttp` 5.5.1 and `sqldelight` 2.4.1 are level. The
  versions the 2026-11 window landed (Gradle 9.9.2, spotless 8.12.0, AGP 9.5.2, metro 1.6.0,
  lifecycle 2.11.1, `compose-bom` 2026.11.01, `navigation3` 1.2.2) were level at `mihon/main`
  `f8e30a8608`; `mihon/main` has since advanced on Gradle, AGP, metro and `compose-bom` (Gradle 9.9.4
  `786a041f90`, `coil` 3.7.0 `09dc01dfb6` and `firebase-bom` 35.3.0 `503dfcbc7f` are the new upstream
  Renovate commits in this window, kept out of the log by the identity filter; komikku's Renovate rows
  — e.g. `android.gradle` 9.4.1 `a877f16a9a`, `compose-bom` 2026.12.00 `d693ee5e0e`, Gradle 9.8.2
  `1b2f792515`, `materialKolor` 5.0.1 `2f0c649612` — are excluded the same way).
- **webgpuviewer fork AAR.** `32eb14c763`, `ede052af17`, `70c73c728b` and the two `imagedecoder` bumps are not
  picks: the fork vendors its own `komi-kun/webgpuviewer` AAR in `maven/` and tracks it through the
  `immersion-deps-sync` skill, so Maven bumps upstream do not apply.

## 5. Rows judged inapplicable — do not re-litigate

Each already carries a note in `cherrypick_log.md`; the reasons are:

- `c67a33f3d4` (mihon, "Remove unused sync scaffold"): every hunk touches columns the fork's SyncYomi
  path reads, so the "unused" scaffold is live here and the commit is inseparable from SyncYomi.
- `9410a1b019`, `8ecbb0f311` (tachiyomiSY, marker-convention docs): SY's own `// SY` prose. This fork
  uses `// KUN` / `// KMK` / `// SY`, so porting it would document the wrong convention.
- `e7dc95dba1` (tachiyomiSY, "Fix possible foreign key errors in migration"): it patches SY's
  `merged_new` / `search_metadata_new` rebuild, tables this schema never had — `43.sqm` here is the
  unrelated `updatesView` change, and the delete-orphans intent already exists in `49.sqm`.
- `cfeccaf08b` (mihon, "Remove unused code, resources and strings"): the symbols it deletes are live fork
  code — `NotificationReceiver` (13 Kotlin files), `WebGpuViewer`, `AppUpdateNotifier`, `DotSeparatorText`,
  `TachiyomiTextInputEditText` — so the removal does not apply. The 2026-10-28 "already present" verdict on
  this row was a false negative.
- `f8334d644e`, `a8ed0a7194` (tachiyomiSY crash guards): the fork has no `runBlocking` path and resolves
  `appGraph` lazily, so both crash paths are absent here.
- `df84ab89ee` ("Fix build"), `df041f0a04` ("Lint"): superseded — the fork already streams `decodeEntries`
  three times and carries the equivalent lint cleanup.
- `4df41cef63` (mihon, "Add agent instructions"): upstream's own `AGENTS.md`, not this repo's guide.
- `4b879d1ceb`, `007ec9a868`: release bookkeeping (`versionCode` bump, `v0.21.3`). The fork pins
  `versionCode` 83 and ships nightlies, so neither is a pick.
- `7a5632c013` and `e8977b4a66` ("Keep tab badges visible…" and its revert): the pair cancels out, and the
  fork keeps the re-applied version that landed as `b19c8abeba` / `2e3ea2a3f5`.
- `e432937015` (mihon, "Rewrite the agent instructions"): upstream's own `AGENTS.md`, not this fork's
  guide (same class as `4df41cef63`); the fork's guide is komi-kun-specific.
- `01ef70abfd` (komikku, "Stop a burst of transactions from deadlocking Dispatchers.IO"): the fork has
  no `AndroidDatabaseHandler` / transaction dispatcher; it uses `sqldelight-androidx-driver` 0.2.2.
- `d8119342ea` (komikku, pull-request skill): the upstream repo's `.claude/skills/pull-request` skill;
  the fork has no such skill or layout.

### 5.1 This sync's deferrals (2026-12)

The 51 rows that were not `O` at the 2026-12 review (§2.2) — 15 `?` and 36 `X` — grouped by reason;
each carries an `AI checked 2026-12-09` note in `cherrypick_log.md` (`dc7fe8dedb` was updated on
2026-12-17 after PR #123 ported it):

- **Dependency / tooling (11 `X` + 25 Renovate).** The fork pins its own, so these are not picks:
  `692fac7c94`, `0bc04f2123`, `e303b2c901` (mihon tooling/CI), `2c3fd3509b`, `a7d9aca6f4`,
  `b6d2512f31` (SY mihon-copy dependency/tooling), `07dac81d08`, `249346d836` (vendored `webgpuviewer`
  AAR), `ca85bf356a` (upstream's own `AGENTS.md`), `468ecb9c23` (Injekt still live — §4),
  `4564917851` (the "deleted" symbols are still live here). The other 25 deferrals in this reason are
  Renovate bumps the log's identity filter drops entirely (they never get a row).
- **Fork-ahead (7 `?`).** The fork already carries a divergent equivalent, so porting would regress it:
  mihon `dbc9af0098` (removing `Manga.copyFrom` breaks `SmartSearchMerge`), `824efae44a`
  (`TrackInfoDialog` rewritten for merged sources), `3866a85205` (vendored `webgpuviewer`); tachiyomiSY
  `28e15bf07b` (`KunRoutes` already carry serialized args); komikku `e1622b99af`, `6b5e905755`,
  `dea3d5bae9` (the KUN rolling-chunk page loader and per-page download jobs supersede the patched queue
  loader).
- **Deferred / subsumed (8 `?`).** `d705f8928d` (test churn inside `6bb1b8a360`), `f71d29ad8d`
  (spotless), `cb55335ffa` (imports), `dc7fe8dedb` (the SY-metadata→memo refactor, ~60-file churn),
  `a354d8e4a0` (marker prose), `31facfdeaf` (SY's `AGENTS.md`), `776c4e7b00` (subsumed by
  the KUN restore path), `b32a72ab35` (not needed — the fork's `createSourcePagingSource` already returns
  a fresh paging source).
- **Fork-owned / inapplicable (25 `X`, komikku).** `ef838f3420` (fork's single-repo versioning),
  `486007e349` (`cherrypick_log.md` content only — the fork's log is authoritative), `290efe1bc9`
  (doc-only), `bb9480a9c1` / `09569d23e8` / `6c45cee4cf` / `46e6a0e9c9` (a layout / `gradle/build-logic`
  / workflow / Compose-BOM assumption the fork does not share), `39266fe04f` (needs an absent
  `.claude/skills/…/sync_log_rows.py`), `f688c2278f` (a large rewrite onto the fork's 1177-line script),
  and `7499d64069`, `eed6e21532`, `9b29ed287f`, `f970740482`, `6a42c989c2`, `1cfdc05649`, `164c92154f`,
  `777e32622c`, `c665c0e377`, `7fc1cb03a4`, `f5707cdc88`, `9eedc71cef`, `d50d6142c0`, `f7232ce71b`,
  `b76f0a8bb6`, `593094c5c7` (fork-owned or inapplicable). A few of these — notably `bb9480a9c1` and
  `f688c2278f` — **need a decision** if the fork ever adopts the SY-placement layout or rewrites the
  script, so re-open them then rather than re-litigating now.

PR #121 `bbf8e94bbe` ("chore: upstream deferred items 2026-12", from branch
`chore/upstream-deferred-2026-12`) landed the 14 remaining `?` deferrals above — the 15th, `776c4e7b00`,
already landed as `O` in PR #120 — and `cherrypick_log.md` records the final disposition on each row:
one `Partial` port (`e1622b99af`, whose retry-of-a-failed-decode invariant was taken into the KUN
`HttpPageLoader.retryPage` while its per-page lock and permit stay fork-native), `b32a72ab35` confirmed
already present and marked `O`, and the remaining 12 SKIP (fork-ahead, fork-owned, or test / formatting
churn). PR #123 `2d0595bff8` then ported `dc7fe8dedb` (SY metadata→memo, migration `71.sqm`), which is
recorded `O` in the log; the `FlatMetadata` deferral text above describes what stood at #120.

## 6. `library_removal` is redundant — the fork's removal sync came first

The fork already synced library removals and un-read / lower-progress chapters before SY's
`78e6a65248` was ported: the owner built it in `5d0a67227d` (2026-10-14), `3991bd8537` (#43),
`c96b78491f` (#51, `data/src/test/java/tachiyomi/data/SyncRepositoryFavoriteTimestampTest.kt` —
`a removed favorite is still uploaded`) and `a52730100f` (#53). The mechanism is `favorite_modified_at`,
stamped on unfavorite and **never reset**, so a removed entry stays visible to the upload queries
(`getMangasToSync`, `getMangasModifiedSince`) unconditionally.

What `78e6a65248` genuinely added, and what to keep:

- the NULL-safe `IS NOT` comparisons for `remote_url` / `remote_description` in the
  `update_manga_version` trigger (`59.sqm:32-33`);
- history-only change detection in `needsRestore` (`app/src/main/java/eu/kanade/tachiyomi/data/sync/SyncDelta.kt:350`,
  `remote.history.any { … }`).

What it added that is redundant today: the `library_removal` table and the two
`OR id IN (SELECT manga_id FROM library_removal …)` terms
(`data/src/main/sqldelight/tachiyomi/data/manga.sq:235` in `getMangasToSync`, `:250` in
`getMangasModifiedSince`). Both triggers share the same `is_syncing = 0` guard, and the tombstone's
`old.user_favorite_at IS NOT NULL AND new.user_favorite_at IS NULL` is a strict subset of
`update_last_favorited_at_mangas`'s `new.user_favorite_at IS NOT old.user_favorite_at`, so every row the
tombstone names is already stamped. The table ships unreleased in `59.sqm` and is kept for SY parity, not
because anything depends on it.

**Latent trap.** If the fork ever ports SY `c54092f4b3` / `570974114c`, which drop `favorite_modified_at`,
removals silently stop being uploaded on a full sync unless the tombstone is promoted to the primary
mechanism in the same change. Do not port those commits standalone.
