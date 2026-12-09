package io.kotatsuredo.server.works

/**
 * A fixed-size, primitive-only tally of normalized title keys, used by the duplicate sweep to find out
 * which works could possibly be merged without keeping a string, a set or an object per work.
 *
 * A key is stored as a 64-bit hash and tallied in two slots of a counting table (two hash functions, as
 * in a counting Bloom filter), four bits per slot: two bits count works that call the key their
 * canonical title, two bits count works that only hold it as a trusted catalogue title. Both counters
 * saturate. The table is a plain `LongArray` whose size depends on the number of titles expected, so
 * the memory the tally needs is known before the first row is read.
 *
 * Collisions between different keys can only make a slot's counters too high, never too low, and a key's
 * estimate is the smaller of its two slots. So [isLive] can say "yes" for a key that is not shared (the
 * sweep then loads a few works it did not need to) but can never say "no" for a key that is. That one-sided
 * error is the whole reason this is safe to use in front of an exact planner.
 */
internal class KeyCensus(slotBits: Int) {

	private val mask = (1L shl slotBits) - 1
	private val cells = LongArray(1 shl (slotBits - 4))

	/** One work's key hashes, each hash once, so a work holding a key twice still counts once. */
	class WorkKeys(
		/** Keys of the canonical title; empty when the title is only a tag, as [DuplicateFinder] treats it. */
		val canonical: LongArray,
		/** Keys of trusted titles that are not already among the canonical ones. */
		val trustedOnly: LongArray,
	)

	fun add(keys: WorkKeys) {
		keys.canonical.forEach { increment(it, CANONICAL_SHIFT) }
		keys.trustedOnly.forEach { increment(it, TRUSTED_SHIFT) }
	}

	/**
	 * Whether [DuplicateFinder] could act on this key: two works name it as their canonical title, or one
	 * names it as its canonical title and a different work holds it as a trusted title. Anything else -
	 * a key one work holds, or that several works hold only as catalogue alternatives - is never used.
	 */
	fun isLive(hash: Long): Boolean {
		val canonical = minOf(read(slotA(hash), CANONICAL_SHIFT), read(slotB(hash), CANONICAL_SHIFT))
		if (canonical >= 2) return true
		val trusted = minOf(read(slotA(hash), TRUSTED_SHIFT), read(slotB(hash), TRUSTED_SHIFT))
		return canonical >= 1 && trusted >= 1
	}

	fun isCandidate(keys: WorkKeys): Boolean = keys.canonical.any(::isLive) || keys.trustedOnly.any(::isLive)

	/**
	 * Whether this work participates in [bucket] of a [buckets]-way key-hash partition: it holds at least
	 * one live key (canonical or trusted) whose hash maps to [bucket].
	 */
	fun isCandidateInBucket(keys: WorkKeys, bucket: Int, buckets: Int): Boolean {
		for (h in keys.canonical) if (isLive(h) && bucketOf(h, buckets) == bucket) return true
		for (h in keys.trustedOnly) if (isLive(h) && bucketOf(h, buckets) == bucket) return true
		return false
	}

	/**
	 * Whether every live canonical key of this work maps to [bucket]. Used when partitioning to keep
	 * the single-claimant trusted-title check exact: a work with live canonical keys split across two
	 * buckets is skipped for trusted-title matching in individual buckets so it can never appear to have
	 * a single claimant when a second claimant lives in another bucket.
	 */
	fun allLiveCanonicalInBucket(keys: WorkKeys, bucket: Int, buckets: Int): Boolean {
		var sawLive = false
		for (h in keys.canonical) {
			if (!isLive(h)) continue
			sawLive = true
			if (bucketOf(h, buckets) != bucket) return false
		}
		return sawLive
	}

	private fun slotA(hash: Long) = (hash and mask).toInt()

	private fun slotB(hash: Long) = ((hash ushr 32) and mask).toInt()

	private fun read(slot: Int, shift: Int): Int = ((cells[slot ushr 4] ushr ((slot and 15) * 4 + shift)) and 3L).toInt()

	private fun increment(hash: Long, shift: Int) {
		bump(slotA(hash), shift)
		val b = slotB(hash)
		if (b != slotA(hash)) bump(b, shift)
	}

	private fun bump(slot: Int, shift: Int) {
		val position = (slot and 15) * 4 + shift
		val word = cells[slot ushr 4]
		if (((word ushr position) and 3L) < 3L) cells[slot ushr 4] = word + (1L shl position)
	}

	companion object {
		private const val CANONICAL_SHIFT = 0
		private const val TRUSTED_SHIFT = 2

		/** Sixteen slots per key keeps the share of unshared keys that look shared well under one in a hundred. */
		private const val SLOTS_PER_KEY = 16
		private const val MIN_SLOT_BITS = 16
		private const val MAX_SLOT_BITS = 27

		fun forExpectedKeys(expected: Long): KeyCensus {
			val wanted = (expected.coerceAtLeast(1) * SLOTS_PER_KEY).coerceAtMost(1L shl MAX_SLOT_BITS)
			val bits = (64 - java.lang.Long.numberOfLeadingZeros(wanted - 1)).coerceIn(MIN_SLOT_BITS, MAX_SLOT_BITS)
			return KeyCensus(bits)
		}

		/**
		 * The hashes of the keys a work holds. [trusted] are the raw titles at trusted weight. A canonical
		 * title that is only a tag names no work, so it contributes no canonical keys.
		 */
		fun keysOf(canonicalTitle: String, trusted: List<String>): WorkKeys {
			val canonical = if (DuplicateFinder.isTagOnly(canonicalTitle)) emptySet() else TitleNormalizer.keys(canonicalTitle)
			val canonicalHashes = distinct(canonical.map(::hash64))
			val trustedHashes = distinct(trusted.flatMap { TitleNormalizer.keys(it) }.map(::hash64))
			return WorkKeys(canonicalHashes, trustedHashes.filter { hash -> canonicalHashes.none { it == hash } }.toLongArray())
		}

		/** Deterministic, non-negative bucket index in `0 until buckets` for a 64-bit key hash. */
		fun bucketOf(hash: Long, buckets: Int): Int {
			if (buckets <= 1) return 0
			return java.lang.Long.remainderUnsigned(hash, buckets.toLong()).toInt()
		}

		private fun distinct(hashes: List<Long>): LongArray = hashes.toLongArray().also { it.sort() }.let { sorted ->
			val unique = LongArray(sorted.size)
			var count = 0
			for (hash in sorted) if (count == 0 || unique[count - 1] != hash) unique[count++] = hash
			unique.copyOf(count)
		}

		/** FNV-1a over the characters, then the murmur3 finalizer so that every output bit depends on every input bit. */
		fun hash64(key: String): Long {
			var h = -0x340d631b7bdddcdbL // FNV offset basis
			for (c in key) h = (h xor c.code.toLong()) * 0x100000001b3L
			h = h xor (h ushr 33)
			h *= -0xae502812aa7333L
			h = h xor (h ushr 33)
			h *= -0x3b314601e57a13adL
			return h xor (h ushr 33)
		}
	}
}
