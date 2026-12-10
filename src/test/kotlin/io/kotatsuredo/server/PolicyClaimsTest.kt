package io.kotatsuredo.server

import io.kotatsuredo.server.filter.FilterRules
import io.kotatsuredo.server.telemetry.TelemetryRetention
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The privacy notice, asserted against the schema it describes.
 *
 * `legal/PRIVACY.md` makes specific, checkable promises - no IP addresses anywhere, raw telemetry
 * deleted at seven days, blocked text at thirty, no email or password column. Those are the kind of
 * claim that is true on the day it is written and quietly false two migrations later, and the cost
 * of that is not a stale document: it is a privacy notice that misrepresents what the service does.
 *
 * So each one is a test. A migration that breaks a promise fails the build and forces the choice to
 * be deliberate - change the code, or change the notice.
 */
class PolicyClaimsTest {

	@BeforeTest
	fun setUp() = PostgresTestBase.requireDatabase()

	private fun columns(): List<Pair<String, String>> =
		PostgresTestBase.database.source.connection.use { connection ->
			connection.prepareStatement(
				"""
				SELECT table_name, column_name FROM information_schema.columns
				WHERE table_schema = 'public'
				""".trimIndent(),
			).use { statement ->
				statement.executeQuery().use { rows ->
					buildList { while (rows.next()) add(rows.getString(1) to rows.getString(2)) }
				}
			}
		}

	/** "We never store your IP address. Not in a web-server log, not in the database, not anywhere." */
	@Test
	fun `no table has anywhere to put an IP address`() {
		val suspects = columns().filter { (_, column) ->
			column.contains("ip_") || column == "ip" || column.endsWith("_ip") ||
				column.contains("address") || column.contains("remote")
		}
		assertTrue(suspects.isEmpty(), "the schema grew somewhere to store an address: $suspects")
	}

	/** "No email address, no password, no phone number, no name." */
	@Test
	fun `the identity table holds no contact details or credentials`() {
		val user = columns().filter { it.first == "app_user" }.map { it.second }.toSet()
		// `nickname` is disclosed and allowed; a real name is not.
		val candidates = user - "nickname"
		listOf("email", "password", "phone", "name", "username").forEach { forbidden ->
			assertTrue(
				candidates.none { it.contains(forbidden) },
				"app_user gained a '$forbidden' column, which the privacy notice says does not exist",
			)
		}
		// What it does hold, and nothing more.
		assertEquals(
			setOf(
				"id", "secret_sha256", "nickname", "created_at", "last_seen_at",
				"is_banned", "ban_reason", "is_shadowbanned", "is_supporter",
			),
			user,
			"app_user changed shape - check legal/PRIVACY.md still describes it",
		)
	}

	/** "The raw rows are deleted after 7 days." */
	@Test
	fun `raw telemetry retention is what the notice says`() {
		assertEquals(7L, TelemetryRetention.RETENTION_DAYS)
	}

	/**
	 * "each day's totals per source ... with no pseudonym in them."
	 *
	 * The rollup outlives the raw rows, so it is the table that must never grow a way back to a reporter.
	 */
	@Test
	fun `the daily telemetry totals hold no pseudonym`() {
		val daily = columns().filter { it.first == "source_probe_daily" }.map { it.second }.toSet()
		assertTrue(daily.isNotEmpty(), "source_probe_daily is gone - check legal/PRIVACY.md")
		assertTrue(
			daily.none { it.contains("reporter_day") || it.contains("user") || it.contains("pseudonym") },
			"source_probe_daily gained a per-reporter column: $daily",
		)
	}

	/** "...keeps a pair only when at least ten accounts did, and stores no account with it." */
	@Test
	fun `co-reading counts hold no account`() {
		val coRead = columns().filter { it.first == "work_coread" }.map { it.second }.toSet()
		assertTrue(coRead.isNotEmpty(), "work_coread is gone - check legal/PRIVACY.md")
		assertEquals(setOf("work_a", "work_b", "readers", "refreshed_at"), coRead, "work_coread gained a column")

		val neighbors = columns().filter { it.first == "work_coread_neighbor" }.map { it.second }.toSet()
		assertTrue(neighbors.isNotEmpty(), "work_coread_neighbor is gone - check legal/PRIVACY.md")
		assertEquals(
			setOf("work_id", "other_work_id", "readers", "score", "refreshed_at"),
			neighbors,
			"work_coread_neighbor gained a column",
		)
		assertEquals(10, io.kotatsuredo.server.works.WorkRepository.CO_READ_MIN_READERS)
	}

	/**
	 * "They are in your export, and they are deleted with your account."
	 *
	 * The notes of what an account opened are the most personal thing the server holds after the
	 * comments themselves, so deleting the account must take them too - by the database, not by code
	 * somebody has to remember to call.
	 */
	@Test
	fun `notes of the manga an account opened are deleted with it`() {
		val rules = PostgresTestBase.database.source.connection.use { connection ->
			connection.prepareStatement(
				"""
				SELECT k.table_name, rc.delete_rule
				FROM information_schema.referential_constraints rc
				JOIN information_schema.key_column_usage k ON k.constraint_name = rc.constraint_name
				WHERE k.column_name = 'user_id'
				  AND k.table_name IN ('work_alias_observation', 'work_genre_observation', 'work_creator_observation')
				""".trimIndent(),
			).use { statement ->
				statement.executeQuery().use { rows ->
					buildMap { while (rows.next()) put(rows.getString(1), rows.getString(2)) }
				}
			}
		}
		assertEquals(
			mapOf(
				"work_alias_observation" to "CASCADE",
				"work_genre_observation" to "CASCADE",
				"work_creator_observation" to "CASCADE",
			),
			rules,
		)
	}

	/**
	 * "Which manga you passed on ... one note for each work, under your account ... when."
	 *
	 * A pass is which work, that it was passed, and when - nothing else - and is tied to the account by
	 * a key that deletes with it. `origin_work_id` is only the work the pass was made on, so a merge can
	 * be undone; it is the same work the pass names. A column more would be something the notice does
	 * not say.
	 */
	@Test
	fun `a pass holds the work, the account and the date, and nothing else`() {
		val pass = columns().filter { it.first == "work_pass" }.map { it.second }.toSet()
		assertEquals(setOf("work_id", "user_id", "created_at", "origin_work_id"), pass, "work_pass changed shape - check legal/PRIVACY.md")
	}

	/** "Deleting your account removes all of them." - by the database, not by code somebody must remember. */
	@Test
	fun `passes are deleted with the account or the work`() {
		val rules = PostgresTestBase.database.source.connection.use { connection ->
			connection.prepareStatement(
				"""
				SELECT k.column_name, rc.delete_rule
				FROM information_schema.referential_constraints rc
				JOIN information_schema.key_column_usage k ON k.constraint_name = rc.constraint_name
				WHERE k.table_name = 'work_pass'
				""".trimIndent(),
			).use { statement ->
				statement.executeQuery().use { rows ->
					buildMap { while (rows.next()) put(rows.getString(1), rows.getString(2)) }
				}
			}
		}
		assertEquals(mapOf("user_id" to "CASCADE", "work_id" to "CASCADE"), rules)
	}

	/**
	 * "A work is ranked lower in suggestions only once at least ten accounts have passed on it."
	 *
	 * That is the lowering only. A pass also removes the work from the passing account's own
	 * contribution to co-reading, which the notice says separately and which can by itself change whether
	 * a pair is still counted. The minimum the notice states is the one the ranking uses.
	 */
	@Test
	fun `passes count in suggestions only from ten accounts`() {
		assertEquals(10, io.kotatsuredo.server.works.PassRule.MIN_ACCOUNTS)
	}

	/** "That text is kept for 30 days and then erased." */
	@Test
	fun `blocked text retention is what the notice says`() {
		assertEquals(30L, FilterRules.CONTEXT_RETENTION_DAYS)
	}

	/**
	 * "Your comments are blanked. The empty rows stay so that replies other people wrote underneath
	 * them still have a thread to hang from."
	 *
	 * Which requires the author to be nullable and the key to be `SET NULL`. If it ever goes back to
	 * `CASCADE`, deleting an account deletes other people's replies - see `AccountDeletionTest`.
	 */
	@Test
	fun `deleting an account cannot cascade into other people's comments`() {
		val nullable = PostgresTestBase.database.source.connection.use { connection ->
			connection.prepareStatement(
				"""
				SELECT is_nullable FROM information_schema.columns
				WHERE table_schema = 'public' AND table_name = 'comment' AND column_name = 'user_id'
				""".trimIndent(),
			).use { it.executeQuery().use { rows -> rows.next(); rows.getString(1) } }
		}
		assertEquals("YES", nullable, "comment.user_id must be nullable for a deletion to tombstone")

		val rule = PostgresTestBase.database.source.connection.use { connection ->
			connection.prepareStatement(
				"""
				SELECT rc.delete_rule
				FROM information_schema.referential_constraints rc
				JOIN information_schema.key_column_usage k ON k.constraint_name = rc.constraint_name
				WHERE k.table_name = 'comment' AND k.column_name = 'user_id'
				""".trimIndent(),
			).use { it.executeQuery().use { rows -> rows.next(); rows.getString(1) } }
		}
		assertEquals("SET NULL", rule, "comment.user_id must not cascade on delete")
	}

	/** "a log the database itself will not let anyone edit or delete" - the content policy's claim. */
	@Test
	fun `the moderation log cannot be rewritten`() {
		val triggers = PostgresTestBase.database.source.connection.use { connection ->
			connection.prepareStatement(
				"SELECT event_manipulation FROM information_schema.triggers WHERE event_object_table = 'mod_action'",
			).use { statement ->
				statement.executeQuery().use { rows ->
					buildSet<String> { while (rows.next()) add(rows.getString(1)) }
				}
			}
		}
		assertTrue("UPDATE" in triggers, "mod_action has no trigger blocking UPDATE")
		assertTrue("DELETE" in triggers, "mod_action has no trigger blocking DELETE")
	}

	/**
	 * A policy nobody can open is not published.
	 *
	 * The documents are Markdown in `legal/` so their history is reviewable, and copied into the jar
	 * so the instance serves the text that was actually committed. A build that forgets the copy step
	 * leaves the server serving "this document is missing", which is worse than not linking to it.
	 */
	@Test
	fun `the policy documents are packaged with the server`() {
		listOf("TERMS", "PRIVACY", "CONTENT-POLICY").forEach { name ->
			val text = javaClass.getResourceAsStream("/legal/$name.md")?.bufferedReader()?.readText()
			assertTrue(!text.isNullOrBlank(), "legal/$name.md is not on the classpath")
			assertTrue(
				text!!.contains("Kotatsu-Redo community server"),
				"legal/$name.md does not look like the document it should be",
			)
		}
		assertTrue(
			!javaClass.getResourceAsStream("/rules.html")?.bufferedReader()?.readText().isNullOrBlank(),
			"rules.html is not on the classpath",
		)
	}

	/**
	 * "It never contains which manga you looked at, or any title, or any search you typed."
	 *
	 * The telemetry table is about sources, so it must have no column that could carry a work.
	 */
	@Test
	fun `telemetry cannot carry what anyone was reading`() {
		val probe = columns().filter { it.first == "source_probe_raw" }.map { it.second }.toSet()
		listOf("work", "manga", "title", "query", "search", "url").forEach { forbidden ->
			assertTrue(
				probe.none { it.contains(forbidden) },
				"source_probe_raw gained a '$forbidden' column; telemetry is about sources, not reading",
			)
		}
	}
}
