# komi-kun – AI Agent Guide

**komi-kun** is a personal vendoring fork of **Komikku** (app name "Komikun"; `applicationId`: `app.komikun`, debug `app.komikun.dev`). Komikku is itself an Android manga reader (min SDK 26, target SDK 36, JVM target 17 / Kotlin) forked from **Mihon** + **TachiyomiSY**. Komikku is the project this fork was forked from and one of its three upstreams: it is cherry-picked from like Mihon and TachiyomiSY, not tracked forward. Mihon and TachiyomiSY are Komikku's upstreams (and therefore also reachable from here).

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

Dependency flow: `app` → `domain` → `source-api`; `data` implements `domain` repos. `:app` also depends on `:core:navigation` (the Navigation 3 wrapper), which depends on `:presentation-core` for shared Compose pieces (e.g. `isTabletUi()`); `:app` depends on the two **GPL-3.0** modules `:core:dictionary` and `:core:ocr`, which are independent and must **never** depend on each other (see [Licensing & native modules](#licensing--native-modules)).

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

**Images** – Coil 3 (`coil3.*`, `context.imageLoader`), configured in `App.kt`. No Glide/Picasso.

**Logging** – komi-kun / Komikku code: `xLogE()` / `xLog()` from `exh.log`. Mihon code: `logcat { }` from `tachiyomi.core.common.util.system`. Avoid raw `android.util.Log`.

---

## Licensing & native modules

komi-kun's upstream-derived code keeps its Apache-2.0 headers, but the Yomitan/dictionary/OCR port is **GPL-3.0-or-later** — the two GPL modules *and* every new app-level helper/test for the port — so the combined distribution is **GPL-3.0-or-later**. See `NOTICE` and `LICENSES/GPL-3.0-or-later.txt`; the top-level `LICENSE` states this in a short note above the retained Apache-2.0 text. The GPL-free seam files (listed in the implementation contract §1.3 and in `scripts/verify-gpl-free.sh`) are the only new files that stay Apache-2.0 — they must also *not reference* GPL code — so they can be contributed back to Komikku.

- **`:core:dictionary`** — the vendored `hoshidicts` C++ engine, added as a nested git submodule (`.gitmodules`; pin recorded in `core/dictionary/README.md`) and built with NDK/CMake behind a JNI bridge.
- **`:core:ocr`** — the OCR pipeline, running PaddleOCR **PP-OCRv6 small** models through an **ONNX Runtime** backend (MIT). `libpaddle_ocr.so` (our own Apache-2.0 JNI shim over ORT's C API) and its `libonnxruntime.so` / `libomp.so` runtime deps are **fetched, not built**: `./gradlew :core:ocr:fetchPaddleNativeLibs` reads `core/ocr/paddle-manifest.json`, verifies each file's SHA-256 and writes it into `core/ocr/src/main/jniLibs/<abi>/` (git-ignored). Models (`.onnx` + dict) download at runtime, opt-in and checksum-verified. Because ORT publishes `x86_64` and the ONNX graphs are architecture-independent, **OCR now works on `arm64-v8a`, `armeabi-v7a` and `x86_64`** — the old "OCR unavailable on x86_64" limitation is gone.
- **ABIs** — one set for every native artifact: `arm64-v8a`, `armeabi-v7a`, `x86_64`; 32-bit `x86` is dropped. Set identically in both modules' `ndk.abiFilters`, in `app`'s `ndk.abiFilters` and in `app/build.gradle.kts` `splits.abi`; the universal APK still carries all three. `splits.abi.include` alone is not enough — it only picks which split APKs exist, while the universal APK would still package every ABI a dependency ships (the AARs bring an `x86` set of their own).
- **`maven/`** — an in-repo Maven repository declared in `settings.gradle.kts` and holding the vendored `komi-kun/webgpuviewer` fork AAR (tag `ocr-accessors-2`, MIT). It exists because JitPack cannot build that AGP 9.x fork; delete `maven/` and its repository line once the accessors land upstream.
- **JNI symbols** — neither native bridge uses `RegisterNatives`: the JVM resolves `Java_<package>_<Class>_<method>` by name, so `./gradlew verifyJniSymbols` wraps `scripts/verify-jni-symbols.sh`, which derives that symbol for every `external fun` under `core/dictionary/src/main/java` and `core/ocr/src/main/java` and looks it up in the *exported* symbols of each module's `.so` (NDK `llvm-nm`, GNU `nm` fallback). The derived name escapes both parts — `_` → `_1`, `.` → `_`, `$` → `_00024` (a nested class *and* a `companion object`), `native_open` → `native_1open` — plus the `__<signature>` suffix for an overloaded native. The symbol must be exported in **every** ABI the module's `abiFilters` declares: the check is per ABI, and the failure names the ABI(s) that are short. A declared-but-not-exported native fails the gate, naming the declaration site; an export with no declaration is a warning. A missing library **fails** rather than skipping, and only the **Debug** artifact the task depends on (`externalNativeBuildDebug`, `fetchPaddleNativeLibs`) is read — a tree with only another variant is an error, not a fallback. An `external fun` the parser cannot read fails the gate instead of dropping out of it, and a modifier list split across lines (`external` on one line, `fun …` on the next) is refused too — it leaves no `external fun` token for the coverage count, so it is rejected rather than silently skipped. `@JvmName` (which renames the JVM entry point) is rejected, not honoured: the remediation is to remove the annotation (it cannot apply to a member function anyway) or to teach `declarations_in()` to derive the symbol from it — the allow-list cannot clear it, because it is consulted only after that exit. The ABI list is the **union** of every `abiFilters += listOf(…)` in the module file (a second, per-variant list can only widen the checked set), and an `abiFilters` shape the script cannot read is an error rather than a guess — a module that declares no `abiFilters` at all included. The newest Debug candidate is picked with GNU `find -printf`, so the gate exits 2 up front (naming the requirement) when `find` is not GNU — on macOS, `gnu-find`/`gfind` first on `PATH`, or run on Linux — instead of reporting a misleading missing library. **Signature drift is out of scope**: JNI binds a non-overloaded native by name alone, so a changed parameter list or return type keeps the name and passes — and nothing on the host covers it, because the module unit tests never load these Android-ABI `.so`s; the mitigation is device-side only (`-Xcheck:jni`, or a behavioural test running on a device). A deliberate forward declaration (a stub that catches `UnsatisfiedLinkError` itself) is recorded with a reason in `scripts/jni-symbol-allowlist.txt` and printed as a warning on every run; the script's self-test (`scripts/test-verify-jni-symbols.sh`, fixtures in `scripts/test-fixtures/jni-symbols/`) runs right after the real-tree pass, and CI runs both (`.github/workflows/build_pull_request.yml`, `build_push.yml`).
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
- Data layer: `ReaderOcrBlockLoader.ensureLoaded()`/`redoOcr()` (so no `.mokuro` sidecar, cache or engine read happens) and `OcrWorker.doWork()` (off returns success and leaves the persisted queue untouched). A forced redo writes the **internal cache only** — it does not rewrite a baked `.mokuro`, so clearing the OCR cache, or an external `.mokuro` consumer, still sees the pre-redo volume (documented on `redoOcr`; a re-download replaces it).
- Download pipeline: `Downloader` **always** maintains the queue metadata (`markChapterReadyForOcr` runs even while off, so a chapter queued earlier is promoted instead of stranded at `WAITING_DOWNLOAD`), but `OcrRuntimePolicy.downloadActions` gates the actions — no auto-queue and no `OcrWorker.start` while off, and promotion alone never starts a run. `MainActivity.ResumeOcrQueue()` starts the worker only when the switch is on **and** `OcrQueueWorkProbe` finds runnable (`PENDING`/`PROCESSING`) work in the persisted queue — so a cold start or rotation with an empty, error-only or waiting-download queue starts nothing — which is how promoted/`PENDING` tasks drain after a re-enable. `OcrWorker.doWork` applies the same two checks before raising its foreground notification.
- Inline OCR while downloading (opt-in, `autoOnDownload`): when the switch is on, `pref_ocr_auto_on_download` is set, the per-manga source policy both persists results and reads a `.mokuro`, and the selected model release is installed and working (`OcrRuntimePolicy.shouldOcrInline`, whose two expensive inputs — the model manifest and `OcrEngine.isAvailable()`, which initialises the native engine — are suppliers asked only after every cheap input holds), `InlineChapterOcr` recognises each page from the temp file the downloader just wrote — on the session's own scope, borrowing the **app-wide** permit pool (`parallelOcrLimit` is a global cap on decoded page buffers held and cache writes in flight, not one per chapter/source; it covers inline sessions only — the queue runner caps its own chapters with the same preference and the reader takes no permit — while native inference is separately capped process-wide by `PaddleOcrEngine.inferPermits`), never holding a download slot — persisting each page through `OcrManager.recognizeDownloadedPage` (cache first, then engine, same cache key/variant as the queue and the reader; an empty recognition is **not** cached, matching `recognizeAndCache`, but still bakes as `"blocks": []`). A chapter whose every page was recognised gets `<chapterDirName>.mokuro` baked into its temp directory (so it ends up inside the CBZ, or in the chapter folder), which the reader then finds **inside** the artifact; the promoted queue task is dropped instead of re-running — but only when every page was recognised **and** the artifact holds exactly that many images (a split page would shift a position-mapped volume, so it is not baked). Each page's **recognition** is bounded on its own (60 s, started once it holds a permit, so time spent queued behind other chapters of the same batch is never charged); a page that blows it fails that page only, and the chapter is simply not baked. `InlineOcrSession.bake` keeps a generous wall-clock safety net (page count × that budget × 6, capped at 2 h) only for a native call that never returns at all, so a released-permit deadlock cannot leave the chapter `DOWNLOADING` forever — it is not the work budget. While every page is on disk and only the tail remains (bake, `ComicInfo`, the archive) the chapter is flagged `Download.postProcessing`: the ongoing notification switches to **indeterminate** progress instead of a frozen 100 %, and `Downloader.stopLocked` puts such a chapter back to `QUEUE` instead of `ERROR` — so the network watchdog (which stops the downloader when the connection drops) can never report a network failure for a chapter that only needed to finish. The flag is cleared in a `finally`. The baked volume declares its pipeline in three additive keys (`komi_cache_generation`, `komi_cache_signature`, `komi_model_identity`, from `OcrManager.currentProvenance()` — the same three parts the internal cache key uses, so replacing the model files without changing the selection is stale too), and the reader ignores a sidecar whose declared values differ from the running ones — so an engine/model change makes the volume stale instead of serving old boxes forever; a volume that declares nothing (every foreign `.mokuro`) is accepted. `title_uuid` is per manga, `volume_uuid` per chapter. Anything short of that (gate closed, a page failed, a bake error) leaves today's behaviour untouched and never fails or `ERROR`s the download.
- Model selection (detector × recogniser): `OcrPreferences` (`pref_ocr_det_model` — default `DIALOGUE` — × `pref_ocr_rec_model`) resolves to one **release** tag (`ModelRelease`), and every release publishes identically named files, so `ModelDownloader` records the installed tag in `paddle_ocr/installed-release.txt` and nothing treats "the file exists" as "the selected weights are installed". `PaddleOcrEngine` keys its reload on that marker **plus the model files' own length/mtime** (`installedModelIdentity`), never on the selection — so a replaced file always forces a reload and the engine can never report a release for bytes it did not load. A trigger whose pass finished on a superseded selection keeps going (bounded) until the selected release is installed. `MainActivity.MigrateOcrModels()` is the one-shot upgrade migration: switch on **and** a marker naming another release, or model files with no marker at all, → one download per process off the main thread; a fresh install (no files) still uses the manual download, and a failed migration toasts the existing `ocr_not_ready` string. OCR result caches are keyed by `ENGINE_CACHE_GENERATION` **and** an always-non-empty release-derived `OcrPreferences.cacheSignature()`, so SFX-detector pages are never served as dialogue.
- The GPL services (`:core:dictionary`, `:core:ocr`) additionally gate their own public entry points, so the app gates are defence in depth rather than the only gate.

Enabling later is always discoverable: the Dictionary entry returns in More as soon as the switch is on (or in the navigation bar if enabled), and both settings screens keep the master visible while the feature is off.

---

## Backup protobuf field numbers

Backup and sync payloads are protobuf (`app/src/main/java/eu/kanade/tachiyomi/data/backup/models/`). A `@ProtoNumber` is a **permanent wire identifier**: changing it makes existing backups and peers decode the field as a different type or lose it entirely. Renumbering a field that has ever shipped is forbidden.

### Upstream ownership

| Range | Owner |
|-------|-------|
| `1-18`, `100-113` | Mihon |
| `600-603` | TachiyomiSY |
| `610` | Komikku |
| `800-805` | J2K, via SY (`803` is skipped: earlier builds used a duplicate) |
| `900` | Komikku |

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

**Parallel builds.** When more than one build/agent runs in the same project directory, serialise Gradle with a shared lock so the daemon and the git index never race: `flock /tmp/opencode/gradle.lock ./gradlew <tasks>`. The Yomitan/OCR port follows this convention (`docs/design/implementation/AGENT-RUNBOOK.md`).

**Workflows** (`.github/workflows/`):
- `build_pull_request.yml` – PR validation: dependency review → wrapper validation → `spotlessCheck` → `assembleNightly` → `testDebugUnitTest` → APK signing (authorized forks)
- `build_push.yml` – push to `master`: full build + signing
- `build_nightly.yml` – **the release path**: manual dispatch on `master` → signed `assembleNightly -Pdist=ci` → a prerelease tagged `r<commit-count>` (4 APKs). See the `nightly-release` skill.
- `build_release.yml` – optional `v*`-tag stable build; **dormant** (this fork ships nightlies only)
- `build_benchmark.yml` – manual benchmark builder
- `opencode_review.yml` – OpenCode automated PR review: runs on non-draft same-repo PR open / ready-for-review and on `/oc review` or `/opencode review` comments (no run on `synchronize`). It installs a **pinned OpenCode v2 CLI** (version + npm sha512, no `@latest` action) and runs `opencode run --format json` with the read-only `opencode-review` agent, so the model output is captured by the step and **no issue comment is created**. `.github/scripts/post_opencode_review.py` parses the JSONL stream and posts one `github-actions[bot]` review with a summary body (optionally Mermaid) and inline diff threads, falling back to the `opencode-repair` agent if the final message is malformed. The agent reads `build/opencode-review/pr.diff`; its step budget scales with PR size (50–120). Tooling PRs need the `review-tooling` label to self-review, and their parser tests run in a separate secret-free job. Agent definitions live in `.github/opencode-review/*.md`.

**Releases are nightlies.** There is no stable channel and the version numbers carry no meaning: the nightly `versionName` is `1.14.1-<commit-count>` (the commit count is the version), `versionCode` stays `83`, and the in-app updater matches the `r<count>` tags and offers an update when the release count exceeds the installed build's `COMMIT_COUNT`. `CI_SETUP.md` documents the setup and the `nightly-release` skill documents cutting one.

---

## Tests

- **Framework:** JUnit (Jupiter) + Kotest assertions + MockK
- **Locations:** `domain/src/test/`, `app/src/test/` (e.g. `app/src/test/java/mihon/core/migration/MigratorTest.kt`). No broad UI test suite — focus on domain and critical logic.
- **Single class:** `./gradlew :domain:testDebugUnitTest --tests "*.ClassName"`
- **Instrumented (device) test:** `app/src/androidTest/` holds exactly one — `OcrBakeArchiveTest`, the OCR bake's archive round trip (plain/encrypted CBZ through `ZipWriter`, read back through `archiveReader`/`ArchiveChapterAccess`, plus the folder-mode rename), which cannot run on the JVM because libarchive, the AndroidKeyStore-backed `CbzCrypto` password and `UniFile` need a device. It needs `androidx.test:runner`/`:core`/ext:junit (declared as `androidTestImplementation` in `app/build.gradle.kts`) and is run **locally only** — CI does not dispatch an emulator: boot a headless AVD (`emulator -avd <x86_64 AVD> -no-window -no-audio -gpu swiftshader_indirect`, wait for `sys.boot_completed`) and `./gradlew :app:connectedDebugAndroidTest`.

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
- `NOTICE`, `LICENSES/GPL-3.0-or-later.txt` – licensing artifacts for the GPL dictionary/OCR port
- `scripts/verify-gpl-free.sh` – `verifyGplFree` GPL-free boundary check
- `scripts/verify-jni-symbols.sh` – `verifyJniSymbols` JNI symbol/ABI drift check (+ `scripts/jni-symbol-allowlist.txt`, self-test `scripts/test-verify-jni-symbols.sh` with fixtures in `scripts/test-fixtures/jni-symbols/`)
- `core/dictionary/README.md`, `core/ocr/README.md` – pins, layout and provenance for the GPL native modules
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
- **First build is slow** – it downloads ~1 GB of dependencies; later builds use the Gradle cache.
