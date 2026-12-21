package com.example.domain.model

import android.content.Context
import java.io.File
import java.io.InputStream
import kotlin.math.abs
import kotlin.math.min
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Structured autocomplete suggestion pairing display text with normalized item, brand, and category.
 */
data class CatalogNameSuggestion(
    val displayLabel: String,
    val productName: String,
    val brandName: String = "",
    val category: String = "",
    val isFromHistory: Boolean = false
)

/**
 * Offline, category-aware brand and product autocomplete catalogue tailored for Bangladeshi
 * households and mixed English / Bengali search queries.
 *
 * Backed by the compact `bd_catalog.json` asset and loaded lazily on first query without
 * writing catalogue data into the user's SQLCipher database.
 */
object BrandCatalog {

    private const val ASSET_FILE_NAME = "bd_catalog.json"

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    private data class CatalogEntry(
        val englishLabel: String,
        val bengaliLabel: String? = null,
        val aliases: List<String> = emptyList(),
        val englishProductName: String = englishLabel,
        val bengaliProductName: String? = bengaliLabel,
        val englishBrandName: String = "",
        val bengaliBrandName: String? = null,
        val priorityRank: Int = 1
    )

    private data class IndexedAlias(
        val raw: String,
        val normalized: String
    )

    private data class IndexedEntry(
        val entry: CatalogEntry,
        val normalizedEnglish: String,
        val normalizedBengali: String?,
        val englishWords: List<String>,
        val aliases: List<IndexedAlias>
    )

    private data class ScoredCandidate<T>(
        val item: T,
        val keyLabel: String,
        val matchRank: Int,
        val sourceRank: Int,
        val priorityRank: Int = 1
    )

    private data class LoadedCatalog(
        val brandsByCategory: Map<String, List<IndexedEntry>>,
        val allBrands: List<IndexedEntry>,
        val itemsByCategory: Map<String, List<IndexedEntry>>,
        val rawJsonBytes: Int
    )

    private val loadedCatalog: LoadedCatalog by lazy { parseCatalogAsset() }

    private fun openCatalogStream(): Pair<InputStream, Int> {
        val ctx = appContext
        if (ctx != null) {
            runCatching {
                ctx.assets.open(ASSET_FILE_NAME).use { stream ->
                    val bytes = stream.readBytes()
                    return bytes.inputStream() to bytes.size
                }
            }
        }
        val classLoader = BrandCatalog::class.java.classLoader
        val resStream = classLoader?.getResourceAsStream("assets/$ASSET_FILE_NAME")
            ?: classLoader?.getResourceAsStream(ASSET_FILE_NAME)
        if (resStream != null) {
            resStream.use { stream ->
                val bytes = stream.readBytes()
                return bytes.inputStream() to bytes.size
            }
        }
        val candidates = listOf(
            File("src/main/assets/$ASSET_FILE_NAME"),
            File("app/src/main/assets/$ASSET_FILE_NAME")
        )
        val localFile = candidates.firstOrNull { it.isFile }
            ?: throw IllegalStateException("Bundled catalogue asset '$ASSET_FILE_NAME' could not be located.")
        val bytes = localFile.readBytes()
        return bytes.inputStream() to bytes.size
    }

    private fun parseCatalogAsset(): LoadedCatalog {
        val (stream, byteCount) = openCatalogStream()
        val rawText = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        val root = Json.parseToJsonElement(rawText).jsonObject
        val categoriesObj = root["c"]?.jsonObject ?: JsonObject(emptyMap())

        val brandsByCategory = LinkedHashMap<String, List<IndexedEntry>>(categoriesObj.size)
        val allBrands = ArrayList<IndexedEntry>(320)
        val itemsByCategory = LinkedHashMap<String, List<IndexedEntry>>(categoriesObj.size)

        for ((categoryName, catElement) in categoriesObj) {
            val catObj = catElement.jsonObject
            val rawBrands = catObj["b"]?.jsonArray ?: JsonArray(emptyList())
            val brandEntries = ArrayList<CatalogEntry>(rawBrands.size)
            val indexedCategoryBrands = ArrayList<IndexedEntry>(rawBrands.size)

            fun parseAliases(element: JsonElement?): List<String> = when (element) {
                is JsonArray -> element.mapNotNull { (it as? JsonPrimitive)?.content }
                is JsonPrimitive -> listOf(element.content)
                else -> emptyList()
            }

            for (brandEl in rawBrands) {
                val arr = brandEl.jsonArray
                val en = arr[0].jsonPrimitive.content
                val bn = arr.getOrNull(1)?.jsonPrimitive?.content
                val aliases = parseAliases(arr.getOrNull(2))
                val entry = CatalogEntry(
                    englishLabel = en,
                    bengaliLabel = bn,
                    aliases = aliases,
                    englishProductName = en,
                    bengaliProductName = bn
                )
                brandEntries += entry
                val indexed = indexEntry(entry)
                indexedCategoryBrands += indexed
                allBrands += indexed
            }
            brandsByCategory[categoryName] = indexedCategoryBrands

            val rawItems = catObj["p"]?.jsonArray ?: JsonArray(emptyList())
            val indexedCategoryItems = ArrayList<IndexedEntry>(rawItems.size)
            for (itemEl in rawItems) {
                val arr = itemEl.jsonArray
                val brandIdx = arr[0].jsonPrimitive.int
                val prodEn = arr[1].jsonPrimitive.content
                val prodBn = arr.getOrNull(2)?.jsonPrimitive?.content
                val aliases = parseAliases(arr.getOrNull(3))
                val labelEnOverride = (arr.getOrNull(4) as? JsonPrimitive)?.takeIf { it.isString }?.content
                val labelBnOverride = (arr.getOrNull(5) as? JsonPrimitive)?.takeIf { it.isString }?.content
                val priorityRank = if ((arr.getOrNull(6) as? JsonPrimitive)?.content?.toIntOrNull() == 1) 0 else 1

                val brand = if (brandIdx in brandEntries.indices) brandEntries[brandIdx] else null
                val englishLabel = labelEnOverride ?: if (brand != null) {
                    "${brand.englishLabel} $prodEn"
                } else {
                    prodEn
                }
                val bengaliLabel = labelBnOverride ?: if (brand != null && !brand.bengaliLabel.isNullOrBlank() && !prodBn.isNullOrBlank()) {
                    "${brand.bengaliLabel} $prodBn"
                } else {
                    prodBn
                }
                val entry = CatalogEntry(
                    englishLabel = englishLabel,
                    bengaliLabel = bengaliLabel,
                    aliases = aliases,
                    englishProductName = prodEn,
                    bengaliProductName = prodBn,
                    englishBrandName = brand?.englishLabel.orEmpty(),
                    bengaliBrandName = brand?.bengaliLabel,
                    priorityRank = priorityRank
                )
                indexedCategoryItems += indexEntry(entry)
            }
            itemsByCategory[categoryName] = indexedCategoryItems
        }

        return LoadedCatalog(
            brandsByCategory = brandsByCategory,
            allBrands = allBrands,
            itemsByCategory = itemsByCategory,
            rawJsonBytes = byteCount
        )
    }

    private fun <T> candidateComparator(): Comparator<ScoredCandidate<T>> = compareBy(
        { it.matchRank },
        { it.sourceRank },
        { it.priorityRank },
        { it.keyLabel.length },
        { it.keyLabel.lowercase() }
    )

    fun getBrandSuggestions(
        category: String,
        query: String,
        previousBrands: List<String> = emptyList(),
        limit: Int = 8
    ): List<String> {
        val trimmed = query.trim()
        if (trimmed.isEmpty() || limit <= 0) return emptyList()

        val catalog = loadedCatalog
        val preferBengali = containsBengaliScript(trimmed)
        val normalizedQuery = normalizeSearchToken(trimmed)
        val candidatesByKey = LinkedHashMap<String, ScoredCandidate<String>>()

        for (raw in previousBrands) {
            val clean = raw.trim()
            if (clean.isEmpty()) continue
            val rank = scoreDynamicString(clean, trimmed, normalizedQuery) ?: continue
            recordCandidate(candidatesByKey, clean, clean, rank, sourceRank = 0)
        }

        val categoryEntries = catalog.brandsByCategory[category] ?: catalog.allBrands
        for (indexed in categoryEntries) {
            val rank = scoreIndexedEntry(indexed, trimmed, normalizedQuery) ?: continue
            val label = if (preferBengali) indexed.entry.bengaliLabel ?: indexed.entry.englishLabel else indexed.entry.englishLabel
            recordCandidate(candidatesByKey, label, label, rank, sourceRank = 1)
        }

        return candidatesByKey.values
            .sortedWith(candidateComparator())
            .take(limit)
            .map { it.item }
    }

    fun getNameSuggestions(
        query: String,
        previousNames: List<String> = emptyList(),
        category: String = "",
        limit: Int = 8
    ): List<String> =
        getStructuredNameSuggestions(
            query = query,
            previousNames = previousNames,
            category = category,
            limit = limit
        ).map { it.displayLabel }

    fun getStructuredNameSuggestions(
        query: String,
        previousNames: List<String> = emptyList(),
        category: String = "",
        limit: Int = 8
    ): List<CatalogNameSuggestion> {
        val trimmed = query.trim()
        if (trimmed.isEmpty() || limit <= 0) return emptyList()

        val catalog = loadedCatalog
        val preferBengali = containsBengaliScript(trimmed)
        val normalizedQuery = normalizeSearchToken(trimmed)
        val candidatesByKey = LinkedHashMap<String, ScoredCandidate<CatalogNameSuggestion>>()

        for (raw in previousNames) {
            val clean = raw.trim()
            if (clean.isEmpty()) continue
            val rank = scoreDynamicString(clean, trimmed, normalizedQuery) ?: continue
            val suggestion = CatalogNameSuggestion(
                displayLabel = clean,
                productName = clean,
                isFromHistory = true
            )
            recordCandidate(candidatesByKey, suggestion, clean, rank, sourceRank = 0)
        }

        fun recordCatalogEntry(indexed: IndexedEntry, entryCategory: String, sourceRank: Int) {
            val rank = scoreIndexedEntry(indexed, trimmed, normalizedQuery) ?: return
            val entry = indexed.entry
            val displayLabel = if (preferBengali) entry.bengaliLabel ?: entry.englishLabel else entry.englishLabel
            val productName = if (preferBengali) entry.bengaliProductName ?: displayLabel else entry.englishProductName
            val brandName = if (preferBengali) {
                entry.bengaliBrandName ?: entry.englishBrandName
            } else {
                entry.englishBrandName
            }
            val suggestion = CatalogNameSuggestion(
                displayLabel = displayLabel,
                productName = productName,
                brandName = brandName,
                category = entryCategory,
                isFromHistory = false
            )
            recordCandidate(candidatesByKey, suggestion, displayLabel, rank, sourceRank = sourceRank, priorityRank = entry.priorityRank)
        }

        if (category.isNotBlank()) {
            for (indexed in catalog.itemsByCategory[category].orEmpty()) {
                recordCatalogEntry(indexed, category, sourceRank = 1)
            }
        }

        val remainingRank = if (category.isNotBlank()) 2 else 1
        for ((catKey, entries) in catalog.itemsByCategory) {
            if (catKey == category) continue
            for (indexed in entries) {
                recordCatalogEntry(indexed, catKey, sourceRank = remainingRank)
            }
        }

        return candidatesByKey.values
            .sortedWith(candidateComparator())
            .take(limit)
            .map { it.item }
    }

    /** Returns total curated catalog entries by category for diagnostics and unit validation. */
    internal fun categorySuggestionCounts(): Map<String, Pair<Int, Int>> {
        val catalog = loadedCatalog
        return AssetCategories.PRESETS.associateWith { category ->
            (catalog.brandsByCategory[category]?.size ?: 0) to (catalog.itemsByCategory[category]?.size ?: 0)
        }
    }

    internal fun rawCatalogAssetBytes(): Int = loadedCatalog.rawJsonBytes

    private fun indexEntry(entry: CatalogEntry): IndexedEntry {
        val words = entry.englishLabel.lowercase()
            .split(' ', '-', '/', '(', ')')
            .map(::normalizeSearchToken)
            .filter { it.length >= 4 }
        return IndexedEntry(
            entry = entry,
            normalizedEnglish = normalizeSearchToken(entry.englishLabel),
            normalizedBengali = entry.bengaliLabel?.let(::normalizeSearchToken),
            englishWords = words,
            aliases = entry.aliases.map { alias ->
                IndexedAlias(raw = alias, normalized = normalizeSearchToken(alias))
            }
        )
    }

    private fun <T> recordCandidate(
        map: MutableMap<String, ScoredCandidate<T>>,
        item: T,
        label: String,
        matchRank: Int,
        sourceRank: Int,
        priorityRank: Int = 1
    ) {
        val key = label.trim().lowercase()
        val existing = map[key]
        if (existing == null ||
            matchRank < existing.matchRank ||
            (matchRank == existing.matchRank && sourceRank < existing.sourceRank) ||
            (matchRank == existing.matchRank && sourceRank == existing.sourceRank && priorityRank < existing.priorityRank)
        ) {
            map[key] = ScoredCandidate(item, label, matchRank, sourceRank, priorityRank)
        }
    }

    private fun scoreIndexedEntry(indexed: IndexedEntry, rawQuery: String, normalizedQuery: String): Int? {
        val englishRank = scorePrecomputedString(
            rawCandidate = indexed.entry.englishLabel,
            normalizedCandidate = indexed.normalizedEnglish,
            words = indexed.englishWords,
            rawQuery = rawQuery,
            normalizedQuery = normalizedQuery
        )
        val bengaliRank = indexed.entry.bengaliLabel?.let { bnLabel ->
            scorePrecomputedString(
                rawCandidate = bnLabel,
                normalizedCandidate = indexed.normalizedBengali.orEmpty(),
                words = emptyList(),
                rawQuery = rawQuery,
                normalizedQuery = normalizedQuery
            )
        }
        val primaryScore = minNonNull(englishRank, bengaliRank)
        if (primaryScore != null && primaryScore <= 2) return primaryScore

        val aliasMatched = indexed.aliases.any { alias ->
            alias.raw.contains(rawQuery, ignoreCase = true) ||
                (normalizedQuery.isNotEmpty() && alias.normalized.contains(normalizedQuery))
        }
        val aliasScore = if (aliasMatched) 3 else null
        return minNonNull(primaryScore, aliasScore)
    }

    private fun scoreDynamicString(candidate: String, rawQuery: String, normalizedQuery: String): Int? {
        val normalizedCandidate = if (normalizedQuery.length >= 2) normalizeSearchToken(candidate) else ""
        val words = if (normalizedQuery.length >= 4 && !containsBengaliScript(rawQuery)) {
            candidate.lowercase().split(' ', '-', '/', '(', ')')
                .map(::normalizeSearchToken)
                .filter { it.length >= 4 }
        } else {
            emptyList()
        }
        return scorePrecomputedString(candidate, normalizedCandidate, words, rawQuery, normalizedQuery)
    }

    private fun scorePrecomputedString(
        rawCandidate: String,
        normalizedCandidate: String,
        words: List<String>,
        rawQuery: String,
        normalizedQuery: String
    ): Int? {
        if (rawCandidate.equals(rawQuery, ignoreCase = true)) return 0
        if (rawCandidate.startsWith(rawQuery, ignoreCase = true)) return 1
        if (rawCandidate.contains(rawQuery, ignoreCase = true)) return 2

        if (normalizedQuery.length >= 2) {
            if (normalizedCandidate == normalizedQuery) return 0
            if (normalizedCandidate.startsWith(normalizedQuery)) return 1
            if (normalizedCandidate.contains(normalizedQuery)) return 2
        }

        if (normalizedQuery.length < 4 || words.isEmpty() || containsBengaliScript(rawQuery)) return null
        val maxEdits = if (normalizedQuery.length >= 7) 2 else 1
        for (word in words) {
            if (abs(word.length - normalizedQuery.length) > maxEdits) continue
            if (boundedLevenshtein(word, normalizedQuery, maxEdits) <= maxEdits) {
                return 4
            }
        }
        return null
    }

    private fun minNonNull(a: Int?, b: Int?): Int? = when {
        a == null -> b
        b == null -> a
        else -> min(a, b)
    }

    private fun boundedLevenshtein(a: String, b: String, maxDistance: Int): Int {
        val m = a.length
        val n = b.length
        if (abs(m - n) > maxDistance) return maxDistance + 1
        var prev = IntArray(n + 1) { it }
        var curr = IntArray(n + 1)
        for (i in 1..m) {
            curr[0] = i
            var rowMin = curr[0]
            val ai = a[i - 1]
            for (j in 1..n) {
                val cost = if (ai == b[j - 1]) 0 else 1
                curr[j] = min(min(prev[j] + 1, curr[j - 1] + 1), prev[j - 1] + cost)
                if (curr[j] < rowMin) rowMin = curr[j]
            }
            if (rowMin > maxDistance) return maxDistance + 1
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[n]
    }

    private fun normalizeSearchToken(text: String): String = buildString(text.length) {
        for (ch in text.lowercase()) {
            when {
                ch.isLetterOrDigit() -> append(ch)
                ch in '\u0980'..'\u09FF' -> append(ch)
            }
        }
    }

    private fun containsBengaliScript(text: String): Boolean =
        text.any { it in '\u0980'..'\u09FF' }
}
