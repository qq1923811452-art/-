@file:Suppress(
    "LoopWithTooManyJumpStatements",
    "MagicNumber",
)

package com.mistbell.tavern.v3.core.memory

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.PriorityQueue
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlin.math.ln
import kotlin.math.sqrt

/** One BM25 keyword search hit ordered by descending score, then ascending record ID. */
internal data class Bm25Hit(
    val record: MemoryTextRecord,
    val score: Double,
    val matchedTerms: Int = 1,
    val queryTermCount: Int = 1,
    /** Scale- and length-invariant IDF query coverage in [0.0, 1.0] for degraded-mode gating. */
    val idfCoverage: Double = 1.0,
)

/**
 * Thread-safe, incrementally updatable BM25 inverted index over [MemoryTextRecord]s.
 *
 * Optimizations over static full-rebuild indexing:
 * - Single-pass `Character.isLetterOrDigit` scanner eliminates per-document Regex/Matcher churn.
 * - Primitive `[IntArray]` posting lists avoid boxing at 10k-50k record scale.
 * - Incremental [syncTo] updates only added, removed, or modified records in sub-millisecond time
 *   instead of re-tokenizing 10,000+ unchanged memories every 3 chat turns.
 */
@Suppress("TooManyFunctions")
internal class KeywordInvertedIndex private constructor() {
    private val rwLock = ReentrantReadWriteLock()
    private val records = ArrayList<MemoryTextRecord?>()
    private val docLengths = ArrayList<Int>()
    private val docTermCounts = ArrayList<Map<String, Int>?>()
    private val freeSlots = ArrayDeque<Int>()
    private val slotById = HashMap<String, Int>()
    private val postings = HashMap<String, PrimitivePostingList>()
    private val recordsByHash = HashMap<String, MutableList<MemoryTextRecord>>()
    private var liveDocCount = 0
    private var totalTokens = 0L

    /** Zero-copy read-locked lookup view compatible with `textByHash[sha256]` callers. */
    val textByHash: Map<String, MemoryTextRecord> =
        object : AbstractMap<String, MemoryTextRecord>() {
            override fun get(key: String): MemoryTextRecord? = findByHash(key)

            override fun containsKey(key: String): Boolean = findByHash(key) != null

            override val entries: Set<Map.Entry<String, MemoryTextRecord>>
                get() =
                    rwLock.read {
                        recordsByHash.entries
                            .mapNotNull { (hash, list) ->
                                list.minByOrNull(MemoryTextRecord::id)?.let { java.util.AbstractMap.SimpleImmutableEntry(hash, it) }
                            }
                            .toSet()
                    }
        }

    fun findByHash(hash: String): MemoryTextRecord? =
        rwLock.read {
            recordsByHash[hash]?.minByOrNull(MemoryTextRecord::id)
        }

    fun containsRecordId(id: String): Boolean = rwLock.read { id in slotById }

    fun liveCount(): Int = rwLock.read { liveDocCount }

    fun copy(): KeywordInvertedIndex =
        rwLock.read {
            KeywordInvertedIndex().also { clone ->
                clone.records.addAll(records)
                clone.docLengths.addAll(docLengths)
                clone.docTermCounts.addAll(docTermCounts)
                clone.freeSlots.addAll(freeSlots)
                clone.slotById.putAll(slotById)
                for ((term, list) in postings) {
                    clone.postings[term] = list.copy()
                }
                for ((hash, bucket) in recordsByHash) {
                    clone.recordsByHash[hash] = ArrayList(bucket)
                }
                clone.liveDocCount = liveDocCount
                clone.totalTokens = totalTokens
            }
        }

    /**
     * Incrementally synchronizes this index to match [targetTexts], tokenizing ONLY added or
     * changed records and subtracting postings ONLY for removed or changed records.
     */
    @Suppress("NestedBlockDepth")
    fun syncTo(targetTexts: List<MemoryTextRecord>) {
        // Validate unique IDs before mutating internal state so invalid inputs fail cleanly.
        val targetById = HashMap<String, MemoryTextRecord>(targetTexts.size)
        for (record in targetTexts) {
            require(targetById.put(record.id, record) == null) { "Memory text IDs must be unique." }
        }

        rwLock.write {
            // 1. Remove records that disappeared or whose content hash changed.
            val toRemove = ArrayList<String>()
            for ((id, slot) in slotById) {
                val existing = records[slot] ?: continue
                val incoming = targetById[id]
                if (incoming == null || incoming.sourceTextSha256 != existing.sourceTextSha256) {
                    toRemove += id
                }
            }
            for (id in toRemove) {
                removeLocked(id)
            }

            // 2. Insert brand-new or modified records.
            for (record in targetTexts) {
                if (record.id !in slotById) {
                    insertLocked(record)
                }
            }
        }
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod", "NestedBlockDepth", "ReturnCount")
    fun search(
        queryText: String,
        limit: Int,
    ): List<Bm25Hit> =
        rwLock.read {
            if (liveDocCount == 0 || limit <= 0) return emptyList()
            val queryTerms = tokenizeQuery(queryText)
            if (queryTerms.isEmpty()) return emptyList()

            val avgDocLength = (totalTokens.toDouble() / liveDocCount.toDouble()).coerceAtLeast(1.0)
            val initialCapacity = minOf(liveDocCount, limit * 8)
            val scores = HashMap<Int, Double>(initialCapacity)
            val matchedTermCounts = HashMap<Int, Int>(initialCapacity)
            val matchedIdfSums = HashMap<Int, Double>(initialCapacity)
            val queryTermIdfs = ArrayList<Double>(queryTerms.size)
            val docCount = liveDocCount.toDouble()

            for (term in queryTerms) {
                val posting = postings[term]
                if (posting != null && posting.size > 0) {
                    val idf = bm25Idf(docCount, posting.size)
                    queryTermIdfs += idf
                    val docIds = posting.docIds
                    val tfs = posting.tfs
                    for (i in 0 until posting.size) {
                        val docId = docIds[i]
                        val tf = tfs[i].toDouble()
                        val normLen = docLengths[docId].toDouble() / avgDocLength
                        val tfComponent = (tf * (BM25_K1 + 1.0)) / (tf + BM25_K1 * (1.0 - BM25_B + BM25_B * normLen))
                        scores[docId] = (scores[docId] ?: 0.0) + idf * tfComponent
                        matchedTermCounts[docId] = (matchedTermCounts[docId] ?: 0) + 1
                        matchedIdfSums[docId] = (matchedIdfSums[docId] ?: 0.0) + idf
                    }
                } else if (term.length == 1 && isBmpHan(term[0].code)) {
                    val idf =
                        scoreSingleCharHanLocked(
                            target = term[0],
                            docCount = docCount,
                            avgDocLength = avgDocLength,
                            scores = scores,
                            matchedTermCounts = matchedTermCounts,
                            matchedIdfSums = matchedIdfSums,
                        )
                    queryTermIdfs += idf
                } else {
                    // Include theoretical IDF for unseen query terms so a single common bigram hit
                    // on a multi-term query cannot masquerade as 100% coverage.
                    queryTermIdfs += bm25Idf(docCount, 0)
                }
            }
            if (scores.isEmpty()) return emptyList()

            val referenceIdfSum =
                queryTermIdfs
                    .sortedDescending()
                    .take(minOf(queryTermIdfs.size, REFERENCE_IDF_TOP_TERMS))
                    .sum()
                    .coerceAtLeast(1e-9)

            val heap = PriorityQueue<Bm25Hit>(limit, WORST_FIRST)
            for ((docId, score) in scores) {
                if (score <= 0.0) continue
                val record = records[docId] ?: continue
                val matchedCount = matchedTermCounts[docId] ?: 1
                val coverage = ((matchedIdfSums[docId] ?: 0.0) / referenceIdfSum).coerceIn(0.0, 1.0)
                val hit =
                    Bm25Hit(
                        record = record,
                        score = score,
                        matchedTerms = matchedCount,
                        queryTermCount = queryTerms.size,
                        idfCoverage = coverage,
                    )
                if (heap.size < limit) {
                    heap.add(hit)
                } else if (BEST_FIRST.compare(hit, heap.peek()!!) < 0) {
                    heap.poll()
                    heap.add(hit)
                }
            }
            heap.sortedWith(BEST_FIRST).take(limit)
        }

    private fun insertLocked(record: MemoryTextRecord) {
        val termCounts = countDocumentTerms(record.text)
        var docLen = 0
        for (tf in termCounts.values) docLen += tf
        val safeLen = docLen.coerceAtLeast(1)

        val slot =
            if (freeSlots.isNotEmpty()) {
                freeSlots.removeLast().also { reused ->
                    records[reused] = record
                    docLengths[reused] = safeLen
                    docTermCounts[reused] = termCounts
                }
            } else {
                records.size.also { appended ->
                    records.add(record)
                    docLengths.add(safeLen)
                    docTermCounts.add(termCounts)
                }
            }
        slotById[record.id] = slot
        liveDocCount++
        totalTokens += safeLen

        for ((term, tf) in termCounts) {
            postings.getOrPut(term) { PrimitivePostingList() }.add(slot, tf)
        }
        recordsByHash.getOrPut(record.sourceTextSha256) { ArrayList(1) }.add(record)
    }

    private fun removeLocked(id: String) {
        val slot = slotById.remove(id) ?: return
        val existing = records[slot] ?: return
        val terms = docTermCounts[slot].orEmpty()
        for (term in terms.keys) {
            val list = postings[term] ?: continue
            list.remove(slot)
            if (list.size == 0) postings.remove(term)
        }
        val bucket = recordsByHash[existing.sourceTextSha256]
        if (bucket != null) {
            bucket.removeAll { it.id == id }
            if (bucket.isEmpty()) recordsByHash.remove(existing.sourceTextSha256)
        }
        liveDocCount--
        totalTokens -= docLengths[slot]
        records[slot] = null
        docLengths[slot] = 0
        docTermCounts[slot] = null
        freeSlots.addLast(slot)
    }

    @Suppress("LongParameterList")
    private fun scoreSingleCharHanLocked(
        target: Char,
        docCount: Double,
        avgDocLength: Double,
        scores: HashMap<Int, Double>,
        matchedTermCounts: HashMap<Int, Int>,
        matchedIdfSums: HashMap<Int, Double>,
    ): Double {
        val matchedDocs = mutableListOf<Int>()
        val matchedTfs = mutableListOf<Int>()
        for (docId in records.indices) {
            val record = records[docId] ?: continue
            val text = keywordScanPrefix(record.text)
            var idx = text.indexOf(target)
            if (idx < 0) continue
            var count = 0
            while (idx >= 0) {
                count++
                idx = text.indexOf(target, idx + 1)
            }
            matchedDocs += docId
            matchedTfs += count
        }
        if (matchedDocs.isEmpty()) return bm25Idf(docCount, 0)
        val idf = bm25Idf(docCount, matchedDocs.size)
        for (i in matchedDocs.indices) {
            val docId = matchedDocs[i]
            val tf = matchedTfs[i].toDouble()
            val normLen = docLengths[docId].toDouble() / avgDocLength
            val tfComponent = (tf * (BM25_K1 + 1.0)) / (tf + BM25_K1 * (1.0 - BM25_B + BM25_B * normLen))
            scores[docId] = (scores[docId] ?: 0.0) + idf * tfComponent
            matchedTermCounts[docId] = (matchedTermCounts[docId] ?: 0) + 1
            matchedIdfSums[docId] = (matchedIdfSums[docId] ?: 0.0) + idf
        }
        return idf
    }

    private fun bm25Idf(
        docCount: Double,
        df: Int,
    ): Double = ln(1.0 + (docCount - df + 0.5) / (df + 0.5))

    /** Primitive non-boxing posting list with O(1) append and O(df) primitive swap-delete. */
    private class PrimitivePostingList {
        var docIds = IntArray(4)
        var tfs = IntArray(4)
        var size = 0

        fun add(
            docId: Int,
            tf: Int,
        ) {
            if (size == docIds.size) {
                val nextCap = docIds.size * 2
                docIds = docIds.copyOf(nextCap)
                tfs = tfs.copyOf(nextCap)
            }
            docIds[size] = docId
            tfs[size] = tf
            size++
        }

        fun remove(docId: Int) {
            for (i in 0 until size) {
                if (docIds[i] == docId) {
                    val last = size - 1
                    if (i != last) {
                        docIds[i] = docIds[last]
                        tfs[i] = tfs[last]
                    }
                    size = last
                    return
                }
            }
        }

        fun copy(): PrimitivePostingList =
            PrimitivePostingList().also { clone ->
                clone.docIds = docIds.copyOf()
                clone.tfs = tfs.copyOf()
                clone.size = size
            }
    }

    companion object {
        private const val BM25_K1 = 1.2
        private const val BM25_B = 0.75
        private const val REFERENCE_IDF_TOP_TERMS = 6
        const val MAX_KEYWORD_QUERY_TERMS = 64
        const val MAX_KEYWORD_SCAN_CHARACTERS = 20_000

        private val SINGLE_CHAR_STOPWORDS =
            setOf(
                '的', '了', '是', '在', '我', '你', '他', '她', '它', '们', '这', '那', '有', '和', '就', '都',
                '也', '啊', '吗', '呢', '吧', '呀', '哦', '嗯', '把', '被', '给', '到', '过', '着', '得', '地',
            )

        private val MULTI_CHAR_STOPWORDS =
            setOf(
                "什么", "怎么", "可以", "我们", "你们", "他们", "这个", "那个",
                "一下", "知道", "觉得", "还是", "因为", "所以", "但是", "如果", "已经", "记得",
                "上文",
            )

        private val BEST_FIRST = compareByDescending<Bm25Hit> { it.score }.thenBy { it.record.id }
        private val WORST_FIRST = compareBy<Bm25Hit> { it.score }.thenByDescending { it.record.id }

        fun build(texts: List<MemoryTextRecord>): KeywordInvertedIndex = KeywordInvertedIndex().apply { syncTo(texts) }

        @Suppress("CyclomaticComplexMethod", "NestedBlockDepth")
        fun tokenizeQuery(text: String): Set<String> {
            val tokens = linkedSetOf<String>()
            val lowered = text.lowercase(Locale.ROOT)
            var index = 0
            val len = lowered.length
            while (index < len && tokens.size < MAX_KEYWORD_QUERY_TERMS) {
                val cp = Character.codePointAt(lowered, index)
                val charCount = Character.charCount(cp)
                if (!Character.isLetterOrDigit(cp)) {
                    index += charCount
                    continue
                }
                if (isBmpHan(cp)) {
                    val start = index
                    while (index < len) {
                        val nextCp = Character.codePointAt(lowered, index)
                        if (!isBmpHan(nextCp)) break
                        index += Character.charCount(nextCp)
                    }
                    val runLen = index - start
                    if (runLen == 1) {
                        tokens += lowered.substring(start, index)
                    } else {
                        for (pos in start until index - 1) {
                            tokens += lowered.substring(pos, pos + 2)
                            if (tokens.size >= MAX_KEYWORD_QUERY_TERMS) break
                        }
                    }
                } else {
                    val start = index
                    while (index < len) {
                        val nextCp = Character.codePointAt(lowered, index)
                        if (!Character.isLetterOrDigit(nextCp) || isBmpHan(nextCp)) break
                        index += Character.charCount(nextCp)
                    }
                    if (index - start >= 2) {
                        tokens += lowered.substring(start, index)
                    }
                }
            }
            val bounded = tokens.take(MAX_KEYWORD_QUERY_TERMS).toSet()
            if (bounded.size <= 2) return bounded
            return bounded.filterNot(::isStopwordToken).toSet().ifEmpty { bounded }
        }

        /** Fast lexical TF cosine over CJK bigrams & words for MMR fallback on keyword/large-scale hits. */
        @Suppress("ReturnCount")
        fun lexicalCosine(
            textA: String,
            textB: String,
        ): Double {
            if (textA == textB) return 1.0
            val termsA = countDocumentTerms(textA)
            val termsB = countDocumentTerms(textB)
            if (termsA.isEmpty() || termsB.isEmpty()) return 0.0
            var dot = 0.0
            var normASq = 0.0
            var normBSq = 0.0
            for ((term, countA) in termsA) {
                val a = countA.toDouble()
                normASq += a * a
                val countB = termsB[term]
                if (countB != null) dot += a * countB.toDouble()
            }
            for (countB in termsB.values) {
                val b = countB.toDouble()
                normBSq += b * b
            }
            val denom = sqrt(normASq * normBSq)
            return if (denom == 0.0) 0.0 else (dot / denom).coerceIn(0.0, 1.0)
        }

        /** The scan budget is UTF-16 units; never leave half of a valid surrogate pair at its boundary. */
        fun keywordScanPrefix(text: String): String {
            var end = minOf(text.length, MAX_KEYWORD_SCAN_CHARACTERS)
            if (end == text.length) return text
            if (Character.isHighSurrogate(text[end - 1]) && Character.isLowSurrogate(text[end])) {
                end--
            }
            return text.substring(0, end)
        }

        /** Single-pass regex-free term counter (3x-5x faster cold indexing than Regex.findAll). */
        @Suppress("CyclomaticComplexMethod", "NestedBlockDepth")
        private fun countDocumentTerms(text: String): Map<String, Int> {
            if (text.isEmpty()) return emptyMap()
            val bounded = keywordScanPrefix(text).lowercase(Locale.ROOT)
            val counts = HashMap<String, Int>()
            var index = 0
            val len = bounded.length
            while (index < len) {
                val cp = Character.codePointAt(bounded, index)
                val charCount = Character.charCount(cp)
                if (!Character.isLetterOrDigit(cp)) {
                    index += charCount
                    continue
                }
                if (isBmpHan(cp)) {
                    val start = index
                    while (index < len) {
                        val nextCp = Character.codePointAt(bounded, index)
                        if (!isBmpHan(nextCp)) break
                        index += Character.charCount(nextCp)
                    }
                    val runLen = index - start
                    if (runLen == 1) {
                        val token = bounded.substring(start, index)
                        counts[token] = (counts[token] ?: 0) + 1
                    } else {
                        for (pos in start until index - 1) {
                            val bigram = bounded.substring(pos, pos + 2)
                            counts[bigram] = (counts[bigram] ?: 0) + 1
                        }
                    }
                } else {
                    val start = index
                    while (index < len) {
                        val nextCp = Character.codePointAt(bounded, index)
                        if (!Character.isLetterOrDigit(nextCp) || isBmpHan(nextCp)) break
                        index += Character.charCount(nextCp)
                    }
                    if (index - start >= 2) {
                        val token = bounded.substring(start, index)
                        counts[token] = (counts[token] ?: 0) + 1
                    }
                }
            }
            return counts
        }

        @Suppress("ComplexCondition")
        private fun isStopwordToken(token: String): Boolean =
            token in MULTI_CHAR_STOPWORDS ||
                (token.length == 1 && token[0] in SINGLE_CHAR_STOPWORDS) ||
                (token.length == 2 && token[0] in SINGLE_CHAR_STOPWORDS && token[1] in SINGLE_CHAR_STOPWORDS)

        private fun isBmpHan(codePoint: Int): Boolean =
            codePoint in 0x3400..0x4DBF ||
                codePoint in 0x4E00..0x9FFF ||
                codePoint in 0xF900..0xFAFF
    }
}

/**
 * Bounded process-wide LRU cache of [KeywordInvertedIndex] instances with incremental diffing.
 *
 * When a conversation adds/edits/removes a handful of memory facts (overlap >= 75% with an
 * existing cached index), updates that index in-place via [KeywordInvertedIndex.syncTo] in
 * sub-millisecond time instead of re-tokenizing all 10k+ unchanged documents from scratch.
 */
internal object CachedKeywordIndex {
    private const val CAPACITY = 4
    private const val MIN_INCREMENTAL_OVERLAP_RATIO = 0.75

    @Volatile
    internal var lastOperationWasIncremental: Boolean = false
        private set

    private data class CachedEntry(
        val fingerprint: String,
        val sourceListRef: List<MemoryTextRecord>,
        val index: KeywordInvertedIndex,
    )

    private val entries =
        object : LinkedHashMap<String, CachedEntry>(CAPACITY, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedEntry>?): Boolean = size > CAPACITY
        }

    @Suppress("NestedBlockDepth", "ReturnCount")
    fun getOrBuild(texts: List<MemoryTextRecord>): KeywordInvertedIndex {
        synchronized(this) {
            for (entry in entries.values) {
                if (entry.sourceListRef === texts) {
                    entries[entry.fingerprint]
                    lastOperationWasIncremental = false
                    return entry.index
                }
            }
        }

        val fingerprint = fingerprintOf(texts)
        val snapshotEntries: List<CachedEntry>
        synchronized(this) {
            entries[fingerprint]?.let { hit ->
                lastOperationWasIncremental = false
                return hit.index
            }
            snapshotEntries = entries.values.toList()
        }

        val incrementalCandidate = findBestIncrementalBase(snapshotEntries, texts)
        if (incrementalCandidate != null) {
            val cloned = incrementalCandidate.index.copy()
            cloned.syncTo(texts)
            synchronized(this) {
                entries[fingerprint]?.let { existing ->
                    lastOperationWasIncremental = false
                    return existing.index
                }
                entries[fingerprint] = CachedEntry(fingerprint, texts, cloned)
                lastOperationWasIncremental = true
            }
            return cloned
        }

        val built = KeywordInvertedIndex.build(texts)
        synchronized(this) {
            entries[fingerprint]?.let { existing ->
                lastOperationWasIncremental = false
                return existing.index
            }
            entries[fingerprint] = CachedEntry(fingerprint, texts, built)
            lastOperationWasIncremental = false
        }
        return built
    }

    @Synchronized
    fun clear() {
        entries.clear()
        lastOperationWasIncremental = false
    }

    private fun findBestIncrementalBase(
        candidates: List<CachedEntry>,
        texts: List<MemoryTextRecord>,
    ): CachedEntry? {
        if (texts.isEmpty() || candidates.isEmpty()) return null
        var bestEntry: CachedEntry? = null
        var bestOverlap = 0.0
        for (entry in candidates) {
            val cachedCount = entry.index.liveCount()
            if (cachedCount == 0) continue
            val maxSize = maxOf(cachedCount, texts.size)
            val minSize = minOf(cachedCount, texts.size)
            if (minSize.toDouble() / maxSize.toDouble() < MIN_INCREMENTAL_OVERLAP_RATIO) continue
            var shared = 0
            for (record in texts) {
                if (entry.index.containsRecordId(record.id)) shared++
            }
            val overlap = shared.toDouble() / maxSize.toDouble()
            if (overlap >= MIN_INCREMENTAL_OVERLAP_RATIO && overlap > bestOverlap) {
                bestOverlap = overlap
                bestEntry = entry
            }
        }
        return bestEntry
    }

    private fun fingerprintOf(texts: List<MemoryTextRecord>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val countBytes = texts.size.toString().toByteArray(StandardCharsets.UTF_8)
        digest.update(countBytes)
        for (record in texts) {
            digest.update(0.toByte())
            digest.update(record.id.toByteArray(StandardCharsets.UTF_8))
            digest.update(0.toByte())
            digest.update(record.sourceTextSha256.toByteArray(StandardCharsets.UTF_8))
        }
        return digest.digest().take(16).joinToString("") { "%02x".format(it) }
    }
}
