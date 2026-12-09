package io.kotatsuredo.server

import io.kotatsuredo.server.catalogue.CatalogueLookup
import io.kotatsuredo.server.catalogue.CatalogueProvider
import io.kotatsuredo.server.catalogue.CatalogueRecommendation
import io.kotatsuredo.server.catalogue.CatalogueRecord
import io.kotatsuredo.server.works.WorkRepository
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Pure-JVM tests for server-side MangaUpdates recommendation scoring and catalogue combination.
 */
class CatalogueRecommendationScoreTest {

	@Test
	fun `zero catalogue recommendation leaves similarity score unchanged`() {
		val without = WorkRepository.computeSimilarityScore(
			genre = 2.4,
			bestGenre = 3.0,
			coReadCosine = 0.4,
			catalogueRec = 0.0,
			bayesian = 8.2,
			globalMean = 7.0,
			readers = 250,
			year = 2021,
			ownYear = 2020,
			passers = 0,
		)
		val defaultArg = WorkRepository.computeSimilarityScore(
			genre = 2.4,
			bestGenre = 3.0,
			coReadCosine = 0.4,
			bayesian = 8.2,
			globalMean = 7.0,
			readers = 250,
			year = 2021,
			ownYear = 2020,
			passers = 0,
		)
		assertEquals(defaultArg, without)
	}

	@Test
	fun `user recommendations outrank category recommendations and outgoing outranks reverse`() {
		val weakUser = WorkRepository.catalogueRecommendationStrength(CatalogueRecommendation.KIND_USER, weight = 1)
		val strongUser = WorkRepository.catalogueRecommendationStrength(CatalogueRecommendation.KIND_USER, weight = 15)
		val maxUser = WorkRepository.catalogueRecommendationStrength(CatalogueRecommendation.KIND_USER, weight = 100)
		val strongCategory = WorkRepository.catalogueRecommendationStrength(CatalogueRecommendation.KIND_CATEGORY, weight = 25_000)
		val reverseStrongUser = WorkRepository.catalogueRecommendationStrength(CatalogueRecommendation.KIND_USER, weight = 15, outgoing = false)

		assertTrue(weakUser >= WorkRepository.MU_USER_REC_FLOOR)
		assertTrue(strongUser > weakUser, "higher user recommendation count must increase strength")
		assertEquals(1.0, maxUser, "strength must saturate at 1.0")
		assertTrue(strongUser > strongCategory, "human-curated user recs must outrank category overlap")
		assertTrue(strongCategory <= WorkRepository.CATALOGUE_CATEGORY_REC_SCALE)
		assertTrue(reverseStrongUser < strongUser && reverseStrongUser > 0.0)
		assertEquals(0.0, WorkRepository.catalogueRecommendationStrength(CatalogueRecommendation.KIND_USER, weight = 0))
	}

	@Test
	fun `catalogue recommendation lifts cross-genre work while staying below strong co-reading`() {
		val genreOnly = WorkRepository.computeSimilarityScore(genre = 2.0, bestGenre = 2.0, coReadCosine = 0.0, catalogueRec = 0.0)
		val withUserRec = WorkRepository.computeSimilarityScore(genre = 0.0, bestGenre = 2.0, coReadCosine = 0.0, catalogueRec = 1.0)
		val withCoRead = WorkRepository.computeSimilarityScore(genre = 0.0, bestGenre = 2.0, coReadCosine = 1.0, catalogueRec = 0.0)

		assertTrue(withUserRec > genreOnly, "strong human recommendation should surface cross-genre work above a plain genre match")
		assertTrue(withCoRead > withUserRec, "real reader co-reading stays the strongest signal")
	}

	@Test
	fun `catalogue lookup combines recommendations across providers keeping highest weight`() = runBlocking {
		val first = object : CatalogueProvider {
			override val name = "mangadex"
			override suspend fun lookup(title: String, year: Int?, contentType: String?) = CatalogueRecord(
				provider = name,
				externalId = "md-1",
				canonicalTitle = "Seed",
				titles = listOf("Seed"),
				year = 2020,
				contentType = "manga",
				nsfw = false,
				externalIds = mapOf("mangadex" to "md-1"),
			)
		}
		val second = object : CatalogueProvider {
			override val name = "mangaupdates"
			override suspend fun lookup(title: String, year: Int?, contentType: String?) = CatalogueRecord(
				provider = name,
				externalId = "1001",
				canonicalTitle = "Seed",
				titles = listOf("Seed"),
				year = 2020,
				contentType = "manga",
				nsfw = false,
				externalIds = mapOf("mangaupdates" to "1001"),
				recommendations = listOf(
					CatalogueRecommendation("mangaupdates", "2002", "Rec A", CatalogueRecommendation.KIND_USER, 4),
					CatalogueRecommendation("mangaupdates", "2002", "Rec A", CatalogueRecommendation.KIND_USER, 9),
					CatalogueRecommendation("mangaupdates", "3003", "Rec B", CatalogueRecommendation.KIND_CATEGORY, 21000),
				),
			)
		}

		val record = CatalogueLookup(listOf(first, second)).lookup("Seed", 2020, "manga")
		assertNotNull(record)
		val byKey = record.recommendations.associateBy { it.targetExternalId to it.kind }
		assertEquals(2, byKey.size)
		assertEquals(9, byKey["2002" to CatalogueRecommendation.KIND_USER]?.weight)
		assertEquals(21000, byKey["3003" to CatalogueRecommendation.KIND_CATEGORY]?.weight)
	}
}
