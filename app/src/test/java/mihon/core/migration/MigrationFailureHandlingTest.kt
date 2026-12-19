// KUN -->
package mihon.core.migration

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

/**
 * The migration runner must fail closed: a failed migration stops normal downstream migrations so
 * they never run against a half-migrated database, and the persisted progress only advances to the
 * last successful normal migration so the failed one (and the pending ones after it) are retried on
 * the next launch. A failure return value and a thrown exception are both failures. Repair
 * migrations explicitly opt out of the stop and still run, without turning the run into a success.
 */
class MigrationFailureHandlingTest {

    private fun migration(
        version: Float,
        runsAfterFailure: Boolean = false,
        action: suspend (MigrationContext) -> Boolean,
    ) = object : Migration {
        override val version = version
        override val runsAfterFailure = runsAfterFailure
        override suspend fun invoke(migrationContext: MigrationContext) = action(migrationContext)
    }

    @Test
    fun `a migration returning false stops normal downstream migrations and keeps progress at last success`() {
        runBlocking {
            val executed = mutableListOf<Float>()
            val progress = mutableListOf<Int>()
            var stored = 85
            var completed = 0
            val migrations = listOf(
                migration(86f) {
                    executed += 86f
                    true
                },
                migration(87f) {
                    executed += 87f
                    false
                },
                migration(88f) {
                    executed += 88f
                    true
                },
                migration(89f) {
                    executed += 89f
                    true
                },
            )
            val factory = MigrationJobFactory(
                MigrationContext(dryrun = false, previousVersion = stored),
                Migrator.scope,
            ) { version ->
                progress += version
                stored = version
            }
            val strategy = MigrationStrategyFactory(factory) {
                completed++
                stored = 89
            }.create(old = stored, new = 89)

            strategy(migrations).await() shouldBe false

            executed shouldContainExactly listOf(86f, 87f)
            progress shouldContainExactly listOf(86)
            stored shouldBe 86
            completed shouldBe 0
        }
    }

    @Test
    fun `a throwing migration stops normal downstream migrations and keeps progress at last success`() {
        runBlocking {
            val executed = mutableListOf<Float>()
            val progress = mutableListOf<Int>()
            var stored = 85
            var completed = 0
            val migrations = listOf(
                migration(86f) {
                    executed += 86f
                    true
                },
                migration(87f) {
                    executed += 87f
                    error("boom")
                },
                migration(88f) {
                    executed += 88f
                    true
                },
            )
            val factory = MigrationJobFactory(
                MigrationContext(dryrun = false, previousVersion = stored),
                Migrator.scope,
            ) { version ->
                progress += version
                stored = version
            }
            val strategy = MigrationStrategyFactory(factory) {
                completed++
                stored = 88
            }.create(old = stored, new = 88)

            strategy(migrations).await() shouldBe false

            executed shouldContainExactly listOf(86f, 87f)
            progress shouldContainExactly listOf(86)
            stored shouldBe 86
            completed shouldBe 0
        }
    }

    @Test
    fun `repair migration runs after a failure and next launch retries the failed and skipped migrations`() {
        runBlocking {
            val executed = mutableListOf<String>()
            val progress = mutableListOf<Int>()
            var stored = 90
            var completed = 0
            var fail91 = true
            val migrations = listOf(
                migration(91f) {
                    executed += "91"
                    !fail91
                },
                migration(92f) {
                    executed += "92"
                    true
                },
                migration(93f, runsAfterFailure = true) {
                    executed += "93"
                    true
                },
            )
            val target = 93

            suspend fun launch(): Boolean {
                val factory = MigrationJobFactory(
                    MigrationContext(dryrun = false, previousVersion = stored),
                    Migrator.scope,
                ) { version ->
                    progress += version
                    stored = version
                }
                val strategy = MigrationStrategyFactory(factory) {
                    stored = target
                    completed++
                }.create(old = stored, new = target)
                return strategy(migrations).await()
            }

            launch() shouldBe false
            executed shouldContainExactly listOf("91", "93")
            progress shouldBe emptyList()
            stored shouldBe 90
            completed shouldBe 0

            // Next launch: the stored version stayed at 90, so 91 is selected and retried, then the
            // skipped 92 and the idempotent repair 93 run.
            executed.clear()
            fail91 = false
            launch() shouldBe true
            executed shouldContainExactly listOf("91", "92", "93")
            progress shouldContainExactly listOf(91, 92)
            eventually(2.seconds) { completed shouldBe 1 }
            stored shouldBe 93
        }
    }

    @Test
    fun `a successful upgrade persists each normal migration and completes at the target`() {
        runBlocking {
            val executed = mutableListOf<Float>()
            val progress = mutableListOf<Int>()
            var stored = 85
            var completed = 0
            val migrations = listOf(
                migration(Migration.ALWAYS) {
                    executed += Migration.ALWAYS
                    true
                },
                migration(86f) {
                    executed += 86f
                    true
                },
                migration(87f) {
                    executed += 87f
                    true
                },
            )
            val factory = MigrationJobFactory(
                MigrationContext(dryrun = false, previousVersion = stored),
                Migrator.scope,
            ) { version ->
                progress += version
                stored = version
            }
            val strategy = MigrationStrategyFactory(factory) {
                stored = 87
                completed++
            }.create(old = stored, new = 87)

            strategy(migrations).await() shouldBe true

            executed shouldContainExactly listOf(Migration.ALWAYS, 86f, 87f)
            // `isAlways` runs but never moves the stored version; normal versions advance in order.
            progress shouldContainExactly listOf(86, 87)
            eventually(2.seconds) { completed shouldBe 1 }
            stored shouldBe 87
        }
    }

    @Test
    fun `a fresh install runs isAlways migrations and stores the target without progress`() {
        runBlocking {
            val executed = mutableListOf<Float>()
            val progress = mutableListOf<Int>()
            var stored = 0
            var completed = 0
            val migrations = listOf(
                migration(Migration.ALWAYS) {
                    executed += Migration.ALWAYS
                    true
                },
                migration(86f) {
                    executed += 86f
                    true
                },
                migration(93f, runsAfterFailure = true) {
                    executed += 93f
                    true
                },
            )
            val factory = MigrationJobFactory(
                MigrationContext(dryrun = false, previousVersion = stored),
                Migrator.scope,
            ) { version ->
                progress += version
                stored = version
            }
            val strategy = MigrationStrategyFactory(factory) {
                stored = 93
                completed++
            }.create(old = 0, new = 93)

            strategy(migrations).await() shouldBe true

            executed shouldContainExactly listOf(Migration.ALWAYS)
            progress shouldBe emptyList()
            eventually(2.seconds) { completed shouldBe 1 }
            stored shouldBe 93
        }
    }
}
// KUN <--
