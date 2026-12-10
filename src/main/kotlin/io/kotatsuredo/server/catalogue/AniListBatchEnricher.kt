package io.kotatsuredo.server.catalogue

import io.kotatsuredo.server.works.CatalogueTags
import io.kotatsuredo.server.works.WorkRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private val log = LoggerFactory.getLogger("AniListBatchEnricher")

/**
 * Optional, non-blocking background enricher that pulls community-upvoted manga recommendations
 * and ranked non-spoiler trope tags from AniList for works that already carry an `anilist` id
 * in `work_external_id`.
 *
 * Batches up to [batchSize] works into a single GraphQL request (`id_in`), staying well below
 * AniList's rate limit. Because it never runs on the request path and AniList is never a
 * dependency, an outage or rate limit simply defers the sweep with zero user-facing impact.
 */
class AniListBatchEnricher(
	private val repository: WorkRepository,
	private val fetcher: HttpFetcher,
	private val endpoint: String = DEFAULT_ENDPOINT,
	private val batchSize: Int = DEFAULT_BATCH_SIZE,
) {

	private val json = Json { ignoreUnknownKeys = true }

	data class Report(
		val checked: Int,
		val recommendationsStored: Int,
		val tagsStored: Int,
		val unavailable: Boolean = false,
	)

	data class MediaSignals(
		val anilistId: Int,
		val recommendations: List<CatalogueRecommendation>,
		val tags: List<CatalogueTag>,
	)

	suspend fun drainOnce(): Report {
		val pending = repository.pendingAniListEnrichments(batchSize)
		if (pending.isEmpty()) return Report(0, 0, 0)

		val idToWorkIds = pending.groupBy({ it.second }, { it.first })
		val requestBody = buildRequestBody(idToWorkIds.keys.toList())
		val responseBody = fetcher.post(endpoint, requestBody, ACCEPT_JSON)
			?: return Report(0, 0, 0, unavailable = true)

		val parsed = runCatching { parseBatch(responseBody) }
			.onFailure { log.warn("Failed to parse AniList batch response", it) }
			.getOrNull() ?: return Report(0, 0, 0, unavailable = true)

		var recsStored = 0
		var tagsStored = 0
		parsed.forEach { (anilistId, signals) ->
			val workIds = idToWorkIds[anilistId].orEmpty()
			workIds.forEach { workId ->
				if (signals.recommendations.isNotEmpty()) {
					runCatching {
						repository.applyCatalogueRecommendations(workId, signals.recommendations)
						recsStored += signals.recommendations.size
					}.onFailure { log.warn("Failed to store AniList recommendations for work {}", workId, it) }
				}
				if (signals.tags.isNotEmpty()) {
					runCatching {
						repository.applyCatalogueTags(workId, signals.tags)
						tagsStored += signals.tags.size
					}.onFailure { log.warn("Failed to store AniList tags for work {}", workId, it) }
				}
			}
		}

		// Mark every requested work checked (including ids AniList no longer lists) so missing ids
		// are not polled in a tight loop.
		repository.markAniListChecked(pending.map { it.first })
		return Report(
			checked = pending.size,
			recommendationsStored = recsStored,
			tagsStored = tagsStored,
		)
	}

	internal fun buildRequestBody(anilistIds: List<Int>): String = buildJsonObject {
		put("query", GRAPHQL_QUERY)
		put(
			"variables",
			buildJsonObject {
				put("ids", JsonArray(anilistIds.map { JsonPrimitive(it) }))
				put("perPage", anilistIds.size)
			},
		)
	}.toString()

	internal fun parseBatch(body: String): Map<Int, MediaSignals> {
		val root = json.parseToJsonElement(body).jsonObject
		val mediaList = root["data"]?.jsonObject?.get("Page")?.jsonObject?.get("media")?.jsonArray
			?: return emptyMap()
		val result = LinkedHashMap<Int, MediaSignals>(mediaList.size)
		mediaList.forEach { element ->
			val media = element as? JsonObject ?: return@forEach
			val id = media["id"]?.jsonPrimitive?.intOrNull ?: return@forEach
			val recs = parseRecommendations(media, id)
			val tags = parseTags(media)
			result[id] = MediaSignals(id, recs, tags)
		}
		return result
	}

	private fun parseRecommendations(media: JsonObject, selfId: Int): List<CatalogueRecommendation> {
		val nodes = media["recommendations"]?.jsonObject?.get("nodes") as? JsonArray ?: return emptyList()
		return nodes.mapNotNull { element ->
			val node = element as? JsonObject ?: return@mapNotNull null
			val rating = node["rating"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
			if (rating <= 0) return@mapNotNull null
			val target = node["mediaRecommendation"] as? JsonObject ?: return@mapNotNull null
			val type = target["type"]?.jsonPrimitive?.contentOrNull
			if (type != null && !type.equals("MANGA", ignoreCase = true)) return@mapNotNull null
			val targetId = target["id"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
			if (targetId == selfId) return@mapNotNull null
			val titleObj = target["title"] as? JsonObject
			val title = titleObj?.get("romaji")?.jsonPrimitive?.contentOrNull
				?: titleObj?.get("english")?.jsonPrimitive?.contentOrNull
			CatalogueRecommendation(
				targetProvider = PROVIDER,
				targetExternalId = targetId.toString(),
				targetTitle = title,
				kind = CatalogueRecommendation.KIND_USER,
				weight = rating,
			)
		}
			.groupBy { it.targetExternalId }
			.values
			.map { group -> group.maxBy { it.weight } }
	}

	private fun parseTags(media: JsonObject): List<CatalogueTag> {
		val tags = media["tags"] as? JsonArray ?: return emptyList()
		return tags.mapNotNull { element ->
			val obj = element as? JsonObject ?: return@mapNotNull null
			if (obj["isMediaSpoiler"]?.jsonPrimitive?.booleanOrNull == true) return@mapNotNull null
			if (obj["isGeneralSpoiler"]?.jsonPrimitive?.booleanOrNull == true) return@mapNotNull null
			if (obj["isAdult"]?.jsonPrimitive?.booleanOrNull == true) return@mapNotNull null
			val rank = obj["rank"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
			if (rank < MIN_TAG_RANK) return@mapNotNull null
			val rawName = obj["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
			val tag = CatalogueTags.parseTag(rawName) ?: return@mapNotNull null
			// Map AniList's 40..100% tag relevance onto (0.4, 1.4] so strong 90%+ tags outweigh weak ones.
			val weight = (rank / 100.0) * 1.4
			CatalogueTag(tag = tag, weight = weight, origin = PROVIDER)
		}
			.groupBy { it.tag }
			.values
			.map { group -> group.maxBy { it.weight } }
			.sortedByDescending { it.weight }
			.take(MAX_TAGS_PER_WORK)
	}

	fun schedule(
		scope: CoroutineScope,
		initialDelay: Duration = INITIAL_DELAY,
		activeGap: Duration = ACTIVE_GAP,
		idleGap: Duration = IDLE_GAP,
		outageGap: Duration = OUTAGE_GAP,
	) = scope.launch(Dispatchers.IO) {
		delay(initialDelay)
		while (isActive) {
			val report = runCatching { drainOnce() }
				.onFailure { log.warn("AniList batch enrichment sweep failed", it) }
				.getOrNull()
			if (report != null && report.checked > 0) {
				log.info(
					"AniList enrichment: checked={} recs={} tags={}",
					report.checked, report.recommendationsStored, report.tagsStored,
				)
			}
			val nextDelay = when {
				report == null || report.unavailable -> outageGap
				report.checked >= batchSize -> activeGap
				else -> idleGap
			}
			delay(nextDelay)
		}
	}

	companion object {
		const val PROVIDER = "anilist"
		const val DEFAULT_ENDPOINT = "https://graphql.anilist.co"
		const val DEFAULT_BATCH_SIZE = 30
		const val MIN_TAG_RANK = 40
		const val MAX_TAGS_PER_WORK = 40

		private val INITIAL_DELAY = 2.minutes
		private val ACTIVE_GAP = 30.seconds
		private val IDLE_GAP = 10.minutes
		private val OUTAGE_GAP = 15.minutes

		private val GRAPHQL_QUERY = """
			query (${'$'}ids: [Int], ${'$'}perPage: Int) {
			  Page(page: 1, perPage: ${'$'}perPage) {
			    media(id_in: ${'$'}ids, type: MANGA) {
			      id
			      tags {
			        name
			        rank
			        isGeneralSpoiler
			        isMediaSpoiler
			        isAdult
			      }
			      recommendations(sort: RATING_DESC, perPage: 25) {
			        nodes {
			          rating
			          mediaRecommendation {
			            id
			            type
			            title { romaji english }
			          }
			        }
			      }
			    }
			  }
			}
		""".trimIndent()
	}
}
