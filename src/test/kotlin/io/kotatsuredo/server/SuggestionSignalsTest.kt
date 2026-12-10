package io.kotatsuredo.server

import io.kotatsuredo.server.catalogue.AniListBatchEnricher
import io.kotatsuredo.server.catalogue.CatalogueRecommendation
import io.kotatsuredo.server.catalogue.HttpFetcher
import io.kotatsuredo.server.catalogue.KitsuCatalogue
import io.kotatsuredo.server.catalogue.MangaDexCatalogue
import io.kotatsuredo.server.catalogue.MangaUpdatesCatalogue
import io.kotatsuredo.server.works.CatalogueTags
import io.kotatsuredo.server.works.SimilarWork
import io.kotatsuredo.server.works.WorkRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pure-JVM tests for Stage 1 suggestion signals: tag/creator/publication normalization, real-fixture
 * catalogue extraction, AniList batch GraphQL parsing, calibrated scoring, and diversity de-crowding.
 */
class SuggestionSignalsTest {

	private fun fixture(name: String): String =
		requireNotNull(javaClass.getResourceAsStream("/catalogue/$name.json")) { "missing fixture $name" }
			.bufferedReader().readText()

	private val emptyFetcher = HttpFetcher { _, _, _ -> null }

	@Test
	fun `catalogue tag normalization keeps story tropes and drops noisy meta tags`() {
		assertEquals("demon-hunter", CatalogueTags.parseTag("Demon Hunter/s"))
		assertEquals("blood-and-gore", CatalogueTags.parseTag("Blood and Gore"))
		assertEquals("body-horror", CatalogueTags.parseTag("  Body Horror "))
		assertNull(CatalogueTags.parseTag("Adapted to Anime"))
		assertNull(CatalogueTags.parseTag("Award-Winning Work"))
		assertNull(CatalogueTags.parseTag("1990s"))
		assertNull(CatalogueTags.parseTag("20th Century"))
		assertNull(CatalogueTags.parseTag("Official Colored"))
		assertNull(CatalogueTags.parseTag("a"))
	}

	@Test
	fun `creator and publication keys converge across order and spelling variants`() {
		assertEquals(
			CatalogueTags.creatorNameKey("FUJIMOTO Tatsuki"),
			CatalogueTags.creatorNameKey("Tatsuki Fujimoto"),
		)
		assertNull(CatalogueTags.creatorNameKey("Unknown"))

		assertEquals("shounen-jump", CatalogueTags.publicationKey("Shuukan Shounen Jump"))
		assertEquals("shounen-jump", CatalogueTags.publicationKey("Shounen Jump (Weekly)"))
		assertEquals("shounen-jump", CatalogueTags.publicationKey("Weekly Shonen Jump"))
		assertNull(CatalogueTags.publicationKey("Pixiv"))
	}

	@Test
	fun `mangaupdates fixture yields weighted categories, authors, and publications for free`() {
		val record = MangaUpdatesCatalogue(emptyFetcher).parseSeries(fixture("mangaupdates-series"))
		assertNotNull(record)

		val tagNames = record.tags.map { it.tag }.toSet()
		assertTrue("blood-and-gore" in tagNames, "tags: $tagNames")
		assertTrue("body-horror" in tagNames, "tags: $tagNames")
		assertTrue("demon-hunter" in tagNames, "tags: $tagNames")
		assertFalse("adapted-to-anime" in tagNames, "meta tags must be filtered: $tagNames")
		assertFalse("1990s" in tagNames, "decade tags must be filtered: $tagNames")
		assertFalse("attempted-rape" in tagNames, "low/negative net vote tags must be dropped: $tagNames")

		val creatorKeys = record.creators.map { it.key }.toSet()
		assertTrue("mu:63796996182" in creatorKeys, "creators: $creatorKeys")
		assertTrue("name:fujimoto tatsuki" in creatorKeys, "creators: $creatorKeys")

		assertTrue("shounen-jump" in record.publications, "publications: ${record.publications}")
	}

	@Test
	fun `mangadex and kitsu fixtures yield theme tags, creators, and serialization for free`() {
		val md = MangaDexCatalogue(emptyFetcher)
			.parse(fixture("mangadex-chainsaw-man"), "Chainsaw Man", contentType = "manga")
		assertNotNull(md)
		val mdTags = md.tags.map { it.tag }.toSet()
		assertTrue("demons" in mdTags && "gore" in mdTags && "shounen" in mdTags, "md tags: $mdTags")
		assertTrue(md.creators.any { it.key == "md:f85a5b93-3c87-4c61-9032-07ceacbb9e64" }, "creators: ${md.creators}")

		val kitsu = KitsuCatalogue(emptyFetcher).parse(fixture("kitsu-chainsaw-man"), "Chainsaw Man")
		assertNotNull(kitsu)
		assertEquals(listOf("shounen-jump"), kitsu.publications)
	}

	@Test
	fun `anilist batch parser keeps non-spoiler tags and positive manga recommendations`() {
		val body = """
			{
			  "data": {
			    "Page": {
			      "media": [
			        {
			          "id": 105778,
			          "tags": [
			            {"name": "Urban Fantasy", "rank": 92, "isGeneralSpoiler": false, "isMediaSpoiler": false, "isAdult": false},
			            {"name": "Gore", "rank": 88, "isGeneralSpoiler": false, "isMediaSpoiler": false, "isAdult": false},
			            {"name": "Major Character Death", "rank": 95, "isGeneralSpoiler": false, "isMediaSpoiler": true, "isAdult": false},
			            {"name": "Weak Tag", "rank": 20, "isGeneralSpoiler": false, "isMediaSpoiler": false, "isAdult": false},
			            {"name": "Explicit", "rank": 90, "isGeneralSpoiler": false, "isMediaSpoiler": false, "isAdult": true}
			          ],
			          "recommendations": {
			            "nodes": [
			              {"rating": 42, "mediaRecommendation": {"id": 87170, "type": "MANGA", "title": {"romaji": "Fire Punch"}}},
			              {"rating": 10, "mediaRecommendation": {"id": 105778, "type": "MANGA", "title": {"romaji": "Self"}}},
			              {"rating": 15, "mediaRecommendation": {"id": 99999, "type": "ANIME", "title": {"romaji": "Anime Skip"}}},
			              {"rating": -3, "mediaRecommendation": {"id": 88888, "type": "MANGA", "title": {"romaji": "Downvoted"}}}
			            ]
			          }
			        }
			      ]
			    }
			  }
			}
		""".trimIndent()

		val enricher = AniListBatchEnricher(
			repository = WorkRepository(
				java.lang.reflect.Proxy.newProxyInstance(
					javax.sql.DataSource::class.java.classLoader,
					arrayOf(javax.sql.DataSource::class.java),
				) { _, _, _ -> error("not used") } as javax.sql.DataSource,
			),
			fetcher = emptyFetcher,
		)
		val parsed = enricher.parseBatch(body)[105778]
		assertNotNull(parsed)
		assertEquals(listOf("urban-fantasy", "gore"), parsed.tags.map { it.tag })
		assertEquals(1, parsed.recommendations.size)
		val rec = parsed.recommendations.single()
		assertEquals("anilist", rec.targetProvider)
		assertEquals("87170", rec.targetExternalId)
		assertEquals(CatalogueRecommendation.KIND_USER, rec.kind)
		assertEquals(42, rec.weight)
	}

	@Test
	fun `calibrated scoring reflects tags, creators, publications, and cross-format factor`() {
		val genreOnly = WorkRepository.computeSimilarityScore(genre = 0.8, bestGenre = 1.0, coReadCosine = 0.0)
		val withTags = WorkRepository.computeSimilarityScore(genre = 0.8, bestGenre = 1.0, coReadCosine = 0.0, tagScore = 0.7)
		val withCreator = WorkRepository.computeSimilarityScore(genre = 0.8, bestGenre = 1.0, coReadCosine = 0.0, sameCreator = true)
		val withPub = WorkRepository.computeSimilarityScore(genre = 0.8, bestGenre = 1.0, coReadCosine = 0.0, samePublication = true)
		val crossFormat = WorkRepository.computeSimilarityScore(genre = 0.8, bestGenre = 1.0, coReadCosine = 0.0, crossFormat = true)

		assertTrue(withTags > genreOnly)
		assertTrue(withCreator > withPub && withPub > genreOnly)
		assertEquals(genreOnly * WorkRepository.CROSS_FORMAT_FACTOR, crossFormat, 1e-12)
	}

	@Test
	fun `diversity reranker caps same-creator and related sequels in top slots without dropping them`() {
		val works = (1L..16L).map { id ->
			SimilarWork(
				workId = id,
				title = "Work $id",
				year = 2020,
				contentType = "manga",
				nsfw = false,
				score = 20.0 - id,
				sharedGenres = 2,
			)
		}
		// Works 1..4 are by the same prolific author; works 5..7 are direct franchise sequels.
		val creators = mapOf(
			1L to setOf("name:author a"),
			2L to setOf("name:author a"),
			3L to setOf("name:author a"),
			4L to setOf("name:author a"),
		)
		val related = setOf(5L, 6L, 7L)

		val reranked = WorkRepository.diversifySimilar(works, creators, related, limit = 16)
		val top12 = reranked.take(12).map { it.workId }

		assertEquals(16, reranked.size, "no work should be dropped")
		assertEquals(2, top12.count { it in 1L..4L }, "at most 2 from same author in top 12: $top12")
		assertEquals(2, top12.count { it in 5L..7L }, "at most 2 directly related works in top 12: $top12")
		assertTrue(3L in reranked.drop(12).map { it.workId } && 4L in reranked.drop(12).map { it.workId })
		assertTrue(7L in reranked.drop(12).map { it.workId })
		// Scores are never mutated.
		assertEquals(20.0 - 3L, reranked.first { it.workId == 3L }.score, 1e-12)
	}
}
