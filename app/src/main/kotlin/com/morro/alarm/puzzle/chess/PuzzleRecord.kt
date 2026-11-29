package com.morro.alarm.puzzle.chess

/**
 * The six tactical puzzle families bundled with Morro.
 *
 * Weighted sampling avoids repeating any of the last 3 families or last 30 puzzle IDs.
 * Standard difficulty excludes [MATE_IN_2] and uses the lower half of each family's rating band;
 * Hard difficulty includes all 6 families in the upper half of each rating band.
 */
enum class PuzzleFamily(
    val assetPath: String,
    val label: String,
    val helperHint: String,
    val primaryThemeTag: String,
    val standardWeight: Int,
    val hardWeight: Int,
    val isMateFamily: Boolean,
) {
    MATE_IN_1(
        assetPath = "puzzles/mate_in_1.csv.gz",
        label = "Mate in 1",
        helperHint = "Mate in 1 · Any delivering checkmate passes",
        primaryThemeTag = "mateIn1",
        standardWeight = 30,
        hardWeight = 12,
        isMateFamily = true,
    ),
    MATE_IN_2(
        assetPath = "puzzles/mate_in_2.csv.gz",
        label = "Mate in 2",
        helperHint = "Mate in 2 · Find the exact winning line",
        primaryThemeTag = "mateIn2",
        standardWeight = 0, // Excluded from Standard difficulty
        hardWeight = 28,
        isMateFamily = true,
    ),
    WIN_MATERIAL(
        assetPath = "puzzles/win_material.csv.gz",
        label = "Win material",
        helperHint = "Tactic · Find the move that wins decisively",
        primaryThemeTag = "winMaterial",
        standardWeight = 25,
        hardWeight = 20,
        isMateFamily = false,
    ),
    BACK_RANK(
        assetPath = "puzzles/back_rank.csv.gz",
        label = "Back rank",
        helperHint = "Back rank · Exploit the trapped king",
        primaryThemeTag = "backRankMate",
        standardWeight = 20,
        hardWeight = 14,
        isMateFamily = true,
    ),
    PROMOTION(
        assetPath = "puzzles/promotion.csv.gz",
        label = "Promotion",
        helperHint = "Promotion · Drive the pawn to the last rank",
        primaryThemeTag = "promotion",
        standardWeight = 15,
        hardWeight = 12,
        isMateFamily = false,
    ),
    SMOTHERED(
        assetPath = "puzzles/smothered.csv.gz",
        label = "Smothered mate",
        helperHint = "Smothered mate · Cornered king vs knight",
        primaryThemeTag = "smotheredMate",
        standardWeight = 10,
        hardWeight = 14,
        isMateFamily = true,
    );

    companion object {
        /** Infers [PuzzleFamily] from space-separated theme tags in CSV records. */
        fun fromThemes(themes: String): PuzzleFamily {
            val tokens = themes.split("\\s+".toRegex()).filter { it.isNotBlank() }.toSet()
            return when {
                "smotheredMate" in tokens -> SMOTHERED
                "backRankMate" in tokens -> BACK_RANK
                "promotion" in tokens -> PROMOTION
                "mateIn2" in tokens -> MATE_IN_2
                "winMaterial" in tokens ||
                    "fork" in tokens ||
                    "pin" in tokens ||
                    "skewer" in tokens ||
                    "hangingPiece" in tokens ||
                    "discoveredAttack" in tokens -> WIN_MATERIAL
                "mateIn1" in tokens -> MATE_IN_1
                else -> MATE_IN_1
            }
        }
    }
}

/**
 * One tactical chess puzzle parsed from the bundled gzipped CSV assets.
 *
 * @property puzzleId  Unique puzzle ID.
 * @property fen       FEN of the position BEFORE the opponent's setup move.
 * @property moves     Space-separated UCI moves. moves[0] is the opponent's
 *                     setup move; the solver's first answer is moves[1].
 * @property rating    Puzzle rating (Glicko-2 / difficulty score).
 * @property themes    Space-separated theme tags (e.g. "mateIn1 tactical").
 * @property family    Tactical family used for weighted rotation and move validation.
 */
data class PuzzleRecord(
    val puzzleId: String,
    val fen: String,
    val moves: String,
    val rating: Int,
    val themes: String,
    val family: PuzzleFamily = PuzzleFamily.fromThemes(themes),
)
