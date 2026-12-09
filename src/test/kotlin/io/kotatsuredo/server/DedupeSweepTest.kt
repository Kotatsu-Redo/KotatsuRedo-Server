package io.kotatsuredo.server

import io.kotatsuredo.server.ratings.RatingRepository
import io.kotatsuredo.server.ratings.RatingService
import io.kotatsuredo.server.works.DuplicateFinder
import io.kotatsuredo.server.works.WorkDeduplicator
import io.kotatsuredo.server.works.WorkRepository
import java.sql.Connection
import kotlin.random.Random
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The bounded duplicate sweep must plan exactly the merges the full-snapshot path plans, in the same
 * order: a wrong merge mixes two works' ratings and comments, so "almost the same" is not good enough.
 * [WorkRepository.dedupeSnapshot] stays in the code as the oracle for that comparison.
 */
class DedupeSweepTest {

	private val source by lazy { PostgresTestBase.database.source }
	private val repository by lazy { WorkRepository(source) }

	@BeforeTest
	fun clean() {
		PostgresTestBase.requireDatabase()
		source.connection.use { connection ->
			connection.createStatement().use {
				it.execute(
					"TRUNCATE work, work_title, work_alias, work_alias_observation, work_external_id, " +
						"work_merge_log, work_relation, work_pass, rating, work_rating_agg, comment, comment_vote, " +
						"dedupe_sweep_run, app_user, user_active_day, app_device RESTART IDENTITY CASCADE",
				)
			}
		}
	}

	/** Builds works, with the rows the sweep reads, from a seeded generator. */
	private class Seeder(private val connection: Connection, private val random: Random) {
		private val blocked = mutableListOf<Pair<Long, Long>>()
		private var counter = 0
		private val words = listOf(
			"Silver", "Tide", "Keeper", "Hollow", "Crown", "Ember", "Night", "Garden", "Blade", "Mirror",
			"Winter", "Harbor", "Phantom", "Lantern", "Orchard", "Thunder", "Velvet", "Compass", "Falcon", "Marrow",
		)

		init {
			connection.createStatement().use { statement ->
				statement.execute(
					"INSERT INTO app_user (id, secret_sha256) " +
						"SELECT 'u' || g, sha256(('secret-' || g)::bytea) FROM generate_series(0, 5) g",
				)
			}
		}

		/** A title no other call returns, made of letters only so no normalizer rule treats it as a number. */
		fun fresh(): String {
			var n = counter++
			val letters = StringBuilder()
			do {
				letters.append('a' + n % 26)
				n /= 26
			} while (n > 0)
			return letters.toString().replaceFirstChar { it.uppercase() }
		}

		fun stem(): String = "${words.random(random)} ${words.random(random)} ${fresh()}"

		fun <T> pick(vararg options: T): T = options[random.nextInt(options.size)]

		fun block(a: Long, b: Long) {
			blocked += a to b
		}

		fun work(
			canonical: String,
			year: Int? = null,
			type: String? = null,
			trusted: List<String> = listOf(canonical),
			untrusted: List<String> = emptyList(),
			externals: Map<String, String> = emptyMap(),
			sources: List<String> = listOf("MANGADEX"),
			activity: Int = 0,
		): Long {
			val id = connection.prepareStatement(
				"INSERT INTO work (canonical_title, year, content_type) VALUES (?, ?, ?) RETURNING id",
			).use { statement ->
				statement.setString(1, canonical)
				statement.setObject(2, year)
				statement.setString(3, type)
				statement.executeQuery().use { it.next(); it.getLong(1) }
			}
			connection.prepareStatement(
				"INSERT INTO work_title (work_id, title_raw, title_norm, kind, weight) VALUES (?, ?, ?, ?, ?) " +
					"ON CONFLICT DO NOTHING",
			).use { statement ->
				(trusted.map { it to 1.0 } + untrusted.map { it to 0.3 }).forEachIndexed { index, (title, weight) ->
					statement.setLong(1, id)
					statement.setString(2, title)
					statement.setString(3, title.lowercase())
					statement.setString(4, "t$index")
					statement.setDouble(5, weight)
					statement.addBatch()
				}
				statement.executeBatch()
			}
			externals.forEach { (provider, externalId) ->
				connection.prepareStatement("INSERT INTO work_external_id (provider, external_id, work_id) VALUES (?, ?, ?)").use {
					it.setString(1, provider)
					it.setString(2, externalId)
					it.setLong(3, id)
					it.executeUpdate()
				}
			}
			// Observations are both "which sources reported this work" and the activity count.
			val observations = sources.map { it to "u0" } + List(activity) { "MANGADEX" to "u${1 + it % 5}" }
			connection.prepareStatement(
				"INSERT INTO work_alias_observation (source, source_key, user_id, work_id, title_keys) " +
					"VALUES (?, ?, ?, ?, ARRAY['t']) ON CONFLICT DO NOTHING",
			).use { statement ->
				observations.forEachIndexed { index, (sourceName, user) ->
					statement.setString(1, sourceName)
					statement.setString(2, "k-$id-$index")
					statement.setString(3, user)
					statement.setLong(4, id)
					statement.addBatch()
				}
				statement.executeBatch()
			}
			return id
		}

		fun external(): Map<String, String> = mapOf(pick("mal", "anilist", "mangaupdates") to "x${counter++}")

		fun finish() {
			connection.prepareStatement("INSERT INTO work_relation (from_work, to_work, type) VALUES (?, ?, 'sequel')").use { statement ->
				blocked.forEach { (a, b) ->
					statement.setLong(1, a)
					statement.setLong(2, b)
					statement.addBatch()
				}
				statement.executeBatch()
			}
		}

		/** Every kind of case the planner has a rule for, plus plenty of works that match nothing. */
		fun populate() {
			// Plain duplicates, some differing in case, year, content type or blocked by a moderator.
			repeat(250) {
				val title = stem()
				val ids = List(2 + random.nextInt(2)) { index ->
					work(
						if (index == 1 && random.nextBoolean()) title.uppercase() else title,
						year = pick(null, 2020, 2020, 2031),
						type = pick("manga", "manhwa", null, "novel"),
						activity = random.nextInt(4),
					)
				}
				if (random.nextInt(5) == 0) block(ids[0], ids[1])
			}
			// Generic titles: more works than MAX_WORKS_PER_KEY must not be merged, exactly MAX must.
			for (size in listOf(DuplicateFinder.MAX_WORKS_PER_KEY, DuplicateFinder.MAX_WORKS_PER_KEY + 1, 12, 12, 15)) {
				val title = stem()
				repeat(size) { work(title) }
			}
			// A canonical title another work holds as a catalogue alternative.
			repeat(20) {
				// One claimant, with and without an external id.
				var alt = stem()
				work(alt)
				work(stem(), trusted = listOf(stem(), alt), externals = external())
				alt = stem()
				work(alt)
				work(stem(), trusted = listOf(alt))
				// Two claimants, both catalogue-backed: ambiguous.
				alt = stem()
				work(alt)
				work(stem(), trusted = listOf(alt), externals = external())
				work(stem(), trusted = listOf(alt), externals = external())
				// Three claimants, exactly one catalogue-backed: that one wins.
				alt = stem()
				work(alt, activity = 1)
				work(stem(), trusted = listOf(alt))
				work(stem(), trusted = listOf(alt), externals = external())
				work(stem(), trusted = listOf(alt))
				// Several claimants, none catalogue-backed.
				alt = stem()
				work(alt)
				work(stem(), trusted = listOf(alt))
				work(stem(), trusted = listOf(alt))
				// Several claimants, two of them catalogue-backed.
				alt = stem()
				work(alt)
				work(stem(), trusted = listOf(alt), externals = external())
				work(stem(), trusted = listOf(alt), externals = external())
				work(stem(), trusted = listOf(alt))
				// The work with the title has an identity of its own, so it does not join this way.
				alt = stem()
				work(alt, externals = external())
				work(stem(), trusted = listOf(alt), externals = external())
				// The alternative is only held at untrusted weight.
				alt = stem()
				work(alt)
				work(stem(), untrusted = listOf(alt))
				// A claimant that only a placeholder source ever reported takes no part.
				alt = stem()
				work(alt)
				work(stem(), trusted = listOf(alt), externals = external(), sources = listOf("LOCAL"))
				// A claimant that is blocked from the work.
				alt = stem()
				val first = work(alt)
				block(first, work(stem(), trusted = listOf(alt)))
			}
			// Titles that are only a tag name no work, but a tag-only work still holds trusted titles.
			repeat(20) {
				repeat(3) { work(pick("(ai generated)", "[Colored]", "{Official}")) }
				val alt = stem()
				work(alt)
				work("(ai generated)", trusted = listOf("(ai generated)", alt))
				work("(ai generated)", trusted = listOf(alt), externals = external())
			}
			// Works only a placeholder source reported, beside real ones with the same title.
			repeat(60) {
				val title = stem()
				work(title)
				work(title, sources = listOf("LOCAL"))
				work(title, sources = listOf("LOCAL", "MANGADEX"))
				work(title, sources = emptyList())
			}
			// Same title, different year or content type, or a year only the title states.
			repeat(40) {
				val title = stem()
				work(title, year = 1994)
				work(title, year = 2015)
				val other = stem()
				work(other, type = "novel")
				work(other, type = "manhwa")
				val dated = stem()
				work("$dated (2016-)")
				work("$dated (1940)")
				work("$dated (2017)")
				val sequel = stem()
				work(sequel)
				work("$sequel Part 2")
			}
			// Catalogue identities that agree, conflict or say nothing.
			repeat(30) {
				val title = stem()
				work(title, externals = mapOf("mal" to "m${counter++}"))
				work(title, externals = mapOf("anilist" to "a${counter++}"))
				work(title, externals = mapOf("mal" to "m${counter++}"))
				work(title)
				val twin = stem()
				work(twin, externals = mapOf("mal" to "m${counter++}", "anilist" to "a${counter++}"))
				work(twin, externals = mapOf("mal" to "m${counter++}"))
			}
			// A catalogue alternative that two works share while no canonical title uses it.
			repeat(100) {
				val alt = stem()
				work(stem(), trusted = listOf(stem(), alt))
				work(stem(), trusted = listOf(stem(), alt), externals = external())
			}
			// Everything else is unique.
			repeat(1500) { work(stem(), year = pick(null, 2010, 2020), type = pick("manga", "manhwa", null)) }
			finish()
		}
	}

	private fun seed(seed: Int) {
		source.connection.use { connection -> Seeder(connection, Random(seed)).populate() }
	}

	@Test
	fun `the bounded sweep plans exactly what the full snapshot plans`() {
		seed(20261113)
		val blocked = repository.blockedMergePairs()
		val snapshot = repository.dedupeSnapshot()
		val expected = DuplicateFinder.plan(snapshot, blocked)
		assertTrue(expected.size > 300, "the data should produce many merges, got ${expected.size}")
		assertTrue(snapshot.size > 3000, "a few thousand works, got ${snapshot.size}")

		// A tiny table that collides a lot, a roomy one, and slices smaller than the data in both.
		for ((expectedKeys, perBatch, chunk) in listOf(Triple(1L, 5_000, 1_000), Triple(1L, 7, 5), Triple(2_000_000L, 5_000, 1_000), Triple(2_000_000L, 13, 3))) {
			val candidates = repository.dedupeCandidates(perBatch, chunk, expectedKeys)
			assertEquals(
				expected,
				DuplicateFinder.plan(candidates, blocked),
				"same plan with table for $expectedKeys keys, $perBatch works per slice, $chunk ids per chunk",
			)
			assertEquals(candidates.map { it.id }, candidates.map { it.id }.sorted(), "candidates stay in id order")
			val involved = expected.flatMap { listOf(it.from, it.into) }.toSet()
			assertTrue(candidates.map { it.id }.containsAll(involved), "every work in the plan is a candidate")
			if (expectedKeys > 1) {
				assertTrue(candidates.size < snapshot.size, "a roomy table cuts the set down: ${candidates.size} of ${snapshot.size}")
			}
		}

		// The placeholder-only works are out of both.
		val sweep = WorkDeduplicator(repository, ratings = RatingService(RatingRepository(source))).run(dryRun = true)
		assertEquals(expected.size, sweep.planned)
	}

	@Test
	fun `a different seed agrees too`() {
		seed(7)
		val blocked = repository.blockedMergePairs()
		val expected = DuplicateFinder.plan(repository.dedupeSnapshot(), blocked)
		assertTrue(expected.isNotEmpty())
		assertEquals(expected, DuplicateFinder.plan(repository.dedupeCandidates(expectedKeys = 1_000_000), blocked))
	}

	@Test
	fun `reindexing in small batches adds the same rows as one big batch`() {
		fun seedTitles() {
			clean()
			source.connection.use { connection ->
				connection.createStatement().use { statement ->
					statement.execute("INSERT INTO work (canonical_title) SELECT 'Work ' || g FROM generate_series(1, 25) g")
					// Titles stored with a stale key only: the current normalizer also gives the spaceless one and,
					// for macrons, the expanded one. Odd works are merged away and must be left alone.
					statement.execute(
						"""
						INSERT INTO work_title (work_id, title_raw, title_norm, lang, kind, weight)
						SELECT g, CASE WHEN g % 3 = 0 THEN 'Ōsama Ranking ' || g ELSE 'Dragon Hunter ' || g END,
						       CASE WHEN g % 3 = 0 THEN 'osama ranking ' || g ELSE 'dragon hunter ' || g END,
						       'en', 'synonym', CASE WHEN g % 2 = 0 THEN 1.0 ELSE 0.3 END
						FROM generate_series(1, 25) g
						""".trimIndent(),
					)
					// A second row for the same title at a higher weight: the added keys take the higher one.
					statement.execute(
						"INSERT INTO work_title (work_id, title_raw, title_norm, lang, kind, weight) " +
							"SELECT g, 'Dragon Hunter ' || g, 'dragon hunter ' || g || ' alt', 'en', 'synonym', 0.9 " +
							"FROM generate_series(1, 25, 5) g WHERE g % 3 <> 0",
					)
					statement.execute("UPDATE work SET merged_into = 1 WHERE id IN (7, 19)")
				}
			}
		}

		fun rows(): List<String> = source.connection.use { connection ->
			connection.createStatement().use { statement ->
				statement.executeQuery(
					"SELECT work_id || '|' || title_raw || '|' || title_norm || '|' || lang || '|' || kind || '|' || weight " +
						"FROM work_title ORDER BY 1",
				).use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
			}
		}

		seedTitles()
		val before = rows().size
		val everything = repository.reindexTitleKeys(worksPerBatch = 1_000_000)
		val oneBatch = rows()
		assertTrue(everything > 0 && oneBatch.size == before + everything, "rows were added: $everything")
		assertEquals(0, repository.reindexTitleKeys(worksPerBatch = 1_000_000), "a second pass has nothing to add")

		seedTitles()
		val batched = repository.reindexTitleKeys(worksPerBatch = 4)
		assertEquals(everything, batched)
		assertEquals(oneBatch, rows())
		assertEquals(0, repository.reindexTitleKeys(worksPerBatch = 4))
	}

	@Test
	fun `crash guard skips a sweep when the previous run did not finish and resumes once acknowledged`() {
		seed(19)
		val sweep = WorkDeduplicator(repository, ratings = RatingService(RatingRepository(source)), maxMergesPerRun = 5)

		val first = sweep.run(dryRun = false)
		assertTrue(!first.skipped && first.merged in 1..5, "first run should apply up to cap: $first")
		assertEquals("completed", repository.latestDedupeRun()?.status)

		// Simulate a crashed/OOMed run that started and never wrote finished_at.
		val crashedId = repository.beginDedupeRun()
		assertTrue(crashedId != null)
		assertEquals("running", repository.latestDedupeRun()?.status)

		val skipped = sweep.run(dryRun = false)
		assertTrue(skipped.skipped, "must skip when previous run is still running")
		assertEquals(0, skipped.merged)

		// Operator acknowledges the crashed run; the next sweep proceeds normally.
		assertEquals(1, repository.acknowledgeUnfinishedDedupeRuns())
		val resumed = sweep.run(dryRun = false)
		assertTrue(!resumed.skipped, "must resume once unfinished run is acknowledged")
		assertEquals("completed", repository.latestDedupeRun()?.status)
	}

	@Test
	fun `bucketed sweep respects maxMergesPerRun without exceeding per-pass candidate budget`() {
		seed(23)
		val sweep = WorkDeduplicator(
			repository = repository,
			ratings = RatingService(RatingRepository(source)),
			maxMergesPerRun = 15,
			maxCandidatesPerPass = 200,
		)
		val report = sweep.run(dryRun = false)
		assertTrue(!report.skipped)
		assertEquals(15, report.merged, "must stop once maxMergesPerRun is reached")
	}
}
