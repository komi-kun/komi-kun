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
     * The OCR pipeline that produced this file ([MokuroProvenance]); `null` on a foreign `.mokuro`
     * (which the reader accepts). Additive top-level keys, so every other consumer keeps working and
     * old files still parse.
     */
    @SerialName("komi_cache_generation") val komiCacheGeneration: String? = null,
    @SerialName("komi_cache_signature") val komiCacheSignature: String? = null,
    @SerialName("komi_model_identity") val komiModelIdentity: String? = null,
    // KUN <--
)

// KUN -->
/**
 * The pipeline identity a baked `.mokuro` records, checked before the reader trusts it.
 *
 * Unlike the internal cache, a sidecar survives an engine/model change: without this, an upgrade
 * served the stale boxes for good. The reader ignores a sidecar whose declared provenance differs
 * (the file is left alone; a re-download replaces it). [modelIdentity] covers replacing the model
 * files without changing the selection, which leaves [cacheSignature] identical; `null` means the
 * engine could not tell, and a recorded identity is then never treated as stale.
 */
data class MokuroProvenance(
    val cacheGeneration: String,
    val cacheSignature: String,
    val modelIdentity: String? = null,
)

/**
 * Whether this volume may be used under [expected] provenance. A volume declaring none (every
 * foreign `.mokuro`) is accepted; a differing value is stale, except model identity which only
 * counts when the engine reports one now (`null` is "unknown", not "different").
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
    /** The producer version, optional: consumers tolerate its absence and older files have none. */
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
     * Glyph size in pixels, required by `mokuro` itself (its overlay reads `font_size`
     * unconditionally). Nullable so a file omitting it still parses; the writer always emits it,
     * using `-1` when unknown.
     */
    @SerialName("font_size") val fontSize: Float? = null,
    // KUN <--
)
