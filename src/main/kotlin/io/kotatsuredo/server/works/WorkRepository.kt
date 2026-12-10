package io.kotatsuredo.server.works

import io.kotatsuredo.server.catalogue.CatalogueCreator
import io.kotatsuredo.server.catalogue.CatalogueRecommendation
import io.kotatsuredo.server.catalogue.CatalogueRelation
import io.kotatsuredo.server.catalogue.CatalogueTag
import io.kotatsuredo.server.comments.CommentState
import io.kotatsuredo.server.db.withBackgroundLimits
import java.sql.Connection
import java.sql.Statement
import java.sql.Types
import java.time.Instant
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import javax.sql.DataSource

data class TitleToStore(
	val raw: String,
	val kind: String,
	val lang: String? = null,
	val weight: Double = 1.0,
)

data class WorkSeed(
	val canonicalTitle: String,
	val year: Int?,
	val contentType: String?,
	val nsfw: Boolean,
	val titles: List<TitleToStore>,
	val externalIds: Map<String, String>,
)

/** A work created from a source's own words, still waiting for a catalogue to describe it. */
data class PendingEnrichment(
	val workId: Long,
	val title: String,
	val year: Int?,
	val contentType: String?,
	val attempts: Int,
)

data class WorkCreationResult(
	val workId: Long,
	val created: Boolean,
	/** True when another request had already claimed this exact source alias. */
	val aliasAlreadyExisted: Boolean,
)

/** A work that shares genres with another, as [WorkRepository.similarTo] reports it. */
data class SimilarWork(
	val workId: Long,
	val title: String,
	val year: Int?,
	val contentType: String?,
	val nsfw: Boolean,
	/** See [WorkRepository.similarTo]. Comparable within one response, not across works. */
	val score: Double,
	val sharedGenres: Int,
	/**
	 * Found through co-reading alone, sharing too few genres to have been a candidate otherwise. Such
	 * a work is only worth listing where somebody can actually open it.
	 */
	val coReadOnly: Boolean = false,
	/** Stage 2 explainability hints (`co_read`, `catalogue_rec`, `same_creator`, `shared_tags`, `shared_genres`). */
	val reasons: List<String> = emptyList(),
	/** Stage 2 story relation to the seed (`sequel`, `prequel`, `side_story`, `alternative_version`). */
	val relation: String? = null,
	/** Stage 2 opaque 8-char SHA-256 creator tokens for cross-seed de-crowding on the client. */
	val creators: List<String> = emptyList(),
)

/** What one co-reading rebuild did, for the log. */
data class CoReadRefresh(
	/** Distinct (account, work) rows read, after the per-account cap. */
	val accountWorks: Long,
	/** Pairs stored: those at least [WorkRepository.CO_READ_MIN_READERS] accounts share. */
	val pairs: Long,
	val accountBuckets: Int,
	val pairBatches: Int,
)

/** One account's record of a source entry it asked about, as the data export reports it. */
data class AliasObservation(
	val source: String,
	val sourceKey: String,
	val workId: Long,
	/** The normalized title keys the entry was matched on - not the raw titles. */
	val titleKeys: List<String>,
	val createdAt: java.time.OffsetDateTime,
	val updatedAt: java.time.OffsetDateTime,
)

/** How "not interested" lowers a work in [WorkRepository.similarTo]. */
object PassRule {
	/** Accounts that must have passed on a work before it is lowered at all. */
	const val MIN_ACCOUNTS = 10

	/** The most a work can be lowered: if all of its readers passed on it, by this share. */
	const val WEIGHT = 0.3
}

/** A work an account said it was not interested in, for the account's own data export. */
data class WorkPass(
	val workId: Long,
	val createdAt: java.time.OffsetDateTime,
)

/** A cover address an account reported for a source entry, for the account's own data export. */
data class CoverObservation(
	val source: String,
	val sourceKey: String,
	val coverUrl: String,
	val updatedAt: java.time.OffsetDateTime,
)

/** One account's genre report for a work, as the data export reports it. */
data class GenreObservation(
	val workId: Long,
	val genre: String,
	val createdAt: java.time.OffsetDateTime,
)

/** One account's normalized author report for a work, as the data export reports it. */
data class CreatorObservation(
	val workId: Long,
	val creatorKey: String,
	val createdAt: java.time.OffsetDateTime,
)

/** One source known to carry a work, as [WorkRepository.sourcesFor] reports it. */
data class WorkSource(
	val source: String,
	val sourceKey: String,
	/** Distinct accounts that have seen this work on this source. Never fewer than two. */
	val reporters: Int,
	/** Day the work was last seen there, so a source that dropped it can fall down the list. */
	val lastSeen: LocalDate,
	/** True once the alias passed the resolver's own quorum. */
	val verified: Boolean,
	/** An address enough accounts agree on for this entry's cover. Null is the usual answer. */
	val coverUrl: String? = null,
)

class WorkRepository(internal val dataSource: DataSource) : DedupeRunGuard {

	/**
	 * Creates or updates a work identified by an external id, and returns its id.
	 *
	 * Keyed on the external id rather than the title so the importer is **idempotent**: re-running it
	 * updates the same rows instead of duplicating the catalogue, which matters because it will be
	 * re-run - on a schedule, and by hand whenever something goes wrong.
	 */
	fun upsertSeeded(provider: String, externalId: String, seed: WorkSeed): Long =
		dataSource.connection.use { connection ->
			connection.autoCommit = false
			try {
				val existing = connection.prepareStatement(
					"SELECT work_id FROM work_external_id WHERE provider = ? AND external_id = ?",
				).use { statement ->
					statement.setString(1, provider)
					statement.setString(2, externalId)
					statement.executeQuery().use { if (it.next()) it.getLong(1) else null }
				}

				val workId = existing?.also { id ->
					connection.prepareStatement(
						"UPDATE work SET canonical_title = ?, year = ?, content_type = ?, nsfw = ? WHERE id = ?",
					).use { statement ->
						statement.setString(1, seed.canonicalTitle)
						seed.year?.let {
							require(WorkLimits.isValidYear(it)) { "work year is outside the supported range" }
							statement.setShort(2, it.toShort())
						} ?: statement.setNull(2, Types.SMALLINT)
						statement.setString(3, seed.contentType)
						statement.setBoolean(4, seed.nsfw)
						statement.setLong(5, id)
						statement.executeUpdate()
					}
				} ?: connection.prepareStatement(
					"INSERT INTO work (canonical_title, year, content_type, nsfw) VALUES (?, ?, ?, ?)",
					Statement.RETURN_GENERATED_KEYS,
				).use { statement ->
					statement.setString(1, seed.canonicalTitle)
					seed.year?.let {
						require(WorkLimits.isValidYear(it)) { "work year is outside the supported range" }
						statement.setShort(2, it.toShort())
					} ?: statement.setNull(2, Types.SMALLINT)
					statement.setString(3, seed.contentType)
					statement.setBoolean(4, seed.nsfw)
					statement.executeUpdate()
					statement.generatedKeys.use { keys ->
						keys.next()
						keys.getLong(1)
					}
				}

				storeTitles(connection, workId, seed.titles)
				storeExternalIds(connection, workId, seed.externalIds)

				connection.commit()
				workId
			} catch (e: Exception) {
				connection.rollback()
				throw e
			}
		}

	/**
	 * Every title is stored under every key the normalizer produces, so a source using a different
	 * romanization still finds the work with an exact lookup instead of a fuzzy one.
	 */
	private fun storeTitles(connection: java.sql.Connection, workId: Long, titles: List<TitleToStore>) {
		connection.prepareStatement(
			"""
			INSERT INTO work_title (work_id, title_raw, title_norm, lang, kind, weight)
			VALUES (?, ?, ?, ?, ?, ?)
			ON CONFLICT (work_id, title_norm, kind) DO UPDATE SET
				weight = GREATEST(work_title.weight, EXCLUDED.weight)
			""".trimIndent(),
		).use { statement ->
			titles.forEach { title ->
				TitleNormalizer.keys(title.raw).forEach { key ->
					statement.setLong(1, workId)
					statement.setString(2, title.raw)
					statement.setString(3, key)
					statement.setString(4, title.lang)
					statement.setString(5, title.kind)
					statement.setDouble(6, title.weight)
					statement.addBatch()
				}
			}
			statement.executeBatch()
		}
	}

	private fun storeExternalIds(connection: java.sql.Connection, workId: Long, ids: Map<String, String>) {
		if (ids.isEmpty()) return
		connection.prepareStatement(
			"""
			INSERT INTO work_external_id (provider, external_id, work_id) VALUES (?, ?, ?)
			ON CONFLICT (provider, external_id) DO NOTHING
			""".trimIndent(),
		).use { statement ->
			ids.forEach { (provider, externalId) ->
				statement.setString(1, provider)
				statement.setString(2, externalId)
				statement.setLong(3, workId)
				statement.addBatch()
			}
			statement.executeBatch()
		}
	}

	/**
	 * Atomically claims a new source alias and all data belonging to its work.
	 *
	 * Misses are rare after warm-up, so a single transaction-level advisory lock is deliberately
	 * simpler and safer than leaving orphan works when two different aliases discover the same
	 * catalogue id concurrently. Existing alias hits never enter this path.
	 */
	fun createAndLinkWork(
		canonicalTitle: String,
		year: Int?,
		contentType: String?,
		nsfw: Boolean,
		titles: List<TitleToStore>,
		externalIds: Map<String, String>,
		source: String,
		sourceKey: String,
		confidence: Double,
		evidence: String,
		coverPHash: Long?,
	): WorkCreationResult = dataSource.connection.use connectionUse@ { connection ->
		connection.autoCommit = false
		try {
			connection.prepareStatement("SELECT pg_advisory_xact_lock(?)").use { statement ->
				statement.setLong(1, WORK_CREATION_LOCK)
				statement.execute()
			}

			val existingAlias = connection.prepareStatement(
				"SELECT work_id FROM work_alias WHERE source = ? AND source_key = ?",
			).use { statement ->
				statement.setString(1, source)
				statement.setString(2, sourceKey)
				statement.executeQuery().use { rows -> if (rows.next()) rows.getLong(1) else null }
			}
			if (existingAlias != null) {
				connection.commit()
				return@connectionUse WorkCreationResult(existingAlias, created = false, aliasAlreadyExisted = true)
			}

			// These identifiers come from a server-side catalogue record. Re-check them under the
			// creation lock: different source aliases can finish the same lookup concurrently, before
			// either work was visible to the resolver. Client-supplied identifiers never select here.
			val existingWork = findByExternalIds(connection, externalIds)
			val workId = existingWork ?: connection.prepareStatement(
				"INSERT INTO work (canonical_title, year, content_type, nsfw) VALUES (?, ?, ?, ?)",
				Statement.RETURN_GENERATED_KEYS,
			).use { statement ->
				statement.setString(1, canonicalTitle)
				year?.let {
					require(WorkLimits.isValidYear(it)) { "work year is outside the supported range" }
					statement.setShort(2, it.toShort())
				} ?: statement.setNull(2, Types.SMALLINT)
				statement.setString(3, contentType)
				statement.setBoolean(4, nsfw)
				statement.executeUpdate()
				statement.generatedKeys.use { keys -> keys.next(); keys.getLong(1) }
			}

			storeTitles(connection, workId, titles)
			storeExternalIds(connection, workId, externalIds)
			val aliasInserted = connection.prepareStatement(
				"""
				INSERT INTO work_alias (source, source_key, work_id, confidence, evidence, is_verified)
				VALUES (?, ?, ?, ?, ?, TRUE)
				ON CONFLICT (source, source_key) DO NOTHING
				""".trimIndent(),
			).use { statement ->
				statement.setString(1, source)
				statement.setString(2, sourceKey)
				statement.setLong(3, workId)
				statement.setDouble(4, confidence)
				statement.setString(5, evidence)
				statement.executeUpdate() > 0
			}
			if (!aliasInserted) {
				// Another resolution path claimed the alias after our initial check. Roll back every
				// provisional row and return its winner instead of leaking an orphan or a 500.
				val winner = connection.prepareStatement(
					"SELECT work_id FROM work_alias WHERE source = ? AND source_key = ?",
				).use { statement ->
					statement.setString(1, source)
					statement.setString(2, sourceKey)
					statement.executeQuery().use { rows -> if (rows.next()) rows.getLong(1) else null }
				}
				connection.rollback()
				return@connectionUse WorkCreationResult(
					checkNotNull(winner) { "conflicting alias disappeared" },
					created = false,
					aliasAlreadyExisted = true,
				)
			}
			coverPHash?.let { phash ->
				connection.prepareStatement(
					"""
					INSERT INTO work_cover_hash (work_id, phash, source) VALUES (?, ?, ?)
					ON CONFLICT (work_id, source) DO UPDATE SET phash = EXCLUDED.phash
					""".trimIndent(),
				).use { statement ->
					statement.setLong(1, workId)
					statement.setLong(2, phash)
					statement.setString(3, source)
					statement.executeUpdate()
				}
			}

			connection.commit()
			WorkCreationResult(workId, created = existingWork == null, aliasAlreadyExisted = false)
		} catch (e: Exception) {
			connection.rollback()
			throw e
		}
	}

	/**
	 * Relations are stored in a second pass: an edge often points at a work the importer has not
	 * reached yet, and creating a placeholder for it would pollute the catalogue with title-less rows.
	 */
	fun linkRelations(provider: String, edges: List<Triple<String, String, String>>): Int {
		if (edges.isEmpty()) return 0
		return dataSource.connection.use { connection ->
			connection.prepareStatement(
				"""
				INSERT INTO work_relation (from_work, to_work, type)
				SELECT f.work_id, t.work_id, ?
				FROM work_external_id f, work_external_id t
				WHERE f.provider = ? AND f.external_id = ?
				  AND t.provider = ? AND t.external_id = ?
				ON CONFLICT DO NOTHING
				""".trimIndent(),
			).use { statement ->
				edges.forEach { (fromExternal, toExternal, type) ->
					statement.setString(1, type)
					statement.setString(2, provider)
					statement.setString(3, fromExternal)
					statement.setString(4, provider)
					statement.setString(5, toExternal)
					statement.addBatch()
				}
				statement.executeBatch().count { it > 0 }
			}
		}
	}

	/** Works that still exist as themselves. A merged-away row is a redirect, not a work. */
	fun countWorks(): Long = dataSource.connection.use { connection ->
		connection.createStatement().use { statement ->
			statement.executeQuery("SELECT count(*) FROM work WHERE merged_into IS NULL").use {
				it.next()
				it.getLong(1)
			}
		}
	}

	fun findByTitle(normalized: String): List<Long> = dataSource.connection.use { connection ->
		connection.prepareStatement(
			"SELECT DISTINCT t.work_id FROM work_title t $ACTIVE_WORK WHERE t.title_norm = ?",
		).use { statement ->
			statement.setString(1, normalized)
			statement.executeQuery().use { rows ->
				buildList { while (rows.next()) add(rows.getLong(1)) }
			}
		}
	}

	// -- resumable progress ----------------------------------------------------------------------

	fun lastPage(provider: String): Int = dataSource.connection.use { connection ->
		connection.prepareStatement("SELECT last_page FROM seed_progress WHERE provider = ?").use { statement ->
			statement.setString(1, provider)
			statement.executeQuery().use { if (it.next()) it.getInt(1) else 0 }
		}
	}

	fun recordProgress(provider: String, page: Int, completed: Boolean) {
		dataSource.connection.use { connection ->
			connection.prepareStatement(
				"""
				INSERT INTO seed_progress (provider, last_page, last_run_at, completed)
				VALUES (?, ?, now(), ?)
				ON CONFLICT (provider) DO UPDATE SET
					last_page = EXCLUDED.last_page,
					last_run_at = EXCLUDED.last_run_at,
					completed = EXCLUDED.completed
				""".trimIndent(),
			).use { statement ->
				statement.setString(1, provider)
				statement.setInt(2, page)
				statement.setBoolean(3, completed)
				statement.executeUpdate()
			}
		}
	}

	// -- resolution lookups ----------------------------------------------------------------------

	fun findByAlias(source: String, sourceKey: String): Long? =
		dataSource.connection.use { connection ->
			connection.prepareStatement(
				"SELECT work_id FROM work_alias WHERE source = ? AND source_key = ?",
			).use { statement ->
				statement.setString(1, source)
				statement.setString(2, sourceKey)
				statement.executeQuery().use { if (it.next()) it.getLong(1) else null }
			}
		}

	/**
	 * The work an entry is, for a caller with no account - read-only, and only when it is aggregate.
	 *
	 * A verified alias answers outright. Otherwise the work that at least
	 * [SOURCE_CORROBORATION_REQUIRED] distinct, unsanctioned accounts have seen the entry as - the
	 * same rule [sourcesFor] uses, so an answer can never be one person's reading played back. Never
	 * writes: no work, alias or observation is created, and nothing about the asker is recorded.
	 *
	 * @return the work as stored, which may since have been merged - see [mergedInto]
	 */
	fun corroboratedWorkFor(source: String, sourceKey: String): Long? =
		dataSource.connection.use { connection -> corroboratedWork(connection, source, sourceKey) }

	/**
	 * [corroboratedWorkFor] on a connection the caller already holds, so that it can run inside a transaction.
	 *
	 * With [established], only accounts past the lowest trust tier count towards an observed work: more than a
	 * day old and active on at least three days, written out as [passersOf] and [agreedCovers] write it. A
	 * verified alias needs no such accounts, so it is unaffected.
	 */
	private fun corroboratedWork(
		connection: Connection,
		source: String,
		sourceKey: String,
		established: Boolean = false,
	): Long? =
		connection.prepareStatement(
			"""
			SELECT work_id FROM (
				SELECT work_id, 0 AS priority, 0 AS support
				FROM work_alias
				WHERE source = ? AND source_key = ? AND is_verified
				UNION ALL
				SELECT observation.work_id, 1, count(DISTINCT observation.user_id)
				FROM work_alias_observation observation
				JOIN app_user account ON account.id = observation.user_id
				WHERE observation.source = ? AND observation.source_key = ?
				  AND NOT account.is_banned AND NOT account.is_shadowbanned
				${if (established) ESTABLISHED_ACCOUNT_SQL else ""}
				GROUP BY observation.work_id
				HAVING count(DISTINCT observation.user_id) >= ?
			) candidates
			ORDER BY priority, support DESC, work_id
			LIMIT 1
			""".trimIndent(),
		).use { statement ->
			statement.setString(1, source)
			statement.setString(2, sourceKey)
			statement.setString(3, source)
			statement.setString(4, sourceKey)
			statement.setInt(5, SOURCE_CORROBORATION_REQUIRED)
			statement.executeQuery().use { rows -> if (rows.next()) rows.getLong(1) else null }
		}

	/** [findVerifiedAlias] on a connection the caller already holds. */
	private fun verifiedAlias(connection: Connection, source: String, sourceKey: String): Long? =
		connection.prepareStatement(
			"SELECT work_id FROM work_alias WHERE source = ? AND source_key = ? AND is_verified",
		).use { statement ->
			statement.setString(1, source)
			statement.setString(2, sourceKey)
			statement.executeQuery().use { rows -> if (rows.next()) rows.getLong(1) else null }
		}

	/** Only corroborated aliases may short-circuit resolution for every account. */
	fun findVerifiedAlias(source: String, sourceKey: String): Long? =
		dataSource.connection.use { connection ->
			connection.prepareStatement(
				"SELECT work_id FROM work_alias WHERE source = ? AND source_key = ? AND is_verified",
			).use { statement ->
				statement.setString(1, source)
				statement.setString(2, sourceKey)
				statement.executeQuery().use { rows -> if (rows.next()) rows.getLong(1) else null }
			}
		}

	fun observedAlias(source: String, sourceKey: String, userId: String, titleKeys: Collection<String>): Long? {
		if (titleKeys.isEmpty()) return null
		return dataSource.connection.use { connection ->
			connection.prepareStatement(
				"""
				SELECT work_id FROM work_alias_observation
				WHERE source = ? AND source_key = ? AND user_id = ? AND title_keys && ?::text[]
				""".trimIndent(),
			).use { statement ->
				statement.setString(1, source)
				statement.setString(2, sourceKey)
				statement.setString(3, userId)
				statement.setArray(4, connection.createArrayOf("text", titleKeys.distinct().toTypedArray()))
				statement.executeQuery().use { rows -> if (rows.next()) rows.getLong(1) else null }
			}
		}
	}

	/** Pending claims sharing a normalized title, ordered by independent support. */
	fun matchingObservedAliases(source: String, sourceKey: String, titleKeys: Collection<String>): List<Long> {
		if (titleKeys.isEmpty()) return emptyList()
		return dataSource.connection.use { connection ->
			connection.prepareStatement(
				"""
				SELECT work_id
				FROM work_alias_observation
				WHERE source = ? AND source_key = ? AND title_keys && ?::text[]
				GROUP BY work_id
				ORDER BY count(*) DESC, work_id
				LIMIT 20
				""".trimIndent(),
			).use { statement ->
				statement.setString(1, source)
				statement.setString(2, sourceKey)
				statement.setArray(3, connection.createArrayOf("text", titleKeys.distinct().toTypedArray()))
				statement.executeQuery().use { rows ->
					buildList { while (rows.next()) add(rows.getLong(1)) }
				}
			}
		}
	}

	/**
	 * Records one account's claim and promotes it only after independent settled-account agreement.
	 * A previously verified, conflicting alias is never replaced automatically.
	 */
	fun observeAlias(
		source: String,
		sourceKey: String,
		userId: String,
		workId: Long,
		titleKeys: Collection<String>,
	): Boolean = dataSource.connection.use { connection ->
		connection.autoCommit = false
		try {
			val verified = observeAlias(connection, source, sourceKey, userId, workId, titleKeys)
			connection.commit()
			verified
		} catch (error: Exception) {
			connection.rollback()
			throw error
		} finally {
			connection.autoCommit = true
		}
	}

	private fun observeAlias(
		connection: java.sql.Connection,
		source: String,
		sourceKey: String,
		userId: String,
		workId: Long,
		titleKeys: Collection<String>,
	): Boolean {
			// Serialise the count-and-promote decision for this source key. Without this lock, the
			// second and third observations can each see only two committed rows and both skip promotion.
			connection.prepareStatement("SELECT pg_advisory_xact_lock(hashtext(?), hashtext(?))").use { statement ->
				statement.setString(1, source)
				statement.setString(2, sourceKey)
				statement.execute()
			}
			connection.prepareStatement(
				"""
				INSERT INTO work_alias_observation (source, source_key, user_id, work_id, title_keys)
				VALUES (?, ?, ?, ?, ?)
				ON CONFLICT (source, source_key, user_id) DO UPDATE SET
					work_id = EXCLUDED.work_id, title_keys = EXCLUDED.title_keys, updated_at = now()
				""".trimIndent(),
			).use { statement ->
				statement.setString(1, source)
				statement.setString(2, sourceKey)
				statement.setString(3, userId)
				statement.setLong(4, workId)
				statement.setArray(5, connection.createArrayOf("text", titleKeys.distinct().toTypedArray()))
				statement.executeUpdate()
			}
			val agreement = connection.prepareStatement(
				"""
				SELECT count(*)
				FROM work_alias_observation observation
				JOIN user_trust trust ON trust.user_id = observation.user_id
				JOIN app_user account ON account.id = observation.user_id
				WHERE observation.source = ? AND observation.source_key = ? AND observation.work_id = ?
				  AND observation.title_keys && ?::text[] AND trust.tier >= ?
				  AND NOT account.is_banned AND NOT account.is_shadowbanned
				""".trimIndent(),
			).use { statement ->
				statement.setString(1, source)
				statement.setString(2, sourceKey)
				statement.setLong(3, workId)
				statement.setArray(4, connection.createArrayOf("text", titleKeys.distinct().toTypedArray()))
				statement.setInt(5, io.kotatsuredo.server.identity.TrustTier.ESTABLISHED.level)
				statement.executeQuery().use { rows -> rows.next(); rows.getInt(1) }
			}
			val verified = agreement >= ALIAS_AGREEMENT_REQUIRED
			if (verified) {
				connection.prepareStatement(
					"""
					INSERT INTO work_alias (source, source_key, work_id, confidence, evidence, is_verified)
					VALUES (?, ?, ?, ?, 'account_quorum', TRUE)
					ON CONFLICT (source, source_key) DO UPDATE SET
						work_id = EXCLUDED.work_id,
						confidence = EXCLUDED.confidence,
						evidence = EXCLUDED.evidence,
						is_verified = TRUE
					WHERE NOT work_alias.is_verified
					""".trimIndent(),
				).use { statement ->
					statement.setString(1, source)
					statement.setString(2, sourceKey)
					statement.setLong(3, workId)
					statement.setDouble(4, ResolutionMethod.OBSERVATION.confidence)
					statement.executeUpdate()
				}
			}
			return verified
	}

	/**
	 * A scrobbler link is the strongest anchor there is, so any one of them hitting is enough. Each
	 * provider is a separate cheap indexed lookup rather than one clever query.
	 */
	fun findByExternalIds(ids: Map<String, String>): Long? {
		if (ids.isEmpty()) return null
		dataSource.connection.use { connection ->
			return findByExternalIds(connection, ids)
		}
	}

	private fun findByExternalIds(connection: java.sql.Connection, ids: Map<String, String>): Long? {
		if (ids.isEmpty()) return null
		var match: Long? = null
		connection.prepareStatement(
			"SELECT work_id FROM work_external_id WHERE provider = ? AND external_id = ?",
		).use { statement ->
			ids.forEach { (provider, externalId) ->
				statement.setString(1, provider)
				statement.setString(2, externalId)
				statement.executeQuery().use { rows ->
					if (rows.next()) {
						val candidate = rows.getLong(1)
						// A bad catalogue payload can occasionally contain identifiers belonging to two
						// works. Refuse the ambiguous anchor instead of selecting by map iteration order.
						if (match != null && match != candidate) return null
						match = candidate
					}
				}
			}
		}
		return match
	}

	private fun findCompatibleObservedWork(
		connection: java.sql.Connection,
		userId: String,
		titleKeys: Collection<String>,
		canonicalTitle: String,
		year: Int?,
		contentType: String?,
	): Long? {
		if (titleKeys.isEmpty()) return null
		return connection.prepareStatement(
			"""
			SELECT DISTINCT work.id, work.canonical_title, work.year, work.content_type
			FROM work_alias_observation observation
			JOIN work ON work.id = observation.work_id AND work.merged_into IS NULL
			WHERE observation.user_id = ? AND observation.title_keys && ?::text[]
			ORDER BY work.id
			LIMIT 20
			""".trimIndent(),
		).use { statement ->
			statement.setString(1, userId)
			statement.setArray(2, connection.createArrayOf("text", titleKeys.distinct().toTypedArray()))
			statement.executeQuery().use { rows ->
				while (rows.next()) {
					val candidateYear = rows.getInt(3).takeUnless { rows.wasNull() }
					val metadata = Triple(rows.getString(2), candidateYear, rows.getString(4))
					if (WorkCompatibility.isCompatible(canonicalTitle, year, contentType, metadata)) {
						return rows.getLong(1)
					}
				}
				null
			}
		}
	}

	/** Exact-title works this account has already associated with any source. */
	fun observedWorks(userId: String, titleKeys: Collection<String>): List<Long> {
		if (titleKeys.isEmpty()) return emptyList()
		return dataSource.connection.use { connection ->
			connection.prepareStatement(
				"""
				SELECT DISTINCT observation.work_id
				FROM work_alias_observation observation
				JOIN work ON work.id = observation.work_id AND work.merged_into IS NULL
				WHERE observation.user_id = ? AND observation.title_keys && ?::text[]
				ORDER BY observation.work_id
				LIMIT 20
				""".trimIndent(),
			).use { statement ->
				statement.setString(1, userId)
				statement.setArray(2, connection.createArrayOf("text", titleKeys.distinct().toTypedArray()))
				statement.executeQuery().use { rows ->
					buildList { while (rows.next()) add(rows.getLong(1)) }
				}
			}
		}
	}

	/** Exact key hit. The hot path once a work knows the renderings sources actually use. */
	fun findByTitleKeys(keys: Collection<String>, minimumWeight: Double = 0.0): List<Long> {
		if (keys.isEmpty()) return emptyList()
		val placeholders = keys.joinToString(",") { "?" }
		return dataSource.connection.use { connection ->
			connection.prepareStatement(
				"SELECT DISTINCT t.work_id FROM work_title t $ACTIVE_WORK " +
					"WHERE t.weight >= ? AND t.title_norm IN ($placeholders)",
			).use { statement ->
				statement.setDouble(1, minimumWeight)
				keys.forEachIndexed { index, key -> statement.setString(index + 2, key) }
				statement.executeQuery().use { rows ->
					buildList { while (rows.next()) add(rows.getLong(1)) }
				}
			}
		}
	}

	/**
	 * Trigram candidates, ranked. Uses the pg_trgm GIN index via the `%` operator rather than
	 * computing similarity over every row.
	 */
	fun findSimilarTitles(
		key: String,
		threshold: Double,
		limit: Int = 20,
		minimumWeight: Double = 0.0,
	): List<Pair<Long, Double>> = findSimilarTitles(listOf(key), threshold, limit, minimumWeight)

	/**
	 * Resolves all fuzzy keys with one checkout and one statement. The lateral subquery preserves the
	 * per-key candidate limit and lets PostgreSQL use the pg_trgm index for each input key.
	 */
	fun findSimilarTitles(
		keys: Collection<String>,
		threshold: Double,
		limitPerKey: Int = 20,
		minimumWeight: Double = 0.0,
	): List<Pair<Long, Double>> {
		if (keys.isEmpty()) return emptyList()
		return dataSource.connection.use { connection ->
			connection.prepareStatement("SELECT set_limit(?::real)").use {
				it.setDouble(1, threshold)
				it.execute()
			}
			connection.prepareStatement(
				"""
				SELECT candidate.work_id, MAX(candidate.sim) AS sim
				FROM unnest(?::text[]) AS input(key)
				CROSS JOIN LATERAL (
					SELECT t.work_id, MAX(similarity(t.title_norm, input.key)) AS sim
					FROM work_title t $ACTIVE_WORK
					WHERE t.weight >= ? AND t.title_norm % input.key
					GROUP BY t.work_id
					ORDER BY sim DESC
					LIMIT ?
				) candidate
				GROUP BY candidate.work_id
				ORDER BY sim DESC
				""".trimIndent(),
			).use { statement ->
				statement.setArray(1, connection.createArrayOf("text", keys.distinct().toTypedArray()))
				statement.setDouble(2, minimumWeight)
				statement.setInt(3, limitPerKey)
				statement.executeQuery().use { rows ->
					return@use buildList { while (rows.next()) add(rows.getLong(1) to rows.getDouble(2)) }
				}
			}
		}
	}

	@Deprecated("Use the batched overload")
	private fun findSimilarTitlesOneAtATime(key: String, threshold: Double, limit: Int): List<Pair<Long, Double>> =
		dataSource.connection.use { connection ->
			// set_limit takes `real`, so the cast is required; it also sets the threshold the `%`
			// operator uses, and it is session-scoped - hence doing it on this same connection.
			connection.prepareStatement("SELECT set_limit(?::real)").use {
				it.setDouble(1, threshold)
				it.execute()
			}
			connection.prepareStatement(
				"""
				SELECT t.work_id, MAX(similarity(t.title_norm, ?)) AS sim
				FROM work_title t $ACTIVE_WORK
				WHERE t.title_norm % ?
				GROUP BY t.work_id
				ORDER BY sim DESC
				LIMIT ?
				""".trimIndent(),
			).use { statement ->
				statement.setString(1, key)
				statement.setString(2, key)
				statement.setInt(3, limit)
				statement.executeQuery().use { rows ->
					buildList { while (rows.next()) add(rows.getLong(1) to rows.getDouble(2)) }
				}
			}
		}

	fun coverHashesFor(workIds: Collection<Long>): Map<Long, List<Long>> {
		if (workIds.isEmpty()) return emptyMap()
		val placeholders = workIds.joinToString(",") { "?" }
		return dataSource.connection.use { connection ->
			connection.prepareStatement(
				"SELECT work_id, phash FROM work_cover_hash WHERE work_id IN ($placeholders)",
			).use { statement ->
				workIds.forEachIndexed { index, id -> statement.setLong(index + 1, id) }
				statement.executeQuery().use { rows ->
					buildMap<Long, MutableList<Long>> {
						while (rows.next()) {
							getOrPut(rows.getLong(1)) { mutableListOf() }.add(rows.getLong(2))
						}
					}
				}
			}
		}
	}

	fun titlesOf(workId: Long): Set<String> = dataSource.connection.use { connection ->
		connection.prepareStatement("SELECT title_norm FROM work_title WHERE work_id = ?").use { statement ->
			statement.setLong(1, workId)
			statement.executeQuery().use { rows ->
				buildSet { while (rows.next()) add(rows.getString(1)) }
			}
		}
	}

	fun metadataOf(workId: Long): Triple<String, Int?, String?>? = dataSource.connection.use { connection ->
		connection.prepareStatement(
			"SELECT canonical_title, year, content_type FROM work WHERE id = ? AND merged_into IS NULL",
		)
			.use { statement ->
				statement.setLong(1, workId)
				statement.executeQuery().use { rows ->
					if (!rows.next()) return@use null
					val year = rows.getInt(2).takeUnless { rows.wasNull() }
					Triple(rows.getString(1), year, rows.getString(3))
				}
			}
	}

	fun metadataOf(workIds: Collection<Long>): Map<Long, Triple<String, Int?, String?>> {
		if (workIds.isEmpty()) return emptyMap()
		val placeholders = workIds.joinToString(",") { "?" }
		return dataSource.connection.use { connection ->
			connection.prepareStatement(
				"SELECT id, canonical_title, year, content_type FROM work " +
					"WHERE merged_into IS NULL AND id IN ($placeholders)",
			).use { statement ->
				workIds.forEachIndexed { index, id -> statement.setLong(index + 1, id) }
				statement.executeQuery().use { rows ->
					buildMap {
						while (rows.next()) {
							val year = rows.getInt(3).takeUnless { rows.wasNull() }
							put(rows.getLong(1), Triple(rows.getString(2), year, rows.getString(4)))
						}
					}
				}
			}
		}
	}

	// -- writes ----------------------------------------------------------------------------------

	/** Creates a provisional work and its account observation as one all-or-nothing unit. */
	fun createObservedWork(
		canonicalTitle: String,
		year: Int?,
		contentType: String?,
		nsfw: Boolean,
		titles: List<TitleToStore>,
		externalIds: Map<String, String>,
		source: String,
		sourceKey: String,
		reporterId: String,
		titleKeys: Collection<String>,
		coverPHash: Long?,
	): WorkCreationResult = dataSource.connection.use { connection ->
		connection.autoCommit = false
		try {
			// Resolutions for different source keys use different in-process locks. Serialize only their
			// commit path, then recheck authoritative ids and this account's compatible observations in
			// case another request won the race while this one was resolving.
			connection.prepareStatement("SELECT pg_advisory_xact_lock(?)").use { statement ->
				statement.setLong(1, WORK_CREATION_LOCK)
				statement.execute()
			}
			val existingWork = findByExternalIds(connection, externalIds) ?: findCompatibleObservedWork(
				connection,
				reporterId,
				titleKeys,
				canonicalTitle,
				year,
				contentType,
			)
			val workId = existingWork ?: connection.prepareStatement(
				"INSERT INTO work (canonical_title, year, content_type, nsfw) VALUES (?, ?, ?, ?)",
				Statement.RETURN_GENERATED_KEYS,
			).use { statement ->
				statement.setString(1, canonicalTitle)
				year?.let {
					require(WorkLimits.isValidYear(it)) { "work year is outside the supported range" }
					statement.setShort(2, it.toShort())
				} ?: statement.setNull(2, Types.SMALLINT)
				statement.setString(3, contentType)
				statement.setBoolean(4, nsfw)
				statement.executeUpdate()
				statement.generatedKeys.use { keys -> keys.next(); keys.getLong(1) }
			}
			storeTitles(connection, workId, titles)
			storeExternalIds(connection, workId, externalIds)
			coverPHash?.let { phash ->
				connection.prepareStatement(
					"INSERT INTO work_cover_hash (work_id, phash, source) VALUES (?, ?, ?)",
				).use { statement ->
					statement.setLong(1, workId)
					statement.setLong(2, phash)
					statement.setString(3, source)
					statement.executeUpdate()
				}
			}
			observeAlias(connection, source, sourceKey, reporterId, workId, titleKeys)
			connection.commit()
			WorkCreationResult(workId, created = existingWork == null, aliasAlreadyExisted = false)
		} catch (error: Exception) {
			connection.rollback()
			throw error
		} finally {
			connection.autoCommit = true
		}
	}

	fun createWork(canonicalTitle: String, year: Int?, contentType: String?, nsfw: Boolean): Long =
		dataSource.connection.use { connection ->
			connection.prepareStatement(
				"INSERT INTO work (canonical_title, year, content_type, nsfw) VALUES (?, ?, ?, ?)",
				Statement.RETURN_GENERATED_KEYS,
			).use { statement ->
				statement.setString(1, canonicalTitle)
				year?.let {
					require(WorkLimits.isValidYear(it)) { "work year is outside the supported range" }
					statement.setShort(2, it.toShort())
				} ?: statement.setNull(2, Types.SMALLINT)
				statement.setString(3, contentType)
				statement.setBoolean(4, nsfw)
				statement.executeUpdate()
				statement.generatedKeys.use { keys -> keys.next(); keys.getLong(1) }
			}
		}

	fun addTitles(workId: Long, titles: List<TitleToStore>) {
		if (titles.isEmpty()) return
		dataSource.connection.use { connection -> storeTitles(connection, workId, titles) }
	}

	fun addExternalIds(workId: Long, ids: Map<String, String>) {
		if (ids.isEmpty()) return
		dataSource.connection.use { connection -> storeExternalIds(connection, workId, ids) }
	}

	fun linkAlias(source: String, sourceKey: String, workId: Long, confidence: Double, evidence: String): Long =
		dataSource.connection.use { connection ->
			connection.prepareStatement(
				"""
				WITH linked AS (
				INSERT INTO work_alias (source, source_key, work_id, confidence, evidence, is_verified)
				VALUES (?, ?, ?, ?, ?, TRUE)
				ON CONFLICT (source, source_key) DO UPDATE SET
					work_id = EXCLUDED.work_id,
					confidence = EXCLUDED.confidence,
					evidence = EXCLUDED.evidence,
					is_verified = TRUE
				WHERE NOT work_alias.is_verified
				RETURNING work_id
				)
				SELECT work_id FROM linked
				UNION ALL
				SELECT work_id FROM work_alias WHERE source = ? AND source_key = ?
				LIMIT 1
				""".trimIndent(),
			).use { statement ->
				statement.setString(1, source)
				statement.setString(2, sourceKey)
				statement.setLong(3, workId)
				statement.setDouble(4, confidence)
				statement.setString(5, evidence)
				statement.setString(6, source)
				statement.setString(7, sourceKey)
				statement.executeQuery().use { rows ->
					check(rows.next()) { "alias insert or lookup returned no row" }
					rows.getLong(1)
				}
			}
		}

	fun storeCoverHash(workId: Long, source: String, phash: Long) {
		dataSource.connection.use { connection ->
			connection.prepareStatement(
				"""
				INSERT INTO work_cover_hash (work_id, phash, source) VALUES (?, ?, ?)
				ON CONFLICT (work_id, source) DO UPDATE SET phash = EXCLUDED.phash
				""".trimIndent(),
			).use { statement ->
				statement.setLong(1, workId)
				statement.setLong(2, phash)
				statement.setString(3, source)
				statement.executeUpdate()
			}
		}
	}

	/**
	 * True when a work already carries user content, which makes an automatic merge unacceptable.
	 *
	 * Checks whatever content tables exist, so it starts returning real answers the moment M3 and M4a
	 * create `rating` and `comment` - rather than needing to be remembered and updated then.
	 */
	// -- genres ------------------------------------------------------------------------------------

	/**
	 * Records one account's genres for a work and publishes those enough accounts now agree on.
	 *
	 * Terms are mapped onto the closed vocabulary before anything is stored, so an unrecognised
	 * label never reaches the database, let alone a reader. Agreement is what makes the rest safe:
	 * one person's source calling everything "action" moves nothing.
	 *
	 * @return the genres published by this call
	 */
	fun observeGenres(workId: Long, userId: String, genres: Collection<String>): List<String> {
		val recognised = Genres.parseAll(genres)
		if (recognised.isEmpty()) return emptyList()
		return dataSource.connection.use { connection ->
			connection.prepareStatement(
				"""
				INSERT INTO work_genre_observation (work_id, genre, user_id)
				VALUES (?, ?, ?) ON CONFLICT DO NOTHING
				""".trimIndent(),
			).use { statement ->
				recognised.forEach { genre ->
					statement.setLong(1, workId)
					statement.setString(2, genre)
					statement.setString(3, userId)
					statement.addBatch()
				}
				statement.executeBatch()
			}
			connection.prepareStatement(
				"""
				INSERT INTO work_genre (work_id, genre, origin, reporters)
				SELECT observation.work_id, observation.genre, 'readers', count(*)
				FROM work_genre_observation observation
				JOIN app_user account ON account.id = observation.user_id
				WHERE observation.work_id = ? AND observation.genre = ANY(?)
				  AND NOT account.is_banned AND NOT account.is_shadowbanned
				GROUP BY observation.work_id, observation.genre
				HAVING count(*) >= ?
				ON CONFLICT (work_id, genre) DO UPDATE SET reporters = EXCLUDED.reporters
				RETURNING genre
				""".trimIndent(),
			).use { statement ->
				statement.setLong(1, workId)
				statement.setArray(2, connection.createArrayOf("text", recognised.toTypedArray()))
				statement.setInt(3, GENRE_AGREEMENT_REQUIRED)
				statement.executeQuery().use { rows ->
					buildList { while (rows.next()) add(rows.getString(1)) }
				}
			}
		}
	}

	/**
	 * Records one account's author reports for [workId] and promotes any normalized creator key
	 * corroborated by at least [CREATOR_AGREEMENT_REQUIRED] distinct established accounts into
	 * `work_creator`. Individual accounts' notes stay private and cascade on account deletion.
	 *
	 * @return the normalized creator keys promoted by this call
	 */
	fun observeCreators(workId: Long, userId: String, rawAuthors: Collection<String>): List<String> {
		val keys = rawAuthors.mapNotNull(CatalogueTags::creatorNameKey).distinct().take(MAX_CREATORS_PER_OBSERVATION)
		if (keys.isEmpty()) return emptyList()
		return dataSource.connection.use { connection ->
			connection.prepareStatement(
				"""
				INSERT INTO work_creator_observation (work_id, creator_key, user_id)
				VALUES (?, ?, ?) ON CONFLICT DO NOTHING
				""".trimIndent(),
			).use { statement ->
				keys.forEach { key ->
					statement.setLong(1, workId)
					statement.setString(2, key)
					statement.setString(3, userId)
					statement.addBatch()
				}
				statement.executeBatch()
			}
			connection.prepareStatement(
				"""
				INSERT INTO work_creator (work_id, creator_key, role)
				SELECT observation.work_id, observation.creator_key, 'author'
				FROM work_creator_observation observation
				JOIN app_user account ON account.id = observation.user_id
				WHERE observation.work_id = ? AND observation.creator_key = ANY(?)
				  AND NOT account.is_banned AND NOT account.is_shadowbanned
				  $ESTABLISHED_ACCOUNT_SQL
				GROUP BY observation.work_id, observation.creator_key
				HAVING count(*) >= ?
				ON CONFLICT (work_id, creator_key, role) DO NOTHING
				RETURNING creator_key
				""".trimIndent(),
			).use { statement ->
				statement.setLong(1, workId)
				statement.setArray(2, connection.createArrayOf("text", keys.toTypedArray()))
				statement.setInt(3, CREATOR_AGREEMENT_REQUIRED)
				statement.executeQuery().use { rows ->
					buildList { while (rows.next()) add(rows.getString(1)) }
				}
			}
		}
	}

	/**
	 * Remembers the cover address this account saw on a source entry, replacing what it reported before.
	 *
	 * Other readers' apps load what is served from here, which hands whoever controls the address those readers'
	 * IP addresses and a picture of their choosing. So nothing is served on anyone's word: see [agreedCovers].
	 */
	fun observeCover(source: String, sourceKey: String, userId: String, coverUrl: String) {
		dataSource.connection.use { connection ->
			connection.prepareStatement(
				"""
				INSERT INTO work_cover_observation (source, source_key, user_id, cover_url)
				VALUES (?, ?, ?, ?)
				ON CONFLICT (source, source_key, user_id)
				DO UPDATE SET cover_url = EXCLUDED.cover_url, updated_at = now()
				WHERE work_cover_observation.cover_url IS DISTINCT FROM EXCLUDED.cover_url
				""".trimIndent(),
			).use { statement ->
				statement.setString(1, source)
				statement.setString(2, sourceKey)
				statement.setString(3, userId)
				statement.setString(4, coverUrl)
				statement.executeUpdate()
			}
		}
	}

	/**
	 * The address several established accounts independently reported for each entry, where there is one.
	 *
	 * Exact agreement, so an address that differs per reader, like a signed one, simply never appears and the
	 * app falls back to asking the site. Only an account past the new tier counts: at least a day old and active on
	 * three days, the same bar as `user_trust` tier 1, so that making a few to agree with each other takes patience.
	 * Written out rather than joined to that view, which counts every active day of every reader of every entry.
	 *
	 * A cover is an extra on top of the list of sources, so this failing costs the covers and nothing else.
	 */
	private fun agreedCovers(connection: java.sql.Connection, entries: Collection<WorkSource>): Map<Pair<String, String>, String> {
		if (entries.isEmpty()) return emptyMap()
		// One entry can be listed under two works, and asking for it twice would count each report twice.
		val wanted = entries.map { it.source to it.sourceKey }.distinct()
		return runCatching {
			connection.prepareStatement(
				"""
				SELECT observation.source, observation.source_key, observation.cover_url
				FROM unnest(?::text[], ?::text[]) AS wanted(source, source_key)
				JOIN work_cover_observation observation
				  ON observation.source = wanted.source AND observation.source_key = wanted.source_key
				JOIN app_user account ON account.id = observation.user_id
				WHERE NOT account.is_banned AND NOT account.is_shadowbanned
				  AND account.created_at < now() - interval '1 day'
				  AND EXISTS (SELECT 1 FROM user_active_day active WHERE active.user_id = account.id OFFSET 2)
				GROUP BY observation.source, observation.source_key, observation.cover_url
				HAVING count(*) >= ?
				ORDER BY count(*)
				""".trimIndent(),
			).use { statement ->
				statement.setArray(1, connection.createArrayOf("text", wanted.map { it.first }.toTypedArray()))
				statement.setArray(2, connection.createArrayOf("text", wanted.map { it.second }.toTypedArray()))
				statement.setInt(3, COVER_AGREEMENT_REQUIRED)
				statement.executeQuery().use { rows ->
					// Most agreed last, so that it is the one left standing
					buildMap { while (rows.next()) put(rows.getString(1) to rows.getString(2), rows.getString(3)) }
				}
			}
		}.getOrElse { error ->
			log.warn("Could not look up agreed covers; answering without them", error)
			emptyMap()
		}
	}

	fun coverObservationsByPage(userId: String, after: Pair<String, String>?, limit: Int): List<CoverObservation> =
		dataSource.connection.use { connection ->
			connection.prepareStatement(
				"""
				SELECT source, source_key, cover_url, updated_at
				FROM work_cover_observation
				WHERE user_id = ? AND (source, source_key) > (?, ?)
				ORDER BY source, source_key
				LIMIT ?
				""".trimIndent(),
			).use { statement ->
				statement.setString(1, userId)
				statement.setString(2, after?.first.orEmpty())
				statement.setString(3, after?.second.orEmpty())
				statement.setInt(4, limit)
				statement.executeQuery().use { rows ->
					buildList {
						while (rows.next()) {
							add(
								CoverObservation(
									source = rows.getString(1),
									sourceKey = rows.getString(2),
									coverUrl = rows.getString(3),
									updatedAt = rows.getObject(4, java.time.OffsetDateTime::class.java),
								),
							)
						}
					}
				}
			}
		}

	/**
	 * Genres from a catalogue, which are curated upstream and need no quorum.
	 *
	 * A genre both sides know is marked as the catalogue's, because that is the stronger claim.
	 */
	fun applyCatalogueGenres(workId: Long, genres: Collection<String>) {
		val recognised = Genres.parseAll(genres)
		if (recognised.isEmpty()) return
		dataSource.connection.use { connection ->
			connection.prepareStatement(
				"""
				INSERT INTO work_genre (work_id, genre, origin, reporters)
				VALUES (?, ?, 'catalogue', 0)
				ON CONFLICT (work_id, genre) DO UPDATE SET origin = 'catalogue'
				""".trimIndent(),
			).use { statement ->
				recognised.forEach { genre ->
					statement.setLong(1, workId)
					statement.setString(2, genre)
					statement.addBatch()
				}
				statement.executeBatch()
			}
		}
	}

	/** The published genres of a work, catalogue-backed ones first. */
	fun genresOf(workId: Long): List<String> = dataSource.connection.use { connection ->
		connection.prepareStatement(
			"""
			SELECT genre FROM work_genre WHERE work_id = ?
			ORDER BY origin = 'catalogue' DESC, reporters DESC, genre
			""".trimIndent(),
		).use { statement ->
			statement.setLong(1, workId)
			statement.executeQuery().use { rows ->
				buildList { while (rows.next()) add(rows.getString(1)) }
			}
		}
	}

	/** [genresOf] for many works in one query. A work without published genres is absent. */
	fun genresOfAll(workIds: Collection<Long>): Map<Long, List<String>> {
		if (workIds.isEmpty()) return emptyMap()
		return dataSource.connection.use { connection ->
			connection.prepareStatement(
				"""
				SELECT work_id, genre FROM work_genre WHERE work_id = ANY(?)
				ORDER BY work_id, origin = 'catalogue' DESC, reporters DESC, genre
				""".trimIndent(),
			).use { statement ->
				statement.setArray(1, connection.createArrayOf("bigint", workIds.toTypedArray()))
				statement.executeQuery().use { rows ->
					val result = LinkedHashMap<Long, MutableList<String>>()
					while (rows.next()) {
						result.getOrPut(rows.getLong(1)) { ArrayList() }.add(rows.getString(2))
					}
					result
				}
			}
		}
	}

	/**
	 * Works like this one, best first.
	 *
	 * **Genres** are the base. Two works both tagged `action` have said almost nothing about each
	 * other, while two tagged `villainess` have said a great deal, so each shared genre is worth
	 * `ln(1 + commonest / works)` - `works` being how many works carry that genre and `commonest` the
	 * same count for the most common of this work's genres. Candidates come from the work's
	 * [SIMILAR_SEED_GENRES] rarest genres, because `action` alone would sweep in tens of thousands of
	 * works to score and throw away, and need [SIMILAR_SHARED_REQUIRED] genres in common: one is a
	 * coincidence. That sum is then scaled by `sqrt(shared / theirGenres)`: a work tagged with sixteen genres
	 * shares a few with almost anything, and without this it turns up near the top of every answer ahead of works
	 * that are actually about the same thing.
	 *
	 * Adult works only answer for adult works: a work flagged adult, or carrying `adult` or `ecchi` when the work
	 * asked about does not, is never a candidate. See [SUITED_TO_SEED].
	 *
	 * **Co-reading** says what genres cannot: that the people who read one thing read another. The
	 * [CO_READ_NEIGHBOURS] works most often opened by the same accounts (see [refreshCoReading]) join
	 * the candidates whatever their genres, each lifted by its cosine similarity
	 * `coreaders / sqrt(readers(this) * readers(that))`, scaled to the best genre score in the answer
	 * so that the two add up meaningfully:
	 *
	 *     base = genre + CO_READ_WEIGHT * bestGenre * cosine        (bestGenre = 1 with no genre match)
	 *
	 * Then three adjustments, deliberately mild and each exactly 1 without data, multiply the base:
	 *
	 *     quality   = 1 + QUALITY_WEIGHT * clamp((bayesian - globalMean) / RATING_HALF_SPAN, -1, 1)
	 *     readers   = 1 + READERSHIP_WEIGHT * min(1, ln(1 + readers) / ln(1 + READERSHIP_SATURATION))
	 *     era       = YEAR_FLOOR + (1 - YEAR_FLOOR) * exp(-|year - thisYear| / YEAR_SCALE)
	 *
	 * Quality comes from the rating aggregate, whose Bayesian prior already pulls a thinly rated work
	 * to the mean; readership is distinct accounts, so a widely read work wins a tie without drowning
	 * a niche match; era applies only when both years are known. Every input is an aggregate - nothing
	 * here can describe one person.
	 *
	 * One more adjustment only ever lowers, and only once enough readers agree. A work that at least
	 * [PassRule.MIN_ACCOUNTS] distinct, unsanctioned accounts said they were not interested in (`work_pass`)
	 * is multiplied by
	 *
	 *     passed    = 1 - PassRule.WEIGHT * passers / (passers + readers)      (exactly 1 below the minimum)
	 *
	 * with `readers` the same distinct-account readership used above, so a work most of its readers
	 * passed on loses nearly a third of its score and a widely read one that a few dozen passed on
	 * barely moves. Passers must also be past the lowest trust tier (see [passersOf]), so a crowd of
	 * fresh accounts cannot lower a work. Below the minimum this adjustment does nothing, so a handful of
	 * passes cannot be read off an answer; the other effect of a pass, on co-reading, is described there. Scores compare within one answer only: their scale depends on the
	 * work asked about.
	 */
	fun similarTo(workId: Long, limit: Int = MAX_SIMILAR): List<SimilarWork> =
		dataSource.connection.use { connection ->
			val byGenre = genreCandidates(connection, workId, limit * SIMILAR_RESCORE_POOL)
			val byTag = tagCandidates(connection, workId, limit * TAG_RESCORE_POOL)
			val coRead = coReadersOf(connection, workId)
			val catalogueRecs = catalogueRecommendationsOf(connection, workId)
			val sameCreators = sameCreatorWorksOf(connection, workId)
			val extraIds = (coRead.keys + catalogueRecs.keys + byTag.keys + sameCreators) - byGenre.keys
			val candidates = byGenre + candidateWorks(connection, workId, extraIds)
			if (candidates.isEmpty()) {
				return@use emptyList()
			}

			val readers = readersOf(connection, candidates.keys + workId)
			val (globalMean, bayesian) = qualityOf(connection, candidates.keys)
			val passers = passersOf(connection, candidates.keys)
			val (ownYear, ownContentType) = seedMetadataOf(connection, workId)
			val samePublications = samePublicationWorksOf(connection, workId, candidates.keys)
			val relatedWorks = relatedWorksOf(connection, workId)
			val ownReaders = readers[workId] ?: 0

			val scored = candidates.values
				.map { candidate ->
					val coReadEntry = coRead[candidate.workId]
					val theirReaders = readers[candidate.workId] ?: 0
					val coReadSignal = when {
						coReadEntry == null -> 0.0
						coReadEntry.precomputedScore != null -> coReadEntry.precomputedScore
						coReadEntry.readers > 0 && ownReaders > 0 && theirReaders > 0 -> {
							// Fallback when work_coread_neighbor has not been rebuilt yet: shrunk cosine.
							val shrink = coReadEntry.readers / (coReadEntry.readers + CO_READ_SHRINKAGE)
							(shrink * coReadEntry.readers / sqrt(ownReaders.toDouble() * theirReaders)).coerceAtMost(1.0)
						}
						else -> 0.0
					}
					val catRec = catalogueRecs[candidate.workId] ?: 0.0
					val tagSim = byTag[candidate.workId] ?: 0.0
					val isSameCreator = candidate.workId in sameCreators
					val reasons = buildList {
						if (coReadSignal > 0.0) add(REASON_CO_READ)
						if (catRec > 0.0) add(REASON_CATALOGUE_REC)
						if (isSameCreator) add(REASON_SAME_CREATOR)
						if (tagSim > 0.0) add(REASON_SHARED_TAGS)
						if (candidate.sharedGenres >= SIMILAR_SHARED_REQUIRED) add(REASON_SHARED_GENRES)
					}
					candidate.copy(
						score = similarityScore(
							genre = candidate.score,
							bestGenre = 1.0,
							coReadCosine = coReadSignal,
							catalogueRec = catRec,
							tagScore = tagSim,
							sameCreator = isSameCreator,
							samePublication = candidate.workId in samePublications,
							crossFormat = isCrossFormat(ownContentType, candidate.contentType),
							bayesian = bayesian[candidate.workId],
							globalMean = globalMean,
							readers = theirReaders,
							year = candidate.year,
							ownYear = ownYear,
							passers = passers[candidate.workId] ?: 0,
						),
						reasons = reasons,
						relation = relatedWorks[candidate.workId],
					)
				}
				.sortedWith(compareByDescending<SimilarWork> { it.score }.thenByDescending { it.sharedGenres }.thenBy { it.workId })

			val pool = scored.take((limit * 3).coerceAtLeast(limit))
			val creatorsByWork = creatorsOfAll(connection, pool.map { it.workId })
			diversifySimilar(pool, creatorsByWork, relatedWorks.keys, limit).map { work ->
				val tokens = creatorsByWork[work.workId].orEmpty()
					.map(::creatorToken)
					.distinct()
					.sorted()
					.take(MAX_CREATOR_TOKENS_PER_SIMILAR)
				if (tokens.isEmpty()) work else work.copy(creators = tokens)
			}
		}

	/**
	 * Works sharing enough of this one's rarest genres, scored by Global-IDF Weighted Cosine in `(0, 1]`.
	 * Using corpus-wide genre frequencies keeps scores calibrated across seed works for client-side
	 * multi-seed blending while still penalizing over-tagged works.
	 */
	private fun genreCandidates(connection: Connection, workId: Long, limit: Int): Map<Long, SimilarWork> =
		connection.prepareStatement(
			"""
			WITH target AS (SELECT genre FROM work_genre WHERE work_id = ?),
			seed AS (
				SELECT nsfw OR EXISTS (SELECT 1 FROM target WHERE genre = 'adult') AS adult FROM work WHERE id = ?
			),
			genre_df AS (
				SELECT genre, count(*)::float8 AS works FROM work_genre GROUP BY genre
			),
			corpus AS (
				SELECT greatest(sum(works) / 3.0, max(works), 1.0) AS total_works FROM genre_df
			),
			stats AS (
				SELECT genre, works, ln(1.0 + (SELECT total_works FROM corpus) / works) AS idf
				FROM genre_df
			),
			target_stats AS (
				SELECT s.genre, s.works, s.idf
				FROM target t JOIN stats s ON s.genre = t.genre
			),
			target_norm AS (
				SELECT sqrt(sum(idf * idf)) AS norm FROM target_stats
			),
			rare AS (SELECT genre FROM target_stats ORDER BY works LIMIT $SIMILAR_SEED_GENRES),
			-- Those with the most of them first. Which ones made the cut used to be up to the plan, and most of a
			-- common genre shares nothing else with this work, which left too few to score on a big catalogue.
			candidates AS (
				SELECT wg.work_id
				FROM work_genre wg JOIN rare r ON r.genre = wg.genre
				WHERE wg.work_id <> ?
				GROUP BY wg.work_id
				ORDER BY count(*) DESC, wg.work_id
				LIMIT $SIMILAR_CANDIDATES
			),
			scored AS (
				SELECT c.work_id,
				       (sum(CASE WHEN ts.genre IS NOT NULL THEN ts.idf * ts.idf ELSE 0.0 END) /
				         NULLIF((SELECT norm FROM target_norm) * sqrt(sum(s.idf * s.idf)), 0.0)) AS score,
				       count(ts.genre) AS shared
				FROM candidates c
				JOIN work_genre wg ON wg.work_id = c.work_id
				JOIN stats s ON s.genre = wg.genre
				LEFT JOIN target_stats ts ON ts.genre = wg.genre
				GROUP BY c.work_id
				HAVING count(ts.genre) >= $SIMILAR_SHARED_REQUIRED
			)
			SELECT w.id, w.canonical_title, w.year, w.content_type, w.nsfw, scored.score, scored.shared
			FROM scored
			JOIN work w ON w.id = scored.work_id AND w.merged_into IS NULL
			WHERE ($SAME_CONTENT_TYPE) AND $SUITED_TO_SEED
			ORDER BY scored.score DESC, scored.shared DESC, w.id
			LIMIT ?
			""".trimIndent(),
		).use { statement ->
			statement.setLong(1, workId)
			statement.setLong(2, workId)
			statement.setLong(3, workId)
			statement.setLong(4, workId)
			statement.setLong(5, workId)
			statement.setInt(6, limit)
			statement.executeQuery().use { rows -> rows.readSimilar(coReadOnly = false) }
		}

	/**
	 * Candidates discovered via granular curated tags (`work_tag`: MangaUpdates categories, MangaDex
	 * themes, AniList tags), scored by IDF-weighted cosine in `(0, 1]`.
	 */
	private fun tagCandidates(connection: Connection, workId: Long, limit: Int): Map<Long, Double> = runCatching {
		connection.prepareStatement(
			"""
			WITH target_tags AS (
				SELECT tag, weight::float8 AS weight
				FROM work_tag
				WHERE work_id = ?
				ORDER BY weight DESC, tag
				LIMIT $TAG_SEED_LIMIT
			),
			tag_df AS (
				SELECT wt.tag, count(*)::float8 AS df
				FROM work_tag wt
				JOIN target_tags tt ON tt.tag = wt.tag
				GROUP BY wt.tag
			),
			corpus AS (
				SELECT greatest(
					(SELECT greatest(reltuples, 0)::float8 FROM pg_class WHERE oid = 'work'::regclass),
					coalesce((SELECT max(df) FROM tag_df), 1.0),
					1.0
				) AS total_works
			),
			target_weighted AS (
				SELECT tt.tag,
				       tt.weight * ln(1.0 + (SELECT total_works FROM corpus) / df.df) AS w_idf,
				       ln(1.0 + (SELECT total_works FROM corpus) / df.df) AS idf
				FROM target_tags tt
				JOIN tag_df df ON df.tag = tt.tag
			),
			target_stats AS (
				SELECT sqrt(sum(w_idf * w_idf)) AS norm,
				       avg(idf * idf) AS avg_idf_sq
				FROM target_weighted
			),
			seed_tags AS (
				SELECT tag FROM target_weighted ORDER BY w_idf DESC LIMIT $TAG_RETRIEVAL_SEEDS
			),
			candidates AS (
				SELECT wt.work_id
				FROM work_tag wt JOIN seed_tags st ON st.tag = wt.tag
				WHERE wt.work_id <> ?
				GROUP BY wt.work_id
				HAVING count(*) >= $TAG_SHARED_REQUIRED
				ORDER BY count(*) DESC, wt.work_id
				LIMIT $TAG_CANDIDATES
			),
			target AS (SELECT genre FROM work_genre WHERE work_id = ?),
			seed AS (
				SELECT nsfw OR EXISTS (SELECT 1 FROM target WHERE genre = 'adult') AS adult FROM work WHERE id = ?
			),
			scored AS (
				SELECT c.work_id,
				       sum(CASE WHEN tw.tag IS NOT NULL THEN tw.w_idf * wt.weight::float8 * tw.idf ELSE 0.0 END) /
				         NULLIF(
				           (SELECT norm FROM target_stats) *
				             sqrt(sum(
				               CASE WHEN tw.tag IS NOT NULL
				                 THEN (wt.weight::float8 * tw.idf) * (wt.weight::float8 * tw.idf)
				                 ELSE (wt.weight::float8 * wt.weight::float8) * (SELECT avg_idf_sq FROM target_stats)
				               END
				             )),
				           0.0
				         ) AS score
				FROM candidates c
				JOIN work_tag wt ON wt.work_id = c.work_id
				LEFT JOIN target_weighted tw ON tw.tag = wt.tag
				GROUP BY c.work_id
				HAVING count(tw.tag) >= $TAG_SHARED_REQUIRED
			)
			SELECT w.id, scored.score
			FROM scored
			JOIN work w ON w.id = scored.work_id AND w.merged_into IS NULL
			WHERE scored.score > 0 AND ($COMPATIBLE_COMIC_TYPE) AND $SUITED_TO_SEED
			ORDER BY scored.score DESC, w.id
			LIMIT ?
			""".trimIndent(),
		).use { statement ->
			statement.setLong(1, workId)
			statement.setLong(2, workId)
			statement.setLong(3, workId)
			statement.setLong(4, workId)
			statement.setLong(5, workId)
			statement.setLong(6, workId)
			statement.setLong(7, workId)
			statement.setInt(8, limit)
			statement.executeQuery().use { rows ->
				val result = LinkedHashMap<Long, Double>()
				while (rows.next()) result[rows.getLong(1)] = rows.getDouble(2).coerceIn(0.0, 1.0)
				result
			}
		}
	}.getOrElse { error ->
		log.warn("Could not look up tag candidates for work {}; answering without them", workId, error)
		emptyMap()
	}

	/**
	 * Candidates from co-reading, catalogue recommendations, tags, or creators that did not come in
	 * through [genreCandidates], scored with the same Global-IDF Weighted Cosine for whatever genres
	 * they do share. Allows cross-comic matches (`manga` <-> `manhwa` <-> `manhua`) while keeping
	 * NSFW/adult and novel/hentai boundaries strict.
	 */
	private fun candidateWorks(connection: Connection, workId: Long, ids: Collection<Long>): Map<Long, SimilarWork> {
		if (ids.isEmpty()) return emptyMap()
		return connection.prepareStatement(
			"""
			WITH target AS (SELECT genre FROM work_genre WHERE work_id = ?),
			seed AS (
				SELECT nsfw OR EXISTS (SELECT 1 FROM target WHERE genre = 'adult') AS adult FROM work WHERE id = ?
			),
			genre_df AS (
				SELECT genre, count(*)::float8 AS works FROM work_genre GROUP BY genre
			),
			corpus AS (
				SELECT greatest(sum(works) / 3.0, max(works), 1.0) AS total_works FROM genre_df
			),
			stats AS (
				SELECT genre, works, ln(1.0 + (SELECT total_works FROM corpus) / works) AS idf
				FROM genre_df
			),
			target_stats AS (
				SELECT s.genre, s.works, s.idf
				FROM target t JOIN stats s ON s.genre = t.genre
			),
			target_norm AS (
				SELECT sqrt(sum(idf * idf)) AS norm FROM target_stats
			),
			scored AS (
				SELECT wg.work_id,
				       (sum(CASE WHEN ts.genre IS NOT NULL THEN ts.idf * ts.idf ELSE 0.0 END) /
				         NULLIF((SELECT norm FROM target_norm) * sqrt(sum(s.idf * s.idf)), 0.0)) AS score,
				       count(ts.genre) AS shared
				FROM work_genre wg
				JOIN stats s ON s.genre = wg.genre
				LEFT JOIN target_stats ts ON ts.genre = wg.genre
				WHERE wg.work_id = ANY(?)
				GROUP BY wg.work_id
			)
			SELECT w.id, w.canonical_title, w.year, w.content_type, w.nsfw,
			       coalesce(scored.score, 0), coalesce(scored.shared, 0)
			FROM work w
			LEFT JOIN scored ON scored.work_id = w.id
			WHERE w.id = ANY(?) AND w.id <> ? AND w.merged_into IS NULL
			  AND ($COMPATIBLE_COMIC_TYPE) AND $SUITED_TO_SEED
			""".trimIndent(),
		).use { statement ->
			val array = connection.createArrayOf("bigint", ids.toTypedArray())
			statement.setLong(1, workId)
			statement.setLong(2, workId)
			statement.setArray(3, array)
			statement.setArray(4, array)
			statement.setLong(5, workId)
			statement.setLong(6, workId)
			statement.setLong(7, workId)
			statement.setLong(8, workId)
			statement.executeQuery().use { rows -> rows.readSimilar(coReadOnly = true) }
		}
	}

	private fun java.sql.ResultSet.readSimilar(coReadOnly: Boolean): Map<Long, SimilarWork> {
		val result = LinkedHashMap<Long, SimilarWork>()
		while (next()) {
			val shared = getInt(7)
			val work = SimilarWork(
				workId = getLong(1),
				title = getString(2),
				year = getInt(3).takeUnless { wasNull() },
				contentType = getString(4),
				nsfw = getBoolean(5),
				score = getDouble(6),
				sharedGenres = shared,
				coReadOnly = coReadOnly && shared < SIMILAR_SHARED_REQUIRED,
			)
			result[work.workId] = work
		}
		return result
	}

	private data class CoReadNeighbour(val readers: Int, val precomputedScore: Double?)

	/**
	 * This work's strongest co-read neighbours. Reads pre-ranked Shrunk IUF-RP3beta rows from
	 * `work_coread_neighbor` (indexed by `score DESC`, avoiding raw-count blockbuster truncation),
	 * and falls back gracefully to `work_coread` before the first rebuild after migration.
	 */
	private fun coReadersOf(connection: Connection, workId: Long): Map<Long, CoReadNeighbour> {
		val ranked = runCatching {
			connection.prepareStatement(
				"""
				SELECT other_work_id, readers, score
				FROM work_coread_neighbor
				WHERE work_id = ?
				ORDER BY score DESC, other_work_id
				LIMIT ?
				""".trimIndent(),
			).use { statement ->
				statement.setLong(1, workId)
				statement.setInt(2, CO_READ_NEIGHBOURS)
				statement.executeQuery().use { rows ->
					val result = LinkedHashMap<Long, CoReadNeighbour>()
					while (rows.next()) {
						result[rows.getLong(1)] = CoReadNeighbour(rows.getInt(2), rows.getDouble(3))
					}
					result
				}
			}
		}.getOrNull()
		if (!ranked.isNullOrEmpty()) return ranked

		return connection.prepareStatement(
			"""
			SELECT work_b AS other, readers FROM work_coread WHERE work_a = ?
			UNION ALL
			SELECT work_a, readers FROM work_coread WHERE work_b = ?
			ORDER BY readers DESC, other
			LIMIT ?
			""".trimIndent(),
		).use { statement ->
			statement.setLong(1, workId)
			statement.setLong(2, workId)
			statement.setInt(3, CO_READ_NEIGHBOURS)
			statement.executeQuery().use { rows ->
				val result = LinkedHashMap<Long, CoReadNeighbour>()
				while (rows.next()) result[rows.getLong(1)] = CoReadNeighbour(rows.getInt(2), null)
				result
			}
		}
	}

	/**
	 * Cross-title recommendations from external catalogues (MangaUpdates, AniList, etc.), resolved to
	 * active works via `work_external_id`. Combines distinct `(provider, direction)` channels with
	 * noisy-OR consensus so independent catalogues agreeing on a recommendation lift it smoothly.
	 */
	private fun catalogueRecommendationsOf(connection: Connection, workId: Long): Map<Long, Double> = runCatching {
		val byChannel = HashMap<Long, MutableMap<Pair<String, Boolean>, Double>>()
		connection.prepareStatement(
			"""
			SELECT e.work_id, r.target_provider, r.kind, r.weight, TRUE AS outgoing
			FROM work_catalogue_recommendation r
			JOIN work_external_id e
			  ON e.provider = r.target_provider AND e.external_id = r.target_external_id
			JOIN work w ON w.id = e.work_id AND w.merged_into IS NULL
			WHERE r.work_id = ? AND e.work_id <> ?
			UNION ALL
			SELECT r.work_id, r.target_provider, r.kind, r.weight, FALSE AS outgoing
			FROM work_external_id own
			JOIN work_catalogue_recommendation r
			  ON r.target_provider = own.provider AND r.target_external_id = own.external_id
			JOIN work w ON w.id = r.work_id AND w.merged_into IS NULL
			WHERE own.work_id = ? AND r.work_id <> ?
			""".trimIndent(),
		).use { statement ->
			statement.setLong(1, workId)
			statement.setLong(2, workId)
			statement.setLong(3, workId)
			statement.setLong(4, workId)
			statement.executeQuery().use { rows ->
				while (rows.next()) {
					val targetId = rows.getLong(1)
					val provider = rows.getString(2)
					val kind = rows.getString(3)
					val weight = rows.getInt(4)
					val outgoing = rows.getBoolean(5)
					val strength = catalogueRecommendationStrength(kind, weight, outgoing, provider)
					if (strength > 0.0) {
						val channels = byChannel.getOrPut(targetId) { HashMap() }
						val channelKey = provider to outgoing
						if (strength > (channels[channelKey] ?: 0.0)) channels[channelKey] = strength
					}
				}
			}
		}
		val scores = byChannel.mapValues { (_, channels) ->
			var remaining = 1.0
			channels.values.forEach { s -> remaining *= (1.0 - s.coerceIn(0.0, 1.0)) }
			(1.0 - remaining).coerceIn(0.0, 1.0)
		}
		scores.entries
			.sortedWith(compareByDescending<Map.Entry<Long, Double>> { it.value }.thenBy { it.key })
			.take(CATALOGUE_REC_NEIGHBOURS)
			.associateTo(LinkedHashMap()) { it.key to it.value }
	}.getOrElse { error ->
		log.warn("Could not look up catalogue recommendations for work {}; answering without them", workId, error)
		emptyMap()
	}

	/** Active works sharing an author or artist with [workId]. */
	private fun sameCreatorWorksOf(connection: Connection, workId: Long): Set<Long> = runCatching {
		connection.prepareStatement(
			"""
			SELECT DISTINCT other.work_id
			FROM work_creator own
			JOIN work_creator other ON other.creator_key = own.creator_key AND other.work_id <> own.work_id
			JOIN work w ON w.id = other.work_id AND w.merged_into IS NULL
			WHERE own.work_id = ?
			ORDER BY other.work_id
			LIMIT $SAME_CREATOR_NEIGHBOURS
			""".trimIndent(),
		).use { statement ->
			statement.setLong(1, workId)
			statement.executeQuery().use { rows ->
				buildSet { while (rows.next()) add(rows.getLong(1)) }
			}
		}
	}.getOrElse { error ->
		log.warn("Could not look up same-creator works for {}; answering without them", workId, error)
		emptySet()
	}

	/** Candidates that share a magazine / serialization with [workId]. */
	private fun samePublicationWorksOf(connection: Connection, workId: Long, candidateIds: Collection<Long>): Set<Long> {
		if (candidateIds.isEmpty()) return emptySet()
		return runCatching {
			connection.prepareStatement(
				"""
				SELECT DISTINCT other.work_id
				FROM work_publication own
				JOIN work_publication other
				  ON other.publication_key = own.publication_key
				 AND other.work_id = ANY(?)
				WHERE own.work_id = ?
				""".trimIndent(),
			).use { statement ->
				statement.setArray(1, connection.createArrayOf("bigint", candidateIds.toTypedArray()))
				statement.setLong(2, workId)
				statement.executeQuery().use { rows ->
					buildSet { while (rows.next()) add(rows.getLong(1)) }
				}
			}
		}.getOrElse { error ->
			log.warn("Could not look up same-publication works for {}; answering without them", workId, error)
			emptySet()
		}
	}

	/**
	 * Directly related works (sequel, prequel, side story, alternate version) keyed by target work id.
	 * Reverse edges invert `sequel` <-> `prequel` so the relation always describes the candidate
	 * relative to [workId].
	 */
	private fun relatedWorksOf(connection: Connection, workId: Long): Map<Long, String> = runCatching {
		connection.prepareStatement(
			"""
			SELECT to_work AS other, type, TRUE AS outgoing FROM work_relation WHERE from_work = ?
			UNION ALL
			SELECT from_work AS other, type, FALSE AS outgoing FROM work_relation WHERE to_work = ?
			""".trimIndent(),
		).use { statement ->
			statement.setLong(1, workId)
			statement.setLong(2, workId)
			statement.executeQuery().use { rows ->
				val result = LinkedHashMap<Long, String>()
				while (rows.next()) {
					val other = rows.getLong(1)
					val rawType = rows.getString(2)
					val outgoing = rows.getBoolean(3)
					val type = if (outgoing) rawType else invertRelation(rawType)
					if (outgoing || other !in result) result[other] = type
				}
				result
			}
		}
	}.getOrElse { emptyMap() }

	/** Creator keys per candidate work, used to prevent one prolific author from flooding the top slots. */
	private fun creatorsOfAll(connection: Connection, workIds: Collection<Long>): Map<Long, Set<String>> {
		if (workIds.isEmpty()) return emptyMap()
		return runCatching {
			connection.prepareStatement(
				"SELECT work_id, creator_key FROM work_creator WHERE work_id = ANY(?)",
			).use { statement ->
				statement.setArray(1, connection.createArrayOf("bigint", workIds.toTypedArray()))
				statement.executeQuery().use { rows ->
					val result = HashMap<Long, MutableSet<String>>()
					while (rows.next()) {
						result.getOrPut(rows.getLong(1)) { HashSet() }.add(rows.getString(2))
					}
					result
				}
			}
		}.getOrElse { emptyMap() }
	}

	/** Stores granular curated tags (MangaUpdates categories, MangaDex themes, AniList tags). */
	fun applyCatalogueTags(workId: Long, tags: Collection<CatalogueTag>) {
		val clean = tags.filter { it.tag.isNotBlank() && it.weight > 0.0 }
		if (clean.isEmpty()) return
		dataSource.connection.use { connection ->
			connection.prepareStatement(
				"""
				INSERT INTO work_tag (work_id, tag, weight, origin)
				VALUES (?, ?, ?, ?)
				ON CONFLICT (work_id, tag) DO UPDATE
				SET weight = GREATEST(work_tag.weight, EXCLUDED.weight),
				    updated_at = now()
				""".trimIndent(),
			).use { statement ->
				clean.forEach { tag ->
					statement.setLong(1, workId)
					statement.setString(2, tag.tag)
					statement.setFloat(3, tag.weight.toFloat())
					statement.setString(4, tag.origin)
					statement.addBatch()
				}
				statement.executeBatch()
			}
		}
	}

	/** Stores normalized creator keys (authors/artists) for [workId]. */
	fun applyCatalogueCreators(workId: Long, creators: Collection<CatalogueCreator>) {
		val clean = creators.filter { it.key.isNotBlank() && it.role.isNotBlank() }
		if (clean.isEmpty()) return
		dataSource.connection.use { connection ->
			connection.prepareStatement(
				"""
				INSERT INTO work_creator (work_id, creator_key, role)
				VALUES (?, ?, ?)
				ON CONFLICT (work_id, creator_key, role) DO NOTHING
				""".trimIndent(),
			).use { statement ->
				clean.forEach { creator ->
					statement.setLong(1, workId)
					statement.setString(2, creator.key)
					statement.setString(3, creator.role)
					statement.addBatch()
				}
				statement.executeBatch()
			}
		}
	}

	/** Stores normalized magazine / serialization keys for [workId]. */
	fun applyCataloguePublications(workId: Long, publications: Collection<String>) {
		val clean = publications.filter { it.isNotBlank() }.distinct()
		if (clean.isEmpty()) return
		dataSource.connection.use { connection ->
			connection.prepareStatement(
				"""
				INSERT INTO work_publication (work_id, publication_key)
				VALUES (?, ?)
				ON CONFLICT (work_id, publication_key) DO NOTHING
				""".trimIndent(),
			).use { statement ->
				clean.forEach { pub ->
					statement.setLong(1, workId)
					statement.setString(2, pub)
					statement.addBatch()
				}
				statement.executeBatch()
			}
		}
	}

	/**
	 * Links curated story relations (`sequel`, `prequel`, `side_story`, `alternative_version`) to
	 * active target works already carrying the referenced external id.
	 */
	fun applyCatalogueRelations(workId: Long, relations: Collection<CatalogueRelation>) {
		val clean = relations.filter { !it.targetProvider.isNullOrBlank() && !it.targetId.isNullOrBlank() && it.type.isNotBlank() }
		if (clean.isEmpty()) return
		dataSource.connection.use { connection ->
			connection.prepareStatement(
				"""
				INSERT INTO work_relation (from_work, to_work, type)
				SELECT ?, e.work_id, ?
				FROM work_external_id e
				JOIN work w ON w.id = e.work_id AND w.merged_into IS NULL
				WHERE e.provider = ? AND e.external_id = ? AND e.work_id <> ?
				ON CONFLICT DO NOTHING
				""".trimIndent(),
			).use { statement ->
				clean.forEach { rel ->
					statement.setLong(1, workId)
					statement.setString(2, rel.type)
					statement.setString(3, rel.targetProvider)
					statement.setString(4, rel.targetId)
					statement.setLong(5, workId)
					statement.addBatch()
				}
				statement.executeBatch()
			}
		}
	}

	/**
	 * Stores cross-title recommendations reported by external catalogues for [workId].
	 * Replaces any older recommendations from the same target provider(s) so removed entries do not
	 * linger forever while keeping recommendations from other providers intact.
	 */
	fun applyCatalogueRecommendations(workId: Long, recommendations: Collection<CatalogueRecommendation>) {
		val clean = recommendations.filter { it.targetExternalId.isNotBlank() && it.weight > 0 }
		if (clean.isEmpty()) return
		dataSource.connection.use { connection ->
			connection.autoCommit = false
			try {
				val providers = clean.map { it.targetProvider }.distinct()
				connection.prepareStatement(
					"DELETE FROM work_catalogue_recommendation WHERE work_id = ? AND target_provider = ANY(?)",
				).use { statement ->
					statement.setLong(1, workId)
					statement.setArray(2, connection.createArrayOf("text", providers.toTypedArray()))
					statement.executeUpdate()
				}
				connection.prepareStatement(
					"""
					INSERT INTO work_catalogue_recommendation (work_id, target_provider, target_external_id, kind, weight)
					VALUES (?, ?, ?, ?, ?)
					ON CONFLICT (work_id, target_provider, target_external_id, kind) DO UPDATE
					SET weight = GREATEST(work_catalogue_recommendation.weight, EXCLUDED.weight),
					    updated_at = now()
					""".trimIndent(),
				).use { statement ->
					clean.forEach { rec ->
						statement.setLong(1, workId)
						statement.setString(2, rec.targetProvider)
						statement.setString(3, rec.targetExternalId)
						statement.setString(4, rec.kind)
						statement.setInt(5, rec.weight)
						statement.addBatch()
					}
					statement.executeBatch()
				}
				connection.commit()
			} catch (e: Exception) {
				connection.rollback()
				throw e
			} finally {
				connection.autoCommit = true
			}
		}
	}

	/** Distinct unsanctioned accounts that have opened each work - its readership, as a count. */
	private fun readersOf(connection: Connection, ids: Collection<Long>): Map<Long, Int> =
		connection.prepareStatement(
			"""
			SELECT observation.work_id, count(DISTINCT observation.user_id)
			FROM work_alias_observation observation
			JOIN app_user account ON account.id = observation.user_id
			WHERE observation.work_id = ANY(?)
			  AND NOT account.is_banned AND NOT account.is_shadowbanned
			GROUP BY observation.work_id
			""".trimIndent(),
		).use { statement ->
			statement.setArray(1, connection.createArrayOf("bigint", ids.toTypedArray()))
			statement.executeQuery().use { rows ->
				val result = HashMap<Long, Int>()
				while (rows.next()) result[rows.getLong(1)] = rows.getInt(2)
				result
			}
		}

	/**
	 * Distinct accounts that passed on each work - only for works at least [PassRule.MIN_ACCOUNTS] did,
	 * so a count below the minimum never leaves the database.
	 *
	 * Only established-enough accounts count: not banned, not shadowbanned, and past the lowest trust
	 * tier. Accounts are free to create, so without the tier rule ten throwaway ones could lower any work.
	 * Past the lowest tier means more than a day old and active on at least three days, which is what the
	 * `user_trust` view (V19) and [IdentityRepository.trustTier] call tier 1 or above. It is written out here,
	 * as [agreedCovers] does, rather than joined to the view: the view counts every active day of every
	 * account it is joined to, and this runs on the path of every "similar works" answer. A new account's
	 * pass is stored, exported and removable, but counts only once the account is no longer in tier 0.
	 *
	 * The adjustment is an extra on top of the answer, so this failing costs the adjustment and nothing else.
	 */
	private fun passersOf(connection: Connection, ids: Collection<Long>): Map<Long, Int> = runCatching {
		connection.prepareStatement(
			"""
			SELECT pass.work_id, count(*)
			FROM work_pass pass
			JOIN app_user account ON account.id = pass.user_id
			WHERE pass.work_id = ANY(?)
			  AND NOT account.is_banned AND NOT account.is_shadowbanned
			  AND account.created_at < now() - interval '1 day'
			  AND EXISTS (SELECT 1 FROM user_active_day active WHERE active.user_id = account.id OFFSET 2)
			GROUP BY pass.work_id
			HAVING count(*) >= ?
			""".trimIndent(),
		).use { statement ->
			statement.setArray(1, connection.createArrayOf("bigint", ids.toTypedArray()))
			statement.setInt(2, PassRule.MIN_ACCOUNTS)
			statement.executeQuery().use { rows ->
				val result = HashMap<Long, Int>()
				while (rows.next()) result[rows.getLong(1)] = rows.getInt(2)
				result
			}
		}
	}.getOrElse { error ->
		log.warn("Could not look up passes; answering without the pass adjustment", error)
		emptyMap()
	}

	/** The global mean rating (null before anyone has rated) and each rated work's Bayesian average. */
	private fun qualityOf(connection: Connection, ids: Collection<Long>): Pair<Double?, Map<Long, Double>> {
		val globalMean = connection.createStatement().use { statement ->
			statement.executeQuery(
				"SELECT sum(value_sum)::float8 / NULLIF(sum(count), 0) FROM rating_global_shard",
			).use { rows -> if (rows.next()) rows.getDouble(1).takeUnless { rows.wasNull() } else null }
		}
		val bayesian = connection.prepareStatement(
			"SELECT work_id, bayesian FROM work_rating_agg WHERE work_id = ANY(?) AND count > 0",
		).use { statement ->
			statement.setArray(1, connection.createArrayOf("bigint", ids.toTypedArray()))
			statement.executeQuery().use { rows ->
				val result = HashMap<Long, Double>()
				while (rows.next()) result[rows.getLong(1)] = rows.getDouble(2)
				result
			}
		}
		return globalMean to bayesian
	}

	private fun seedMetadataOf(connection: Connection, workId: Long): Pair<Int?, String?> =
		connection.prepareStatement("SELECT year, content_type FROM work WHERE id = ?").use { statement ->
			statement.setLong(1, workId)
			statement.executeQuery().use { rows ->
				if (rows.next()) {
					val year = rows.getInt(1).takeUnless { rows.wasNull() }
					year to rows.getString(2)
				} else {
					null to null
				}
			}
		}

	// -- co-reading --------------------------------------------------------------------------------

	/**
	 * Rebuilds `work_coread`: for each pair of works, how many accounts opened both.
	 *
	 * Read from the notes the resolver already keeps, with the same exclusions as everything else
	 * aggregate - sanctioned accounts do not count, merged works count as their survivor. Each account
	 * contributes only its [perAccountCap] most recently opened works, which bounds the pairs one
	 * account can generate (`cap * (cap - 1) / 2`) and keeps one bulk-opening account from defining
	 * everyone's neighbours. A pair is stored only when at least [minReaders] accounts share it, and
	 * nothing about which accounts they were is stored at all. A work an account passed on (`work_pass`)
	 * is left out of that account's contribution.
	 *
	 * Built in session-local scratch tables, in slices, so no single statement outgrows the pool's
	 * statement timeout as the data grows: accounts are read in hash buckets, pairs counted in ranges
	 * of the lower work id. The published table is replaced in the same transaction, so readers see
	 * either yesterday's pairs or today's, never a half-built mix.
	 */
	fun refreshCoReading(
		perAccountCap: Int = CO_READ_PER_ACCOUNT,
		minReaders: Int = CO_READ_MIN_READERS,
	): CoReadRefresh = dataSource.connection.use { connection ->
		require(perAccountCap > 1 && minReaders > 1)
		connection.withBackgroundLimits {
			val buckets = accountBuckets(connection)
			connection.createStatement().use { statement ->
				statement.execute(
					"CREATE TEMP TABLE coread_recent (" +
						"user_id TEXT NOT NULL, work_id BIGINT NOT NULL, " +
						"last_seen TIMESTAMPTZ NOT NULL, liked BOOLEAN NOT NULL" +
						") ON COMMIT DROP",
				)
			}
			connection.prepareStatement(
				"""
				INSERT INTO coread_recent (user_id, work_id, last_seen, liked)
				SELECT user_id, work_id, last_seen, liked FROM (
					SELECT observation.user_id,
					       observation.work_id,
					       max(observation.updated_at) AS last_seen,
					       coalesce(max(r.value) >= $CO_READ_POSITIVE_RATING, FALSE) AS liked,
					       row_number() OVER (
					         PARTITION BY observation.user_id
					         ORDER BY max(observation.updated_at) DESC, observation.work_id
					       ) AS position
					FROM work_alias_observation observation
					JOIN app_user account ON account.id = observation.user_id
					JOIN work w ON w.id = observation.work_id AND w.merged_into IS NULL
					LEFT JOIN rating r ON r.user_id = observation.user_id AND r.work_id = observation.work_id
					WHERE NOT account.is_banned AND NOT account.is_shadowbanned
					  -- A work the account said it was not interested in, or rated poorly (<= 2 stars),
					  -- is not something it enjoyed reading together with the rest.
					  AND NOT EXISTS (
					    SELECT 1 FROM work_pass pass
					    WHERE pass.user_id = observation.user_id AND pass.work_id = observation.work_id
					  )
					  AND (r.value IS NULL OR r.value > $CO_READ_NEGATIVE_RATING_MAX)
					  AND ((hashtext(observation.user_id)::bigint % ?) + ?) % ? = ?
					GROUP BY observation.user_id, observation.work_id
				) ranked
				WHERE position <= ?
				""".trimIndent(),
			).use { statement ->
				for (bucket in 0 until buckets) {
					statement.setLong(1, buckets.toLong())
					statement.setLong(2, buckets.toLong())
					statement.setLong(3, buckets.toLong())
					statement.setLong(4, bucket.toLong())
					statement.setInt(5, perAccountCap)
					statement.executeUpdate()
				}
			}
			connection.createStatement().use { statement ->
				// Inverse User Frequency (IUF): heavy readers opening 200 works contribute less per pair
				// than focused readers opening 8 works, curbing power-user noise.
				statement.execute(
					"CREATE TEMP TABLE coread_user_weight (" +
						"user_id TEXT PRIMARY KEY, inv_deg DOUBLE PRECISION NOT NULL" +
						") ON COMMIT DROP",
				)
				statement.execute(
					"INSERT INTO coread_user_weight (user_id, inv_deg) " +
						"SELECT user_id, 1.0 / power(count(*)::float8, $CO_READ_USER_ALPHA) " +
						"FROM coread_recent GROUP BY user_id",
				)
				statement.execute(
					"CREATE TEMP TABLE coread_work_weight (" +
						"work_id BIGINT PRIMARY KEY, readers INTEGER NOT NULL, total_weight DOUBLE PRECISION NOT NULL" +
						") ON COMMIT DROP",
				)
				statement.execute(
					"INSERT INTO coread_work_weight (work_id, readers, total_weight) " +
						"SELECT r.work_id, count(*)::int, sum(u.inv_deg) " +
						"FROM coread_recent r JOIN coread_user_weight u ON u.user_id = r.user_id " +
						"GROUP BY r.work_id",
				)
				statement.execute("ANALYZE coread_user_weight")
				statement.execute("ANALYZE coread_work_weight")
				// A work with fewer than minReaders total readers can mathematically never reach minReaders
				// shared readers in any pair. Pruning them before the self-join eliminates ~90%+ of noise
				// rows without changing any surviving pair or weight.
				statement.execute(
					"CREATE TEMP TABLE coread_eligible (" +
						"user_id TEXT NOT NULL, work_id BIGINT NOT NULL, " +
						"last_seen TIMESTAMPTZ NOT NULL, liked BOOLEAN NOT NULL, " +
						"inv_deg DOUBLE PRECISION NOT NULL" +
						") ON COMMIT DROP",
				)
			}
			connection.prepareStatement(
				"""
				INSERT INTO coread_eligible (user_id, work_id, last_seen, liked, inv_deg)
				SELECT r.user_id, r.work_id, r.last_seen, r.liked, u.inv_deg
				FROM coread_recent r
				JOIN coread_work_weight w ON w.work_id = r.work_id AND w.readers >= ?
				JOIN coread_user_weight u ON u.user_id = r.user_id
				""".trimIndent(),
			).use { statement ->
				statement.setInt(1, minReaders)
				statement.executeUpdate()
			}
			connection.createStatement().use { statement ->
				statement.execute("CREATE INDEX ON coread_eligible (user_id, work_id)")
				statement.execute("ANALYZE coread_eligible")
				statement.execute(
					"CREATE TEMP TABLE coread_pairs (" +
						"work_a BIGINT NOT NULL, work_b BIGINT NOT NULL, " +
						"readers INTEGER NOT NULL, weighted DOUBLE PRECISION NOT NULL" +
						") ON COMMIT DROP",
				)
			}
			val accountWorks = connection.createStatement().use { statement ->
				statement.executeQuery("SELECT count(*) FROM coread_recent").use { rows ->
					rows.next()
					rows.getLong(1)
				}
			}
			val eligibleRows = connection.createStatement().use { statement ->
				statement.executeQuery("SELECT count(*) FROM coread_eligible").use { rows ->
					rows.next()
					rows.getLong(1)
				}
			}
			var batches = 0
			if (eligibleRows > 0) {
				// Modulo bucketing spreads dense low work IDs uniformly across every batch instead of
				// piling 90% of popular works into batch 0 of a min..max range.
				batches = (eligibleRows / CO_READ_ROWS_PER_BATCH + 1).toInt().coerceIn(1, CO_READ_MAX_BATCHES)
				connection.prepareStatement(
					"""
					INSERT INTO coread_pairs (work_a, work_b, readers, weighted)
					SELECT x.work_id,
					       y.work_id,
					       count(*)::int,
					       sum(
					         x.inv_deg
					         * ($CO_READ_TIME_FLOOR + (1.0 - $CO_READ_TIME_FLOOR) *
					             exp(-abs(extract(epoch FROM (x.last_seen - y.last_seen))) / $CO_READ_TIME_SCALE_SECONDS))
					         * CASE WHEN x.liked AND y.liked THEN $CO_READ_COLIKE_BOOST ELSE 1.0 END
					       )
					FROM coread_eligible x
					JOIN coread_eligible y ON y.user_id = x.user_id AND y.work_id > x.work_id
					WHERE (x.work_id % ?) = ?
					GROUP BY x.work_id, y.work_id
					HAVING count(*) >= ?
					""".trimIndent(),
				).use { statement ->
					for (batch in 0 until batches) {
						statement.setLong(1, batches.toLong())
						statement.setLong(2, batch.toLong())
						statement.setInt(3, minReaders)
						statement.executeUpdate()
					}
				}
			}
			val pairs = connection.createStatement().use { statement ->
				statement.executeUpdate("DELETE FROM work_coread")
				val inserted = statement.executeUpdate(
					"INSERT INTO work_coread (work_a, work_b, readers, refreshed_at) " +
						"SELECT work_a, work_b, readers, now() FROM coread_pairs",
				).toLong()
				statement.executeUpdate("DELETE FROM work_coread_neighbor")
				inserted
			}
			if (pairs > 0) {
				connection.createStatement().use { statement ->
					statement.execute("CREATE INDEX ON coread_pairs (work_a)")
					statement.execute("CREATE INDEX ON coread_pairs (work_b)")
					statement.execute("ANALYZE coread_pairs")
				}
				val neighborBatches = (pairs / CO_READ_ROWS_PER_BATCH + 1).toInt().coerceIn(1, CO_READ_MAX_BATCHES)
				// Shrunk IUF-weighted asymmetric similarity (RP3beta / Aiolli popularity debiasing):
				//   shrink = n / (n + lambda)
				//   score(i -> j) = shrink * min(1.0, weighted_ij / (W_i^(1 - beta) * W_j^beta))
				// Beta > 0.5 penalizes blockbuster target hubs so niche/mid-tail neighbours surface.
				connection.prepareStatement(
					"""
					INSERT INTO work_coread_neighbor (work_id, other_work_id, readers, score, refreshed_at)
					SELECT work_id, other_work_id, readers, score::real, now() FROM (
						SELECT directed.work_id,
						       directed.other_work_id,
						       directed.readers,
						       (directed.readers::float8 / (directed.readers::float8 + $CO_READ_SHRINKAGE)) *
						         least(
						           1.0,
						           directed.weighted / NULLIF(
						             power(own_w.total_weight, 1.0 - $CO_READ_POPULARITY_BETA) *
						               power(other_w.total_weight, $CO_READ_POPULARITY_BETA),
						             0.0
						           )
						         ) AS score,
						       row_number() OVER (
						         PARTITION BY directed.work_id
						         ORDER BY (directed.readers::float8 / (directed.readers::float8 + $CO_READ_SHRINKAGE)) *
						           least(
						             1.0,
						             directed.weighted / NULLIF(
						               power(own_w.total_weight, 1.0 - $CO_READ_POPULARITY_BETA) *
						                 power(other_w.total_weight, $CO_READ_POPULARITY_BETA),
						               0.0
						             )
						           ) DESC,
						           directed.other_work_id
						       ) AS rank
						FROM (
							SELECT work_a AS work_id, work_b AS other_work_id, readers, weighted
							FROM coread_pairs WHERE (work_a % ?) = ?
							UNION ALL
							SELECT work_b AS work_id, work_a AS other_work_id, readers, weighted
							FROM coread_pairs WHERE (work_b % ?) = ?
						) directed
						JOIN coread_work_weight own_w ON own_w.work_id = directed.work_id
						JOIN coread_work_weight other_w ON other_w.work_id = directed.other_work_id
					) ranked
					WHERE rank <= $CO_READ_STORED_NEIGHBOURS AND score > 0
					""".trimIndent(),
				).use { statement ->
					for (batch in 0 until neighborBatches) {
						statement.setLong(1, neighborBatches.toLong())
						statement.setLong(2, batch.toLong())
						statement.setLong(3, neighborBatches.toLong())
						statement.setLong(4, batch.toLong())
						statement.executeUpdate()
					}
				}
			}
			CoReadRefresh(accountWorks = accountWorks, pairs = pairs, accountBuckets = buckets, pairBatches = batches)
		}
	}

	/** Enough hash buckets that each holds about [CO_READ_OBSERVATIONS_PER_BUCKET] observations. */
	private fun accountBuckets(connection: Connection): Int {
		val estimate = connection.createStatement().use { statement ->
			statement.executeQuery(
				"SELECT greatest(reltuples, 0)::bigint FROM pg_class WHERE oid = 'work_alias_observation'::regclass",
			).use { rows -> if (rows.next()) rows.getLong(1) else 0L }
		}
		return (estimate / CO_READ_OBSERVATIONS_PER_BUCKET + 1).toInt().coerceIn(1, CO_READ_MAX_BATCHES)
	}

	// -- passes ("not interested") ----------------------------------------------------------------

	/**
	 * Records or takes back an account's pass, and says which work it was about (null if none is known).
	 *
	 * Read-only about works by design: saying "not interested" is not opening or reading a work, so this
	 * never creates a work, an alias or an observation. A [workId] that exists wins; otherwise the work
	 * the [source] entry is, by the first of these that knows, in the order [WorkResolver] resolves for an
	 * account: a verified alias, then what this same account has itself observed the entry as (its own note,
	 * so nothing it could not already read), then the work at least [SOURCE_CORROBORATION_REQUIRED] distinct
	 * unsanctioned accounts observed it as. Only accounts past the lowest trust tier (more than a day old and
	 * active on at least three days) count for that last step, so that two accounts made today cannot decide
	 * where another reader's pass is recorded; [corroboratedWorkFor], which the public route uses, keeps its
	 * own rule. An alias nobody has verified is not trusted. A merge is followed to the survivor, as ratings do.
	 *
	 * One transaction does the lookup and the write, holding a shared lock on every work row it walks
	 * through. [mergeWorks] takes those rows for no-key update before it moves anything, which conflicts
	 * with a shared lock, so the pass either lands before a merge and is moved with it, or waits and finds
	 * the work already merged away - it can never be written to, or lost from, a work a merge has just
	 * emptied.
	 */
	fun applyPass(workId: Long?, source: String?, sourceKey: String?, userId: String, passed: Boolean): Long? =
		dataSource.connection.use { connection ->
			connection.autoCommit = false
			try {
				val start = workId?.takeIf { lockedWork(connection, it) != null }
					?: if (source != null && sourceKey != null) {
						verifiedAlias(connection, source, sourceKey)
							?: ownObservation(connection, source, sourceKey, userId)
							?: corroboratedWork(connection, source, sourceKey, established = true)
					} else {
						null
					}
				var current = start
				var hops = 0
				var survivor: Long? = null
				while (current != null) {
					// Locking is what makes the read below current: a merge in flight holds this row.
					val next = lockedWork(connection, current) ?: break
					if (next.mergedInto == null) {
						survivor = current
						break
					}
					if (++hops > MAX_MERGE_HOPS) break
					current = next.mergedInto
				}
				if (survivor != null) {
					if (passed) {
						connection.prepareStatement(
							"INSERT INTO work_pass (work_id, origin_work_id, user_id) SELECT ?, ?, id FROM app_user " +
								"WHERE id = ? ON CONFLICT DO NOTHING",
						).use { statement ->
							statement.setLong(1, survivor)
							statement.setLong(2, survivor)
							statement.setString(3, userId)
							statement.executeUpdate()
						}
					} else {
						connection.prepareStatement("DELETE FROM work_pass WHERE work_id = ? AND user_id = ?")
							.use { statement ->
								statement.setLong(1, survivor)
								statement.setString(2, userId)
								statement.executeUpdate()
							}
					}
				}
				connection.commit()
				survivor
			} catch (error: Exception) {
				connection.rollback()
				throw error
			} finally {
				connection.autoCommit = true
			}
		}

	/** The work this account itself has observed a source entry as, if it has. */
	private fun ownObservation(connection: Connection, source: String, sourceKey: String, userId: String): Long? =
		connection.prepareStatement(
			"SELECT work_id FROM work_alias_observation WHERE source = ? AND source_key = ? AND user_id = ?",
		).use { statement ->
			statement.setString(1, source)
			statement.setString(2, sourceKey)
			statement.setString(3, userId)
			statement.executeQuery().use { rows -> if (rows.next()) rows.getLong(1) else null }
		}

	private class LockedWork(val mergedInto: Long?)

	/** Takes a shared row lock on a work and reads what it was merged into, or null if there is no such work. */
	private fun lockedWork(connection: Connection, workId: Long): LockedWork? =
		connection.prepareStatement("SELECT merged_into FROM work WHERE id = ? FOR SHARE").use { statement ->
			statement.setLong(1, workId)
			statement.executeQuery().use { rows ->
				if (rows.next()) LockedWork(rows.getLong(1).takeUnless { rows.wasNull() }) else null
			}
		}

	/** Records a pass on exactly this work, without following merges. For callers that already hold the survivor. */
	fun setPass(workId: Long, userId: String) {
		dataSource.connection.use { connection ->
			connection.prepareStatement(
				"INSERT INTO work_pass (work_id, origin_work_id, user_id) SELECT ?, ?, id FROM app_user WHERE id = ? " +
					"ON CONFLICT DO NOTHING",
			).use { statement ->
				statement.setLong(1, workId)
				statement.setLong(2, workId)
				statement.setString(3, userId)
				statement.executeUpdate()
			}
		}
	}


	/** This account's passes in work id order, for the data export. */
	fun passesByPage(userId: String, afterWorkId: Long, limit: Int): List<WorkPass> =
		dataSource.connection.use { connection ->
			connection.prepareStatement(
				"SELECT work_id, created_at FROM work_pass WHERE user_id = ? AND work_id > ? " +
					"ORDER BY work_id LIMIT ?",
			).use { statement ->
				statement.setString(1, userId)
				statement.setLong(2, afterWorkId)
				statement.setInt(3, limit)
				statement.executeQuery().use { rows ->
					buildList {
						while (rows.next()) {
							add(WorkPass(rows.getLong(1), rows.getObject(2, java.time.OffsetDateTime::class.java)))
						}
					}
				}
			}
		}

	// -- per-account records, for the data export ---------------------------------------------

	/**
	 * The source entries this account asked about, ordered by (source, key) so the export can page
	 * through them without holding a whole library in memory.
	 *
	 * @param after the last (source, key) of the previous page, or null for the first
	 */
	fun aliasObservationsByPage(userId: String, after: Pair<String, String>?, limit: Int): List<AliasObservation> =
		dataSource.connection.use { connection ->
			connection.prepareStatement(
				"""
				SELECT source, source_key, work_id, title_keys, created_at, updated_at
				FROM work_alias_observation
				WHERE user_id = ? AND (source, source_key) > (?, ?)
				ORDER BY source, source_key
				LIMIT ?
				""".trimIndent(),
			).use { statement ->
				statement.setString(1, userId)
				statement.setString(2, after?.first.orEmpty())
				statement.setString(3, after?.second.orEmpty())
				statement.setInt(4, limit)
				statement.executeQuery().use { rows ->
					buildList {
						while (rows.next()) {
							@Suppress("UNCHECKED_CAST")
							val keys = (rows.getArray(4)?.array as? Array<String>)?.toList().orEmpty()
							add(
								AliasObservation(
									source = rows.getString(1),
									sourceKey = rows.getString(2),
									workId = rows.getLong(3),
									titleKeys = keys,
									createdAt = rows.getObject(5, java.time.OffsetDateTime::class.java),
									updatedAt = rows.getObject(6, java.time.OffsetDateTime::class.java),
								),
							)
						}
					}
				}
			}
		}

	/**
	 * The genres this account reported, ordered by (work, genre) for paging like [aliasObservationsByPage].
	 *
	 * @param after the last (work, genre) of the previous page, or null for the first
	 */
	fun genreObservationsByPage(userId: String, after: Pair<Long, String>?, limit: Int): List<GenreObservation> =
		dataSource.connection.use { connection ->
			connection.prepareStatement(
				"""
				SELECT work_id, genre, created_at
				FROM work_genre_observation
				WHERE user_id = ? AND (work_id, genre) > (?, ?)
				ORDER BY work_id, genre
				LIMIT ?
				""".trimIndent(),
			).use { statement ->
				statement.setString(1, userId)
				statement.setLong(2, after?.first ?: Long.MIN_VALUE)
				statement.setString(3, after?.second.orEmpty())
				statement.setInt(4, limit)
				statement.executeQuery().use { rows ->
					buildList {
						while (rows.next()) {
							add(
								GenreObservation(
									workId = rows.getLong(1),
									genre = rows.getString(2),
									createdAt = rows.getObject(3, java.time.OffsetDateTime::class.java),
								),
							)
						}
					}
				}
			}
		}

	/**
	 * The normalized authors this account reported, ordered by (work, creator_key) for paging.
	 */
	fun creatorObservationsByPage(userId: String, after: Pair<Long, String>?, limit: Int): List<CreatorObservation> =
		dataSource.connection.use { connection ->
			connection.prepareStatement(
				"""
				SELECT work_id, creator_key, created_at
				FROM work_creator_observation
				WHERE user_id = ? AND (work_id, creator_key) > (?, ?)
				ORDER BY work_id, creator_key
				LIMIT ?
				""".trimIndent(),
			).use { statement ->
				statement.setString(1, userId)
				statement.setLong(2, after?.first ?: Long.MIN_VALUE)
				statement.setString(3, after?.second.orEmpty())
				statement.setInt(4, limit)
				statement.executeQuery().use { rows ->
					buildList {
						while (rows.next()) {
							add(
								CreatorObservation(
									workId = rows.getLong(1),
									creatorKey = rows.getString(2),
									createdAt = rows.getObject(3, java.time.OffsetDateTime::class.java),
								),
							)
						}
					}
				}
			}
		}

	// -- catalogue enrichment --------------------------------------------------------------------

	/** Records that this work was created from what a source said and still needs a catalogue. */
	fun enqueueEnrichment(
		workId: Long,
		title: String,
		year: Int?,
		contentType: String?,
		delaySeconds: Long = 0,
	) {
		dataSource.connection.use { connection ->
			enqueueEnrichment(connection, workId, title, year, contentType, delaySeconds)
		}
	}

	/** How many entries are due right now, for deciding whether to seed more. */
	fun dueEnrichmentCount(): Int = dataSource.connection.use { connection ->
		connection.prepareStatement(
			"SELECT count(*) FROM work_enrichment WHERE done_at IS NULL AND next_attempt_at <= now()",
		).use { statement ->
			statement.executeQuery().use { rows -> if (rows.next()) rows.getInt(1) else 0 }
		}
	}

	private fun enqueueEnrichment(
		connection: java.sql.Connection,
		workId: Long,
		title: String,
		year: Int?,
		contentType: String?,
		delaySeconds: Long = 0,
	) {
		if (!CatalogueCoverage.isCatalogued(contentType)) return
		connection.prepareStatement(
			"""
			INSERT INTO work_enrichment (work_id, title, year, content_type, next_attempt_at)
			VALUES (?, ?, ?, ?, now() + make_interval(secs => ?)) ON CONFLICT (work_id) DO NOTHING
			""".trimIndent(),
		).use { statement ->
			statement.setLong(1, workId)
			statement.setString(2, title)
			year?.takeIf(WorkLimits::isValidYear)?.let { statement.setShort(3, it.toShort()) }
				?: statement.setNull(3, Types.SMALLINT)
			statement.setString(4, contentType)
			statement.setDouble(5, delaySeconds.toDouble())
			statement.executeUpdate()
		}
	}

	/**
	 * Which sources carry this work, and how well corroborated each one is.
	 *
	 * Built from observations the resolver already writes, so it collects nothing new. What it adds
	 * is the question ranking could never answer before: not "is this source good" but "does this
	 * source have this manga, and is it still there". The client ranks the answer by its own
	 * per-operation scores.
	 *
	 * Two rules keep it aggregate. A source needs [SOURCE_CORROBORATION_REQUIRED] distinct accounts
	 * before it appears, so the endpoint can never read back one person's library; and sanctioned
	 * accounts are excluded, exactly as alias verification excludes them.
	 */
	fun sourcesFor(workId: Long, limit: Int = MAX_SOURCES_PER_WORK): List<WorkSource> =
		dataSource.connection.use { connection ->
			connection.prepareStatement(
				"""
				SELECT observation.source,
				       (array_agg(observation.source_key ORDER BY observation.updated_at DESC))[1] AS source_key,
				       count(DISTINCT observation.user_id) AS reporters,
				       max(observation.updated_at)::date AS last_seen,
				       bool_or(alias.is_verified) AS verified
				FROM work_alias_observation observation
				JOIN app_user account ON account.id = observation.user_id
				LEFT JOIN work_alias alias
				       ON alias.source = observation.source AND alias.source_key = observation.source_key
				WHERE observation.work_id = ?
				  AND NOT account.is_banned AND NOT account.is_shadowbanned
				GROUP BY observation.source
				HAVING count(DISTINCT observation.user_id) >= ?
				-- Corroboration, faded by how long ago the work was last seen there. A source that
				-- carried it for a year and dropped it last month should not outrank one carrying it
				-- now; a thirty-day half-life is slow enough that a quiet series does not vanish.
				ORDER BY count(DISTINCT observation.user_id) *
				         power(
				           0.5,
				           EXTRACT(EPOCH FROM now() - max(observation.updated_at)) / 86400.0 / $COVERAGE_HALF_LIFE_DAYS
				         ) DESC,
				         reporters DESC, observation.source
				LIMIT ?
				""".trimIndent(),
			).use { statement ->
				statement.setLong(1, workId)
				statement.setInt(2, SOURCE_CORROBORATION_REQUIRED)
				statement.setInt(3, limit)
				statement.executeQuery().use { rows ->
					buildList {
						while (rows.next()) {
							add(
								WorkSource(
									source = rows.getString(1),
									sourceKey = rows.getString(2),
									reporters = rows.getInt(3),
									lastSeen = rows.getObject(4, LocalDate::class.java),
									verified = rows.getBoolean(5),
								),
							)
						}
					}
				}
			}
		}

	/**
	 * [sourcesFor] for many works in one query, at most [limit] each: the same corroboration rule,
	 * the same exclusions and the same freshness-faded order, ranked per work. A work no source
	 * qualifies for is absent.
	 */
	fun sourcesForAll(workIds: Collection<Long>, limit: Int): Map<Long, List<WorkSource>> {
		if (workIds.isEmpty()) return emptyMap()
		return dataSource.connection.use { connection ->
			connection.prepareStatement(
				"""
				WITH per_source AS (
					SELECT observation.work_id,
					       observation.source,
					       (array_agg(observation.source_key ORDER BY observation.updated_at DESC))[1] AS source_key,
					       count(DISTINCT observation.user_id) AS reporters,
					       max(observation.updated_at) AS last_seen_at,
					       bool_or(alias.is_verified) AS verified
					FROM work_alias_observation observation
					JOIN app_user account ON account.id = observation.user_id
					LEFT JOIN work_alias alias
					       ON alias.source = observation.source AND alias.source_key = observation.source_key
					WHERE observation.work_id = ANY(?)
					  AND NOT account.is_banned AND NOT account.is_shadowbanned
					GROUP BY observation.work_id, observation.source
					HAVING count(DISTINCT observation.user_id) >= ?
				),
				ranked AS (
					SELECT per_source.*,
					       row_number() OVER (
					         PARTITION BY work_id
					         ORDER BY reporters *
					                  power(0.5, EXTRACT(EPOCH FROM now() - last_seen_at) / 86400.0 / $COVERAGE_HALF_LIFE_DAYS) DESC,
					                  reporters DESC, source
					       ) AS position
					FROM per_source
				)
				SELECT work_id, source, source_key, reporters, last_seen_at::date, verified
				FROM ranked
				WHERE position <= ?
				ORDER BY work_id, position
				""".trimIndent(),
			).use { statement ->
				statement.setArray(1, connection.createArrayOf("bigint", workIds.toTypedArray()))
				statement.setInt(2, SOURCE_CORROBORATION_REQUIRED)
				statement.setInt(3, limit)
				statement.executeQuery().use { rows ->
					val result = LinkedHashMap<Long, MutableList<WorkSource>>()
					while (rows.next()) {
						result.getOrPut(rows.getLong(1)) { ArrayList() }.add(
							WorkSource(
								source = rows.getString(2),
								sourceKey = rows.getString(3),
								reporters = rows.getInt(4),
								lastSeen = rows.getObject(5, LocalDate::class.java),
								verified = rows.getBoolean(6),
							),
						)
					}
					val covers = agreedCovers(connection, result.values.flatten())
					result.mapValues { (_, sources) ->
						sources.map { it.copy(coverUrl = covers[it.source to it.sourceKey]) }
					}
				}
			}
		}
	}

	/**
	 * Works readers rated or discussed in the last [hours], best first, every one that qualifies:
	 * whether it can be opened is the caller's check, through [sourcesForAll].
	 *
	 *     activity = 2 * distinct raters + distinct commenters
	 *     quality  = the work's Bayesian rating, or [CHART_DEFAULT_QUALITY] with no ratings at all
	 *     score    = activity * quality / 10
	 *
	 * A public ranking, so its inputs are only what people chose to publish: ratings and comments,
	 * never `work_alias_observation` or `work_genre_observation`, which record what they opened.
	 * [CHART_ACCOUNTS_REQUIRED] distinct accounts are needed, so that no entry describes one person.
	 * A sanctioned account counts for nothing, and neither does a comment nobody else can see.
	 *
	 * Only `updated_at` is compared for ratings: it starts equal to `created_at` and only moves
	 * forward, so a new rating and a changed one both show there.
	 *
	 * Nothing adult is ever on a chart, and the flag alone would not ensure that: a work can carry an
	 * adult genre without it, the type comes from whichever source was seen first, and a merge does not
	 * carry the flag across, so a flagged work merged away leaves the survivor looking clean.
	 *
	 * A merge moves everything it can, but a rating by someone who rated both works stays behind on
	 * the loser, so activity is followed along the merge chain to the work it now belongs to. Counting
	 * distinct accounts keeps that person from counting twice.
	 */
	fun chartCandidates(hours: Int, background: Boolean = false): List<SimilarWork> =
		dataSource.connection.use { connection ->
			// The scheduled refresh asks for the background limits: this walk is the one query that grows with
			// the library and can outlast a request's 15 seconds, and a timeout there fails the same way each time.
			if (background) {
				connection.withBackgroundLimits { chartCandidatesOn(connection, hours) }
			} else {
				chartCandidatesOn(connection, hours)
			}
		}

	private fun chartCandidatesOn(connection: Connection, hours: Int): List<SimilarWork> =
		run {
			connection.prepareStatement(
				"""
				WITH RECURSIVE activity AS (
					SELECT r.work_id, r.user_id, TRUE AS rated
					FROM rating r
					JOIN app_user account ON account.id = r.user_id
					WHERE r.updated_at >= now() - make_interval(hours => ?)
					  AND NOT account.is_banned AND NOT account.is_shadowbanned
					UNION ALL
					SELECT c.work_id, c.user_id, FALSE
					FROM comment c
					JOIN app_user account ON account.id = c.user_id
					WHERE c.created_at >= now() - make_interval(hours => ?)
					  AND c.state = ${CommentState.VISIBLE.code} AND c.deleted_at IS NULL
					  AND NOT account.is_banned AND NOT account.is_shadowbanned
				),
				followed AS (
					SELECT DISTINCT work_id AS origin, work_id AS current_id, 0 AS hops FROM activity
					UNION ALL
					SELECT followed.origin, w.merged_into, followed.hops + 1
					FROM followed
					JOIN work w ON w.id = followed.current_id
					WHERE w.merged_into IS NOT NULL AND followed.hops < $MAX_MERGE_HOPS
				),
				canonical AS (
					SELECT DISTINCT ON (origin) origin, current_id FROM followed ORDER BY origin, hops DESC
				),
				merged_nsfw AS (
					SELECT w.merged_into AS work_id, 0 AS hops
					FROM work w
					WHERE w.nsfw AND w.merged_into IS NOT NULL
					UNION ALL
					SELECT w.merged_into, merged_nsfw.hops + 1
					FROM merged_nsfw
					JOIN work w ON w.id = merged_nsfw.work_id
					WHERE w.merged_into IS NOT NULL AND merged_nsfw.hops < $MAX_MERGE_HOPS
				),
				tally AS (
					SELECT canonical.current_id AS work_id,
					       count(DISTINCT activity.user_id) FILTER (WHERE activity.rated) AS raters,
					       count(DISTINCT activity.user_id) FILTER (WHERE NOT activity.rated) AS commenters
					FROM activity
					JOIN canonical ON canonical.origin = activity.work_id
					GROUP BY canonical.current_id
					HAVING count(DISTINCT activity.user_id) >= $CHART_ACCOUNTS_REQUIRED
				)
				SELECT w.id, w.canonical_title, w.year, w.content_type, w.nsfw,
				       (2 * tally.raters + tally.commenters) *
				           coalesce(agg.bayesian::float8, $CHART_DEFAULT_QUALITY) / 10.0 AS score,
				       0
				FROM tally
				-- Still a redirect at the end of the walk means a cycle: the chain never reached a work.
				JOIN work w ON w.id = tally.work_id AND w.merged_into IS NULL
				-- The row outlives the last rating, with a Bayesian of zero that only means no ratings.
				LEFT JOIN work_rating_agg agg ON agg.work_id = w.id AND agg.count > 0
				WHERE NOT w.nsfw
				  AND coalesce(lower(w.content_type), '') <> '$CHART_EXCLUDED_TYPE'
				  AND w.id NOT IN (SELECT work_id FROM merged_nsfw)
				  AND NOT EXISTS (
				        SELECT 1 FROM work_genre g
				        WHERE g.work_id = w.id AND g.genre IN ($CHART_EXCLUDED_GENRES_SQL)
				      )
				ORDER BY score DESC, w.id
				""".trimIndent(),
			).use { statement ->
				statement.setInt(1, hours)
				statement.setInt(2, hours)
				statement.executeQuery().use { rows -> rows.readSimilar(coReadOnly = false).values.toList() }
			}
		}

	/** The formula documented on [similarTo]. */
	internal fun similarityScore(
		genre: Double,
		bestGenre: Double,
		coReadCosine: Double,
		bayesian: Double?,
		globalMean: Double?,
		readers: Int,
		year: Int?,
		ownYear: Int?,
		passers: Int = 0,
		catalogueRec: Double = 0.0,
		tagScore: Double = 0.0,
		sameCreator: Boolean = false,
		samePublication: Boolean = false,
		crossFormat: Boolean = false,
	): Double = computeSimilarityScore(
		genre = genre,
		bestGenre = bestGenre,
		coReadCosine = coReadCosine,
		catalogueRec = catalogueRec,
		tagScore = tagScore,
		sameCreator = sameCreator,
		samePublication = samePublication,
		crossFormat = crossFormat,
		bayesian = bayesian,
		globalMean = globalMean,
		readers = readers,
		year = year,
		ownYear = ownYear,
		passers = passers,
	)

	/** A work still its own, never queued, never described by any catalogue, and one they cover. */
	private val backfillCandidate = """
		w.merged_into IS NULL
		AND lower(coalesce(w.content_type, '')) <> '${CatalogueCoverage.UNCATALOGUED_TYPE}'
		AND NOT EXISTS (SELECT 1 FROM work_enrichment e WHERE e.work_id = w.id)
		AND NOT EXISTS (SELECT 1 FROM work_external_id x WHERE x.work_id = w.id)
	""".trimIndent()

	/**
	 * Queues works that no catalogue has ever described, most-read first.
	 *
	 * These are the works created while Kitsu answered 406 to every request and nothing but a title
	 * match could join them, so the duplicates among them are invisible to everything except the ids
	 * a catalogue can now supply. Bounded per call and idempotent: pressing the button twice queues
	 * the next batch rather than the same one.
	 *
	 * Readership is counted in one grouped pass. It used to be a count per candidate, and with no
	 * index on `work_alias_observation.work_id` that was a full scan of the table for each of sixteen
	 * thousand works: past the statement timeout every time, which failed the sweep it ran in.
	 *
	 * @return how many were queued
	 */
	fun enqueueBackfill(limit: Int): Int = dataSource.connection.use { connection ->
		connection.prepareStatement(
			"""
			INSERT INTO work_enrichment (work_id, title, year, content_type)
			SELECT w.id, w.canonical_title, w.year, w.content_type
			FROM work w
			LEFT JOIN (SELECT work_id, count(*) AS n FROM work_alias_observation GROUP BY work_id) o
				ON o.work_id = w.id
			WHERE $backfillCandidate
			ORDER BY coalesce(o.n, 0) DESC, w.id
			LIMIT ?
			ON CONFLICT (work_id) DO NOTHING
			""".trimIndent(),
		).use { statement ->
			statement.setInt(1, limit)
			statement.executeUpdate()
		}
	}

	/**
	 * Reopens works a catalogue described before its genres were kept, most-read first.
	 *
	 * Only works some catalogue did describe - an external id is the evidence - since one that no
	 * catalogue lists has no genres to offer. Each is reopened at most once, marked by
	 * `genres_rechecked_at`, so a work whose catalogue lists no genres is not asked about forever.
	 * The lookup that follows is the ordinary enrichment one, exactly as a partial answer is rechecked.
	 *
	 * @return how many were reopened
	 */
	fun reopenForGenres(limit: Int): Int = dataSource.connection.use { connection ->
		connection.prepareStatement(
			"""
			UPDATE work_enrichment SET done_at = NULL, attempts = 0, next_attempt_at = now(),
				genres_rechecked_at = now()
			WHERE work_id IN (
				SELECT e.work_id
				FROM work_enrichment e
				JOIN work w ON w.id = e.work_id AND w.merged_into IS NULL
				WHERE e.done_at IS NOT NULL AND e.genres_rechecked_at IS NULL
				  AND lower(coalesce(w.content_type, '')) <> '${CatalogueCoverage.UNCATALOGUED_TYPE}'
				  AND EXISTS (SELECT 1 FROM work_external_id x WHERE x.work_id = w.id)
				  AND NOT EXISTS (SELECT 1 FROM work_genre g WHERE g.work_id = w.id AND g.origin = 'catalogue')
				ORDER BY (SELECT count(*) FROM work_alias_observation o WHERE o.work_id = w.id) DESC, e.work_id
				LIMIT ?
			)
			""".trimIndent(),
		).use { statement ->
			statement.setInt(1, limit)
			statement.executeUpdate()
		}
	}

	/** Records that this work's catalogue answer was read with genres kept, so [reopenForGenres] skips it. */
	fun markGenresChecked(workId: Long) {
		dataSource.connection.use { connection ->
			connection.prepareStatement(
				"UPDATE work_enrichment SET genres_rechecked_at = now() WHERE work_id = ? AND genres_rechecked_at IS NULL",
			).use { statement ->
				statement.setLong(1, workId)
				statement.executeUpdate()
			}
		}
	}

	/**
	 * Reopens works described before MangaUpdates recommendations were stored, most-read first, so
	 * existing works gradually collect cross-title recommendations without bursting upstream APIs.
	 */
	fun reopenForRecommendations(limit: Int): Int = dataSource.connection.use { connection ->
		connection.prepareStatement(
			"""
			UPDATE work_enrichment SET done_at = NULL, attempts = 0, next_attempt_at = now(),
				recs_rechecked_at = now()
			WHERE work_id IN (
				SELECT e.work_id
				FROM work_enrichment e
				JOIN work w ON w.id = e.work_id AND w.merged_into IS NULL
				WHERE e.done_at IS NOT NULL AND e.recs_rechecked_at IS NULL
				  AND lower(coalesce(w.content_type, '')) <> '${CatalogueCoverage.UNCATALOGUED_TYPE}'
				  AND EXISTS (SELECT 1 FROM work_external_id x WHERE x.work_id = w.id)
				  AND NOT EXISTS (SELECT 1 FROM work_catalogue_recommendation r WHERE r.work_id = w.id)
				ORDER BY (SELECT count(*) FROM work_alias_observation o WHERE o.work_id = w.id) DESC, e.work_id
				LIMIT ?
			)
			""".trimIndent(),
		).use { statement ->
			statement.setInt(1, limit)
			statement.executeUpdate()
		}
	}

	/** Records that this work's catalogue answer was read with recommendations kept. */
	fun markRecommendationsChecked(workId: Long) {
		dataSource.connection.use { connection ->
			connection.prepareStatement(
				"UPDATE work_enrichment SET recs_rechecked_at = now() WHERE work_id = ? AND recs_rechecked_at IS NULL",
			).use { statement ->
				statement.setLong(1, workId)
				statement.executeUpdate()
			}
		}
	}

	/**
	 * Reopens works described before granular tags, creators, publications, and relations were stored,
	 * most-read first, so existing works gradually collect those signals without bursting upstream APIs.
	 */
	fun reopenForSignals(limit: Int): Int = dataSource.connection.use { connection ->
		connection.prepareStatement(
			"""
			UPDATE work_enrichment SET done_at = NULL, attempts = 0, next_attempt_at = now(),
				signals_rechecked_at = now()
			WHERE work_id IN (
				SELECT e.work_id
				FROM work_enrichment e
				JOIN work w ON w.id = e.work_id AND w.merged_into IS NULL
				WHERE e.done_at IS NOT NULL AND e.signals_rechecked_at IS NULL
				  AND lower(coalesce(w.content_type, '')) <> '${CatalogueCoverage.UNCATALOGUED_TYPE}'
				  AND EXISTS (SELECT 1 FROM work_external_id x WHERE x.work_id = w.id)
				  AND NOT EXISTS (SELECT 1 FROM work_tag t WHERE t.work_id = w.id)
				ORDER BY (SELECT count(*) FROM work_alias_observation o WHERE o.work_id = w.id) DESC, e.work_id
				LIMIT ?
			)
			""".trimIndent(),
		).use { statement ->
			statement.setInt(1, limit)
			statement.executeUpdate()
		}
	}

	/** Records that this work's catalogue answer was read with tags, creators, publications and relations kept. */
	fun markSignalsChecked(workId: Long) {
		dataSource.connection.use { connection ->
			connection.prepareStatement(
				"UPDATE work_enrichment SET signals_rechecked_at = now() WHERE work_id = ? AND signals_rechecked_at IS NULL",
			).use { statement ->
				statement.setLong(1, workId)
				statement.executeUpdate()
			}
		}
	}

	/**
	 * Active works carrying an AniList id that have not yet been queried for AniList recommendations
	 * and ranked tags, most-read first. Returned as `(workId, anilistId)`.
	 */
	fun pendingAniListEnrichments(limit: Int): List<Pair<Long, Int>> = dataSource.connection.use { connection ->
		connection.prepareStatement(
			"""
			SELECT w.id, x.external_id::int
			FROM work_external_id x
			JOIN work w ON w.id = x.work_id AND w.merged_into IS NULL
			LEFT JOIN work_enrichment e ON e.work_id = w.id
			WHERE x.provider = 'anilist'
			  AND x.external_id ~ '^[0-9]+$'
			  AND length(x.external_id) <= 9
			  AND lower(coalesce(w.content_type, '')) <> '${CatalogueCoverage.UNCATALOGUED_TYPE}'
			  AND (e.work_id IS NULL OR e.anilist_checked_at IS NULL)
			ORDER BY (SELECT count(*) FROM work_alias_observation o WHERE o.work_id = w.id) DESC, w.id
			LIMIT ?
			""".trimIndent(),
		).use { statement ->
			statement.setInt(1, limit)
			statement.executeQuery().use { rows ->
				buildList { while (rows.next()) add(rows.getLong(1) to rows.getInt(2)) }
			}
		}
	}

	/** Marks [workIds] as checked against AniList so they are not re-fetched on every sweep. */
	fun markAniListChecked(workIds: Collection<Long>) {
		if (workIds.isEmpty()) return
		dataSource.connection.use { connection ->
			connection.prepareStatement(
				"""
				INSERT INTO work_enrichment (work_id, title, year, content_type, done_at, anilist_checked_at)
				SELECT w.id, w.canonical_title, w.year, w.content_type, now(), now()
				FROM work w
				WHERE w.id = ANY(?)
				ON CONFLICT (work_id) DO UPDATE SET anilist_checked_at = now()
				""".trimIndent(),
			).use { statement ->
				statement.setArray(1, connection.createArrayOf("bigint", workIds.toTypedArray()))
				statement.executeUpdate()
			}
		}
	}

	/** How many works are still waiting for their first catalogue description. */
	fun backfillCandidates(): Int = dataSource.connection.use { connection ->
		connection.prepareStatement(
			"""
			SELECT count(*) FROM work w WHERE $backfillCandidate
			""".trimIndent(),
		).use { statement ->
			statement.executeQuery().use { rows -> if (rows.next()) rows.getInt(1) else 0 }
		}
	}

	/** The oldest due entries. Merged-away works are skipped: their enrichment landed elsewhere. */
	fun dueEnrichments(limit: Int): List<PendingEnrichment> = dataSource.connection.use { connection ->
		connection.prepareStatement(
			"""
			SELECT e.work_id, e.title, e.year, e.content_type, e.attempts
			FROM work_enrichment e
			JOIN work w ON w.id = e.work_id AND w.merged_into IS NULL
			WHERE e.done_at IS NULL AND e.next_attempt_at <= now()
			ORDER BY e.next_attempt_at, e.work_id
			LIMIT ?
			""".trimIndent(),
		).use { statement ->
			statement.setInt(1, limit)
			statement.executeQuery().use { rows ->
				buildList {
					while (rows.next()) {
						add(
							PendingEnrichment(
								workId = rows.getLong(1),
								title = rows.getString(2),
								year = rows.getInt(3).takeUnless { rows.wasNull() },
								contentType = rows.getString(4),
								attempts = rows.getInt(5),
							),
						)
					}
				}
			}
		}
	}

	fun finishEnrichment(workId: Long) {
		dataSource.connection.use { connection -> finishEnrichment(connection, workId) }
	}

	private fun finishEnrichment(connection: java.sql.Connection, workId: Long) {
		// Marked rather than deleted: the row is the record that this work has been asked about, and
		// without it a work nothing lists looks identical to one nobody has ever looked up.
		connection.prepareStatement(
			"UPDATE work_enrichment SET done_at = now() WHERE work_id = ? AND done_at IS NULL",
		).use { statement ->
			statement.setLong(1, workId)
			statement.executeUpdate()
		}
	}

	/**
	 * Opens a finished entry again, later. Used when an answer was assembled while one provider was
	 * unreachable: what came back is already applied, and the rest is worth asking for once it is up.
	 */
	fun scheduleRecheck(workId: Long, delaySeconds: Long) {
		dataSource.connection.use { connection ->
			connection.prepareStatement(
				"UPDATE work_enrichment SET done_at = NULL, attempts = 0, " +
					"next_attempt_at = now() + make_interval(secs => ?) WHERE work_id = ?",
			).use { statement ->
				statement.setDouble(1, delaySeconds.toDouble())
				statement.setLong(2, workId)
				statement.executeUpdate()
			}
		}
	}

	/** A provider that could not answer gets another go later, never a silent drop. */
	fun retryEnrichmentLater(workId: Long, delaySeconds: Long) {
		dataSource.connection.use { connection ->
			connection.prepareStatement(
				"UPDATE work_enrichment SET attempts = attempts + 1, next_attempt_at = now() + " +
					"make_interval(secs => ?) WHERE work_id = ?",
			).use { statement ->
				statement.setDouble(1, delaySeconds.toDouble())
				statement.setLong(2, workId)
				statement.executeUpdate()
			}
		}
	}

	/**
	 * Applies what a catalogue says to a work created from a source's own words, and clears the queue
	 * entry in the same transaction so a crash between the two cannot lose either.
	 *
	 * The canonical title, year and type are only filled in where the work has nothing better: a
	 * source's rendering is what its readers see, and replacing it wholesale would rename works under
	 * people mid-session for no gain.
	 */
	fun applyCatalogue(
		workId: Long,
		canonicalTitle: String,
		year: Int?,
		contentType: String?,
		nsfw: Boolean,
		titles: List<TitleToStore>,
		externalIds: Map<String, String>,
	) = dataSource.connection.use { connection ->
		connection.autoCommit = false
		try {
			connection.prepareStatement(
				"""
				UPDATE work SET
					canonical_title = ?,
					year = COALESCE(year, ?),
					content_type = COALESCE(content_type, ?),
					nsfw = nsfw OR ?
				WHERE id = ? AND merged_into IS NULL
				""".trimIndent(),
			).use { statement ->
				statement.setString(1, canonicalTitle)
				year?.takeIf(WorkLimits::isValidYear)?.let { statement.setShort(2, it.toShort()) }
					?: statement.setNull(2, Types.SMALLINT)
				statement.setString(3, contentType)
				statement.setBoolean(4, nsfw)
				statement.setLong(5, workId)
				statement.executeUpdate()
			}
			storeTitles(connection, workId, titles)
			storeExternalIds(connection, workId, externalIds)
			finishEnrichment(connection, workId)
			connection.commit()
		} catch (error: Exception) {
			connection.rollback()
			throw error
		} finally {
			connection.autoCommit = true
		}
	}

	// -- duplicate sweep -------------------------------------------------------------------------

	override fun latestDedupeRun(): DedupeRunRecord? = dataSource.connection.use { connection ->
		connection.prepareStatement(
			"SELECT id, started_at, status FROM dedupe_sweep_run ORDER BY id DESC LIMIT 1",
		).use { statement ->
			statement.executeQuery().use { rows ->
				if (!rows.next()) return@use null
				DedupeRunRecord(
					id = rows.getLong(1),
					startedAt = rows.getObject(2, java.time.OffsetDateTime::class.java).toInstant(),
					status = rows.getString(3),
				)
			}
		}
	}

	override fun beginDedupeRun(): Long? = dataSource.connection.use { connection ->
		connection.autoCommit = false
		try {
			connection.prepareStatement("SELECT pg_advisory_xact_lock(?)").use { statement ->
				statement.setLong(1, DEDUPE_RUN_LOCK)
				statement.execute()
			}
			val unfinished = connection.prepareStatement(
				"SELECT status FROM dedupe_sweep_run ORDER BY id DESC LIMIT 1",
			).use { statement ->
				statement.executeQuery().use { rows -> rows.next() && rows.getString(1) == "running" }
			}
			if (unfinished) {
				connection.commit()
				return@use null
			}
			val runId = connection.prepareStatement(
				"INSERT INTO dedupe_sweep_run (status) VALUES ('running') RETURNING id",
			).use { statement ->
				statement.executeQuery().use { rows -> rows.next(); rows.getLong(1) }
			}
			connection.commit()
			runId
		} catch (e: Exception) {
			connection.rollback()
			throw e
		} finally {
			connection.autoCommit = true
		}
	}

	override fun completeDedupeRun(runId: Long, report: WorkDeduplicator.Report) {
		dataSource.connection.use { connection ->
			connection.prepareStatement(
				"""
				UPDATE dedupe_sweep_run
				SET finished_at = now(), status = 'completed',
				    candidates = ?, planned = ?, merged = ?, undone = ?, reindexed_titles = ?
				WHERE id = ?
				""".trimIndent(),
			).use { statement ->
				statement.setInt(1, report.candidates)
				statement.setInt(2, report.planned)
				statement.setInt(3, report.merged)
				statement.setInt(4, report.undone)
				statement.setInt(5, report.reindexedTitles)
				statement.setLong(6, runId)
				statement.executeUpdate()
			}
		}
	}

	override fun failDedupeRun(runId: Long, error: String) {
		dataSource.connection.use { connection ->
			connection.prepareStatement(
				"UPDATE dedupe_sweep_run SET finished_at = now(), status = 'failed', error = ? WHERE id = ?",
			).use { statement ->
				statement.setString(1, error)
				statement.setLong(2, runId)
				statement.executeUpdate()
			}
		}
	}

	override fun acknowledgeUnfinishedDedupeRuns(): Int = dataSource.connection.use { connection ->
		connection.prepareStatement(
			"UPDATE dedupe_sweep_run SET finished_at = now(), status = 'acknowledged' WHERE status = 'running'",
		).use { it.executeUpdate() }
	}

	/**
	 * Every active work with what [DuplicateFinder] needs, in a handful of full scans.
	 *
	 * Unbounded by design: it holds the whole catalogue in memory, which is what took the server down at
	 * several hundred thousand works. The sweep uses [forEachDedupeBucket] / [dedupeCandidates] instead;
	 * this one is kept as the reference that the bounded path must agree with (the tests compare the two
	 * plans), and is ordered by id so that the comparison does not depend on the order the heap happens
	 * to be read in.
	 */
	fun dedupeSnapshot(): List<DedupeWork> = dataSource.connection.use { connection ->
		fun <T> query(sql: String, read: (java.sql.ResultSet) -> T): List<T> =
			connection.prepareStatement(sql).use { statement ->
				statement.fetchSize = 5_000
				statement.executeQuery().use { rows -> buildList { while (rows.next()) add(read(rows)) } }
			}

		val trusted = query(
			"SELECT DISTINCT t.work_id, t.title_raw FROM work_title t $ACTIVE_WORK " +
				"WHERE t.weight >= ${WorkResolver.MIN_TRUSTED_TITLE_WEIGHT}",
		) { it.getLong(1) to it.getString(2) }.groupBy({ it.first }, { it.second })
		val externals = query(
			"SELECT e.work_id, e.provider, e.external_id FROM work_external_id e " +
				"JOIN work w ON w.id = e.work_id AND w.merged_into IS NULL",
		) { Triple(it.getLong(1), it.getString(2), it.getString(3)) }
			.groupBy { it.first }
			.mapValues { (_, rows) -> rows.groupBy({ it.second }, { it.third }).mapValues { it.value.toSet() } }
		val activity = query(
			"""
			SELECT work_id, count(*) FROM (
				SELECT work_id FROM rating
				UNION ALL SELECT work_id FROM comment
				UNION ALL SELECT work_id FROM work_alias_observation
			) content GROUP BY work_id
			""".trimIndent(),
		) { it.getLong(1) to it.getInt(2) }.toMap()

		// A work only a device-local placeholder source ever reported ("Downloads", a folder name) is not
		// a work anyone else can open, so it takes no part in merging.
		val placeholderOnly = query(
			"""
			SELECT work_id FROM (
				SELECT work_id, source FROM work_alias_observation
				UNION ALL SELECT work_id, source FROM work_alias
			) seen GROUP BY work_id
			HAVING bool_and(source IN (${WorkLimits.NON_NETWORK_SOURCES.joinToString(",") { "'$it'" }}))
			""".trimIndent(),
		) { it.getLong(1) }.toSet()

		query("SELECT id, canonical_title, year, content_type FROM work WHERE merged_into IS NULL ORDER BY id") { rows ->
			val id = rows.getLong(1)
			DedupeWork(
				id = id,
				canonicalTitle = rows.getString(2),
				year = rows.getInt(3).takeUnless { rows.wasNull() },
				contentType = rows.getString(4),
				trustedTitles = trusted[id].orEmpty(),
				externalIds = externals[id].orEmpty(),
				activity = activity[id] ?: 0,
			)
		}.filterNot { it.id in placeholderOnly }
	}

	/**
	 * The works [DuplicateFinder.plan] can possibly act on, loaded in bounded memory: the same list
	 * [dedupeSnapshot] would give, cut down to the works that share a normalized title key with another.
	 */
	fun dedupeCandidates(
		worksPerBatch: Int = DEDUPE_WORKS_PER_BATCH,
		candidateChunk: Int = DEDUPE_CANDIDATE_CHUNK,
		expectedKeys: Long? = null,
	): List<DedupeWork> = dataSource.connection.use { connection ->
		require(worksPerBatch > 0 && candidateChunk > 0)
		val census = buildKeyCensus(connection, worksPerBatch, expectedKeys)
		val marked = LongList()
		scanActiveWorks(connection, worksPerBatch) { id, canonical, trusted ->
			if (census.isCandidate(KeyCensus.keysOf(canonical, trusted))) marked.add(id)
		}
		loadCandidateChunks(connection, marked.toArray(), candidateChunk)
	}

	/**
	 * Streams candidate works to [visit] in bounded memory even when hundreds of thousands of works
	 * collide on title keys (live data shape).
	 *
	 * When the colliding candidate count fits within [maxCandidatesPerPass], yields a single bucket
	 * identical to [dedupeCandidates]. Otherwise partitions the live key hashes into deterministic
	 * buckets so each bucket loads at most ~[maxCandidatesPerPass] works at a time. [visit] returns
	 * `true` to continue to the next bucket or `false` to stop early (e.g. once `maxMergesPerRun` is hit).
	 */
	fun forEachDedupeBucket(
		maxCandidatesPerPass: Int = WorkDeduplicator.DEFAULT_MAX_CANDIDATES_PER_PASS,
		worksPerBatch: Int = DEDUPE_WORKS_PER_BATCH,
		candidateChunk: Int = DEDUPE_CANDIDATE_CHUNK,
		expectedKeys: Long? = null,
		visit: (DedupeCandidateBucket) -> Boolean,
	) {
		require(maxCandidatesPerPass > 0 && worksPerBatch > 0 && candidateChunk > 0)
		val census = dataSource.connection.use { connection ->
			buildKeyCensus(connection, worksPerBatch, expectedKeys)
		}

		// Second pass: collect candidate ids if they fit in one pass, or count them to size buckets.
		val singlePass = LongList()
		var markedCount = 0
		dataSource.connection.use { connection ->
			scanActiveWorks(connection, worksPerBatch) { id, canonical, trusted ->
				if (census.isCandidate(KeyCensus.keysOf(canonical, trusted))) {
					markedCount++
					if (markedCount <= maxCandidatesPerPass) singlePass.add(id)
				}
			}
		}

		if (markedCount == 0) return

		if (markedCount <= maxCandidatesPerPass) {
			val works = dataSource.connection.use { connection ->
				loadCandidateChunks(connection, singlePass.toArray(), candidateChunk)
			}
			visit(DedupeCandidateBucket(works = works))
			return
		}

		val buckets = ((markedCount + maxCandidatesPerPass - 1) / maxCandidatesPerPass).coerceAtLeast(2)
		for (bucket in 0 until buckets) {
			val bucketIds = LongList()
			val trustedAllowed = HashSet<Long>()
			dataSource.connection.use { connection ->
				scanActiveWorks(connection, worksPerBatch) { id, canonical, trusted ->
					val keys = KeyCensus.keysOf(canonical, trusted)
					if (census.isCandidateInBucket(keys, bucket, buckets)) {
						bucketIds.add(id)
						if (census.allLiveCanonicalInBucket(keys, bucket, buckets)) {
							trustedAllowed.add(id)
						}
					}
				}
			}
			if (bucketIds.size == 0) continue
			val works = dataSource.connection.use { connection ->
				loadCandidateChunks(connection, bucketIds.toArray(), candidateChunk)
			}
			val keepGoing = visit(
				DedupeCandidateBucket(
					works = works,
					keyFilter = { key -> KeyCensus.bucketOf(KeyCensus.hash64(key), buckets) == bucket },
					allowTrustedMatch = { id -> id in trustedAllowed },
				),
			)
			if (!keepGoing) return
		}
	}

	private fun buildKeyCensus(connection: Connection, worksPerBatch: Int, expectedKeys: Long?): KeyCensus {
		val estimate = expectedKeys ?: connection.createStatement().use { statement ->
			statement.executeQuery(
				"SELECT greatest(w.reltuples, 0)::bigint + greatest(t.reltuples, 0)::bigint " +
					"FROM pg_class w, pg_class t WHERE w.oid = 'work'::regclass AND t.oid = 'work_title'::regclass",
			).use { rows -> if (rows.next()) rows.getLong(1) else 0L }
		}
		val census = KeyCensus.forExpectedKeys(estimate)
		scanActiveWorks(connection, worksPerBatch) { _, canonical, trusted ->
			census.add(KeyCensus.keysOf(canonical, trusted))
		}
		return census
	}

	private fun loadCandidateChunks(connection: Connection, ids: LongArray, candidateChunk: Int): List<DedupeWork> =
		buildList(ids.size) {
			for (from in ids.indices step candidateChunk) {
				addAll(loadDedupeWorks(connection, ids.copyOfRange(from, minOf(from + candidateChunk, ids.size))))
			}
		}

	/** Walks the active works in id order, [perBatch] at a time, with their canonical and trusted titles. */
	private fun scanActiveWorks(
		connection: Connection,
		perBatch: Int,
		visit: (id: Long, canonicalTitle: String, trustedTitles: List<String>) -> Unit,
	) {
		var after = Long.MIN_VALUE
		while (true) {
			val ids = ArrayList<Long>(perBatch)
			val titles = ArrayList<String>(perBatch)
			connection.prepareStatement(
				"SELECT id, canonical_title FROM work WHERE merged_into IS NULL AND id > ? ORDER BY id LIMIT ?",
			).use { statement ->
				statement.setLong(1, after)
				statement.setInt(2, perBatch)
				statement.executeQuery().use { rows ->
					while (rows.next()) {
						ids += rows.getLong(1)
						titles += rows.getString(2)
					}
				}
			}
			if (ids.isEmpty()) return
			val trusted = HashMap<Long, MutableList<String>>()
			connection.prepareStatement(
				"SELECT DISTINCT t.work_id, t.title_raw FROM work_title t $ACTIVE_WORK " +
					"WHERE t.weight >= ${WorkResolver.MIN_TRUSTED_TITLE_WEIGHT} AND t.work_id > ? AND t.work_id <= ?",
			).use { statement ->
				statement.setLong(1, after)
				statement.setLong(2, ids.last())
				statement.executeQuery().use { rows ->
					while (rows.next()) trusted.getOrPut(rows.getLong(1)) { mutableListOf() } += rows.getString(2)
				}
			}
			ids.indices.forEach { visit(ids[it], titles[it], trusted[ids[it]].orEmpty()) }
			after = ids.last()
		}
	}

	/** [dedupeSnapshot]'s rows and filters, for just the works in [ids] (ascending). */
	private fun loadDedupeWorks(connection: Connection, ids: LongArray): List<DedupeWork> {
		val array = connection.createArrayOf("bigint", ids.toTypedArray())
		fun <T> query(sql: String, arrays: Int = 1, read: (java.sql.ResultSet) -> T): List<T> =
			connection.prepareStatement(sql).use { statement ->
				for (index in 1..arrays) statement.setArray(index, array)
				statement.executeQuery().use { rows -> buildList { while (rows.next()) add(read(rows)) } }
			}

		val trusted = query(
			"SELECT DISTINCT t.work_id, t.title_raw FROM work_title t $ACTIVE_WORK " +
				"WHERE t.weight >= ${WorkResolver.MIN_TRUSTED_TITLE_WEIGHT} AND t.work_id = ANY(?)",
		) { it.getLong(1) to it.getString(2) }.groupBy({ it.first }, { it.second })
		val externals = query(
			"SELECT e.work_id, e.provider, e.external_id FROM work_external_id e " +
				"JOIN work w ON w.id = e.work_id AND w.merged_into IS NULL WHERE e.work_id = ANY(?)",
		) { Triple(it.getLong(1), it.getString(2), it.getString(3)) }
			.groupBy { it.first }
			.mapValues { (_, rows) -> rows.groupBy({ it.second }, { it.third }).mapValues { it.value.toSet() } }
		val activity = query(
			"""
			SELECT work_id, count(*) FROM (
				SELECT work_id FROM rating WHERE work_id = ANY(?)
				UNION ALL SELECT work_id FROM comment WHERE work_id = ANY(?)
				UNION ALL SELECT work_id FROM work_alias_observation WHERE work_id = ANY(?)
			) content GROUP BY work_id
			""".trimIndent(),
			arrays = 3,
		) { it.getLong(1) to it.getInt(2) }.toMap()

		// Same rule as the snapshot: a work only a device-local placeholder source ever reported takes no part.
		val placeholderOnly = query(
			"""
			SELECT work_id FROM (
				SELECT work_id, source FROM work_alias_observation WHERE work_id = ANY(?)
				UNION ALL SELECT work_id, source FROM work_alias WHERE work_id = ANY(?)
			) seen GROUP BY work_id
			HAVING bool_and(source IN (${WorkLimits.NON_NETWORK_SOURCES.joinToString(",") { "'$it'" }}))
			""".trimIndent(),
			arrays = 2,
		) { it.getLong(1) }.toSet()

		return query(
			"SELECT id, canonical_title, year, content_type FROM work WHERE merged_into IS NULL AND id = ANY(?) ORDER BY id",
		) { rows ->
			val id = rows.getLong(1)
			DedupeWork(
				id = id,
				canonicalTitle = rows.getString(2),
				year = rows.getInt(3).takeUnless { rows.wasNull() },
				contentType = rows.getString(4),
				trustedTitles = trusted[id].orEmpty(),
				externalIds = externals[id].orEmpty(),
				activity = activity[id] ?: 0,
			)
		}.filterNot { it.id in placeholderOnly }
	}

	/** A growable list of longs without boxing, for the ids the first sweep pass marks. */
	private class LongList {
		private var items = LongArray(1024)
		var size = 0
			private set

		fun add(value: Long) {
			if (size == items.size) items = items.copyOf(size * 2)
			items[size++] = value
		}

		fun toArray(): LongArray = items.copyOf(size)
	}

	/** Automatic merges still in effect, as (from, into), for re-checking against current guards. */
	fun activeAutoMerges(reason: String): List<Pair<DedupeWork, DedupeWork>> = dataSource.connection.use { connection ->
		connection.prepareStatement(
			"""
			SELECT f.id, f.canonical_title, f.year, f.content_type, i.id, i.canonical_title, i.year, i.content_type
			FROM work_merge_log l
			JOIN work f ON f.id = l.from_work AND f.merged_into = l.into_work
			JOIN work i ON i.id = l.into_work
			WHERE l.reason = ? AND l.undone_at IS NULL
			""".trimIndent(),
		).use { statement ->
			statement.setString(1, reason)
			statement.executeQuery().use { rows ->
				fun work(offset: Int) = DedupeWork(
					id = rows.getLong(offset),
					canonicalTitle = rows.getString(offset + 1),
					year = rows.getInt(offset + 2).takeUnless { rows.wasNull() },
					contentType = rows.getString(offset + 3),
				)
				buildList { while (rows.next()) add(work(1) to work(5)) }
			}
		}
	}

	/** Pairs that must never be merged automatically: undone merges and known sequels/side stories. */
	fun blockedMergePairs(): Set<Pair<Long, Long>> = dataSource.connection.use { connection ->
		connection.prepareStatement(
			"""
			SELECT from_work, into_work FROM work_merge_log WHERE undone_at IS NOT NULL
			UNION SELECT from_work, to_work FROM work_relation
			""".trimIndent(),
		).use { statement ->
			statement.executeQuery().use { rows ->
				buildSet { while (rows.next()) add(rows.getLong(1) to rows.getLong(2)) }
			}
		}
	}

	/**
	 * Adds the keys the current [TitleNormalizer] produces for stored titles but that are not indexed
	 * yet. Stale keys are left alone: they can only ever make an exact lookup hit, never miss.
	 *
	 * Works through the active works in id order, [worksPerBatch] at a time, and inserts each batch's
	 * missing keys before reading the next, so memory is bounded by a batch rather than by the table and
	 * every statement stays short. A work's titles are all in its own batch, so the rows added are the same
	 * as with one pass over everything.
	 *
	 * @return the number of key rows added
	 */
	fun reindexTitleKeys(worksPerBatch: Int = REINDEX_WORKS_PER_BATCH): Int = dataSource.connection.use { connection ->
		require(worksPerBatch > 0)
		data class Title(val workId: Long, val raw: String, val lang: String?, val kind: String)

		var added = 0
		var after = Long.MIN_VALUE
		while (true) {
			val last = connection.prepareStatement(
				"SELECT max(id) FROM (SELECT id FROM work WHERE merged_into IS NULL AND id > ? ORDER BY id LIMIT ?) batch",
			).use { statement ->
				statement.setLong(1, after)
				statement.setInt(2, worksPerBatch)
				statement.executeQuery().use { rows ->
					rows.next()
					rows.getLong(1).takeUnless { rows.wasNull() }
				}
			} ?: break

			val indexed = HashMap<Title, Pair<MutableSet<String>, Double>>()
			connection.prepareStatement(
				"SELECT t.work_id, t.title_raw, t.lang, t.kind, t.title_norm, t.weight FROM work_title t $ACTIVE_WORK " +
					"WHERE t.work_id > ? AND t.work_id <= ?",
			).use { statement ->
				statement.setLong(1, after)
				statement.setLong(2, last)
				statement.executeQuery().use { rows ->
					while (rows.next()) {
						val title = Title(rows.getLong(1), rows.getString(2), rows.getString(3), rows.getString(4))
						val (keys, weight) = indexed.getOrPut(title) { mutableSetOf<String>() to rows.getDouble(6) }
						keys += rows.getString(5)
						if (rows.getDouble(6) > weight) indexed[title] = keys to rows.getDouble(6)
					}
				}
			}
			val missing = indexed.flatMap { (title, stored) ->
				(TitleNormalizer.keys(title.raw) - stored.first).map { key -> Triple(title, key, stored.second) }
			}
			if (missing.isNotEmpty()) {
				connection.prepareStatement(
					"""
					INSERT INTO work_title (work_id, title_raw, title_norm, lang, kind, weight)
					VALUES (?, ?, ?, ?, ?, ?)
					ON CONFLICT (work_id, title_norm, kind) DO NOTHING
					""".trimIndent(),
				).use { statement ->
					missing.forEach { (title, key, weight) ->
						statement.setLong(1, title.workId)
						statement.setString(2, title.raw)
						statement.setString(3, key)
						statement.setString(4, title.lang)
						statement.setString(5, title.kind)
						statement.setDouble(6, weight)
						statement.addBatch()
					}
					added += statement.executeBatch().count { it != 0 }
				}
			}
			after = last
		}
		added
	}

	fun hasUserContent(workId: Long): Boolean = dataSource.connection.use { connection ->
		val present = connection.prepareStatement(
			"SELECT table_name FROM information_schema.tables " +
				"WHERE table_schema = 'public' AND table_name IN ('rating', 'comment')",
		).use { statement ->
			statement.executeQuery().use { rows ->
				buildList { while (rows.next()) add(rows.getString(1)) }
			}
		}
		present.any { table ->
			connection.prepareStatement("SELECT EXISTS (SELECT 1 FROM $table WHERE work_id = ?)")
				.use { statement ->
					statement.setLong(1, workId)
					statement.executeQuery().use { it.next(); it.getBoolean(1) }
				}
		}
	}

	/**
	 * Moves everything from one work onto another.
	 *
	 * **Nothing is destroyed.** The losing work keeps its row and becomes a redirect, which is what
	 * makes this reversible: V5 promised as much and the first implementation deleted the row anyway,
	 * turning `comment.origin_work_id` into decoration. Aliases, external ids and cover hashes move
	 * and are recorded in `work_merge_log.moved_rows`; comments and ratings move and carry their own
	 * origin; titles are copied, so the losing work can still describe itself if it comes back.
	 *
	 * Rows that would collide - a cover hash from the same source, a rating or a pass by a user who did
	 * both - stay where they are rather than being dropped. They are unreachable while the merge stands,
	 * because every lookup ignores merged works, and they are correct again the moment it is undone.
	 */
	fun mergeWorks(from: Long, into: Long, reason: String, moderatorId: String? = null) {
		require(from != into) { "cannot merge a work into itself" }
		dataSource.connection.use { connection ->
			connection.autoCommit = false
			try {
				// Taken first, in id order, and held to the end: a pass being written ([applyPass]) takes
				// the same rows, so it either lands before the merge and is moved with it, or waits and
				// sees the work merged away. Nothing can land on a work this is emptying.
				//
				// NO KEY UPDATE rather than UPDATE: every insert that references a work by foreign key (a
				// rating, a comment, an observation, a co-reading pair) takes FOR KEY SHARE on the work row,
				// and FOR UPDATE conflicts with that, so those inserts would wait for a merge and could
				// deadlock with it. FOR NO KEY UPDATE does not conflict with FOR KEY SHARE, and still
				// conflicts with the FOR SHARE that applyPass takes, which is all the pass logic needs.
				connection.prepareStatement("SELECT id FROM work WHERE id IN (?, ?) ORDER BY id FOR NO KEY UPDATE").use { statement ->
					statement.setLong(1, from)
					statement.setLong(2, into)
					statement.executeQuery().use { while (it.next()) Unit }
				}
				val moved = buildJsonObject {
					put("aliases", movedAliases(connection, from))
					put("observations", movedObservations(connection, from))
					put("externals", movedExternalIds(connection, from))
					put("covers", movedCoverHashes(connection, from, into))
				}

				listOf(
					"UPDATE work_alias SET work_id = ? WHERE work_id = ?",
					"UPDATE work_alias_observation SET work_id = ? WHERE work_id = ?",
					// Genres belong to the work, so they follow it into the survivor. Keyed by
					// (work_id, genre), so whatever the survivor already knows wins.
					"INSERT INTO work_genre_observation (work_id, genre, user_id) " +
						"SELECT ?, genre, user_id FROM work_genre_observation WHERE work_id = ? " +
						"ON CONFLICT DO NOTHING",
					"INSERT INTO work_genre (work_id, genre, origin, reporters) " +
						"SELECT ?, genre, origin, reporters FROM work_genre WHERE work_id = ? " +
						"ON CONFLICT DO NOTHING",
					"INSERT INTO work_catalogue_recommendation (work_id, target_provider, target_external_id, kind, weight) " +
						"SELECT ?, target_provider, target_external_id, kind, weight FROM work_catalogue_recommendation WHERE work_id = ? " +
						"ON CONFLICT (work_id, target_provider, target_external_id, kind) DO UPDATE " +
						"SET weight = GREATEST(work_catalogue_recommendation.weight, EXCLUDED.weight)",
					"INSERT INTO work_tag (work_id, tag, weight, origin) " +
						"SELECT ?, tag, weight, origin FROM work_tag WHERE work_id = ? " +
						"ON CONFLICT (work_id, tag) DO UPDATE " +
						"SET weight = GREATEST(work_tag.weight, EXCLUDED.weight)",
					"INSERT INTO work_creator_observation (work_id, creator_key, user_id) " +
						"SELECT ?, creator_key, user_id FROM work_creator_observation WHERE work_id = ? " +
						"ON CONFLICT DO NOTHING",
					"INSERT INTO work_creator (work_id, creator_key, role) " +
						"SELECT ?, creator_key, role FROM work_creator WHERE work_id = ? " +
						"ON CONFLICT DO NOTHING",
					"INSERT INTO work_publication (work_id, publication_key) " +
						"SELECT ?, publication_key FROM work_publication WHERE work_id = ? " +
						"ON CONFLICT DO NOTHING",
					"UPDATE work_external_id SET work_id = ? WHERE work_id = ?",
					"UPDATE comment SET work_id = ? WHERE work_id = ?",
				).forEach { sql ->
					connection.prepareStatement(sql).use { statement ->
						statement.setLong(1, into)
						statement.setLong(2, from)
						statement.executeUpdate()
					}
				}

				// (work_id, source) is the primary key on one and (work_id, user_id) on the other, so
				// a hash from a source the target already has, or a rating by someone who rated both,
				// would collide. Those rows stay behind rather than being dropped.
				listOf(
					"INSERT INTO work_relation (from_work, to_work, type, chapter_offset) " +
						"SELECT ?, to_work, type, chapter_offset FROM work_relation WHERE from_work = ? AND to_work <> ? " +
						"ON CONFLICT DO NOTHING",
					"INSERT INTO work_relation (from_work, to_work, type, chapter_offset) " +
						"SELECT from_work, ?, type, chapter_offset FROM work_relation WHERE to_work = ? AND from_work <> ? " +
						"ON CONFLICT DO NOTHING",
					"UPDATE work_cover_hash SET work_id = ? WHERE work_id = ? " +
						"AND source NOT IN (SELECT source FROM work_cover_hash WHERE work_id = ?)",
					"UPDATE rating SET work_id = ? WHERE work_id = ? " +
						"AND user_id NOT IN (SELECT user_id FROM rating WHERE work_id = ?)",
					"UPDATE work_pass SET work_id = ? WHERE work_id = ? " +
						"AND user_id NOT IN (SELECT user_id FROM work_pass WHERE work_id = ?)",
				).forEach { sql ->
					connection.prepareStatement(sql).use { statement ->
						statement.setLong(1, into)
						statement.setLong(2, from)
						statement.setLong(3, into)
						statement.executeUpdate()
					}
				}
				rebuildRatingAggregate(connection, into)
				connection.prepareStatement("DELETE FROM work_rating_agg WHERE work_id = ?").use { statement ->
					statement.setLong(1, from)
					statement.executeUpdate()
				}

				// Titles can collide on (work_id, title_norm, kind), so let the conflict drop them.
				connection.prepareStatement(
					"""
					INSERT INTO work_title (work_id, title_raw, title_norm, lang, kind, weight)
					SELECT ?, title_raw, title_norm, lang, kind, weight FROM work_title WHERE work_id = ?
					ON CONFLICT (work_id, title_norm, kind) DO NOTHING
					""".trimIndent(),
				).use { statement ->
					statement.setLong(1, into)
					statement.setLong(2, from)
					statement.executeUpdate()
				}

				connection.prepareStatement(
					"""
					INSERT INTO work_merge_log (from_work, into_work, reason, moved_rows, by_moderator)
					VALUES (?, ?, ?, ?::jsonb, ?)
					""".trimIndent(),
				).use { statement ->
					statement.setLong(1, from)
					statement.setLong(2, into)
					statement.setString(3, reason)
					statement.setString(4, moved.toString())
					statement.setString(5, moderatorId)
					statement.executeUpdate()
				}
				connection.prepareStatement("UPDATE work SET merged_into = ? WHERE id = ?").use { statement ->
					statement.setLong(1, into)
					statement.setLong(2, from)
					statement.executeUpdate()
				}
				// The loser's queue entry can never be worked again - every enrichment query requires a
				// work that is still its own - so leaving it open makes it pending forever. Done here,
				// in the merge itself, because that is the one path every merge goes through: the
				// duplicate sweep, the enricher and a moderator pressing the button.
				finishEnrichment(connection, from)
				connection.commit()
			} catch (e: Exception) {
				connection.rollback()
				throw e
			}
		}
	}

	/**
	 * Undoes a merge, putting back exactly the rows it moved.
	 *
	 * Content follows its `origin_work_id`, which never changed, so a comment written on the losing
	 * work goes home even if it was edited, voted on or replied to in the meantime. Anything created
	 * *after* the merge stays with the surviving work, because that is where it was written.
	 *
	 * @return the pair (from, into) that was undone, or null if there is nothing to undo.
	 */
	fun unmergeWork(from: Long): Pair<Long, Long>? = dataSource.connection.use { connection ->
		connection.autoCommit = false
		try {
			val pending = connection.prepareStatement(
				"""
				SELECT id, into_work, moved_rows::text FROM work_merge_log
				WHERE from_work = ? AND undone_at IS NULL
				ORDER BY merged_at DESC LIMIT 1
				""".trimIndent(),
			).use { statement ->
				statement.setLong(1, from)
				statement.executeQuery().use { rows ->
					if (rows.next()) Triple(rows.getLong(1), rows.getLong(2), rows.getString(3)) else null
				}
			}
			if (pending == null) {
				connection.rollback()
				return@use null
			}
			val (logId, into, moved) = pending
			val record = moved?.let { Json.parseToJsonElement(it).jsonObject }

			// Taken before anything is moved, and held to the end, like the lock [mergeWorks] takes. Without
			// it a pass being written for the merged work ([applyPass]) holds a shared lock on the work row
			// and waits for its own work_pass row, which this is moving back, while this waits at its final
			// update of the work for that shared lock: each waits for the other. With it, the pass either
			// lands first and is moved back with the rest, or waits here and finds the work unmerged.
			//
			// NO KEY UPDATE, as in [mergeWorks], so that inserts referencing a work do not wait for it. The
			// order differs on purpose: [mergeWorks] takes the lower id first, but a pass walking a merge
			// takes the merged work and then the survivor, whichever id is lower. Taking them in that same
			// order here is what keeps this from deadlocking with a pass when the merged work has the higher id.
			// Two lock-takers could only clash on the same pair, in opposite orders, which needs a merge and
			// an unmerge of one pair at once, and the database ends that with an error rather than a hang.
			connection.prepareStatement("SELECT id FROM work WHERE id = ? FOR NO KEY UPDATE").use { statement ->
				listOf(from, into).forEach { id ->
					statement.setLong(1, id)
					statement.executeQuery().use { while (it.next()) Unit }
				}
			}

			record?.get("aliases")?.jsonArray?.forEach { element ->
				val alias = element.jsonObject
				connection.prepareStatement(
					"UPDATE work_alias SET work_id = ? WHERE source = ? AND source_key = ?",
				).use { statement ->
					statement.setLong(1, from)
					statement.setString(2, alias.getValue("source").jsonPrimitive.content)
					statement.setString(3, alias.getValue("key").jsonPrimitive.content)
					statement.executeUpdate()
				}
			}
			record?.get("observations")?.jsonArray?.forEach { element ->
				val observation = element.jsonObject
				connection.prepareStatement(
					"UPDATE work_alias_observation SET work_id = ? " +
						"WHERE work_id = ? AND source = ? AND source_key = ? AND user_id = ?",
				).use { statement ->
					statement.setLong(1, from)
					statement.setLong(2, into)
					statement.setString(3, observation.getValue("source").jsonPrimitive.content)
					statement.setString(4, observation.getValue("key").jsonPrimitive.content)
					statement.setString(5, observation.getValue("user").jsonPrimitive.content)
					statement.executeUpdate()
				}
			}
			record?.get("externals")?.jsonArray?.forEach { element ->
				val external = element.jsonObject
				connection.prepareStatement(
					"UPDATE work_external_id SET work_id = ? WHERE provider = ? AND external_id = ?",
				).use { statement ->
					statement.setLong(1, from)
					statement.setString(2, external.getValue("provider").jsonPrimitive.content)
					statement.setString(3, external.getValue("id").jsonPrimitive.content)
					statement.executeUpdate()
				}
			}
			record?.get("covers")?.jsonArray?.forEach { element ->
				connection.prepareStatement(
					"UPDATE work_cover_hash SET work_id = ? WHERE work_id = ? AND source = ?",
				).use { statement ->
					statement.setLong(1, from)
					statement.setLong(2, into)
					statement.setString(3, element.jsonObject.getValue("source").jsonPrimitive.content)
					statement.executeUpdate()
				}
			}

			listOf(
				"UPDATE comment SET work_id = origin_work_id WHERE work_id = ? AND origin_work_id = ?",
				"UPDATE rating SET work_id = origin_work_id WHERE work_id = ? AND origin_work_id = ?",
				"UPDATE work_pass SET work_id = origin_work_id WHERE work_id = ? AND origin_work_id = ?",
			).forEach { sql ->
				connection.prepareStatement(sql).use { statement ->
					statement.setLong(1, into)
					statement.setLong(2, from)
					statement.executeUpdate()
				}
			}
			rebuildRatingAggregate(connection, into)
			rebuildRatingAggregate(connection, from)

			connection.prepareStatement("UPDATE work SET merged_into = NULL WHERE id = ?").use { statement ->
				statement.setLong(1, from)
				statement.executeUpdate()
			}
			connection.prepareStatement("UPDATE work_merge_log SET undone_at = now() WHERE id = ?")
				.use { statement ->
					statement.setLong(1, logId)
					statement.executeUpdate()
				}
			connection.commit()
			from to into
		} catch (e: Exception) {
			connection.rollback()
			throw e
		}
	}

	private fun movedAliases(connection: java.sql.Connection, from: Long): JsonArray =
		connection.prepareStatement("SELECT source, source_key FROM work_alias WHERE work_id = ?")
			.use { statement ->
				statement.setLong(1, from)
				statement.executeQuery().use { rows ->
					buildJsonArray {
						while (rows.next()) {
							add(
								buildJsonObject {
									put("source", rows.getString(1))
									put("key", rows.getString(2))
								},
							)
						}
					}
				}
			}

	private fun movedObservations(connection: java.sql.Connection, from: Long): JsonArray =
		connection.prepareStatement(
			"SELECT source, source_key, user_id FROM work_alias_observation WHERE work_id = ?",
		).use { statement ->
			statement.setLong(1, from)
			statement.executeQuery().use { rows ->
				buildJsonArray {
					while (rows.next()) {
						add(
							buildJsonObject {
								put("source", rows.getString(1))
								put("key", rows.getString(2))
								put("user", rows.getString(3))
							},
						)
					}
				}
			}
		}

	private fun movedExternalIds(connection: java.sql.Connection, from: Long): JsonArray =
		connection.prepareStatement("SELECT provider, external_id FROM work_external_id WHERE work_id = ?")
			.use { statement ->
				statement.setLong(1, from)
				statement.executeQuery().use { rows ->
					buildJsonArray {
						while (rows.next()) {
							add(
								buildJsonObject {
									put("provider", rows.getString(1))
									put("id", rows.getString(2))
								},
							)
						}
					}
				}
			}

	/** Only the ones that will actually move; a colliding source stays put and must not be recorded. */
	private fun movedCoverHashes(connection: java.sql.Connection, from: Long, into: Long): JsonArray =
		connection.prepareStatement(
			"""
			SELECT source FROM work_cover_hash WHERE work_id = ?
			  AND source NOT IN (SELECT source FROM work_cover_hash WHERE work_id = ?)
			""".trimIndent(),
		).use { statement ->
			statement.setLong(1, from)
			statement.setLong(2, into)
			statement.executeQuery().use { rows ->
				buildJsonArray {
					while (rows.next()) add(buildJsonObject { put("source", rows.getString(1)) })
				}
			}
		}

	/** Rebuilds one denormalized rating row after a merge changes rating ownership. */
	private fun rebuildRatingAggregate(connection: java.sql.Connection, workId: Long) {
		connection.prepareStatement("DELETE FROM work_rating_agg WHERE work_id = ?").use { statement ->
			statement.setLong(1, workId)
			statement.executeUpdate()
		}
		connection.prepareStatement(
			"""
			INSERT INTO work_rating_agg (work_id, count, value_sum, mean, bayesian, histogram, updated_at)
			SELECT ?, count(*)::integer, sum(value)::bigint, avg(value)::real,
			       ((20.0 * COALESCE(
			           (SELECT sum(value_sum)::float8 / NULLIF(sum(count), 0) FROM rating_global_shard), 0
			       )) + sum(value)) / (20.0 + count(*)),
			       ARRAY[
			           count(*) FILTER (WHERE value BETWEEN 1 AND 2),
			           count(*) FILTER (WHERE value BETWEEN 3 AND 4),
			           count(*) FILTER (WHERE value BETWEEN 5 AND 6),
			           count(*) FILTER (WHERE value BETWEEN 7 AND 8),
			           count(*) FILTER (WHERE value BETWEEN 9 AND 10)
			       ]::integer[], now()
			FROM rating WHERE work_id = ?
			HAVING count(*) > 0
			""".trimIndent(),
		).use { statement ->
			statement.setLong(1, workId)
			statement.setLong(2, workId)
			statement.executeUpdate()
		}
	}

	/**
	 * Where a merged-away work went, so clients holding a stale id can be redirected (PLAN.md §5).
	 *
	 * Follows a chain, because A can be merged into B and B later into C, and a client still holding
	 * A's id deserves C rather than a dead end.
	 */
	fun mergedInto(workId: Long): Long? = dataSource.connection.use { connection ->
		connection.prepareStatement("SELECT merged_into FROM work WHERE id = ?").use { statement ->
			var current = workId
			repeat(MAX_MERGE_HOPS) {
				statement.setLong(1, current)
				val next = statement.executeQuery().use { rows ->
					if (rows.next()) rows.getLong(1).takeUnless { rows.wasNull() } else null
				}
				if (next == null) return@use current.takeIf { it != workId }
				current = next
			}
			current
		}
	}

	internal companion object {

		private val log = org.slf4j.LoggerFactory.getLogger(WorkRepository::class.java)

		/**
		 * Maps a raw catalogue recommendation `(kind, weight, direction, provider)` onto `(0.0, 1.0]`.
		 * Human-curated recommendations (`user`) outrank automated tag overlap (`category`), and direct
		 * outgoing recommendations outrank reverse incoming ones.
		 */
		internal fun catalogueRecommendationStrength(
			kind: String,
			weight: Int,
			outgoing: Boolean = true,
			provider: String = "mangaupdates",
		): Double {
			if (weight <= 0) return 0.0
			val base = when (kind) {
				CatalogueRecommendation.KIND_USER -> {
					val sat = if (provider == "anilist") AL_USER_REC_SATURATION else MU_USER_REC_SATURATION
					(ln(1.0 + weight) / ln(1.0 + sat)).coerceIn(MU_USER_REC_FLOOR, 1.0)
				}
				CatalogueRecommendation.KIND_CATEGORY ->
					CATALOGUE_CATEGORY_REC_SCALE *
						(ln(1.0 + weight) / ln(1.0 + MU_CATEGORY_REC_SATURATION)).coerceIn(0.0, 1.0)
				else -> 0.0
			}
			return if (outgoing) base else base * CATALOGUE_REVERSE_REC_SCALE
		}

		internal fun invertRelation(type: String): String = when (type) {
			"sequel" -> "prequel"
			"prequel" -> "sequel"
			else -> type
		}

		/** Compact opaque 8-char hex token for client-side cross-seed creator de-crowding. */
		internal fun creatorToken(creatorKey: String): String {
			val digest = java.security.MessageDigest.getInstance("SHA-256")
				.digest(creatorKey.toByteArray(Charsets.UTF_8))
			val chars = CharArray(8)
			val hex = "0123456789abcdef"
			for (i in 0 until 4) {
				val b = digest[i].toInt() and 0xFF
				chars[i * 2] = hex[b ushr 4]
				chars[i * 2 + 1] = hex[b and 0x0F]
			}
			return String(chars)
		}

		internal fun isCrossFormat(ownType: String?, candidateType: String?): Boolean {
			val a = ownType?.lowercase() ?: return false
			val b = candidateType?.lowercase() ?: return false
			return a in COMIC_TYPES && b in COMIC_TYPES && a != b
		}

		/**
		 * Prevents a single prolific author or directly-related sequel chain from crowding out
		 * discovery in the top [DIVERSITY_TOP_WINDOW] slots, without mutating scores or dropping items.
		 */
		internal fun diversifySimilar(
			ranked: List<SimilarWork>,
			creatorsByWork: Map<Long, Set<String>>,
			relatedIds: Set<Long>,
			limit: Int,
		): List<SimilarWork> {
			if (ranked.size <= 1 || (creatorsByWork.isEmpty() && relatedIds.isEmpty())) {
				return ranked.take(limit)
			}
			val topWindow = minOf(limit, DIVERSITY_TOP_WINDOW)
			val selected = ArrayList<SimilarWork>(minOf(limit, ranked.size))
			val deferred = ArrayList<SimilarWork>()
			val creatorCounts = HashMap<String, Int>()
			var relatedCount = 0

			for (candidate in ranked) {
				if (selected.size < topWindow) {
					val isRelated = candidate.workId in relatedIds
					val creators = creatorsByWork[candidate.workId].orEmpty()
					val relatedFull = isRelated && relatedCount >= MAX_RELATED_TOP
					val creatorFull = creators.any { (creatorCounts[it] ?: 0) >= MAX_PER_CREATOR_TOP }
					if (relatedFull || creatorFull) {
						deferred += candidate
					} else {
						selected += candidate
						if (isRelated) relatedCount++
						creators.forEach { key -> creatorCounts[key] = (creatorCounts[key] ?: 0) + 1 }
					}
				} else {
					deferred += candidate
				}
			}

			if (selected.size < limit && deferred.isNotEmpty()) {
				for (item in deferred) {
					if (selected.size >= limit) break
					selected += item
				}
			}
			return selected
		}

		internal fun computeSimilarityScore(
			genre: Double,
			bestGenre: Double,
			coReadCosine: Double,
			catalogueRec: Double = 0.0,
			tagScore: Double = 0.0,
			sameCreator: Boolean = false,
			samePublication: Boolean = false,
			crossFormat: Boolean = false,
			bayesian: Double? = null,
			globalMean: Double? = null,
			readers: Int = 0,
			year: Int? = null,
			ownYear: Int? = null,
			passers: Int = 0,
		): Double {
			// Normalize genre against bestGenre (which is 1.0 in production when genre is Global-IDF
			// Weighted Cosine in [0, 1]) so all channels combine on a globally calibrated scale.
			val normGenre = if (genre > 0.0 && bestGenre > 0.0) (genre / bestGenre).coerceAtMost(1.0) else 0.0
			val base = normGenre +
				TAG_WEIGHT * tagScore.coerceIn(0.0, 1.0) +
				CO_READ_WEIGHT * coReadCosine.coerceIn(0.0, 1.0) +
				CATALOGUE_REC_WEIGHT * catalogueRec.coerceIn(0.0, 1.0) +
				(if (sameCreator) SAME_CREATOR_WEIGHT else 0.0) +
				(if (samePublication) SAME_PUBLICATION_WEIGHT else 0.0)
			val format = if (crossFormat) CROSS_FORMAT_FACTOR else 1.0
			val quality = if (bayesian != null && globalMean != null) {
				1.0 + QUALITY_WEIGHT * ((bayesian - globalMean) / RATING_HALF_SPAN).coerceIn(-1.0, 1.0)
			} else {
				1.0
			}
			val readership = 1.0 + READERSHIP_WEIGHT *
				(ln(1.0 + readers) / ln(1.0 + READERSHIP_SATURATION)).coerceAtMost(1.0)
			val era = if (year != null && ownYear != null) {
				YEAR_FLOOR + (1.0 - YEAR_FLOOR) * exp(-abs(year - ownYear) / YEAR_SCALE)
			} else {
				1.0
			}
			val passed = if (passers >= PassRule.MIN_ACCOUNTS) {
				1.0 - PassRule.WEIGHT * passers / (passers + readers).toDouble()
			} else {
				1.0
			}
			return base * format * quality * readership * era * passed
		}

		const val ALIAS_AGREEMENT_REQUIRED = 5

		/**
		 * Accounts that must have seen a work on a source before it is reported as carrying it.
		 * Lower than [ALIAS_AGREEMENT_REQUIRED], which decides what the *resolver* trusts; this only
		 * decides what is worth suggesting. Never one, because one observation is one person's
		 * library and nothing aggregate about it.
		 */
		const val SOURCE_CORROBORATION_REQUIRED = 2

		/**
		 * An account past the lowest trust tier, which is what tier 1 of the `user_trust` view means: more than
		 * a day old and active on at least three days. Written out, as [passersOf] and [agreedCovers] do, rather
		 * than joined to the view. Expects the account to be aliased `account`.
		 */
		private const val ESTABLISHED_ACCOUNT_SQL =
			"AND account.created_at < now() - interval '1 day' " +
				"AND EXISTS (SELECT 1 FROM user_active_day active WHERE active.user_id = account.id OFFSET 2)"

		/**
		 * Accounts that must independently report a genre before it is published. A wrong genre is
		 * a worse suggestion rather than the wrong manga, so this is lower than the alias quorum -
		 * but never one, because one account is not agreement.
		 */
		const val GENRE_AGREEMENT_REQUIRED = 3

		/** Established accounts that must independently report an author before promoting to `work_creator`. */
		const val CREATOR_AGREEMENT_REQUIRED = 3
		const val MAX_CREATORS_PER_OBSERVATION = 5
		const val MAX_CREATOR_TOKENS_PER_SIMILAR = 5

		const val REASON_CO_READ = "co_read"
		const val REASON_CATALOGUE_REC = "catalogue_rec"
		const val REASON_SAME_CREATOR = "same_creator"
		const val REASON_SHARED_TAGS = "shared_tags"
		const val REASON_SHARED_GENRES = "shared_genres"

		/** Accounts that must report the very same cover address before anybody else's app is sent to it. */
		const val COVER_AGREEMENT_REQUIRED = 3

		/** A reader picks from a handful; the rest is a list nobody scrolls and a bigger response. */
		const val MAX_SOURCES_PER_WORK = 40

		/**
		 * A couple of screenfuls per seed work; the app blends several seeds of its own and leaves out what
		 * the reader has, which for a big library can be most of an answer.
		 */
		const val MAX_SIMILAR = 40

		/** Genres that seed the candidate set, rarest first - see [similarTo]. */
		const val SIMILAR_SEED_GENRES = 5

		/** Ceiling on works scored for one request, so a common genre cannot make it unbounded. */
		const val SIMILAR_CANDIDATES = 4_000

		/** One genre in common is a coincidence. */
		const val SIMILAR_SHARED_REQUIRED = 2

		/** Genre candidates re-scored per answer slot, so the adjustments have something to reorder. */
		const val SIMILAR_RESCORE_POOL = 5

		/** Granular tag retrieval bounds (`work_tag`). */
		const val TAG_SEED_LIMIT = 15
		const val TAG_RETRIEVAL_SEEDS = 8
		const val TAG_SHARED_REQUIRED = 2
		const val TAG_CANDIDATES = 3_000
		const val TAG_RESCORE_POOL = 3

		/** Same-creator candidates pulled directly so an author's other works always surface. */
		const val SAME_CREATOR_NEIGHBOURS = 20

		/** Franchise & creator de-crowding limits for the top slots. */
		const val DIVERSITY_TOP_WINDOW = 12
		const val MAX_PER_CREATOR_TOP = 2
		const val MAX_RELATED_TOP = 2

		private val COMIC_TYPES = setOf("manga", "manhwa", "manhua")

		/**
		 * A candidate of the same kind as the work asked about, or one whose kind nobody stated. Takes
		 * the asked-about work's id twice; `w` is the candidate.
		 */
		const val SAME_CONTENT_TYPE = "w.content_type IS NULL" +
			" OR lower(w.content_type) = (SELECT lower(content_type) FROM work WHERE id = ?)" +
			" OR (SELECT content_type FROM work WHERE id = ?) IS NULL"

		/**
		 * Allows comic formats (`manga`, `manhwa`, `manhua`) to cross-suggest on strong behavioral or
		 * curated signals while keeping `novel` / `hentai` boundaries strict. Takes `workId` 3 times.
		 */
		const val COMPATIBLE_COMIC_TYPE = "w.content_type IS NULL" +
			" OR lower(w.content_type) = (SELECT lower(content_type) FROM work WHERE id = ?)" +
			" OR (SELECT content_type FROM work WHERE id = ?) IS NULL" +
			" OR (lower(w.content_type) IN ('manga', 'manhwa', 'manhua')" +
			" AND (SELECT lower(content_type) FROM work WHERE id = ?) IN ('manga', 'manhwa', 'manhua'))"

		/** Co-read neighbours considered per answer, strongest first. */
		const val CO_READ_NEIGHBOURS = 50

		/** Top pre-ranked Shrunk IUF-RP3beta neighbours stored per work during the daily rebuild. */
		const val CO_READ_STORED_NEIGHBOURS = 100

		/** IUF user-degree damping exponent: heavy readers contribute less per pair than focused readers. */
		const val CO_READ_USER_ALPHA = 0.5

		/** Asymmetric popularity debiasing exponent (> 0.5 dampens blockbuster hubs, lifting mid-tail). */
		const val CO_READ_POPULARITY_BETA = 0.6

		/** Support shrinkage prior `n / (n + lambda)` suppressing noisy low-count pairs. */
		const val CO_READ_SHRINKAGE = 20.0

		/** Temporal proximity decay for co-reading pairs (90-day scale, 0.35 floor for older pairs). */
		const val CO_READ_TIME_FLOOR = 0.35
		const val CO_READ_TIME_SCALE_SECONDS = 90.0 * 86_400.0

		/** Rating thresholds inside co-reading: <= 2 stars excluded; both >= 4 stars boosted 1.5x. */
		const val CO_READ_NEGATIVE_RATING_MAX = 4
		const val CO_READ_POSITIVE_RATING = 8
		const val CO_READ_COLIKE_BOOST = 1.5

		/** Channel weights on the calibrated [0, 1] scale. */
		const val CO_READ_WEIGHT = 1.5
		const val CATALOGUE_REC_WEIGHT = 1.25
		const val TAG_WEIGHT = 1.15
		const val SAME_CREATOR_WEIGHT = 0.55
		const val SAME_PUBLICATION_WEIGHT = 0.12
		const val CROSS_FORMAT_FACTOR = 0.85

		/** Catalogue recommendations considered per answer, strongest first. */
		const val CATALOGUE_REC_NEIGHBOURS = 50

		/** Minimum normalized strength for even a single human-curated recommendation. */
		const val MU_USER_REC_FLOOR = 0.25

		/** Human recommendation weight at which strength saturates at 1.0. */
		const val MU_USER_REC_SATURATION = 20.0
		const val AL_USER_REC_SATURATION = 30.0

		/** Automated MangaUpdates category_recommendations cap at half the strength of user recs. */
		const val CATALOGUE_CATEGORY_REC_SCALE = 0.5
		const val MU_CATEGORY_REC_SATURATION = 30_000.0

		/** Reverse (B recommends A) signal is slightly softer than direct (A recommends B). */
		const val CATALOGUE_REVERSE_REC_SCALE = 0.7

		/** The quality prior moves a score by at most this fraction either way. */
		const val QUALITY_WEIGHT = 0.15

		/** Ratings run 1 to 10: a mean this far from the global one is as far as quality can count. */
		const val RATING_HALF_SPAN = 4.5

		/** Readership adds at most this fraction, reached at [READERSHIP_SATURATION] readers. */
		const val READERSHIP_WEIGHT = 0.1
		const val READERSHIP_SATURATION = 1_000.0

		/** The most an era gap can cost: works decades apart keep four fifths of their score. */
		const val YEAR_FLOOR = 0.8

		/** Years over which an era gap costs about two thirds of what it ever can. */
		const val YEAR_SCALE = 10.0

		/**
		 * Most recently opened works each account contributes to co-reading, so one account adds at
		 * most `200 * 199 / 2` pairs however much it has opened.
		 */
		const val CO_READ_PER_ACCOUNT = 200

		/**
		 * Accounts a pair needs before it is stored. Co-reading is the most personal signal derived
		 * here, so this is well above the two the source list needs and the three a genre needs.
		 */
		const val CO_READ_MIN_READERS = 10

		/** Capped (account, work) rows per pair-counting slice: one slice is one statement. */
		const val CO_READ_ROWS_PER_BATCH = 200_000L

		/** Observations per account bucket when reading them in: one bucket is one statement. */
		const val CO_READ_OBSERVATIONS_PER_BUCKET = 500_000L
		const val CO_READ_MAX_BATCHES = 256

		/** Works per slice when the duplicate sweep tallies title keys: small enough for a statement of milliseconds. */
		const val DEDUPE_WORKS_PER_BATCH = 5_000

		/** Candidate ids loaded per `= ANY(?)` query by the duplicate sweep. */
		const val DEDUPE_CANDIDATE_CHUNK = 1_000

		/** Works per slice when title keys are reindexed. */
		const val REINDEX_WORKS_PER_BATCH = 5_000

		/** Advisory lock id serializing duplicate-sweep run start checks. */
		const val DEDUPE_RUN_LOCK = 0x4B524444L

		/** Half-life on coverage freshness. Slower than the score's seven days: a source keeping a
		 * finished series is still carrying it, it just has nothing new to report. */
		const val COVERAGE_HALF_LIFE_DAYS = 30.0
		/** Stable, application-specific lock id; held only while committing a newly discovered work. */
		const val WORK_CREATION_LOCK = 0x4B52574FL
		/** Joined into every title lookup: a merged work is a redirect, not a candidate. */
		const val ACTIVE_WORK = "JOIN work w ON w.id = t.work_id AND w.merged_into IS NULL"

		/** A merge chain longer than this is a cycle, and following it forever is worse than stopping. */
		const val MAX_MERGE_HOPS = 8

		/** Distinct accounts active on a work in a window before a chart lists it. One is a person. */
		const val CHART_ACCOUNTS_REQUIRED = 2

		/** The quality a chart assumes for a work nobody has rated, on the 1 to 10 rating scale. */
		const val CHART_DEFAULT_QUALITY = 7.0

		const val CHART_EXCLUDED_TYPE = "hentai"

		/** Must stay [io.kotatsuredo.server.routes.Charts.EXCLUDED_GENRES]; a route test pins that they agree. */
		const val CHART_EXCLUDED_GENRES_SQL = "'adult', 'ecchi'"

		/**
		 * Nobody reading a school romance asked for porn, and on real answers nearly half of what came back for
		 * ordinary series was adult. Ecchi is fine for someone already reading ecchi. Needs `target` and `seed`.
		 */
		const val SUITED_TO_SEED = "((SELECT adult FROM seed) OR (" +
			"NOT w.nsfw AND NOT EXISTS (" +
			"SELECT 1 FROM work_genre own WHERE own.work_id = w.id AND own.genre IN ($CHART_EXCLUDED_GENRES_SQL) " +
			"AND own.genre NOT IN (SELECT genre FROM target))))"
	}
}
