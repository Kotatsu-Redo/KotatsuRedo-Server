package io.kotatsuredo.server

import io.kotatsuredo.server.works.DedupeRunGuard
import io.kotatsuredo.server.works.DedupeRunRecord
import io.kotatsuredo.server.works.DedupeWork
import io.kotatsuredo.server.works.DuplicateFinder
import io.kotatsuredo.server.works.KeyCensus
import io.kotatsuredo.server.works.WorkDeduplicator
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Pure-JVM tests for the duplicate sweep's production-safety properties:
 *  - Live data shape (~200,000 colliding title keys -> 400,000 colliding works) under KeyCensus +
 *    bucketed DuplicateFinder planning, asserting exact pair detection and bounded heap growth.
 *  - Equivalence / zero false merges for key-hash bucketed planning vs single-pass planning.
 *  - Crash/unfinished-run guard skipping on unfinished (`running`) runs and resuming on acknowledgement.
 *  - Configurable merges-per-run cap and enable toggle in [Config].
 */
class DedupeLiveShapeTest {

	@Test
	fun `bucketed planning at live data shape (200k colliding title keys) finds all pairs in bounded memory`() {
		val collidingKeys = 200_000
		val uniqueWorks = 100_000
		val totalWorks = uniqueWorks + collidingKeys * 2
		val maxCandidatesPerPass = WorkDeduplicator.DEFAULT_MAX_CANDIDATES_PER_PASS

		fun titleFor(index: Int): String = when {
			index < uniqueWorks -> "SoloWorkAlpha$index"
			else -> "TwinWorkBeta${(index - uniqueWorks) % collidingKeys}"
		}

		System.gc()
		ManagementFactory.getMemoryPoolMXBeans().forEach { it.resetPeakUsage() }
		val beforeBytes = usedHeap()

		val census = KeyCensus.forExpectedKeys(totalWorks.toLong())
		for (i in 0 until totalWorks) {
			census.add(KeyCensus.keysOf(titleFor(i), emptyList()))
		}

		var markedCount = 0
		for (i in 0 until totalWorks) {
			if (census.isCandidate(KeyCensus.keysOf(titleFor(i), emptyList()))) markedCount++
		}
		assertTrue(markedCount >= collidingKeys * 2, "all 400k colliding works must be marked, got $markedCount")

		val buckets = ((markedCount + maxCandidatesPerPass - 1) / maxCandidatesPerPass).coerceAtLeast(2)
		var totalPlanned = 0
		var maxBucketWorks = 0
		for (bucket in 0 until buckets) {
			val bucketWorks = ArrayList<DedupeWork>(maxCandidatesPerPass)
			val trustedAllowed = HashSet<Long>()
			for (i in 0 until totalWorks) {
				val title = titleFor(i)
				val keys = KeyCensus.keysOf(title, emptyList())
				if (census.isCandidateInBucket(keys, bucket, buckets)) {
					val id = (i + 1).toLong()
					bucketWorks.add(DedupeWork(id = id, canonicalTitle = title, year = 2022, contentType = "manga"))
					if (census.allLiveCanonicalInBucket(keys, bucket, buckets)) trustedAllowed.add(id)
				}
			}
			maxBucketWorks = maxOf(maxBucketWorks, bucketWorks.size)
			val plan = DuplicateFinder.plan(
				works = bucketWorks,
				keyFilter = { key -> KeyCensus.bucketOf(KeyCensus.hash64(key), buckets) == bucket },
				allowTrustedMatch = { id -> id in trustedAllowed },
			)
			totalPlanned += plan.size
		}

		val peakGrowthMb = (peakHeap() - beforeBytes) / (1024 * 1024)
		assertEquals(collidingKeys, totalPlanned, "every one of the 200k colliding pairs must be planned")
		assertTrue(
			maxBucketWorks < collidingKeys,
			"bucketing must keep each pass far smaller than the full 400k candidate set (max bucket was $maxBucketWorks)",
		)
		assertTrue(peakGrowthMb < 350, "peak heap growth at 200k colliding keys was $peakGrowthMb MB")
	}

	@Test
	fun `bucketed planning never produces a false merge on ambiguous multi-key trusted matches`() {
		// Work 1 has canonical title "Alpha / Beta" (or two keys via normalizer: spaceless + spaced).
		// Suppose two different anchored works claim different keys of work 1: unpartitioned rejects it
		// as ambiguous, and bucketed planning must also never falsely merge it.
		val works = listOf(
			DedupeWork(id = 1, canonicalTitle = "Dragon Hunter", year = 2020, contentType = "manga"),
			DedupeWork(
				id = 2,
				canonicalTitle = "Other One",
				year = 2020,
				contentType = "manga",
				trustedTitles = listOf("Dragon Hunter"),
				externalIds = mapOf("mal" to setOf("1")),
			),
			DedupeWork(
				id = 3,
				canonicalTitle = "Other Two",
				year = 2020,
				contentType = "manga",
				trustedTitles = listOf("DragonHunter"),
				externalIds = mapOf("mal" to setOf("2")),
			),
			// Clean canonical twin that MUST still be planned under bucketing.
			DedupeWork(id = 4, canonicalTitle = "Clean Twin", year = 2021, contentType = "manga"),
			DedupeWork(id = 5, canonicalTitle = "Clean Twin", year = 2021, contentType = "manga"),
		)
		val unpartitioned = DuplicateFinder.plan(works)
		assertEquals(listOf(5L to 4L), unpartitioned.map { it.from to it.into })

		val census = KeyCensus.forExpectedKeys(1000)
		works.forEach { census.add(KeyCensus.keysOf(it.canonicalTitle, it.trustedTitles)) }
		val buckets = 4
		val seenFrom = HashSet<Long>()
		val bucketed = buildList {
			for (bucket in 0 until buckets) {
				val slice = works.filter { census.isCandidateInBucket(KeyCensus.keysOf(it.canonicalTitle, it.trustedTitles), bucket, buckets) }
				val trustedAllowed = slice
					.filter { census.allLiveCanonicalInBucket(KeyCensus.keysOf(it.canonicalTitle, it.trustedTitles), bucket, buckets) }
					.map { it.id }
					.toSet()
				DuplicateFinder.plan(
					works = slice,
					keyFilter = { key -> KeyCensus.bucketOf(KeyCensus.hash64(key), buckets) == bucket },
					allowTrustedMatch = { id -> id in trustedAllowed },
				).forEach { merge ->
					if (seenFrom.add(merge.from)) add(merge)
				}
			}
		}
		assertEquals(listOf(5L to 4L), bucketed.map { it.from to it.into })
	}

	@Test
	fun `crash guard skips after an unfinished run, tolerates normal exceptions, and resumes once acknowledged`() {
		val guard = InMemoryDedupeRunGuard()
		var executions = 0

		// 1. Normal successful run -> recorded completed.
		val ok = WorkDeduplicator.runGuarded(guard, dryRun = false, respectCrashGuard = true) {
			executions++
			WorkDeduplicator.Report(undone = 0, reindexedTitles = 0, planned = 2, merged = 2, candidates = 4)
		}
		assertFalse(ok.skipped)
		assertEquals(1, executions)
		assertEquals("completed", guard.latestDedupeRun()?.status)

		// 2. Ordinary Exception -> recorded failed, does NOT block subsequent runs.
		assertFailsWith<IllegalStateException> {
			WorkDeduplicator.runGuarded(guard, dryRun = false, respectCrashGuard = true) {
				executions++
				throw IllegalStateException("transient db hiccup")
			}
		}
		assertEquals("failed", guard.latestDedupeRun()?.status)
		val afterTransient = WorkDeduplicator.runGuarded(guard, dryRun = false, respectCrashGuard = true) {
			executions++
			WorkDeduplicator.Report(undone = 0, reindexedTitles = 0, planned = 0, merged = 0, candidates = 0)
		}
		assertFalse(afterTransient.skipped)
		assertEquals(3, executions)

		// 3. Fatal Error (e.g. OutOfMemoryError) -> bypasses Exception catch, leaves status = 'running'.
		assertFailsWith<OutOfMemoryError> {
			WorkDeduplicator.runGuarded(guard, dryRun = false, respectCrashGuard = true) {
				executions++
				throw OutOfMemoryError("simulated OOM")
			}
		}
		assertEquals("running", guard.latestDedupeRun()?.status)

		// 4. Next scheduled run sees status = 'running' and SKIPS without executing.
		val skipped = WorkDeduplicator.runGuarded(guard, dryRun = false, respectCrashGuard = true) {
			executions++
			error("must not execute while previous run is unfinished")
		}
		assertTrue(skipped.skipped)
		assertEquals(4, executions)

		// 5. Operator acknowledges the crashed run -> sweeps resume.
		assertEquals(1, guard.acknowledgeUnfinishedDedupeRuns())
		assertEquals("acknowledged", guard.latestDedupeRun()?.status)
		val resumed = WorkDeduplicator.runGuarded(guard, dryRun = false, respectCrashGuard = true) {
			executions++
			WorkDeduplicator.Report(undone = 0, reindexedTitles = 0, planned = 1, merged = 1, candidates = 2)
		}
		assertFalse(resumed.skipped)
		assertEquals(5, executions)
		assertEquals("completed", guard.latestDedupeRun()?.status)
	}

	@Test
	fun `config parses and validates dedupe sweep settings`() {
		val baseEnv = mapOf(
			"APP_ENV" to "development",
			"DATABASE_URL" to "jdbc:postgresql://localhost:5432/kotatsuredo",
			"DATABASE_USER" to "kotatsuredo",
			"DATABASE_PASSWORD" to "secret",
			"DEVICE_PEPPER" to "0123456789abcdef0123456789abcdef",
			"MOD_TOTP_ENCRYPTION_KEY" to "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
		)
		val defaults = Config.fromEnv(baseEnv)
		assertTrue(defaults.dedupeSweepEnabled)
		assertEquals(WorkDeduplicator.MAX_MERGES_PER_RUN, defaults.dedupeMaxMergesPerRun)

		val custom = Config.fromEnv(baseEnv + mapOf("DEDUPE_SWEEP_ENABLED" to "false", "DEDUPE_MAX_MERGES_PER_RUN" to "250"))
		assertFalse(custom.dedupeSweepEnabled)
		assertEquals(250, custom.dedupeMaxMergesPerRun)

		assertFailsWith<IllegalArgumentException> {
			Config.fromEnv(baseEnv + ("DEDUPE_MAX_MERGES_PER_RUN" to "0"))
		}
	}

	private class InMemoryDedupeRunGuard : DedupeRunGuard {
		private val runs = mutableListOf<DedupeRunRecord>()
		private var nextId = 1L

		override fun latestDedupeRun(): DedupeRunRecord? = runs.lastOrNull()

		override fun beginDedupeRun(): Long? {
			if (runs.lastOrNull()?.status == "running") return null
			val id = nextId++
			runs.add(DedupeRunRecord(id, Instant.now(), "running"))
			return id
		}

		override fun completeDedupeRun(runId: Long, report: WorkDeduplicator.Report) {
			update(runId, "completed")
		}

		override fun failDedupeRun(runId: Long, error: String) {
			update(runId, "failed")
		}

		override fun acknowledgeUnfinishedDedupeRuns(): Int {
			var count = 0
			for (i in runs.indices) {
				if (runs[i].status == "running") {
					runs[i] = runs[i].copy(status = "acknowledged")
					count++
				}
			}
			return count
		}

		private fun update(runId: Long, status: String) {
			val idx = runs.indexOfLast { it.id == runId }
			if (idx >= 0) runs[idx] = runs[idx].copy(status = status)
		}
	}

	private fun usedHeap(): Long = ManagementFactory.getMemoryPoolMXBeans()
		.filter { it.type == MemoryType.HEAP }
		.sumOf { it.usage.used }

	private fun peakHeap(): Long = ManagementFactory.getMemoryPoolMXBeans()
		.filter { it.type == MemoryType.HEAP }
		.sumOf { it.peakUsage.used }
}
