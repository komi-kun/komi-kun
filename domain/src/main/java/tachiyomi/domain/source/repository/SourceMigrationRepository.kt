package tachiyomi.domain.source.repository

/**
 * Repoints rows that reference a source when a source's id changes (the delegated E-Hentai /
 * NHentai migrations).
 */
interface SourceMigrationRepository {

    /**
     * Moves every manga, merged entry, saved search and feed that referenced [oldId] to [newId].
     */
    suspend fun migrateSource(newId: Long, oldId: Long)

    // KUN -->
    /**
     * Moves Hitomi rows from [oldId] to [newId], canonicalising their URLs and merging any row that
     * collides on `(source_id, remote_url)` (and any saved search that collides on
     * `(source, name)`) instead of failing the unique constraint. Children, history, merge entries
     * and the user fields follow the surviving row.
     *
     * When [rewritePendingHistory] is true (the ordinary migration), queued `pending_history_deletion`
     * rows are also folded onto the target identity. A repair run passes false so queued whole
     * tombstones stay opaque until the repair migration cleans them under its own rules.
     */
    suspend fun migrateHitomiSource(
        newId: Long,
        oldId: Long,
        rewritePendingHistory: Boolean = true,
    )

    /**
     * Canonicalises every Hitomi manga row created after `75.sqm`: per Hitomi source id (never
     * across different ids), rows with unparseable URLs are left untouched, colliding rows merge
     * like [migrateHitomiSource] (favourite, else lowest id, survives) and the survivor URL becomes
     * the canonical gallery URL. Pending tombstones (`pending_history_deletion` and the queued
     * preference keys) and saved searches, feeds and source-category assignments are not touched.
     */
    suspend fun canonicalizeHitomiUrls()
    // KUN <--
}
