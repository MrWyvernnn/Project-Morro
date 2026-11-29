package com.morro.alarm.puzzle.chess

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.util.zip.GZIPInputStream
import kotlin.random.Random

/**
 * Cognitive difficulty level for chess puzzle selection.
 *
 * - [STANDARD]: Excludes Mate-in-2 and samples from the lower half of each family's rating band.
 * - [HARD]: Includes all 6 tactical families and samples from the upper half of each rating band.
 */
enum class CognitiveDifficulty { STANDARD, HARD }

/**
 * Singleton repository that loads and serves verified chess puzzles from 6 bundled
 * gzipped CSV assets (one per [PuzzleFamily]).
 *
 * - [load] reads and validates all 6 assets once; subsequent calls are no-ops.
 * - [pick] selects a puzzle via weighted [PuzzleFamily] sampling, avoiding the last 3 families
 *   and the last 30 puzzle IDs in SharedPreferences.
 * - [pickDeterministic] performs pure side-effect-free selection from explicit exclusion sets.
 * - No [Context] reference is retained after [load] or [pick] returns.
 */
object PuzzleRepository {

    private const val PREFS_NAME = "morro_prefs"
    private const val KEY_LAST_IDS_STANDARD = "last_puzzle_ids_std"
    private const val KEY_LAST_IDS_HARD = "last_puzzle_ids_hard"
    private const val KEY_LAST_FAMILIES_STANDARD = "last_puzzle_families_std"
    private const val KEY_LAST_FAMILIES_HARD = "last_puzzle_families_hard"
    internal const val RECENT_HISTORY_SIZE = 30
    internal const val RECENT_FAMILY_SIZE = 3

    /**
     * Verified hardcoded fallback if assets cannot be loaded.
     * Black plays g8h8, White delivers back-rank mate with e1e8#.
     */
    val FALLBACK = PuzzleRecord(
        puzzleId = "fallback_001",
        fen = "6k1/5ppp/8/8/8/8/5PPP/4R1K1 b - - 0 1",
        moves = "g8h8 e1e8",
        rating = 600,
        themes = "mateIn1 backRankMate short",
        family = PuzzleFamily.MATE_IN_1,
    )

    @Volatile
    private var familyPools: Map<PuzzleFamily, List<PuzzleRecord>>? = null

    private val mutex = Mutex()

    // Test hooks to allow injecting custom asset and prefs loaders in local unit tests.
    internal var assetOpener: ((Context, String) -> InputStream)? = null
    internal var prefsOpener: ((Context, String) -> SharedPreferences)? = null

    private fun safeAppContext(context: Context): Context =
        try { context.applicationContext ?: context } catch (_: Throwable) { context }

    /**
     * Reads and parses all 6 gzipped CSV assets into memory. Safe to call from
     * any coroutine; runs on [Dispatchers.IO]. Subsequent calls are no-ops once loaded.
     *
     * @param context used only for [Context.assets]; not retained.
     */
    suspend fun load(context: Context) {
        val appCtx = safeAppContext(context)
        mutex.withLock {
            if (familyPools != null) return
            val loaded = withContext(Dispatchers.IO) {
                PuzzleFamily.values().associateWith { family ->
                    parseAsset(appCtx, family.assetPath, family)
                }
            }
            familyPools = loaded
        }
    }

    /**
     * Pure deterministic puzzle selection from loaded pools, excluding [excludeIds] and
     * [excludeFamilies]. Never mutates SharedPreferences or any global state.
     */
    fun pickDeterministic(
        difficulty: CognitiveDifficulty,
        seed: Long,
        excludeIds: Set<String> = emptySet(),
        excludeFamilies: Set<PuzzleFamily> = emptySet(),
    ): PuzzleRecord {
        val pools = familyPools
        if (pools == null || pools.values.all { it.isEmpty() }) {
            return ChessEngine.generateTacticalPuzzle(difficulty, seed) ?: FALLBACK
        }

        val rng = Random(seed)

        val eligibleFamilies = PuzzleFamily.values().filter { family ->
            val weight = familyWeight(family, difficulty)
            weight > 0 && !pools[family].isNullOrEmpty()
        }
        if (eligibleFamilies.isEmpty()) {
            val anyPool = pools.values.flatten()
            return if (anyPool.isEmpty()) FALLBACK else anyPool[rng.nextInt(anyPool.size)]
        }

        val nonRecentFamilies = eligibleFamilies.filter { it !in excludeFamilies }
        val familyChoices = nonRecentFamilies.ifEmpty { eligibleFamilies }
        val chosenFamily = pickWeightedFamily(familyChoices, difficulty, rng)

        val rawPool = pools[chosenFamily].orEmpty()
        val banded = filterByDifficultyBand(rawPool, difficulty)
        val effectiveBand = banded.ifEmpty { rawPool }

        val nonRecentIds = if (excludeIds.isEmpty()) {
            effectiveBand
        } else {
            effectiveBand.filter { it.puzzleId !in excludeIds }
        }
        val finalSource = nonRecentIds.ifEmpty {
            // Fall back to full family pool avoiding recent IDs before reusing recent IDs.
            val nonRecentAnyBand = rawPool.filter { it.puzzleId !in excludeIds }
            nonRecentAnyBand.ifEmpty { effectiveBand }
        }
        return finalSource[rng.nextInt(finalSource.size)]
    }

    /**
     * Picks a puzzle for [difficulty] using [seed], avoiding recently served families (last 3)
     * and IDs (last 30) stored in SharedPreferences. Thread-safe and race-free via [mutex].
     */
    suspend fun pick(
        difficulty: CognitiveDifficulty,
        seed: Long,
        context: Context
    ): PuzzleRecord {
        val appCtx = safeAppContext(context)
        load(appCtx)

        return mutex.withLock {
            val pools = familyPools
            val totalCount = pools?.values?.sumOf { it.size } ?: 0
            if (totalCount == 0) return@withLock FALLBACK

            val idKey = historyKey(difficulty)
            val famKey = familyHistoryKey(difficulty)
            val recentIds = getRecentEntries(appCtx, idKey).toSet()
            val recentFamilies = getRecentEntries(appCtx, famKey)
                .mapNotNull { name -> runCatching { PuzzleFamily.valueOf(name) }.getOrNull() }
                .toSet()

            val chosen = pickDeterministic(
                difficulty = difficulty,
                seed = seed,
                excludeIds = recentIds,
                excludeFamilies = recentFamilies,
            )

            val idCap = minOf(RECENT_HISTORY_SIZE, (totalCount - 1).coerceAtLeast(0))
            saveRecentEntry(appCtx, idKey, chosen.puzzleId, idCap)

            val activeFamiliesCount = PuzzleFamily.values().count {
                familyWeight(it, difficulty) > 0 && !pools?.get(it).isNullOrEmpty()
            }
            val famCap = minOf(RECENT_FAMILY_SIZE, (activeFamiliesCount - 1).coerceAtLeast(0))
            saveRecentEntry(appCtx, famKey, chosen.family.name, famCap)

            chosen
        }
    }

    // ── internals ───────────────────────────────────────────────────────

    private fun familyWeight(family: PuzzleFamily, difficulty: CognitiveDifficulty): Int =
        when (difficulty) {
            CognitiveDifficulty.STANDARD -> family.standardWeight
            CognitiveDifficulty.HARD -> family.hardWeight
        }

    private fun pickWeightedFamily(
        candidates: List<PuzzleFamily>,
        difficulty: CognitiveDifficulty,
        rng: Random,
    ): PuzzleFamily {
        val totalWeight = candidates.sumOf { familyWeight(it, difficulty).coerceAtLeast(1) }
        var roll = rng.nextInt(totalWeight)
        for (fam in candidates) {
            roll -= familyWeight(fam, difficulty).coerceAtLeast(1)
            if (roll < 0) return fam
        }
        return candidates.last()
    }

    /**
     * Splits a family's pool by median rating:
     * - [CognitiveDifficulty.STANDARD] keeps the lower half (rating <= median).
     * - [CognitiveDifficulty.HARD] keeps the upper half (rating >= median).
     */
    internal fun filterByDifficultyBand(
        pool: List<PuzzleRecord>,
        difficulty: CognitiveDifficulty,
    ): List<PuzzleRecord> {
        if (pool.size <= 1) return pool
        val sortedRatings = pool.map { it.rating }.sorted()
        val median = sortedRatings[sortedRatings.size / 2]
        return when (difficulty) {
            CognitiveDifficulty.STANDARD -> pool.filter { it.rating <= median }
            CognitiveDifficulty.HARD -> pool.filter { it.rating >= median }
        }
    }

    private fun historyKey(difficulty: CognitiveDifficulty): String = when (difficulty) {
        CognitiveDifficulty.STANDARD -> KEY_LAST_IDS_STANDARD
        CognitiveDifficulty.HARD -> KEY_LAST_IDS_HARD
    }

    private fun familyHistoryKey(difficulty: CognitiveDifficulty): String = when (difficulty) {
        CognitiveDifficulty.STANDARD -> KEY_LAST_FAMILIES_STANDARD
        CognitiveDifficulty.HARD -> KEY_LAST_FAMILIES_HARD
    }

    private fun parseAsset(
        context: Context,
        path: String,
        family: PuzzleFamily? = null,
    ): List<PuzzleRecord> {
        return try {
            val records = mutableListOf<PuzzleRecord>()
            val stream = assetOpener?.invoke(context, path) ?: context.assets.open(path)
            stream.use { raw ->
                GZIPInputStream(raw).use { gzip ->
                    BufferedReader(InputStreamReader(gzip, Charsets.UTF_8)).use { reader ->
                        var first = true
                        reader.forEachLine { line ->
                            if (first) {
                                first = false
                                return@forEachLine // skip header
                            }
                            parseLine(line, explicitFamily = family)?.let { records.add(it) }
                        }
                    }
                }
            }
            records
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /**
     * Parses and validates one CSV line into a [PuzzleRecord], or null if malformed/illegal.
     * Expected columns: PuzzleId,FEN,Moves,Rating,Themes
     */
    internal fun parseLine(
        line: String,
        explicitFamily: PuzzleFamily? = null,
    ): PuzzleRecord? {
        val parts = line.split(",", limit = 5)
        if (parts.size < 5) return null
        val rating = parts[3].trim().toIntOrNull() ?: return null
        val puzzleId = parts[0].trim()
        val fen = parts[1].trim()
        val moves = parts[2].trim()
        val themes = parts[4].trim()

        if (puzzleId.isEmpty() || fen.isEmpty() || moves.isEmpty()) return null

        val board = FenParser.parse(fen).getOrNull() ?: return null
        val moveTokens = moves.split("\\s+".toRegex()).filter { it.isNotBlank() }
        if (moveTokens.size < 2) return null

        val setupMove = ChessMove.fromUci(moveTokens[0]) ?: return null
        if (setupMove !in ChessRules.allLegalMoves(board)) return null
        val afterSetup = board.apply(setupMove)
        val firstUserMove = ChessMove.fromUci(moveTokens[1]) ?: return null
        if (firstUserMove !in ChessRules.allLegalMoves(afterSetup)) return null

        return PuzzleRecord(
            puzzleId = puzzleId,
            fen = fen,
            moves = moves,
            rating = rating,
            themes = themes,
            family = explicitFamily ?: PuzzleFamily.fromThemes(themes),
        )
    }

    // ── SharedPreferences helpers (deduplicated FIFO LRU) ───────────────

    private fun getPrefs(context: Context): SharedPreferences? {
        return try {
            prefsOpener?.invoke(context, PREFS_NAME)
                ?: context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        } catch (_: Throwable) {
            null
        }
    }

    private fun getRecentEntries(context: Context, key: String): List<String> {
        val prefs = getPrefs(context) ?: return emptyList()
        val raw = prefs.getString(key, "") ?: ""
        return raw.split("|").filter { it.isNotBlank() }
    }

    private fun saveRecentEntry(context: Context, key: String, entry: String, maxSize: Int) {
        if (maxSize <= 0) return
        val prefs = getPrefs(context) ?: return
        val raw = prefs.getString(key, "") ?: ""
        val list = raw.split("|").filter { it.isNotBlank() }.toMutableList()
        list.remove(entry)
        list.add(entry)
        while (list.size > maxSize) list.removeAt(0)
        prefs.edit().putString(key, list.joinToString("|")).apply()
    }

    // ── testing helpers ─────────────────────────────────────────────────

    /**
     * Resets cached state and test hooks. **Only for unit tests.**
     */
    internal fun resetForTesting() {
        familyPools = null
        assetOpener = null
        prefsOpener = null
    }

    internal fun getLoadedCounts(): Pair<Int, Int> {
        val pools = familyPools ?: return Pair(0, 0)
        return Pair(
            pools[PuzzleFamily.MATE_IN_1]?.size ?: 0,
            pools[PuzzleFamily.MATE_IN_2]?.size ?: 0,
        )
    }

    internal fun getLoadedCountsByFamily(): Map<PuzzleFamily, Int> {
        val pools = familyPools ?: return emptyMap()
        return PuzzleFamily.values().associateWith { pools[it]?.size ?: 0 }
    }
}
