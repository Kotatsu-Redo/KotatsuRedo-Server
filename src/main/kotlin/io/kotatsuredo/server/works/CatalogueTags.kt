package io.kotatsuredo.server.works

/**
 * Normalizes curated metadata labels (granular tropes/themes, creator names, magazine names)
 * arriving from trusted external catalogues (MangaUpdates, MangaDex, Kitsu, AniList).
 *
 * Unlike [Genres], these values are never accepted from untrusted client fingerprints and never
 * exposed as raw labels to clients; they exist strictly as internal matching keys for similarity.
 */
object CatalogueTags {

	/**
	 * Normalizes a catalogue tag/category (e.g. `"Demon Hunter/s"`, `"Blood and Gore"`, `"Body Horror"`)
	 * onto a compact hyphenated key, dropping noisy meta-tags (adaptations, awards, release decades,
	 * edition formats) that say nothing about story similarity.
	 */
	fun parseTag(raw: String): String? {
		val cleaned = raw.trim()
			.lowercase()
			.replace("/s", "")
			.replace("(s)", "")
			.replace('&', ' ')
			.replace(Regex("[^a-z0-9]+"), " ")
			.trim()
			.replace(Regex("\\s+"), "-")
		if (cleaned.length < MIN_TAG_LENGTH || cleaned.length > MAX_TAG_LENGTH) return null
		if (cleaned in IGNORED_TAGS) return null
		if (DECADE_OR_CENTURY.matches(cleaned)) return null
		if (cleaned.startsWith("adapted-to-") || cleaned.startsWith("based-on-")) return null
		return cleaned
	}

	/**
	 * Produces a stable, order-independent key for a creator's romanized name so `"FUJIMOTO Tatsuki"`
	 * and `"Tatsuki Fujimoto"` collide on the same key across catalogues.
	 */
	fun creatorNameKey(rawName: String): String? {
		val tokens = rawName.trim()
			.lowercase()
			.replace(Regex("[^\\p{L}\\p{N}]+"), " ")
			.trim()
			.split(Regex("\\s+"))
			.filter { it.isNotBlank() }
		if (tokens.isEmpty()) return null
		val canonical = tokens.sorted().joinToString(" ")
		if (canonical.length < 2 || canonical.length > MAX_CREATOR_KEY_LENGTH) return null
		if (canonical in IGNORED_CREATORS) return null
		return "name:$canonical"
	}

	/**
	 * Normalizes a magazine / serialization name so `"Shuukan Shounen Jump"`, `"Shounen Jump (Weekly)"`,
	 * and `"Weekly Shounen Jump"` converge cleanly when possible.
	 */
	fun publicationKey(raw: String): String? {
		val cleaned = raw.trim()
			.lowercase()
			.replace(Regex("\\([^)]*\\)"), " ")
			.replace(Regex("[^\\p{L}\\p{N}]+"), " ")
			.trim()
			.replace(Regex("\\s+"), "-")
		if (cleaned.length < 3 || cleaned.length > MAX_PUBLICATION_KEY_LENGTH) return null
		if (cleaned in IGNORED_PUBLICATIONS) return null
		return PUBLICATION_ALIASES[cleaned] ?: cleaned
	}

	private const val MIN_TAG_LENGTH = 2
	private const val MAX_TAG_LENGTH = 48
	private const val MAX_CREATOR_KEY_LENGTH = 80
	private const val MAX_PUBLICATION_KEY_LENGTH = 64

	private val DECADE_OR_CENTURY = Regex("^(19|20)\\d0s$|^(19|20|21)(st|nd|rd|th)-century$")

	/** Non-story administrative or meta tags that connect unrelated series. */
	private val IGNORED_TAGS = setOf(
		"award-winning",
		"award-winning-work",
		"award-nominated-work",
		"official-colored",
		"full-color",
		"fan-colored",
		"long-strip",
		"web-comic",
		"webtoon",
		"user-created",
		"self-published",
		"doujinshi",
		"compilation",
		"anthology",
		"english-licensed",
		"licensed",
		"completed",
		"ongoing",
		"hiatus",
		"cancelled",
		"axed",
		"short-story",
		"short-stories",
		"part-of-a-series",
		"sequel",
		"prequel",
		"spin-off",
		"side-story",
		"remake",
		"reboot",
		"crossover",
		"promo",
		"promotional",
		"commercial",
		"oneshot",
		"one-shot",
	)

	private val IGNORED_CREATORS = setOf(
		"unknown",
		"various",
		"anonymous",
		"none",
		"n a",
		"staff",
		"anthology",
	)

	private val IGNORED_PUBLICATIONS = setOf(
		"web",
		"pixiv",
		"twitter",
		"webtoon",
		"naver",
		"kakao",
		"kakaopage",
		"ridibooks",
		"lezhin",
		"bomtoon",
		"comico",
		"tapas",
		"tappytoon",
		"bilibili",
		"kuaikan",
		"tencent",
		"unknown",
	)

	private val PUBLICATION_ALIASES = mapOf(
		"shuukan-shounen-jump" to "shounen-jump",
		"weekly-shounen-jump" to "shounen-jump",
		"weekly-shonen-jump" to "shounen-jump",
		"shonen-jump" to "shounen-jump",
		"shounen-jump-plus" to "shounen-jump-plus",
		"shonen-jump-plus" to "shounen-jump-plus",
		"shuukan-shounen-magazine" to "shounen-magazine",
		"weekly-shounen-magazine" to "shounen-magazine",
		"weekly-shonen-magazine" to "shounen-magazine",
		"shuukan-shounen-sunday" to "shounen-sunday",
		"weekly-shounen-sunday" to "shounen-sunday",
		"weekly-shonen-sunday" to "shounen-sunday",
		"shuukan-young-jump" to "young-jump",
		"weekly-young-jump" to "young-jump",
		"shuukan-young-magazine" to "young-magazine",
		"weekly-young-magazine" to "young-magazine",
		"gekkan-afternoon" to "afternoon",
		"monthly-afternoon" to "afternoon",
		"morning" to "morning",
		"big-comic-spirits" to "big-comic-spirits",
		"weekly-big-comic-spirits" to "big-comic-spirits",
	)
}
