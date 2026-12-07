// SPDX-License-Identifier: GPL-3.0-or-later
// KUN -->
// Ported from Chimahon (https://github.com/Chimahon/Chimahon, GPL-3.0-or-later),
// `chimahon/src/main/java/chimahon/ocr/MokuroModels.kt` @ f85c063.
// KUN <--
package mihon.core.ocr.mokuro

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class MokuroVolume(
    val version: String,
    val title: String,
    @SerialName("title_uuid") val titleUuid: String,
    val volume: String,
    @SerialName("volume_uuid") val volumeUuid: String,
    val pages: List<MokuroPage>,
    // KUN -->
    /**
     * The OCR pipeline that produced this file ([MokuroProvenance]): the engine cache generation, the
     * model/threshold signature and the identity of the model bytes the engine held. `null` on a
     * foreign `.mokuro` (mokuro.moe, a hand-made sidecar, a file our own older build wrote), which the
     * reader therefore accepts.
     *
     * They are additive top-level keys, so every other `.mokuro` consumer keeps working and an old
     * file still parses.
     */
    @SerialName("komi_cache_generation") val komiCacheGeneration: String? = null,
    @SerialName("komi_cache_signature") val komiCacheSignature: String? = null,
    @SerialName("komi_model_identity") val komiModelIdentity: String? = null,
    // KUN <--
)

// KUN -->
/**
 * The pipeline identity a baked `.mokuro` records, and that the reader checks before using it.
 *
 * A sidecar is a *result* of the engine, but unlike the internal cache it survives an engine or
 * model change: without this, an upgrade that bumps the cache generation (or a swapped model) made
 * `cachedBlocks` miss and the reader fell through to the sidecar — serving the old boxes for good,
 * until a re-download or a forced redo. The reader therefore ignores a sidecar whose declared
 * provenance differs from the current one ([mihon.core.ocr.cache.MokuroChapterLoader.blocksForPage]),
 * so the page falls through to the engine and gets fresh results. The file itself is left alone: a
 * re-download replaces it.
 *
 * [modelIdentity] is `OcrEngine.modelBytesIdentity()`: replacing the model files **without** changing
 * the selection (a re-fetch of the same release, a hand-staged replacement, the launch migration)
 * leaves [cacheSignature] byte-identical, and the internal cache key only invalidates because of it —
 * so without it here the reader would keep serving boxes from retired weights. `null` means the
 * engine could not tell; a recorded identity is then never treated as stale.
 */
data class MokuroProvenance(
    val cacheGeneration: String,
    val cacheSignature: String,
    val modelIdentity: String? = null,
)

/**
 * Whether this volume may be used under [expected] provenance.
 *
 * A volume that declares **no** provenance (every `.mokuro` not written by this app) is accepted: the
 * keys are ours, and refusing foreign files would disable the feature for the sources that ship
 * sidecars. A declared value that differs from the current one is stale, and the volume is refused —
 * except the model identity, which only counts when the engine can report one now (a null is
 * "unknown", not "different").
 */
fun MokuroVolume.matchesProvenance(expected: MokuroProvenance): Boolean {
    if (komiCacheGeneration != null && komiCacheGeneration != expected.cacheGeneration) return false
    if (komiCacheSignature != null && komiCacheSignature != expected.cacheSignature) return false
    val expectedIdentity = expected.modelIdentity
    if (komiModelIdentity != null && expectedIdentity != null && komiModelIdentity != expectedIdentity) return false
    return true
}
// KUN <--

@Serializable
data class MokuroPage(
    @SerialName("img_path") val imgPath: String,
    @SerialName("img_width") val imgWidth: Int,
    @SerialName("img_height") val imgHeight: Int,
    val blocks: List<MokuroBlock>,
    // KUN -->
    /**
     * The producer version this page was written by (`manga_page_ocr.py` puts one on every page).
     * Optional: consumers tolerate its absence, and every file our own older builds wrote has none.
     */
    @SerialName("version") val version: String? = null,
    // KUN <--
)

@Serializable
data class MokuroBlock(
    val box: List<Float>,
    val vertical: Boolean,
    val lines: List<String>,
    @SerialName("lines_coords") val linesCoords: List<List<List<Float>>> = emptyList(),
    // KUN -->
    /**
     * Glyph size in pixels — **required by `mokuro` itself**: its overlay pass seeds from the sidecar
     * and reads `result_blk["font_size"]` unconditionally, so a file without it raises `KeyError`
     * there, and mokuro-reader silently loses per-line sizing.
     *
     * Nullable so a file that omits it still parses; the writer always emits it, using upstream's
     * `-1` sentinel when the block carries no usable line geometry.
     */
    @SerialName("font_size") val fontSize: Float? = null,
    // KUN <--
)
