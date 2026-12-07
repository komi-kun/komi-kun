# 03 — OCR (PaddleOCR + `.mokuro`) implementation plan

Status: **plan** · Branch: `feat/introduce-ocr-and-yomitan` · Owner: this doc
Scope: the **OCR track** of `docs/design/yomitan-manga-ocr-port.md` (§6, §7.1–§7.2, phases 3–5).
Depends on: `01-architecture-build.md` (engine module + build flags) and `04-reader-integration.md`
(reader overlay + `OcrViewport` host) — interface needs are flagged inline with `⚠ IFACE-01` /
`⚠ IFACE-04`. `01` now exists: this plan **adopts its module/package layout** (`:core:ocr`,
`core/ocr/`, `mihon.core.ocr`, `di/OcrBindings.kt`, `overlay/OcrViewport.kt`, `merge/LineMerger.kt`)
and records two **conflicts** with it in §1.5 (licensing) and §2.5 (ABI/provenance).

**Fixed decisions (from the design + task):** PaddleOCR directly (Apache-2.0) + `.mokuro`; **drop**
cloud Google Lens and on-device Google Lens; OCR runs off the **page byte stream / cached file**, not
the view bitmap; overlay drawn in komi-kun's existing Compose overlay layer (`compose_overlay`), not by
subclassing SSIV; combined work is GPL-3.0 with `// KUN` markers and `i18n-kmk` strings.

**Reference revision.** `Chimahon/chimahon` @ `f85c063` ("chore: release v2.4.6",
2026-09-28), local clone at `/tmp/opencode/chimahon`. All `path:line` refs below are that revision.
Note: the installed Chimahon is **more integrated** than the design doc assumed — it already has
persistent OCR cache, `ReaderOcrSource`, a DB `ocr_ready` column, `.mokuro` download, and a parallel
OCR queue. Pin this revision in the port PR and re-diff if it moves.

---

## 0. One-paragraph summary

Vendor Chimahon's **engine-agnostic OCR layer** (`chimahon/ocr/**`, minus the Lens pieces) as-is into a
new GPL `:core:ocr` module; port the **Paddle engine** (`PaddleOcrEngine.kt` + a JNI shim we build) and
replace Chimahon's opaque GPL binary release with **our own reproducible, checksummed, Apache-2.0
artifact**; port the **app orchestration** (`OcrManager`/`OcrStore`/`OcrCacheManager`/`OcrJob`/
`ModelDownloader`) to **Metro**; expose OCR results to the dictionary popup through a thin
`ReaderOcrHost`/`OcrViewport` boundary so the reader files that must stay Apache-2.0 never import the
GPL module.

---

## 1. Component inventory — copy as-is vs adapt

### 1.1 Engine-agnostic — **copy as-is** (pure Kotlin, no Lens)

Source root `chimahon/src/main/java/chimahon/ocr/`. These are the reusable IR + algorithms.

| File | Key symbols (`path:line`) | Action |
|---|---|---|
| `OcrEngine.kt` | `OcrEngine` interface `:3-6` (`suspend recognize(bytes, language): List<EngineLine>`) | copy |
| `EngineLine.kt` | `NormalizedBBox` `:5-16`, `WritingDirection` `:18`, `EngineLine` `:24-32`, factory `:37-59` | copy |
| `OcrLanguage.kt` | `OcrLanguage` enum `:3-52`, `prefersVertical`/`prefersNoSpace` `:51-55` | copy |
| `OcrResult.kt` | `BoundingBox` `:3-9`, `OcrResult` `:11-17`, `RawChunk` `:19-26`, `MergeConfig` `:33-45` | copy |
| `OcrBlockData.kt` | `OcrLineGeometry`/`OcrBlockData`/`OcrPageData` (serializable cache DTO) `:6-42` | copy |
| `OcrPreprocessor.kt` | `OcrPreprocessor.clean` `:16-39` (punctuation collapse) | copy |
| `OcrBitmapDecoder.kt` | `decode` `:10-24` (uses `tachiyomi.decoder.ImageDecoder`) | copy |
| `ImageChunking.kt` | constants `:9-13`, `ImageChunk` `:15-22`, `splitImageIntoChunks` `:24-56`, `prepareForOcr` `:62/:95`, `resizeToMaxPixels` `:120`, `normalizeFromChunk` `:164`, `dedupeChunkBoundaryResults` `:179`, `processImageWithChunks` `:241/:251` | copy |
| `OcrHitTester.kt` | `findBlock` `:41-57`, `contains` `:59-74`, `hitCharacter` `:80-120`, `hitLines` `:123-146`, `isLineVertical` `:149-159` | copy |
| `OcrTextOverlayPainter.kt` | font-fit algorithms `drawHorizontal` `:41-78`, `drawVertical` `:80-124` | **adapt** — Android `Canvas`→Compose `DrawScope` (see §3.4) |
| `OcrLookupText.kt` | `isOcrLookupStartChar` `:6-20`, `extractOcrLookupText` `:23-31`, whole-word/scan-resolution helpers `:46-104`, `isOcrAllowedForLanguage` `:111-119`, `extractWholeWord` `:127-137` | copy |
| `OwOCRMerger.kt` | `object OwOCRMerger` `:19` (1261 LOC — line merge, furigana filter, reading order) | **port via seam** (§3.3) |
| `CropPresets.kt` | `CropPresets` `:3-26` | **defer** (Anki crop only; not OCR) |
| `Mokuro*.kt` | `MokuroModels` `:6-30`, `parseMokuro` `:10-14`, `resolveMokuroPage` `:9-35`, `convertMokuroBlocks` `:3-45`, `Mokuro` facade `:3-11` | copy as-is (§4) |
| `Lens*.kt` | `LensClient` `:1-417`, `LensProto`, `LensMerger` `:1-416`, `LensImageProcessor`, `LensConstants` | **DROP** |

### 1.2 Paddle engine — **adapt** (native + ABI)

`chimahon-local-ocr/src/main/java/chimahon/local/ocr/PaddleOcrEngine.kt`:

- `PaddleOcrOptions` `:25-31`, `PaddleOcrResult` `:33-46`.
- `PaddleOcrEngine` `:48-393`: `init` `:101-141` (loads libs by **absolute path** from app storage
  `:112-121`), `recognize` `:145-171` (bounded by a **companion-wide** semaphore + `lock`;
  `INFER_PERMITS` `:83-84`), `parseOutput` `:213-294` (parses `TIMING|`/`LINE|` protocol `:229-281`),
  `quadRotation` `:304-317`, `detectPerformanceCores` `:372-392`, JNI `nativeInit/nativeProcess/
  nativeRelease` `:347-365`.
- Model constants `:69-74` (`manga_det_fp16.{param,bin}`, `manga_rec_fp16.{param,bin}`,
  `ppocrv6_dict.txt`); ABI gate arm64-v8a/armeabi-v7a `:93-97`.
- `chimahon-local-ocr/build.gradle.kts` `:1-35` builds **only** `lens_asset_init` (`:8`) — i.e. the
  Paddle `.so`'s **source is not in the repo**; it is downloaded prebuilt (§2).

### 1.3 App orchestration — **adapt** (Injekt → Metro)

`app/src/main/java/eu/kanade/tachiyomi/data/ocr/`:

| File | Key symbols | Action |
|---|---|---|
| `OcrManager.kt` | class `:43-52`, `queueState` `:80-81`, `queueChapters` `:110-146`, `markChapterReadyForOcr` `:148`, `runPendingQueue` `:291-373`, `processTask` `:462-777`, per-page loop `:538-678`, page-bytes→OCR `:571-633`, retry pass `:680-751`, image providers `:794-919`, `OcrQueueItem` `:920-927`, `OcrQueueStatus` `:929-936` | port + Metro |
| `OcrStore.kt` | `OcrStore` `:11-153` (SharedPreferences JSON), `OcrTask` `:161-170`, status helpers `:172-185` | port + Metro |
| `OcrCacheManager.kt` | package `chimahon.ocr`(!) `:1`, `saveOcrBlocks` `:92`, `loadOcrBlocks` `:126`, `hasOcrData` `:157`, delete `:183/:210`, `getReadableSize` `:237`, `clear` `:253`, `ChapterLocation` `:272-273`, dir/CBZ/internal persistence `:298-493`, `OcrChapterData` `:555-557` | port + Metro |
| `OcrJob.kt` | `CoroutineWorker` `:23-81` (WorkManager, foreground) | port + Metro |
| `ModelDownloader.kt` | class `:22-25`, release base `:27-28`, `isPaddleDownloaded` `:41-44`, `requiredPaddleFiles` `:65-77`, `triggerPaddleDownload` `:89-97`, `importFromUri` `:168-177`, `extractZip` `:179-197` | **rewrite** (§2) |
| `OcrEngineSelector.kt` | `OcrEngineType` `:16-31`, `recognizePage` overloads `:33-181`, paddle branch `:72-101` | **simplify** to Paddle-only |
| `PaddleOcrBridge.kt` | reflection bridge `:11-60` | see §2.4 |
| `LocalOcrBridge.kt` | Lens bridge `:11-60` | **DROP** |

### 1.4 Reader overlay — **adapt** (SSIV subclass → Compose layer)

`app/src/main/java/eu/kanade/tachiyomi/ui/reader/viewer/`:

- `OcrTextBlock.kt` `:1-241` — viewer model + `fullText`/`orderedFullText`/`displayText`
  `:47/:57/:66`, `orderedLineIndices` (reading order) `:123-140`, `uniformCharOffset` `:180-219`,
  `trimLineOverlap` `:227-240`. **Copy** — pure logic, unit-testable.
- `OcrCoordinateMapper.kt` `:19-353` — `mapToSplit` `:36`, `mapToMerged` `:88`, `mapToCropped` `:142`,
  `remapSeamAugmented` `:168`, `mapToSplitAndMerge` `:210`, `mapToRotated` `:263`,
  `mapWithCenterMargin` `:302`, `remapToCanvas` `:340`. **Copy** — these are the per-page
  normalized-space transforms; they are **viewer-agnostic** and slot under `OcrViewport` (§3.5).
- `OcrSubsamplingImageView.kt` `:49-545` — `extends SubsamplingScaleImageView`; `onDraw` `:101`,
  `drawOcrBlock` `:132`, `drawOcrTextBox` `:205`, `getLineRect` `:302`, `getLineSubstringRect` `:319`,
  `getMatchedWordRect` `:347`, `drawVerticalOcrText` `:399`. **DROP the SSIV subclass**; **reuse the
  drawing math** (`sourceToViewCoord` → replace with `OcrViewport`; vertical/horizontal layout +
  highlight rects are reusable).
- `OcrLookupPopup.kt` `:129` (`@Composable OcrLookupPopup`, 62 KB). **Do not port into OCR** — it is a
  dictionary UI concern (handled by the dictionary track); OCR supplies the request (§6).
- Callers: `ReaderPageImageView.kt` OCR state `:91-171` (`onShowOcrPopup` `:156`, `setOcrBlocks` `:769`,
  SSIV creation `:569`), `PagerPageHolder.kt` callbacks `:128-136` + `loadOcrWithTransform` `:729-745`,
  `WebtoonPageHolder.kt` (same shape).

### 1.5 ⚠ Conflict with `01-architecture-build.md` — module licence

`01` places OCR in **`:core:ocr` (`core/ocr/`, `mihon.core.ocr`) and marks it Apache-2.0 /
"GPL-free → upstream-contributable"** (`01` §1.1, §1.3). This plan's fixed decision is different:
the combined work is **GPL-3.0** and the task explicitly allows **copying `chimahon/ocr/**` as-is**
("licensing now permits reuse").

These cannot both hold:

- **`OwOCRMerger.kt`, `OcrTextOverlayPainter.kt`, `OcrHitTester.kt`, `OcrTextBlock` ordering,
  `ImageChunking`, `OcrLookupText`, `Mokuro*`** are **derived from GPL-3.0 Chimahon**. Copying any of
  them makes `:core:ocr` a **GPL-derived** module — it cannot be Apache-2.0, and files in it cannot be
  contributed back to Mihon/Komikku.
- Only **our own** additions (Metro bindings, the JNI shim over ONNX Runtime, the Compose overlay glue)
  are cleanly Apache-2.0.

**Resolution (recommend to `01`):** keep the module split and the **one-way dependency rule**
(`:core:ocr ∌ :core:dictionary`) and the path/package names, but **change `:core:ocr`'s licence to
GPL-3.0** (derived) and move the "upstream-contributable" claim to the **reader-side interface glue
only** (§7.1). Alternative if `01` insists on an Apache `:core:ocr`: clean-room reimplement the
Chimahon-derived files (merger especially, §3.3) — more work for no licensing benefit under the
adopted GPL decision. **Settle this before scaffolding**; if `01` keeps it Apache, every "copy as-is"
in §1.1 becomes a reimplementation.

---

## 2. Native `.so`s (ONNX Runtime) + det/rec models — reproducible, permissive source/build/host

**Problem.** Chimahon downloads `https://github.com/Chimahon/chimahon-local-models/releases/download/
v2.5/paddle-ocr.zip` (`ModelDownloader.kt:27-31`) containing `libpaddle_ocr.so` (+ `libomp.so`,
`libc++_shared.so`) and `manga_*` models. The JNI `.so` **source is not in Chimahon's repo** (its CMake
only builds `lens_asset_init`, `build.gradle.kts:8`). So "copy their release" is not reproducible, and
hot-linking a third-party GPL release is fragile. We need **our own** artifact.

### 2.1 Decision

Ship a **`komi-kun/komi-kun-ocr-models`** release (or GitHub Packages) built by **our CI**, containing:

1. `libpaddle_ocr.so` — **we write** a small JNI shim (`ocr-jni/`) that reproduces
   `nativeInit`/`nativeProcess`/`nativeRelease` (`PaddleOcrEngine.kt:347-365`) against
   **ONNX Runtime** (MIT, loaded dynamically through its ABI-stable C API) + **PaddleOCR** deploy/lite
   post-processing (Apache-2.0), emitting the same `TIMING|`/`LINE|` text protocol (`:229-281`) so
   `PaddleOcrEngine.kt` stays near-unchanged. A forward-compatible `nativeGetOrtError(): String` accessor
   is declared in Kotlin as a stub (catching `UnsatisfiedLinkError` until exported by the pinned native shim).
2. `libonnxruntime.so`, `libomp.so` — ONNX Runtime's republished per-ABI shared library (MIT) and the
   Android NDK OpenMP runtime (`libomp.so`, Apache-2.0 WITH LLVM-exception; required by opencv-mobile's
   `parallel_for_`, not by ONNX Runtime). `libc++_shared.so` **is** shipped in the release but is
   deliberately **not listed in `paddle-manifest.json` / not fetched into `jniLibs`**: AGP already
   packages the NDK copy via `:core:dictionary`'s `-DANDROID_STL=c++_shared`, and a second copy collides
   at app merge. (Matches `00-implementation-contract.md` §1.7 and `core/ocr/README.md`.)
3. Models: **official PaddlePaddle PP-OCRv6 `small`** ONNX exports (Apache-2.0) —
   `ppocrv6_small_det.onnx`, `ppocrv6_small_rec.onnx` (unified ja/zh/en CTC, `h=48`) and
   `ppocrv6_small_dict.txt`. The `manga_det_fp16`/`manga_rec_fp16` Paddle-Lite fine-tune is **no longer
   used**; see `ort-v6-migration.md`.

### 2.2 Alternatives considered

| Option | Verdict |
|---|---|
| Hot-link/re-host Chimahon's `v2.5` zip | ❌ not reproducible, opaque provenance, third-party hosting |
| Reuse `ocrtest` (Chimahon's reference project) | ❌ source not public |
| Official PaddleOCR Android demo `.so` | ⚠️ usable but API/output mismatch; still needs adaptation |
| **Build our JNI over ONNX Runtime + official models (chosen)** | ✅ reproducible, MIT/Apache-2.0, own hosting |

### 2.3 Concrete requirements

- **ABI:** `arm64-v8a`, `armeabi-v7a`, `x86_64` (matches the manifest and `PaddleOcrEngine`); ONNX
  Runtime publishes all three and the ONNX graphs are architecture-independent, so x86_64 is supported.
- **Hosting:** pinned release tag (e.g. `ocr-models-v5`); a `manifest.json` with per-file
  **SHA-256**, byte size, ABI, and SPDX id (`MIT` for ONNX Runtime, `Apache-2.0` for Paddle + our `.so`;
  NDK runtime libs under their terms). **`ModelDownloader` must verify checksums** (Chimahon does not —
  §7 R2).
- **Delivery:** **runtime download, user-opt-in** (Chimahon's model) + an **import-from-file** path
  (`ModelDownloader.importFromUri:168`, kept, but checksum-gated). Do **not** bundle in the APK
  (size + ABI splits); expose a "Download OCR models" CTA in `SettingsOcrScreen` and post-onboarding.
- **Size budget:** record actual sizes in the manifest; expect low-tens-of-MB per ABI `.so` + a few
  MB of ONNX models + small dict. Cap the model download UX accordingly.
- **Load path:** keep Chimahon's **absolute-path** `System.load` (`:112-121`) so the `.so` can live in
  app storage; keep the STL → OpenMP → ONNX Runtime → engine ordering (`:109-116`).
- **License paperwork:** ship `NOTICE`/`LICENSE` in the OSS-licences screen (PaddleOCR, ONNX Runtime,
  opencv-mobile, Clipper, NDK runtime, our JNI). The engine `.so` we build is Apache-2.0; combined APK
  is GPL-3.0.
- **CI:** build the `.so` with `cargo`-free CMake + NDK (AGP 9.4 default r28.2.x) in the models repo,
  publish on tag; the app build consumes the manifest, not the toolchain. ⚠ IFACE-01: `01` §5.4 keeps
  the `.so` in `core/ocr/src/main/jniLibs/<abi>/`; agree whether `:core:ocr` builds it or only
  consumes a fetched AAR/artifact (see §2.5).

### 2.4 Kotlin side in komi-kun

Keep `PaddleOcrEngine.kt` and its JNI signatures (`nativeInit`, `nativeProcess`, `nativeRelease`, plus
the forward-compatible `nativeGetOrtError` stub); **drop** `PaddleOcrBridge`'s reflection
(`PaddleOcrBridge.kt:24-31`) — with a compile-time module dependency we can call
`PaddleOcrEngine(context)` directly. Keep the `OcrEngine` interface (`OcrEngine.kt:3-6`) and the
`PaddleOcrOptions` defaults (`:25-31`).

### 2.5 ⚠ Reconciliation with `01` §5.4 / §5.5

- `01` §5.4 recommends **option A** (pinned, checksummed `libpaddle_ocr.so` in
  `core/ocr/src/main/jniLibs/<abi>/` fetched by a Gradle task; models at runtime) or **option B**
  (build + publish an AAR). This plan's §2.1 (own release + `manifest.json`) is **compatible with A**:
  use A now, keep B open. Whichever is chosen, the artifact must be **ours/checksummed**, not
  Chimahon's `v2.5` zip.
- **ABI mismatch:** `01` §1.2/§5.5 uses `arm64-v8a, x86_64` (engine-module parity), but Chimahon's
  Paddle build supports **`arm64-v8a`, `armeabi-v7a`** only (`PaddleOcrEngine.kt:93-97`). Decide:
  (a) extend our Paddle build to `x86_64` (emulator/CI convenience) or (b) align OCR to
  `arm64-v8a` + `armeabi-v7a` and let 32-bit/x86 gracefully degrade. **Recommend (a) for CI** plus
  keep `armeabi-v7a` for devices; record the final ABI set in the `manifest.json`.
- **Models:** `01` puts only the `.so` in `jniLibs`; models stay **runtime-downloaded** — matches §2.3.
  `01` §5.6 lists Paddle's `.so` in `keepDebugSymbols`; do the same for `libpaddle_ocr.so`.

---

## 3. OCR data model, merging, reading order, hit-testing, seams

### 3.1 Normalized boxes

Keep `NormalizedBBox` 0–1 (`EngineLine.kt:5-16`) and `EngineLine` (`:24-32`) as the **only** engine
output contract. All coordinates are axis-aligned normalized; `rotation` is folded to `[-π/4, π/4]`
with a `0.05 rad` deadband (`PaddleOcrEngine.quadRotation:304-317`). This decouples engine from
renderer/cache and lets `.mokuro` (pixels) share the same IR by dividing by `img_width/height`
(`MokuroConverter.kt:24-27`).

### 3.2 Cache DTO & key generation

Persist `OcrBlockData`/`OcrPageData`/`OcrLineGeometry` (`OcrBlockData.kt:6-42`) via kotlinx
serialization; mapper between DTO and the viewer's `OcrTextBlock`
(`OcrCacheManager.kt:495-521`). Keep `language` on the page/block (needed for scan-resolution and
language gating, §6).

Cache keys are scoped with an engine generation suffix and threshold signature (`OcrManager.kt:388`):
`<base>-v9[-<signature>]`. The `v9` generation token prevents stale caches from older engines/models
(e.g. Paddle-Lite / PP-OCRv5 or pre-filter v6–v8) from masking current PP-OCRv6 results across app upgrades. Non-default detector
thresholds (`DEFAULT_DET_PIXEL = 15`, `DEFAULT_DET_BOX = 25`, `DEFAULT_DET_UNCLIP = 140`) and
the recognizer confidence floor (`recConfidenceFloor`, `DEFAULT_REC_FLOOR = 35` / `0.35f`, filtered in Kotlin post-processing)
are appended to the variant so slider changes invalidate old results without manual cache clearing.

### 3.3 Merging (`OwOCRMerger`) — port behind a seam

OwOCRMerger (`OwOCRMerger.kt:19`, 1261 LOC) does line grouping, furigana filter, paragraph joining,
center-aligned support, reading order. **Port it** (GPL accepted) but wrap it:

```kotlin
// KUN -->
interface OcrLineMerger { fun merge(lines: List<EngineLine>, imageW: Int, imageH: Int): List<OcrTextBlock> }
// KUN <--
```

Reasons: it is the highest-risk file, and the seam lets us unit-test against fixtures and swap later.
`MergeConfig` (`OcrResult.kt:33-45`) already parameterises it. Prefer feeding merger output straight to
the cache DTO to avoid Chimahon's double `OcrTextBlock` types (`OcrManager.kt:834-852` vs
`chimahon.ocr.OcrTextBlock` — unify to one).

### 3.4 Overlay painting

Chimahon paints with `Canvas` inside an SSIV subclass. We paint in the **Compose overlay**
(`compose_overlay`, `reader_activity.xml:27`, host `ReaderActivity.kt:309`). Reuse the font-fit
**algorithms** from `OcrTextOverlayPainter.kt:41-124` (binary-search font size, per-char layout,
highlight ranges) rewritten against `DrawScope`/`TextMeasurer`, plus the vertical-char rotation set
(`OcrSubsamplingImageView.kt:461-490`). ⚠ IFACE-04: the Compose overlay slot + `DrawScope` →
image-normalized transform must come from `04-reader-integration.md`.

### 3.5 Hit-testing + coordinate mapping (the `OcrViewport` boundary)

- Hit math is pure: `OcrHitTester.findBlock/contains/hitCharacter/hitLines/isLineVertical`
  (`OcrHitTester.kt:35-159`). Tap point and boxes must be in the **same normalized space**.
- `OcrCoordinateMapper` (`:19-353`) converts between page-relative normalized spaces (split/merged/
  rotated/cropped). Copy as-is.
- The **view↔image** transform is the only viewer-specific part. ⚠ IFACE-04: `04` owns
  `OcrViewport { fun imageNormalizedToScreen(block): RectF; fun screenToImageNormalized(pt): Offset }`,
  declared at `mihon.core.ocr` `overlay/OcrViewport.kt` (`01` §1.3); the **implementations** live in
  the viewer modules and are injected. Our plan: implement `OcrViewport` for (a) SSIV pager
  (`sourceToViewCoord`, as in `OcrSubsamplingImageView.kt:146-150`), (b) webtoon strip, (c) WebGPU
  paged/continuous via the fork's accessors (`WebGpuViewer.kt:958-970` today discards the normalized
  `onLongTap` offset — it must be **retained**; komi-kun `WebGpuViewer.kt:968`).
- Vertical detection heuristic: `isLineVertical` (`:149-159`) = block-vertical OR aspect > 1.2.
- Reading order: `OcrTextBlock.orderedLineIndices` (`OcrTextBlock.kt:123-140`) — vertical: sort by
  `centerX` **descending** then `ymin`; horizontal: `centerY` then `xmin`.

### 3.6 Unit-test seams (no Android)

| Seam | Source | What to test |
|---|---|---|
| Text cleaning | `OcrPreprocessor.clean` `:16-39` | punctuation collapse, katakana ellipsis |
| IR construction | `EngineLine(...)` `:37-59` | char size, `hasJpText`/`hasKanji` |
| Chunking | `splitImageIntoChunks`/`dedupeChunkBoundaryResults` `ImageChunking.kt:24/:179` | tall-page split, overlap dedupe |
| Merger | `OcrLineMerger` (§3.3) | fixtures per direction/furigana |
| Hit-test | `OcrHitTester` `:35-159` | contain/closest/char offset/rotation |
| Ordering/text | `OcrTextBlock` `:47-240` | reading order, whole-word extraction, overlap trim |
| Map | `OcrCoordinateMapper` `:19-353` | split/merge/rotate round-trips |
| Mokuro | `Mokuro*` | parse/resolve/convert, degenerate boxes |
| Gating | `isOcrAllowedForLanguage` `:111-119`, `shouldScanWholeWord` `:60-65` | language/profile matrix |

Chimahon keeps `app/src/test/kotlin/.../ReaderOcrSourceTest.kt` and `.../CameraOcrTest.kt` — port the
OCRed-away parts (ignore Lens-only cases).

---

## 4. `.mokuro` — parsing, writing, resolution, rendering, discovery, download

- **Parse:** `parseMokuro` (`MokuroParser.kt:16-20`) with lenient JSON; models
  `MokuroVolume` (`MokuroModels.kt:12`), `MokuroPage` (`:78`) and `MokuroBlock` (`:93`). Copy as-is.
- **Resolve page→block:** `resolveMokuroPage` (`MokuroPageResolver.kt:25-63`) matches by
  `img_path` suffix, then basename, then position. A **downloaded** chapter has no page URLs, so the
  caller passes an empty image list **and** `allowPositionalFallback = true`, and the volume is
  walked positionally (`pages.getOrNull(pageIndex)`) — the state that made every downloaded chapter
  resolve nothing before the bake existed.
- **Convert to IR:** `convertMokuroBlocks` → `OcrTextBlock` normalized
  (`MokuroConverter.kt:3-45`, polygon bbox at `:47-73`). Copy.
- **Write:** `MokuroWriter` (`mokuro/MokuroWriter.kt`) is the write half: per-page engine results →
  `MokuroPage` with **pixel** boxes against the decoded (orientation-applied) page size, the page's
  archived file name as `img_path`, `lines_coords` as four-corner polygons, and deterministic
  name-based `title_uuid`/`volume_uuid` (`UUID.nameUUIDFromBytes` over the
  source/manga/chapter identity, so a re-bake is the same volume). `encode` is plain UTF-8 JSON with
  `encodeDefaults` so `lines_coords` and an empty page's `"blocks": []` are always present. A
  write → parse → convert round trip reproduces the normalized blocks (pinned by
  `MokuroWriterTest`).
- **Discovery** (adapt, de-hack): Chimahon's reader looks inside the chapter folder, for a sibling
  `{base}.mokuro`, and inside the archive, stripping a `_[A-Za-z0-9]{6}$` hash
  (`ReaderViewModel.kt:2217` read, `:2275` base names, `:2280` exists-check). Keep the generic
  discovery; **extract the hash/`mokuro.moe` specifics into the extension**, not core (today it is a
  hardcoded `source.name == "Mokuro"` check at `MokuroSidecarCopier.kt:69` and
  `ReaderViewModel.kt:2070`, and a `mokuro.moe` URL builder — that is extension policy).

  Positional mapping is **explicit**: `MokuroPageResolver.resolveMokuroPage`
  (`MokuroChapterLoader.blocksForPage`) takes `allowPositionalFallback`, `false` by default, and the
  reader passes `true` only for a downloaded artifact — the one case where an empty image-name list
  means "the artifact gave no names" rather than "the page list has not loaded". An empty list with
  the flag off answers `null`, so a sidecar is never mapped onto unknown pages.

  Implemented precedence (`ReaderOcrBlockLoader` + `MokuroChapterLoader.selectSidecarLocation`):
  **exact name → archive stem → any `.mokuro`**, and each arm is resolved **inside the artifact
  first** — a CBZ entry read through `ArchiveReader` (encryption is handled by
  `ArchiveInputStream`), or a file in a directory chapter — **then** the sibling file in the manga
  directory. Resolving arm by arm (rather than "inside, then sibling") matters: the last arm is "any
  `.mokuro`, sorted", so an unrelated `foo.mokuro` inside the chapter must not outrank a correctly
  named `Chapter 1.mokuro` beside it. `selectSidecarLocation` is the **only** sidecar selector — the
  single-set `selectSidecar` beside it re-implemented the same arms and disagreed about that
  priority, and was deleted with its cases folded into the location tests. The bake's
  `<chapterDirName>.mokuro` matches the stem arm for a CBZ and the exact arm for a directory. The
  lookup is done once per chapter artifact — keyed by uri + size + mtime, and **single-flight** per
  key so concurrent page loads open the archive once — and remembered for the reader session
  (including the negative answer), because finding an embedded entry opens the archive. A sibling `.mokuro` is **never** written by the app: a manga-directory entry that no
  chapter resolves is deletable to `OrphanedDownloadScanner`.

- **Sidecar download:** `MokuroSidecarCopier` (`:18-105`) runs after download
  (`Downloader.kt:465`) and `MokuroOcrInterceptor` (`core/common/.../MokuroOcrInterceptor.kt:19-73`)
  caches any `.mokuro` HTTP response by URL hash. Port the **generic** sidecar-copy hook (source/
  extension supplies the URL via a source capability) + the network cache; keep them Apache-clean if
  they stay upstream-facing (⚠ they are shared `core/common` — see §7 GPL boundary).
- **Rendering:** identical to engine OCR — `.mokuro` blocks feed the same `OcrTextBlock` overlay
  path; no engine call. `ReaderOcrSource.MOKURO` disables the persistent cache
  (`ReaderOcrSource.kt:16-20`) because the sidecar *is* the cache.
- **"Redo OCR" versus a baked volume.** A forced redo writes the **internal cache** only. The reader
  prefers that cache, so the redo is what the user sees — but the `.mokuro` inside the chapter still
  holds the pre-redo boxes: clearing the OCR cache makes the reader fall back to it, and an external
  `.mokuro` consumer never sees the redo. Rewriting inside a downloaded CBZ is out of scope; a
  re-download replaces the volume.

---

## 5. App orchestration (Metro-first)

### 5.1 Services → Metro

Port with `@Inject` constructors and `@Provides`/`@Binds` in `AppBindings.kt`
(`app/src/main/java/mihon/app/di/AppBindings.kt`), replacing Chimahon's Injekt registrations
(`AppModule.kt:335-341`). ⚠ IFACE-01: `01` §4/§1.3 puts the Metro bindings in
`mihon.core.ocr.di.OcrBindings` (a `@BindingContainer` registered on `AppGraph.kt`) and binds
`OcrEngine`; app-level services (`OcrManager`/`OcrStore`/`OcrCacheManager`/`OcrJob`/`ModelDownloader`)
go in `AppBindings.kt` (they need `Context`/`DownloadManager`). Confirm which side owns each binding
when `:core:ocr` is scaffolded.

| Service | Source | Notes |
|---|---|---|
| `OcrManager` | `OcrManager.kt:43` | drops Lens; keeps queue + `processTask` |
| `OcrStore` | `OcrStore.kt:11` | SharedPreferences JSON queue |
| `OcrCacheManager` | `OcrCacheManager.kt:37` | dir/CBZ/internal persistence |
| `OcrJob` | `OcrJob.kt:23` | WorkManager foreground worker |
| `ModelDownloader` | `ModelDownloader.kt:22` | rewritten (§2) |
| `PaddleOcrEngine` | §2.4 | bound as `OcrEngine` |

`OcrEngineSelector.recognizePage` (`OcrEngineSelector.kt:33/:108`) collapses to **Paddle-only**:
delete the CLOUD/LOCAL branches and `LocalOcrBridge`.

### 5.2 Input = page bytes, not the view

Chimahon already reads page bytes through `ChapterImageProvider` (`OcrManager.kt:854-919`,
`DirectoryImageProvider:858`, `CbzImageProvider:878`) and feeds `recognizePage(bytes, lang)`
(`:571-601`). Keep exactly this — it is the required decoupling from rendering (WebGPU exposes no
bitmap). Reader-side OCR likewise decodes page bytes (`ReaderViewModel.kt:2329 fetchOcrBlocks`,
`:1442 OcrBitmapDecoder.decode`). Do **not** introduce any `View.draw()`/bitmap-capture path.

### 5.3 Per-manga OCR source preference & thresholds

Port `ReaderOcrSource` (`ReaderOcrSource.kt:5-53`) but **shrink** to `AUTOMATIC`, `MOKURO`,
`PADDLE` (drop `GOOGLE_LENS`, `LOCAL`). Keep `usesMokuro`/`usesPersistentCache`/
`persistentCacheVariant` (`<base>-v8[-<signature>]`). Per-manga key: `readerOcrSourcePreferenceKey(mangaId)`
(`ReaderPreferences.kt:370`, app-state scoped). Add prefs to komi-kun `ReaderPreferences.kt`:
`ocrOverlayEnabled` / `ocrSource(mangaId)` / `ocrOutlineVisible` / `ocrAutoOnDownload`
(`ReaderPreferences.kt:117-127`). Detector thresholds (thresh, box, unclip) and recognizer floor
(`DEFAULT_REC_FLOOR = 35` / `0.35f`) are managed in `OcrPreferences.kt`.

### 5.4 Chapter OCR actions + progress

- Actions: `ChapterDownloadAction.OCR` / `DELETE_OCR` (`ReaderViewModel.kt:269-270`), reader top-bar
  `OcrSourceAction` (`ReaderTopBar.kt:124-201`), chapter 3-dot menu, and the chapter-list badge from
  the new `ocr_ready` column.
- Progress: `OcrManager.queueState` (`:80-81`) → `OcrProgressHud` (`ReaderActivity.kt:525`) and the
  OCR queue screen; `OcrJob` foreground notification (`OcrJob.kt:27-41`). Parallelism from
  `dictionaryPreferences.parallelOcrLimit` (`OcrManager.kt:304`) → move to an OCR-owned preference.
- Download integration: `Downloader` calls `markChapterReadyForOcr`/`queueChapters`
  (`Downloader.kt:465-474`); port into komi-kun's `Downloader` with `// KUN` markers.

  **Inline OCR + bake (implemented).** Because the queue path re-opens the finished chapter and runs
  the engine over it a second time, `Downloader.downloadChapter` additionally recognises each page
  **as it lands in the temp directory**, concurrently with the remaining downloads, and bakes the
  result into the chapter:

  - Gate (`OcrRuntimePolicy.shouldOcrInline`, read once per chapter): the combined
    `DictionaryOcrPreferences.isEnabled()` opt-in, `OcrPreferences.autoOnDownload` (the existing
    "OCR on download" switch — no new setting), a source policy that both `persistsOcrResults` and
    `usesMokuro` (`PADDLE` reads no sidecar, so baking for it would be work nothing consumes), the
    selected model release installed (`ModelDownloader.isPaddleDownloaded`) and a working engine
    (`OcrEngine.isAvailable()`). Any one of them missing means no inline run, i.e. the pre-existing
    pipeline unchanged. The last two are **suppliers**, asked only once every cheap input holds: the
    model check parses the cached manifest and `isAvailable()` initialises the native engine, which
    must never happen for a download that will not be recognised.
  - `InlineChapterOcr` opens one `InlineOcrSession` per download. Each finished page is submitted
    from its own download coroutine, and the recognition runs on the session's scope under a
    **shared** permit pool — **not** the downloader's page slots, so the slot is released as soon as
    the page is written and recognition of page N overlaps the download of page N+1.
    `PaddleOcrEngine` already bounds native inference process-wide (`inferPermits`), so what the pool
    bounds is the feature's own work around it: how many decoded page buffers are held at once and
    how many `OcrCacheManager` writes are in flight.
  - **The pool is app-wide, not per chapter — and it covers the inline run only.** A session is one
    chapter and `Downloader` runs one chapter per source concurrently, so a per-session
    `Semaphore(parallelOcrLimit)` made that bound `parallelOcrLimit × active sources` while the
    preference reads as a global cap. `InlineChapterOcr` (the `@SingleIn(AppScope)` singleton) holds
    an atomic `(limit, Semaphore)` pair and every session borrows it; the pair is swapped **only**
    when the preference value differs from the live one, so sessions already running finish on the
    old pool (bounded drift, never a blocked or leaked permit). The queue runner and the reader do
    **not** take a permit: the queue caps its own chapters with the same `parallelOcrLimit`
    preference (`OcrManager.runPendingQueue`), and the reader recognises pages on demand. The
    aggregate is therefore `parallelOcrLimit` inline pages + `parallelOcrLimit` queue chapters + the
    reader's pages, with `PaddleOcrEngine.inferPermits` as the only process-wide cap on inference.
  - **A lost permit retires the pool.** A native call that never returns cannot be interrupted, so
    its permit is never released; `bake`'s safety net is the one place that presumes it lost, and it
    asks `InlineChapterOcr` to retire that semaphore so the next chapter builds a fresh one. The
    ordinary cancellation path never retires anything.
  - **Budget the work, not the queueing.** Because the pool is shared, a page can wait behind the
    other chapters of the same batch for a long time — and `parallelOcrLimit` defaults to 1 while
    `parallelSourceLimit` defaults to 5. A per-chapter wall clock sized for that contention (it was
    `60 s × pages`, capped at 15 min) expired on exactly the batch downloads the feature targets, so
    the budget now starts when a page **holds a permit**: `withTimeoutOrNull(60 s)` wraps only
    `OcrManager.recognizeDownloadedPage` (engine call + its cache write). A page that blows it lands
    in `failedPages` — that page alone, the sibling pages keep running — so the chapter is not baked
    and the queue keeps it. The permit is released by `withPermit`'s `finally` even when a cache
    write is cut short, so a timeout cannot leak one. `bake` still joins under a generous safety net
    (`pages × 60 s × 6`, capped at 2 h) for the one case a per-page timeout cannot cover: a native
    call that never returns at all, so its timeout can never run.
  - Each page goes through `OcrManager.recognizeDownloadedPage`: the internal cache entry when the
    page is already cached, otherwise the engine, persisted under the same cache key/variant the
    reader and the queue use (so nothing is duplicated and a later queue run finds cache hits). An
    unavailable engine aborts the page instead of persisting "no text".
  - **An empty recognition is not cached but is still a page.** `recognizeAndCache` refuses to
    persist an empty result because it usually means a degraded engine (missing models/`.so`, a
    failed init) and caching it would hide a later successful run; this path matches that, but it
    still counts the page as recognised and bakes it as `"blocks": []` — a genuinely silent page
    must not block the sidecar, or most chapters would never get one. Provenance (below) is what
    removes a stale empty volume after an engine or model change.
  - **Format conformance.** The file is meant to be a real `.mokuro`, not just something our own
    parser reads: `version` (top level **and** per page) is the format revision `0.2.0`, and every
    block carries `font_size` — upstream's overlay pass seeds from the sidecar and reads
    `result_blk["font_size"]` unconditionally, so a file without it raises `KeyError` there. The
    **quantity** is upstream's — a per-line text extent in pixels, the line height for horizontal
    text and the line width for vertical — but the **statistic** is not: upstream averages those
    extents (`utils/textblock.py`: `norm_v / len(lines)` / `norm_h / len(lines)`, averaged again on
    merge), while we take their **median**, which is robust to one badly detected quad and does not
    claim to reproduce upstream's numbers. A block with no usable line geometry gets upstream's own
    `-1` sentinel. **Deliberate divergence:** real mokuro always writes one quad per line, while we
    emit `lines_coords: []` for a block whose engine output had no usable per-line geometry. We do
    not invent boxes; mokuro-reader falls back to block-level layout for such a block, which is a
    visual (not a functional) loss.
  - **Provenance.** The volume records the pipeline that produced it in three additive top-level
    keys: `komi_cache_generation`, `komi_cache_signature` and `komi_model_identity`
    (`MokuroVolume.komiCacheGeneration` / `komiCacheSignature` / `komiModelIdentity`, nullable so
    every foreign `.mokuro` and our own older files still parse). The values are
    `OcrManager.currentProvenance()` — the same `ENGINE_CACHE_GENERATION`, `OcrPreferences.cacheSignature()`
    and `OcrEngine.modelBytesIdentity()` the internal cache key is built from, so there is no second
    copy of those constants. The model identity is what covers the case the signature cannot:
    replacing the model files **without** changing the selection (a re-fetch of the same release, a
    hand-staged replacement, the launch migration) leaves the signature byte-identical while the
    cache key does invalidate. The reader refuses a sidecar whose **declared** values differ from the
    current ones (`MokuroChapterLoader.blocksForPage(expectedProvenance = …)`), which treats it as
    absent so the page falls through to the cache or the engine and is recognised again; a volume
    that declares nothing is accepted, and so is a recorded model identity when the engine can no
    longer report one ("unknown", not "different"). The file is left on disk — a re-download replaces
    it — so nothing is deleted behind the user's back.
  - `title_uuid` is derived from the **manga** (`s<source>/m<manga>`) and `volume_uuid` from the
    chapter: a consumer grouping volumes by title must see one title per manga.
  - After `isDownloadSuccessful` and before `createComicInfoFile`, a chapter whose **every** page was
    recognised gets `<chapterDirName>.mokuro` written into the temp directory: `archiveChapter`
    packages it as a CBZ entry, the folder rename keeps it in the chapter directory. It is written
    after the page-count check and excluded from that count, so it can never be mistaken for a page.
    A partial run writes nothing — the volume is mapped by position, so a missing page would shift
    every page after it.
  - Failure isolation: the session start, the per-page recognition and the bake are all contained
    and logged; no OCR error reaches `downloadChapter`'s `catch`, so a download is never marked
    `ERROR` by OCR. A failed or cancelled download cancels the session.
  - **The post-processing window is visible and protected.** From the moment every page is on disk
    until the chapter is archived, `Download.postProcessing` is set (cleared in a `finally`): the
    ongoing notification shows **indeterminate** progress instead of a determinate 100 % that would
    sit there for minutes, and `Downloader.stopLocked` sends such a chapter back to `QUEUE` rather
    than `ERROR` — the network watchdog stops the downloader when the connection drops, and it must
    not report a network failure for a chapter whose pages are all downloaded. A stop therefore
    leaves the chapter queued (its temp directory is reused, so nothing is downloaded twice), never
    failed.
  - **A retry that does not bake deletes the previous attempt's sidecar.** `InlineChapterOcr.bake`
    does that for its own declines (it returns whether it wrote a volume), and `Downloader` repeats
    the cleanup for the case with no session at all (the gate closed), because the temp directory is
    reused.
  - Queue consistency: a complete run makes `OcrRuntimePolicy.downloadActions(inlineBaked = true)`
    drop the task the metadata just promoted (`OcrManager.clearPendingChapters`) and start no
    worker — `PENDING` would otherwise redo work that is already cached. An incomplete run leaves
    today's behaviour exactly as it was (queue + worker), and the chapter is simply not baked.

### 5.5 DB schema: `ocr_ready`

Mirror Chimahon: `ALTER TABLE chapters ADD COLUMN ocr_ready INTEGER NOT NULL DEFAULT 0`
(`data/src/main/sqldelight/tachiyomi/migrations/11.sqm:10-11`), plus `Chapter.isOcrReady`
(`Chapter.kt:22`) and `ChapterUpdate.isOcrReady` (`ChapterUpdate.kt:20`). **komi-kun's latest
migration is `53.sqm` → add `54.sqm`**, update `chapter.sq` + the `*RepositoryImpl` mapper, then run
`./gradlew :data:generateSqlDelightInterface`.

### 5.6 Settings + i18n

- `SettingsOcrScreen` (Chimahon `SettingsOcrScreen.kt:64`: engine, parallel limit, box scale/opacity,
  active text/bg opacity, outline, cache size/clear) — **trim** Lens/video/paddle-vs-cloud bits.
- Register in `SettingsMainScreen.kt` (entries around `:189-259`) and `SettingsSearchScreen.kt`.
- **All new strings → `i18n-kmk/src/commonMain/moko-resources/base/strings.xml` via `KMR`** (never
  `i18n/` `MR` or `i18n-sy/` `SYMR`; never non-base locales). Replace Chimahon's
  `MR.strings.pref_category_ocr` etc.

---

## 6. How OCR results feed the dictionary lookup popup

**Pipeline (per tap):**

1. `OcrViewport.screenToImageNormalized(tap)` (⚠ IFACE-04) → normalized point; retain the WebGPU
   `onLongTap` offset (`WebGpuViewer.kt:968-970`, currently `{ _ -> }`).
2. `OcrHitTester.findBlock` (`:41-57`) then `hitCharacter` (`:80-120`) → `(block, charOffset)`.
3. `OcrTextBlock.extractLookupString(global, wholeWord)` (`OcrTextBlock.kt:162-166`) with
   `wholeWord = shouldScanWholeWord(resolution, language)` (`OcrLookupText.kt:60-65`); the sentence
   context = `orderedDisplayText`/`displayText` (`:57/:66`); clamp via `lineBoundariesFor` (`:169`).
4. Build a request `{ query=lookupString, sentence, sentenceOffset, anchorRect, vertical, language }`
   and hand it to the **dictionary track** — this is the OCR↔dictionary seam.

**Dict-side interface needed** (owned by the dictionary plan; Chimahon shape for reference):
`DictionaryRepository.lookup(query, paths, languageCode): LookupResult2`
(`DictionaryRepository.kt:57`, result `:266-271` = `results/styles/mediaDataUris/error`;
`LookupResult{matched,deinflected,process,term,preprocessorSteps}`). OCR must **not** own
`OcrLookupPopup` (`OcrLookupPopup.kt:129`); the dictionary track renders it from the request.
Anchor rect comes from `OcrSubsamplingImageView.getMatchedWordRect` (`:347-393`) — port as a pure
rect computation under `OcrViewport`.

⚠ IFACE: agree a single DTO (e.g. `OcrLookupRequest(query, sentence, offset, anchor, vertical,
language)`) between this plan and the dictionary plan so the popup never imports OCR internals.

---

## 7. Maintainability, ownership, risks, ordered tasks

### 7.1 GPL boundary / file-ownership map

| Layer | Location | Licence intent | Rule |
|---|---|---|---|
| Engine-agnostic OCR (`chimahon/ocr` port) | **`:core:ocr`** (`core/ocr/`, `mihon.core.ocr`) | **GPL-3.0** (derived from Chimahon) — **see §1.5 conflict** | self-contained; never imported by upstream-facing files |
| Paddle engine + JNI | `:core:ocr` `paddle/` | GPL-3.0 Kotlin + **Apache-2.0** `.so`/libs we build | `.so` in `jniLibs/` or fetched AAR (`01` §5.4) |
| App orchestration | `:core:ocr` + `:app` bindings | GPL-3.0 (services) | Metro-bound (`OcrBindings` + `AppBindings`) |
| Reader overlay composables | `app/.../ui/reader/overlay/…` | GPL-3.0 | behind `ReaderOcrHost` / `OcrViewport` |
| `ReaderActivity`/`ReaderViewModel`/`ReaderPreferences`/`Downloader` | existing upstream files | **stay Apache-2.0** | not §1.3 seam files. The three reader files reach the GPL modules only through the Apache `ReaderOcrHost`/policy interfaces; **`Downloader` already imports GPL types on master** (`OcrManager`, `OcrPreferences`) and now also `InlineChapterOcr` + `MokuroChapterLoader`, so it must stay app-level and can never be contributed upstream as-is |
| `MokuroOcrInterceptor` (`core/common`) | shared upstream-ish | **Apache-2.0** | must not depend on the GPL module; keep generic |
| DB migration `54.sqm`, `Chapter`, `chapter.sq` | `data/` | Apache-2.0 (schema only) | no GPL imports |
| Strings | `i18n-kmk` | — | `KMR` only |

Define the Apache `ReaderOcrHost` interface (in `app`, no GPL imports) and implement it in `:core:ocr`;
`ReaderActivity`/`ReaderViewModel` touch only that interface — this is what keeps the reader file
contributable upstream. **Settled:** `:core:ocr` is **GPL-3.0-or-later** (`00` §1.1/§1.3, §6.1), so
the GPL-derived OCR files stay there; the former “if `01` keeps it Apache” branch is closed.

### 7.2 Risks / unknowns

- **R1 — Paddle model provenance (resolved).** Only the **official** PaddleOCR PP-OCRv6 `small`
  models (Apache-2.0, §2.1) ship; the `manga_det_fp16`/`manga_rec_fp16` Paddle-Lite fine-tune was
  never adopted.
- **R2 — Download integrity.** Chimahon's `ModelDownloader` does no checksum (`ModelDownloader.kt:145-166`).
  Add SHA-256 verification + `manifest.json`.
- **R3 — Merger port.** `OwOCRMerger` (1261 LOC) is the riskiest correctness surface → seam + fixtures.
- **R4 — WebGPU coordinates.** Hit-testing depends on fork accessors (design §7.3); `04` scope.
- **R5 — Overlay perf.** Redrawing boxes + text in Compose at frame rate; cache layouts, reuse
  `TextMeasurer`, cap active-block redraw (Chimahon caches layouts: `ReaderPageImageView.kt:150`).
- **R6 — Memory.** Full-page bitmaps/chunks on low-RAM devices; keep `resizeToMaxPixels` +
  chunking + `runtime.recycle()` (`PaddleOcrEngine.kt:166`, `:208-210`).
- **R7 — DB migration.** `54.sqm` must be appended and the interface regenerated; verify upgrade path.
- **R8 — Reference drift.** Chimahon may move; pin `f85c063` and re-diff before merge.

### 7.3 Ordered task breakdown

0. **Settle the `:core:ocr` licence** with `01` (§1.5) and the Paddle ABI/artifact option (§2.5) —
   both block scaffolding.
1. **Scaffold** `:core:ocr` (`core/ocr/`, `mihon.core.ocr`, `01` §1.3); copy engine-agnostic IR +
   `OcrTextBlock`; drop Lens. Add `di/OcrBindings.kt` (`01` §4). **Merger seam** `OcrLineMerger`
   (`merge/LineMerger.kt`) + port `OwOCRMerger` + fixtures (T-§3.6).
2. **OCR artifact**: write the JNI shim over ONNX Runtime, build `.so` per ABI, export the PP-OCRv6
   small ONNX models, publish `komi-kun-ocr-models` + `manifest.json`; rewrite `ModelDownloader` with
   checksums.
3. **Port `PaddleOcrEngine`** + Metro binding of `OcrEngine`; smoke-test on a downloaded chapter.
4. **DB** `54.sqm` + `Chapter`/`ChapterUpdate`/`chapter.sq` + mapper; regenerate SQLDelight.
5. **App services** `OcrStore`/`OcrCacheManager`/`OcrManager`/`OcrJob` → Metro.
6. **`.mokuro`** parse/resolve/convert + generic sidecar discovery + download hook.
7. **Reader source pref + actions + progress** (`ReaderOcrSource` trimmed, `ReaderPreferences`,
   top-bar action, chapter menu, `Downloader` hooks, `OcrProgressHud`).
8. **Overlay + `OcrViewport` (pager)** in the Compose layer (⚠ IFACE-04); wire hit-test → request.
9. **`ReaderOcrHost` interface** + `ReaderActivity`/`ReaderViewModel` `// KUN` hunks.
10. **Dictionary seam** (§6 DTO) with the dictionary track; popup owned by that track.
11. **Settings + i18n** (`SettingsOcrScreen` trimmed, `KMR`, register in main/search screens).
12. **Webtoon + WebGPU viewports** (fork accessors), then vertical/continuous.
13. **Tests** for §3.6 seams; `spotlessApply`/`spotlessCheck`/`assembleDebug`.
