package io.kotatsuredo.server

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.kotatsuredo.server.ratings.RatingRepository
import io.kotatsuredo.server.ratings.RatingService
import io.kotatsuredo.server.works.WorkDeduplicator
import io.kotatsuredo.server.works.WorkRepository
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Whether the duplicate sweep stays in bounded memory and inside the statement timeout at the size and
 * collision density of production's catalogue. Opt-in (`RUN_DEDUPE_BENCHMARK=1`).
 *
 * Includes both the original 700k sparse benchmark and the live-data-shape benchmark (~200k colliding
 * title keys across ~1M works), running on a production-like pool (15 s statement timeout, 3 s lock).
 */
class DedupeBenchmarkTest {

	private fun seedSparse(works: Int) {
		PostgresTestBase.database.source.connection.use { connection ->
			connection.createStatement().use { statement ->
				statement.execute(
					"TRUNCATE work, work_title, work_alias, work_alias_observation, work_external_id, work_merge_log, " +
						"work_relation, work_pass, rating, work_rating_agg, comment, comment_vote, dedupe_sweep_run RESTART IDENTITY CASCADE",
				)
				statement.execute(
					"""
					INSERT INTO work (canonical_title)
					SELECT substr(md5(t::text), 1, 14) || ' ' || substr(md5('b' || t), 1, 14) || ' ' || substr(md5('c' || t), 1, 14)
					FROM (SELECT CASE WHEN g % 200 = 1 THEN g - 1 ELSE g END AS t FROM generate_series(1, $works) g) titles
					""".trimIndent(),
				)
				statement.execute(
					"INSERT INTO work_title (work_id, title_raw, title_norm, kind, weight) " +
						"SELECT id, canonical_title, lower(canonical_title), 'canonical', 1.0 FROM work",
				)
				statement.execute("ANALYZE work")
				statement.execute("ANALYZE work_title")
			}
		}
	}

	private fun seedLiveShape(uniqueWorks: Int, collidingKeys: Int) {
		PostgresTestBase.database.source.connection.use { connection ->
			connection.createStatement().use { statement ->
				statement.execute(
					"TRUNCATE work, work_title, work_alias, work_alias_observation, work_external_id, work_merge_log, " +
						"work_relation, work_pass, rating, work_rating_agg, comment, comment_vote, dedupe_sweep_run RESTART IDENTITY CASCADE",
				)
				// Unique works + colliding pairs (~200k colliding title keys -> ~400k candidate works).
				statement.execute(
					"""
					INSERT INTO work (canonical_title)
					SELECT 'UniqueSeries ' || g FROM generate_series(1, $uniqueWorks) g
					UNION ALL
					SELECT 'CollidingSeries ' || g FROM generate_series(1, $collidingKeys) g
					UNION ALL
					SELECT 'CollidingSeries ' || g FROM generate_series(1, $collidingKeys) g
					""".trimIndent(),
				)
				statement.execute(
					"INSERT INTO work_title (work_id, title_raw, title_norm, kind, weight) " +
						"SELECT id, canonical_title, lower(canonical_title), 'canonical', 1.0 FROM work",
				)
				statement.execute("ANALYZE work")
				statement.execute("ANALYZE work_title")
			}
		}
	}

	private fun productionLikePool() = HikariDataSource(
		HikariConfig().apply {
			jdbcUrl = System.getenv("TEST_DATABASE_URL")
			username = System.getenv("TEST_DATABASE_USER") ?: "kotatsuredo"
			password = System.getenv("TEST_DATABASE_PASSWORD") ?: "kotatsuredo"
			maximumPoolSize = 2
			addDataSourceProperty("options", "-c statement_timeout=15000 -c lock_timeout=3000 -c idle_in_transaction_session_timeout=30000")
		},
	)

	private fun usedHeap(): Long = ManagementFactory.getMemoryPoolMXBeans()
		.filter { it.type == MemoryType.HEAP }
		.sumOf { it.usage.used }

	private fun peakHeap(): Long = ManagementFactory.getMemoryPoolMXBeans()
		.filter { it.type == MemoryType.HEAP }
		.sumOf { it.peakUsage.used }

	@Test
	fun `the sweep over 700000 works stays under 200 MB of extra heap`() {
		assumeTrue(PostgresTestBase.isAvailable && System.getenv("RUN_DEDUPE_BENCHMARK") == "1", "opt-in benchmark")
		PostgresTestBase.database
		val works = 700_000
		seedSparse(works)
		val expectedPairs = (works - 1) / 200

		productionLikePool().use { pool ->
			val sweep = WorkDeduplicator(WorkRepository(pool), RatingService(RatingRepository(pool)))
			System.gc()
			ManagementFactory.getMemoryPoolMXBeans().forEach { it.resetPeakUsage() }
			val before = usedHeap()
			val started = System.nanoTime()
			val report = sweep.run(dryRun = true)
			val millis = (System.nanoTime() - started) / 1_000_000
			val growthMb = (peakHeap() - before) / (1024 * 1024)
			println(
				"dedupe sweep (sparse): $works works -> ${report.candidates} candidates, ${report.planned} planned merges, " +
					"$millis ms, peak heap growth $growthMb MB",
			)
			assertTrue(report.candidates >= 2 * report.planned, "every planned merge has two candidates")
			assertEquals(expectedPairs, report.planned, "every seeded twin is planned")
			assertTrue(growthMb < 200, "peak heap growth was $growthMb MB")
		}
	}

	@Test
	fun `the sweep at live data shape (200k colliding title keys) stays bounded in memory`() {
		assumeTrue(PostgresTestBase.isAvailable && System.getenv("RUN_DEDUPE_BENCHMARK") == "1", "opt-in benchmark")
		PostgresTestBase.database
		val uniqueWorks = 600_000
		val collidingKeys = 200_000
		seedLiveShape(uniqueWorks, collidingKeys)

		productionLikePool().use { pool ->
			val sweep = WorkDeduplicator(
				repository = WorkRepository(pool),
				ratings = RatingService(RatingRepository(pool)),
				maxMergesPerRun = 500,
			)
			System.gc()
			ManagementFactory.getMemoryPoolMXBeans().forEach { it.resetPeakUsage() }
			val before = usedHeap()
			val started = System.nanoTime()
			val report = sweep.run(dryRun = true)
			val millis = (System.nanoTime() - started) / 1_000_000
			val growthMb = (peakHeap() - before) / (1024 * 1024)
			println(
				"dedupe sweep (live shape): ${uniqueWorks + collidingKeys * 2} works, $collidingKeys colliding keys -> " +
					"${report.candidates} candidates, ${report.planned} planned merges, $millis ms, peak heap growth $growthMb MB",
			)
			assertEquals(collidingKeys, report.planned, "every colliding pair is planned across buckets")
			assertTrue(growthMb < 300, "peak heap growth was $growthMb MB")
		}
	}
}
