package io.kotatsuredo.server.catalogue

import io.kotatsuredo.server.works.CatalogueTags
import io.kotatsuredo.server.works.TitleNormalizer
import io.kotatsuredo.server.works.WorkCompatibility
import kotlin.math.ln
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("MangaUpdatesCatalogue")

/**
 * MangaUpdates, the fallback catalogue.
 *
 * Second in order rather than first purely because it costs two round trips: the search endpoint does
 * not return associated names, so the alt titles - the only field that really matters for resolution -
 * need a follow-up call per series.
 *
 * Worth the extra call when Kitsu misses, because its long-tail coverage of manhwa, manhua and
 * scanlation-only series is considerably better, and those are exactly the works a manga reader with
 * 1200 sources will be looking at.
 */
class MangaUpdatesCatalogue(
	private val fetcher: HttpFetcher,
	private val baseUrl: String = "https://api.mangaupdates.com/v1",
) : CatalogueProvider {

	override val name = PROVIDER

	private val json = Json { ignoreUnknownKeys = true }

	override suspend fun lookup(title: String, year: Int?, contentType: String?): CatalogueRecord? {
		val searchBody = """{"search":${quote(title)},"perpage":$CANDIDATE_LIMIT}"""
		val searchResponse = fetcher.post("$baseUrl/series/search", searchBody)
			?: throw CatalogueUnavailable(name)

		val seriesId = runCatching { pickSeries(searchResponse, title, year, contentType) }
			.onFailure { log.warn("Failed to parse MangaUpdates search response", it) }
			.getOrNull() ?: return null

		val detail = fetcher.get("$baseUrl/series/$seriesId") ?: throw CatalogueUnavailable(name)
		return runCatching { parseSeries(detail) }
			.onFailure { log.warn("Failed to parse MangaUpdates series {}", seriesId, it) }
			.getOrNull()
	}

	/**
	 * The search endpoint only exposes the primary title, so candidate selection has to work from
	 * that alone. A normalized-key hit is required; a year match is accepted as a weaker fallback.
	 */
	fun pickSeries(body: String, wantedTitle: String, year: Int?, contentType: String? = null): String? {
		val results = json.parseToJsonElement(body).jsonObject["results"]?.jsonArray ?: return null
		val wantedKeys = TitleNormalizer.keys(wantedTitle)

		val all = results.mapNotNull { it.jsonObject["record"]?.jsonObject }
		// Same reason as Kitsu: the novel and the comic share a title, and only one of them is what
		// this source is showing.
		val records = all
			.filter { WorkCompatibility.compatibleContentTypes(it.str("type"), contentType) }
			.ifEmpty { all }
		val exact = records.firstOrNull { record ->
			record.str("title")?.let { TitleNormalizer.keys(it).any { key -> key in wantedKeys } } == true
		}
		val chosen = exact ?: records.firstOrNull { record ->
			year != null && record["year"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() == year
		}
		return chosen?.get("series_id")?.jsonPrimitive?.contentOrNull
	}

	fun parseSeries(body: String): CatalogueRecord? {
		val record = json.parseToJsonElement(body).jsonObject
		val canonical = record.str("title") ?: return null
		val seriesId = record["series_id"]?.jsonPrimitive?.contentOrNull ?: return null

		val titles = buildList {
			add(canonical)
			record["associated"]?.jsonArray?.forEach { entry ->
				entry.jsonObject.str("title")?.takeIf { it.isNotBlank() }?.let(::add)
			}
		}.distinct()

		val relations = record["related_series"]?.jsonArray.orEmpty().mapNotNull { entry ->
			val obj = entry.jsonObject
			val type = obj.str("relation_type")?.let(::mapRelation) ?: return@mapNotNull null
			val targetId = obj["related_series_id"]?.jsonPrimitive?.contentOrNull?.let(::canonicalMangaUpdatesId)
			CatalogueRelation(
				type = type,
				targetTitle = obj.str("related_series_name"),
				targetId = targetId,
				targetProvider = PROVIDER,
			)
		}

		val recommendations = (
			parseRecommendations(record["recommendations"]?.jsonArray, seriesId, CatalogueRecommendation.KIND_USER) +
				parseRecommendations(record["category_recommendations"]?.jsonArray, seriesId, CatalogueRecommendation.KIND_CATEGORY)
			)
			.groupBy { Triple(it.targetProvider, it.targetExternalId, it.kind) }
			.values
			.map { group -> group.maxBy { it.weight } }

		val tags = parseCategories(record["categories"]?.jsonArray)
		val creators = parseCreators(record["authors"]?.jsonArray)
		val publications = record["publications"]?.jsonArray.orEmpty()
			.mapNotNull { it.jsonObject.str("publication_name")?.let(CatalogueTags::publicationKey) }
			.distinct()

		return CatalogueRecord(
			provider = PROVIDER,
			externalId = seriesId,
			canonicalTitle = canonical,
			titles = titles,
			year = record["year"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
				?: record["year"]?.jsonPrimitive?.intOrNull,
			contentType = record.str("type"),
			// MangaUpdates marks adult content through genres rather than a flag.
			nsfw = record["genres"]?.jsonArray.orEmpty().any { genre ->
				genre.jsonObject.str("genre")?.lowercase() in ADULT_GENRES
			},
			externalIds = mapOf(PROVIDER to seriesId),
			relations = relations,
			// Already in the series response, so they cost no extra request. `Mature` is left out:
			// MangaUpdates means violence and dark themes by it, not sexual content - which is why it
			// is not in ADULT_GENRES either - and the vocabulary would otherwise read it as `adult`.
			genres = record["genres"]?.jsonArray.orEmpty()
				.mapNotNull { it.jsonObject.str("genre") }
				.filterNot { it.equals(NON_ADULT_MATURE, ignoreCase = true) },
			recommendations = recommendations,
			tags = tags,
			creators = creators,
			publications = publications,
		)
	}

	private fun parseCategories(entries: kotlinx.serialization.json.JsonArray?): List<CatalogueTag> =
		entries.orEmpty().mapNotNull { element ->
			val obj = element.jsonObject
			val raw = obj.str("category") ?: return@mapNotNull null
			val tag = CatalogueTags.parseTag(raw) ?: return@mapNotNull null
			val plus = obj["votes_plus"]?.jsonPrimitive?.intOrNull ?: 0
			val minus = obj["votes_minus"]?.jsonPrimitive?.intOrNull ?: 0
			val votes = obj["votes"]?.jsonPrimitive?.intOrNull ?: (plus - minus)
			val net = if (plus > 0 || minus > 0) plus - minus else votes
			if (net < MIN_CATEGORY_NET_VOTES) return@mapNotNull null
			// Log-scaled confidence weight in (0, 1.5], saturating smoothly so high-vote tropes beat
			// weakly voted ones without letting one mega-popular series blow out the cosine norm.
			val weight = (ln(1.0 + net) / ln(1.0 + CATEGORY_VOTE_SATURATION)).coerceIn(0.25, 1.5)
			CatalogueTag(tag = tag, weight = weight, origin = PROVIDER)
		}
			.groupBy { it.tag }
			.values
			.map { group -> group.maxBy { it.weight } }
			.sortedByDescending { it.weight }
			.take(MAX_TAGS_PER_SERIES)

	private fun parseCreators(entries: kotlinx.serialization.json.JsonArray?): List<CatalogueCreator> =
		entries.orEmpty().flatMap { element ->
			val obj = element.jsonObject
			val role = obj.str("type")?.lowercase()?.takeIf { it == "author" || it == "artist" } ?: "author"
			buildList {
				obj["author_id"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { id ->
					add(CatalogueCreator("mu:$id", role))
				}
				obj.str("name")?.let(CatalogueTags::creatorNameKey)?.let { nameKey ->
					add(CatalogueCreator(nameKey, role))
				}
			}
		}.distinct()

	private fun parseRecommendations(
		entries: kotlinx.serialization.json.JsonArray?,
		selfSeriesId: String,
		kind: String,
	): List<CatalogueRecommendation> = entries.orEmpty().mapNotNull { element ->
		val obj = element.jsonObject
		val rawId = obj["series_id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
		if (rawId.isEmpty()) return@mapNotNull null
		val targetId = canonicalMangaUpdatesId(rawId)
		if (targetId == selfSeriesId) return@mapNotNull null
		val weight = obj["weight"]?.jsonPrimitive?.intOrNull
			?: obj["weight"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
			?: 1
		if (weight <= 0) return@mapNotNull null
		CatalogueRecommendation(
			targetProvider = PROVIDER,
			targetExternalId = targetId,
			targetTitle = obj.str("series_name"),
			kind = kind,
			weight = weight,
		)
	}

	/**
	 * `Colored` and `Alternate Story` are edition variants, which §2.5 merges rather than splits, so
	 * they are not returned as relations - a relation would record them as separate works.
	 */
	private fun mapRelation(relationType: String): String? = when (relationType.lowercase()) {
		"sequel" -> "sequel"
		"prequel" -> "prequel"
		"side story", "spin-off", "spin off" -> "side_story"
		"alternate version", "adaptation" -> "alternative_version"
		else -> null
	}

	private fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

	private fun quote(value: String): String =
		"\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

	private companion object {
		const val PROVIDER = "mangaupdates"
		const val CANDIDATE_LIMIT = 5
		val ADULT_GENRES = setOf("adult", "hentai", "smut")
		const val NON_ADULT_MATURE = "mature"
		const val MIN_CATEGORY_NET_VOTES = 2
		const val CATEGORY_VOTE_SATURATION = 30.0
		const val MAX_TAGS_PER_SERIES = 60
	}
}
