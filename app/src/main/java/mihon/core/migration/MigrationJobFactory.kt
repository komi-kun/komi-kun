package mihon.core.migration

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat

class MigrationJobFactory(
    private val migrationContext: MigrationContext,
    private val scope: CoroutineScope,
    // KUN -->
    /** Persists the integer version of every normal migration that succeeds, in run order. */
    private val onMigrationApplied: (Int) -> Unit = {},
    // KUN <--
) {

    // KUN -->
    fun create(migrations: List<Migration>): Deferred<Boolean> = with(scope) {
        val ordered = migrations.sortedBy { it.version }
        if (migrationContext.dryrun) {
            ordered.forEach { migration ->
                logcat {
                    "(Dry-run) Running migration: { name = ${migration::class.simpleName}, version = ${migration.version} }"
                }
            }
            return@with CompletableDeferred(true)
        }
        async {
            var allApplied = true
            ordered.forEach { migration ->
                // A failure stops normal downstream migrations; only an explicit repair migration
                // still runs, and its success never turns a failed run into a success.
                if (!allApplied && !migration.runsAfterFailure) return@forEach
                logcat {
                    "Running migration: { name = ${migration::class.simpleName}, version = ${migration.version} }"
                }
                val applied = try {
                    migration(migrationContext)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logcat(LogPriority.ERROR, e) {
                        "Migration failed: { name = ${migration::class.simpleName}, version = ${migration.version} }"
                    }
                    false
                }
                if (applied && !migration.isAlways && !migration.runsAfterFailure) {
                    onMigrationApplied(migration.version.toInt())
                }
                allApplied = allApplied && applied
            }
            allApplied
        }
    }
    // KUN <--
}
