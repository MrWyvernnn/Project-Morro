package com.morro.alarm.puzzle.sudoku

import android.content.Context
import android.content.SharedPreferences
import kotlin.math.abs
import kotlin.random.Random

/**
 * Wake-up calibrated Sudoku tiers.
 *
 * - [EASY]:   4×4 grid, 2×2 boxes, digits 1–4, 6–7 cells removed   (target <= 20s).
 * - [MEDIUM]: 6×6 grid, 2×3 boxes, digits 1–6, 10–12 cells removed (target <= 45s).
 * - [HARD]:   9×9 grid, 3×3 boxes, digits 1–9, 14–18 cells removed (target <= 90s).
 */
enum class SudokuMode(val label: String, val detail: String) {
    EASY("Easy", "4×4 · 6–7 blanks"),
    MEDIUM("Medium", "6×6 · 10–12 blanks"),
    HARD("Hard", "9×9 · 14–18 blanks");

    companion object {
        /** Legacy alias preserved for existing tests targeting 4×4 quick solve. */
        val STANDARD: SudokuMode get() = EASY
    }
}

/**
 * Geometric cell-removal strategies so repeated mornings look structurally distinct.
 */
enum class RemovalPattern {
    ROTATIONAL,
    SCATTERED,
    BANDED,
    DIAGONAL,
    BOXED,
}

/**
 * A generated Sudoku puzzle with its unique solution.
 */
data class SudokuPuzzle(
    val grid: SudokuGrid,
    val solution: SudokuGrid,
    val mode: SudokuMode,
    val seed: Long,
    val pattern: RemovalPattern = RemovalPattern.SCATTERED,
)

/**
 * Deterministic Sudoku generator. Same seed + same mode (+ same pattern) -> identical puzzle.
 * Every puzzle has a unique solution and passes [SudokuSolver.canSolveByNakedAndHiddenSingles].
 */
object SudokuGenerator {

    private const val MAX_GRID_ATTEMPTS = 24
    private const val SHUFFLES_PER_GRID = 4

    /**
     * Generates a puzzle for [mode] deterministically from [seed] and [pattern].
     */
    fun generate(
        seed: Long,
        mode: SudokuMode,
        pattern: RemovalPattern = defaultPatternForSeed(seed),
    ): SudokuPuzzle {
        val rng = Random(seed)
        val params = when (mode) {
            SudokuMode.EASY   -> GridParams(4, 2, 2, minRemove = 6,  maxRemove = 7)
            SudokuMode.MEDIUM -> GridParams(6, 2, 3, minRemove = 10, maxRemove = 12)
            SudokuMode.HARD   -> GridParams(9, 3, 3, minRemove = 14, maxRemove = 18)
        }

        var bestPuzzle: SudokuGrid? = null
        var bestSolution: SudokuGrid? = null
        var bestRemoved = -1

        for (attempt in 0 until MAX_GRID_ATTEMPTS) {
            val solution = generateFullGrid(rng, params.size, params.boxRows, params.boxCols)
            for (shuffleTry in 0 until SHUFFLES_PER_GRID) {
                val targetRemove = if (params.minRemove == params.maxRemove) {
                    params.maxRemove
                } else {
                    rng.nextInt(params.minRemove, params.maxRemove + 1)
                }
                val (candidate, removed) = removeCells(
                    rng = rng,
                    solution = solution,
                    targetRemove = targetRemove,
                    pattern = pattern,
                )
                if (removed >= params.minRemove &&
                    SudokuSolver.countSolutions(candidate, 2) == 1 &&
                    SudokuSolver.canSolveByNakedAndHiddenSingles(candidate)
                ) {
                    return SudokuPuzzle(
                        grid = candidate,
                        solution = solution,
                        mode = mode,
                        seed = seed,
                        pattern = pattern,
                    )
                }
                if (removed > bestRemoved &&
                    SudokuSolver.countSolutions(candidate, 2) == 1 &&
                    SudokuSolver.canSolveByNakedAndHiddenSingles(candidate)
                ) {
                    bestRemoved = removed
                    bestPuzzle = candidate
                    bestSolution = solution
                }
            }
        }

        val fallbackSolution = bestSolution ?: generateFullGrid(rng, params.size, params.boxRows, params.boxCols)
        val fallbackGrid = bestPuzzle ?: removeCells(rng, fallbackSolution, params.minRemove, pattern).first
        return SudokuPuzzle(
            grid = fallbackGrid,
            solution = fallbackSolution,
            mode = mode,
            seed = seed,
            pattern = pattern,
        )
    }

    internal fun defaultPatternForSeed(seed: Long): RemovalPattern {
        val patterns = RemovalPattern.values()
        val idx = ((seed % patterns.size) + patterns.size) % patterns.size
        return patterns[idx.toInt()]
    }

    private data class GridParams(
        val size: Int,
        val boxRows: Int,
        val boxCols: Int,
        val minRemove: Int,
        val maxRemove: Int
    )

    private fun generateFullGrid(
        rng: Random, size: Int, boxRows: Int, boxCols: Int
    ): SudokuGrid {
        val board = Array(size) { IntArray(size) }
        val rowMask = IntArray(size)
        val colMask = IntArray(size)
        val boxMask = IntArray(size)
        val boxesAcross = size / boxCols

        fun fill(pos: Int): Boolean {
            if (pos == size * size) return true
            val r = pos / size
            val c = pos % size
            val b = (r / boxRows) * boxesAcross + (c / boxCols)
            val used = rowMask[r] or colMask[c] or boxMask[b]

            val values = IntArray(size) { it + 1 }
            for (i in size - 1 downTo 1) {
                val j = rng.nextInt(i + 1)
                val tmp = values[i]
                values[i] = values[j]
                values[j] = tmp
            }

            for (v in values) {
                val bit = 1 shl (v - 1)
                if ((used and bit) == 0) {
                    board[r][c] = v
                    rowMask[r] = rowMask[r] or bit
                    colMask[c] = colMask[c] or bit
                    boxMask[b] = boxMask[b] or bit
                    if (fill(pos + 1)) return true
                    board[r][c] = 0
                    rowMask[r] = rowMask[r] xor bit
                    colMask[c] = colMask[c] xor bit
                    boxMask[b] = boxMask[b] xor bit
                }
            }
            return false
        }

        fill(0)
        return SudokuGrid(size, boxRows, boxCols, board)
    }

    private fun removeCells(
        rng: Random,
        solution: SudokuGrid,
        targetRemove: Int,
        pattern: RemovalPattern,
    ): Pair<SudokuGrid, Int> {
        val n = solution.size
        var current = solution
        var removed = 0

        if (pattern == RemovalPattern.ROTATIONAL) {
            val pairs = buildRotationalPairs(n, rng)
            for (pair in pairs) {
                if (removed >= targetRemove) break
                val (r1, c1) = pair.first
                val r2 = pair.second?.first
                val c2 = pair.second?.second

                if (r2 != null && c2 != null && removed + 2 <= targetRemove) {
                    val candidate = current.set(r1, c1, 0).set(r2, c2, 0)
                    if (SudokuSolver.countSolutions(candidate, 2) == 1 &&
                        SudokuSolver.canSolveByNakedAndHiddenSingles(candidate)
                    ) {
                        current = candidate
                        removed += 2
                        continue
                    }
                }
                if (current[r1, c1] != 0) {
                    val cand1 = current.set(r1, c1, 0)
                    if (SudokuSolver.countSolutions(cand1, 2) == 1 &&
                        SudokuSolver.canSolveByNakedAndHiddenSingles(cand1)
                    ) {
                        current = cand1
                        removed++
                    }
                }
            }
            return current to removed
        }

        val positions = orderedPositionsForPattern(
            n = n,
            boxRows = solution.boxRows,
            boxCols = solution.boxCols,
            pattern = pattern,
            rng = rng,
        )

        for ((r, c) in positions) {
            if (removed >= targetRemove) break
            if (current[r, c] == 0) continue

            val candidate = current.set(r, c, 0)
            if (SudokuSolver.countSolutions(candidate, 2) != 1) continue
            // Full simulation guarantees no step-down surprise: if adding this blank breaks
            // naked/hidden-single solvability, we skip it (naturally backing down from 18 to 17/16...).
            if (!SudokuSolver.canSolveByNakedAndHiddenSingles(candidate)) continue

            current = candidate
            removed++
        }

        return current to removed
    }

    private fun buildRotationalPairs(
        n: Int,
        rng: Random,
    ): List<Pair<Pair<Int, Int>, Pair<Int, Int>?>> {
        val pairs = mutableListOf<Pair<Pair<Int, Int>, Pair<Int, Int>?>>()
        val total = n * n
        for (idx in 0 until (total + 1) / 2) {
            val r1 = idx / n
            val c1 = idx % n
            val r2 = n - 1 - r1
            val c2 = n - 1 - c1
            if (r1 == r2 && c1 == c2) {
                pairs.add((r1 to c1) to null)
            } else {
                pairs.add((r1 to c1) to (r2 to c2))
            }
        }
        pairs.shuffle(rng)
        return pairs
    }

    internal fun orderedPositionsForPattern(
        n: Int,
        boxRows: Int,
        boxCols: Int,
        pattern: RemovalPattern,
        rng: Random,
    ): List<Pair<Int, Int>> {
        val all = ArrayList<Pair<Int, Int>>(n * n)
        for (r in 0 until n) for (c in 0 until n) all.add(r to c)

        return when (pattern) {
            RemovalPattern.SCATTERED, RemovalPattern.ROTATIONAL -> {
                all.apply { shuffle(rng) }
            }
            RemovalPattern.BANDED -> {
                val horizontal = rng.nextBoolean()
                if (horizontal) {
                    val bandOrder = (0 until (n / boxRows)).toMutableList().apply { shuffle(rng) }
                    bandOrder.flatMap { band ->
                        val startR = band * boxRows
                        val bandCells = mutableListOf<Pair<Int, Int>>()
                        for (r in startR until startR + boxRows) {
                            for (c in 0 until n) bandCells.add(r to c)
                        }
                        bandCells.apply { shuffle(rng) }
                    }
                } else {
                    val bandOrder = (0 until (n / boxCols)).toMutableList().apply { shuffle(rng) }
                    bandOrder.flatMap { band ->
                        val startC = band * boxCols
                        val bandCells = mutableListOf<Pair<Int, Int>>()
                        for (r in 0 until n) {
                            for (c in startC until startC + boxCols) bandCells.add(r to c)
                        }
                        bandCells.apply { shuffle(rng) }
                    }
                }
            }
            RemovalPattern.DIAGONAL -> {
                val grouped = all.groupBy { (r, c) ->
                    minOf(abs(r - c), abs(r + c - (n - 1)))
                }
                grouped.keys.sorted().flatMap { dist ->
                    grouped.getValue(dist).toMutableList().apply { shuffle(rng) }
                }
            }
            RemovalPattern.BOXED -> {
                val boxesAcross = n / boxCols
                val boxCount = (n / boxRows) * boxesAcross
                val boxOrder = (0 until boxCount).toMutableList().apply { shuffle(rng) }
                boxOrder.flatMap { boxIdx ->
                    val bRow = (boxIdx / boxesAcross) * boxRows
                    val bCol = (boxIdx % boxesAcross) * boxCols
                    val boxCells = mutableListOf<Pair<Int, Int>>()
                    for (r in bRow until bRow + boxRows) {
                        for (c in bCol until bCol + boxCols) boxCells.add(r to c)
                    }
                    boxCells.apply { shuffle(rng) }
                }
            }
        }
    }
}

/**
 * Local SharedPreferences history for Sudoku seed & removal-pattern diversity:
 * avoids repeating any of the last 20 seeds or last 3 removal patterns across rings.
 * No Context or Activity reference is retained.
 */
object SudokuHistoryPrefs {
    private const val PREFS_NAME = "morro_prefs"
    private const val KEY_LAST_SEEDS = "last_sudoku_seeds"
    private const val KEY_LAST_PATTERNS = "last_sudoku_patterns"
    internal const val MAX_SEED_HISTORY = 20
    internal const val MAX_PATTERN_HISTORY = 3

    internal var prefsOpener: ((Context, String) -> SharedPreferences)? = null

    private fun getPrefs(context: Context): SharedPreferences? =
        try {
            prefsOpener?.invoke(context, PREFS_NAME)
                ?: (context.applicationContext ?: context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        } catch (_: Throwable) {
            null
        }

    /**
     * Picks a seed and [RemovalPattern] not present in recent history, records them locally,
     * and returns `(seed, pattern)`.
     */
    fun pickNextSeedAndPattern(
        context: Context,
        candidateSeed: Long = System.currentTimeMillis(),
    ): Pair<Long, RemovalPattern> {
        val prefs = getPrefs(context)
        val recentSeeds = prefs?.getString(KEY_LAST_SEEDS, "")
            ?.split("|")
            ?.mapNotNull { it.toLongOrNull() }
            .orEmpty()
        val recentPatterns = prefs?.getString(KEY_LAST_PATTERNS, "")
            ?.split("|")
            ?.mapNotNull { name -> runCatching { RemovalPattern.valueOf(name) }.getOrNull() }
            .orEmpty()

        val recentSeedSet = recentSeeds.toSet()
        var chosenSeed = candidateSeed
        var salt = 0L
        while (chosenSeed in recentSeedSet && salt < 100L) {
            salt++
            chosenSeed = candidateSeed + salt * 7919L
        }

        val allPatterns = RemovalPattern.values().toList()
        val availablePatterns = allPatterns.filter { it !in recentPatterns }.ifEmpty { allPatterns }
        val rng = Random(chosenSeed)
        val chosenPattern = availablePatterns[rng.nextInt(availablePatterns.size)]

        if (prefs != null) {
            val nextSeeds = (recentSeeds.filter { it != chosenSeed } + chosenSeed).takeLast(MAX_SEED_HISTORY)
            val nextPatterns = (recentPatterns.filter { it != chosenPattern } + chosenPattern).takeLast(MAX_PATTERN_HISTORY)
            prefs.edit()
                .putString(KEY_LAST_SEEDS, nextSeeds.joinToString("|"))
                .putString(KEY_LAST_PATTERNS, nextPatterns.joinToString("|") { it.name })
                .apply()
        }

        return chosenSeed to chosenPattern
    }
}
