package com.morro.alarm.puzzle.chess

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.lang.reflect.Proxy
import java.util.zip.GZIPInputStream

class PuzzleRepositoryTest {

    private lateinit var mockContext: Context
    private lateinit var mockPrefs: MockSharedPreferences

    @Before
    fun setUp() {
        PuzzleRepository.resetForTesting()
        mockPrefs = MockSharedPreferences()

        // Allocate Context via sun.misc.Unsafe to satisfy the type without Android runtime
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val theUnsafeField = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafeObj = theUnsafeField.get(null)
        val allocateMethod = unsafeClass.getMethod("allocateInstance", Class::class.java)
        mockContext = allocateMethod.invoke(unsafeObj, android.content.ContextWrapper::class.java) as Context

        // Connect test hooks
        PuzzleRepository.assetOpener = { _, path -> openTestAsset(path) }
        PuzzleRepository.prefsOpener = { _, _ -> mockPrefs }
    }

    @After
    fun tearDown() {
        PuzzleRepository.resetForTesting()
    }

    private fun findAssetFile(path: String): File {
        val candidates = listOf(
            File("app/src/main/assets", path),
            File("src/main/assets", path),
            File("../app/src/main/assets", path)
        )
        return candidates.firstOrNull { it.exists() }
            ?: throw IllegalStateException("Asset not found in candidates: $path")
    }

    private fun openTestAsset(path: String): InputStream {
        return FileInputStream(findAssetFile(path))
    }

    private fun parseAssetLines(path: String): List<String> {
        val file = findAssetFile(path)
        val lines = mutableListOf<String>()
        GZIPInputStream(FileInputStream(file)).use { gzip ->
            BufferedReader(InputStreamReader(gzip, Charsets.UTF_8)).use { reader ->
                reader.forEachLine { lines.add(it) }
            }
        }
        return lines
    }

    private fun validateFen(fen: String) {
        val parts = fen.split(" ")
        assertTrue("FEN must have at least 4 fields (placement, active color, castling, ep): $fen", parts.size >= 4)
        val ranks = parts[0].split("/")
        assertEquals("FEN must have 8 ranks: $fen", 8, ranks.size)
        val validChars = setOf('p', 'r', 'n', 'b', 'q', 'k', 'P', 'R', 'N', 'B', 'Q', 'K', '1', '2', '3', '4', '5', '6', '7', '8')
        for (rank in ranks) {
            var squares = 0
            for (ch in rank) {
                assertTrue("Invalid piece char '$ch' in FEN: $fen", ch in validChars)
                squares += if (ch.isDigit()) ch.digitToInt() else 1
            }
            assertEquals("Rank must sum to 8 squares: $rank in $fen", 8, squares)
        }
    }

    // ── Tests ────────────────────────────────────────────────────────────

    @Test
    fun `every row in all 6 bundled CSV assets parses and passes family verification`() {
        val m1Lines = parseAssetLines("puzzles/mate_in_1.csv.gz")
        val m2Lines = parseAssetLines("puzzles/mate_in_2.csv.gz")
        val wmLines = parseAssetLines("puzzles/win_material.csv.gz")
        val brLines = parseAssetLines("puzzles/back_rank.csv.gz")
        val prLines = parseAssetLines("puzzles/promotion.csv.gz")
        val smLines = parseAssetLines("puzzles/smothered.csv.gz")

        assertTrue("mate_in_1 should have header + rows", m1Lines.size > 1)
        assertTrue("mate_in_2 should have header + rows", m2Lines.size > 1)
        assertTrue("win_material should have header + rows", wmLines.size > 1)
        assertTrue("back_rank should have header + rows", brLines.size > 1)
        assertTrue("promotion should have header + rows", prLines.size > 1)
        assertTrue("smothered should have header + rows", smLines.size > 1)

        for (line in m1Lines.drop(1)) {
            val record = PuzzleRepository.parseLine(line, PuzzleFamily.MATE_IN_1)
            assertNotNull("Row should parse: $line", record)
            assertEquals(PuzzleFamily.MATE_IN_1, record!!.family)
        }
        for (line in m2Lines.drop(1)) {
            val record = PuzzleRepository.parseLine(line, PuzzleFamily.MATE_IN_2)
            assertNotNull("Row should parse: $line", record)
            assertEquals(PuzzleFamily.MATE_IN_2, record!!.family)
        }
        for (line in wmLines.drop(1)) {
            val record = PuzzleRepository.parseLine(line, PuzzleFamily.WIN_MATERIAL)
            assertNotNull("Row should parse: $line", record)
            assertEquals(PuzzleFamily.WIN_MATERIAL, record!!.family)
        }
        for (line in brLines.drop(1)) {
            val record = PuzzleRepository.parseLine(line, PuzzleFamily.BACK_RANK)
            assertNotNull("Row should parse: $line", record)
            assertEquals(PuzzleFamily.BACK_RANK, record!!.family)
        }
        for (line in prLines.drop(1)) {
            val record = PuzzleRepository.parseLine(line, PuzzleFamily.PROMOTION)
            assertNotNull("Row should parse: $line", record)
            assertEquals(PuzzleFamily.PROMOTION, record!!.family)
        }
        for (line in smLines.drop(1)) {
            val record = PuzzleRepository.parseLine(line, PuzzleFamily.SMOTHERED)
            assertNotNull("Row should parse: $line", record)
            assertEquals(PuzzleFamily.SMOTHERED, record!!.family)
        }
    }

    @Test
    fun `every row in all 6 bundled CSV assets and FALLBACK passes full FenParser and ChessRules validation`() {
        // 1. Validate hardcoded FALLBACK
        val fbBoard = FenParser.parse(PuzzleRepository.FALLBACK.fen).getOrThrow()
        val fbMoves = PuzzleRepository.FALLBACK.moves.split(" ").map { ChessMove.fromUci(it)!! }
        assertEquals(2, fbMoves.size)
        assertTrue("FALLBACK moves[0] must be legal", fbMoves[0] in ChessRules.allLegalMoves(fbBoard))
        val fbAfter0 = fbBoard.apply(fbMoves[0])
        assertTrue("FALLBACK moves[1] must be legal", fbMoves[1] in ChessRules.allLegalMoves(fbAfter0))
        val fbAfter1 = fbAfter0.apply(fbMoves[1])
        assertTrue("FALLBACK moves[1] must deliver checkmate", ChessRules.isCheckmate(fbAfter1, fbAfter1.sideToMove))

        // 2. Mate-in-1 (1400..1900, >= 400 rows)
        val m1Lines = parseAssetLines("puzzles/mate_in_1.csv.gz")
        assertTrue("mate_in_1 count=${m1Lines.size - 1}", m1Lines.size - 1 >= 400)
        for (line in m1Lines.drop(1)) {
            val record = PuzzleRepository.parseLine(line, PuzzleFamily.MATE_IN_1)!!
            assertTrue("mate_in_1 rating ${record.rating} out of 1400..1900", record.rating in 1400..1900)
            val board = FenParser.parse(record.fen).getOrThrow()
            val moves = record.moves.split(" ").map { ChessMove.fromUci(it)!! }
            assertEquals(2, moves.size)
            val b1 = board.apply(moves[0])
            assertTrue(moves[1] in ChessRules.allLegalMoves(b1))
            val b2 = b1.apply(moves[1])
            assertTrue("Moves[1] does not deliver checkmate in $line", ChessRules.isCheckmate(b2, b2.sideToMove))
        }

        // 3. Mate-in-2 (1600..2100, >= 250 rows)
        val m2Lines = parseAssetLines("puzzles/mate_in_2.csv.gz")
        assertTrue("mate_in_2 count=${m2Lines.size - 1}", m2Lines.size - 1 >= 250)
        for (line in m2Lines.drop(1)) {
            val record = PuzzleRepository.parseLine(line, PuzzleFamily.MATE_IN_2)!!
            assertTrue("mate_in_2 rating ${record.rating} out of 1600..2100", record.rating in 1600..2100)
            val board = FenParser.parse(record.fen).getOrThrow()
            val moves = record.moves.split(" ").map { ChessMove.fromUci(it)!! }
            assertEquals(4, moves.size)
            val b1 = board.apply(moves[0])
            assertFalse("Mate-in-2 already has mate-in-1: $line", ChessRules.hasMateInOne(b1))
            val b2 = b1.apply(moves[1])
            assertTrue("Moves[1] is not a forced mate-in-2: $line", ChessRules.isForcedMateInTwo(b2))
            val b3 = b2.apply(moves[2])
            assertTrue(moves[3] in ChessRules.allLegalMoves(b3))
            val b4 = b3.apply(moves[3])
            assertTrue("Moves[3] does not deliver checkmate: $line", ChessRules.isCheckmate(b4, b4.sideToMove))
        }

        // 4. Win material (1300..1800, >= 250 rows)
        val wmLines = parseAssetLines("puzzles/win_material.csv.gz")
        assertTrue("win_material count=${wmLines.size - 1}", wmLines.size - 1 >= 250)
        for (line in wmLines.drop(1)) {
            val record = PuzzleRepository.parseLine(line, PuzzleFamily.WIN_MATERIAL)!!
            assertTrue("win_material rating ${record.rating} out of 1300..1800", record.rating in 1300..1800)
            val board = FenParser.parse(record.fen).getOrThrow()
            val moves = record.moves.split(" ").map { ChessMove.fromUci(it)!! }
            assertTrue("win_material moves=${moves.size}", moves.size == 2 || moves.size == 4)
            var b = board.apply(moves[0])
            assertFalse("win_material must not have mateIn1: $line", ChessRules.hasMateInOne(b))
            for (mv in moves.drop(1)) {
                assertTrue("Illegal move $mv in $line", mv in ChessRules.allLegalMoves(b))
                b = b.apply(mv)
            }
        }

        // 5. Back rank (1200..1700, >= 250 rows)
        val brLines = parseAssetLines("puzzles/back_rank.csv.gz")
        assertTrue("back_rank count=${brLines.size - 1}", brLines.size - 1 >= 250)
        for (line in brLines.drop(1)) {
            val record = PuzzleRepository.parseLine(line, PuzzleFamily.BACK_RANK)!!
            assertTrue("back_rank rating ${record.rating} out of 1200..1700", record.rating in 1200..1700)
            var b = FenParser.parse(record.fen).getOrThrow()
            val moves = record.moves.split(" ").map { ChessMove.fromUci(it)!! }
            assertTrue(moves.size == 2 || moves.size == 4)
            for (mv in moves) {
                assertTrue("Illegal move $mv in $line", mv in ChessRules.allLegalMoves(b))
                b = b.apply(mv)
            }
            assertTrue("back_rank final move must deliver checkmate: $line", ChessRules.isCheckmate(b, b.sideToMove))
            assertTrue("back_rank final move must land on rank 0 or 7: $line", moves.last().to.rank == 0 || moves.last().to.rank == 7)
        }

        // 6. Promotion (1300..1800, >= 250 rows)
        val prLines = parseAssetLines("puzzles/promotion.csv.gz")
        assertTrue("promotion count=${prLines.size - 1}", prLines.size - 1 >= 250)
        for (line in prLines.drop(1)) {
            val record = PuzzleRepository.parseLine(line, PuzzleFamily.PROMOTION)!!
            assertTrue("promotion rating ${record.rating} out of 1300..1800", record.rating in 1300..1800)
            var b = FenParser.parse(record.fen).getOrThrow()
            val moves = record.moves.split(" ").map { ChessMove.fromUci(it)!! }
            assertTrue(moves.size == 2 || moves.size == 4)
            for (mv in moves) {
                assertTrue("Illegal move $mv in $line", mv in ChessRules.allLegalMoves(b))
                b = b.apply(mv)
            }
            assertNotNull("promotion puzzle must include a promotion move: $line", moves.last().promotion)
        }

        // 7. Smothered mate (1400..2000, >= 150 rows)
        val smLines = parseAssetLines("puzzles/smothered.csv.gz")
        assertTrue("smothered count=${smLines.size - 1}", smLines.size - 1 >= 150)
        for (line in smLines.drop(1)) {
            val record = PuzzleRepository.parseLine(line, PuzzleFamily.SMOTHERED)!!
            assertTrue("smothered rating ${record.rating} out of 1400..2000", record.rating in 1400..2000)
            var b = FenParser.parse(record.fen).getOrThrow()
            val moves = record.moves.split(" ").map { ChessMove.fromUci(it)!! }
            assertTrue(moves.size == 2 || moves.size == 4)
            for (mv in moves) {
                assertTrue("Illegal move $mv in $line", mv in ChessRules.allLegalMoves(b))
                b = b.apply(mv)
            }
            assertTrue("smothered final move must deliver checkmate: $line", ChessRules.isCheckmate(b, b.sideToMove))
        }
    }

    @Test
    fun `pickDeterministic is pure and reproducible without clearing prefs`() = runBlocking {
        PuzzleRepository.load(mockContext)
        val p1 = PuzzleRepository.pickDeterministic(CognitiveDifficulty.STANDARD, seed = 42L)
        val p2 = PuzzleRepository.pickDeterministic(CognitiveDifficulty.STANDARD, seed = 42L)
        assertEquals(p1.puzzleId, p2.puzzleId)
    }

    @Test
    fun `moves string has valid even token count`() {
        for (family in PuzzleFamily.values()) {
            val lines = parseAssetLines(family.assetPath)
            for (line in lines.drop(1)) {
                val record = PuzzleRepository.parseLine(line, family)!!
                val tokens = record.moves.split(" ").filter { it.isNotBlank() }
                assertTrue("${family.name} must have >= 2 move tokens: ${record.moves}", tokens.size >= 2)
                assertEquals("${family.name} must have even token count: ${record.moves}", 0, tokens.size % 2)
            }
        }
    }

    @Test
    fun `repository loads all 6 families cleanly`() = runBlocking {
        PuzzleRepository.load(mockContext)
        val counts = PuzzleRepository.getLoadedCountsByFamily()
        for (family in PuzzleFamily.values()) {
            assertTrue("${family.name} should load rows: ${counts[family]}", (counts[family] ?: 0) >= 150)
        }

        // Second call should be a no-op
        PuzzleRepository.load(mockContext)
        assertEquals("Loaded counts unchanged after second load", counts, PuzzleRepository.getLoadedCountsByFamily())
    }

    @Test
    fun `no Context retained after load`() {
        val fields = PuzzleRepository::class.java.declaredFields
        for (field in fields) {
            assertFalse(
                "Field '${field.name}' (${field.type.name}) holds or is a Context",
                Context::class.java.isAssignableFrom(field.type)
            )
        }
    }

    @Test
    fun `pick returns different puzzles for different seeds`() = runBlocking {
        PuzzleRepository.load(mockContext)
        val puzzleA = PuzzleRepository.pick(CognitiveDifficulty.STANDARD, seed = 12345L, context = mockContext)
        val puzzleB = PuzzleRepository.pick(CognitiveDifficulty.STANDARD, seed = 67890L, context = mockContext)
        assertNotEquals("Different seeds should yield different puzzles", puzzleA.puzzleId, puzzleB.puzzleId)
    }

    @Test
    fun `pick returns the same puzzle for the same seed`() = runBlocking {
        mockPrefs.clear()
        val puzzle1 = PuzzleRepository.pick(CognitiveDifficulty.STANDARD, seed = 42L, context = mockContext)

        mockPrefs.clear()
        val puzzle2 = PuzzleRepository.pick(CognitiveDifficulty.STANDARD, seed = 42L, context = mockContext)

        assertEquals("Same seed must yield same puzzle", puzzle1.puzzleId, puzzle2.puzzleId)
        assertEquals("Same seed must yield same FEN", puzzle1.fen, puzzle2.fen)
        assertEquals("Same seed must yield same moves", puzzle1.moves, puzzle2.moves)
    }

    @Test
    fun `STANDARD excludes MATE_IN_2 and samples from multiple families`() = runBlocking {
        mockPrefs.clear()
        val familiesSeen = mutableSetOf<PuzzleFamily>()
        for (i in 1..60) {
            val puzzle = PuzzleRepository.pick(CognitiveDifficulty.STANDARD, seed = i * 97L, context = mockContext)
            assertNotEquals("STANDARD must exclude MATE_IN_2", PuzzleFamily.MATE_IN_2, puzzle.family)
            familiesSeen.add(puzzle.family)
        }
        assertTrue("STANDARD should draw across >= 4 families, got $familiesSeen", familiesSeen.size >= 4)
    }

    @Test
    fun `HARD includes all 6 families`() = runBlocking {
        mockPrefs.clear()
        val familiesSeen = mutableSetOf<PuzzleFamily>()
        for (i in 1..120) {
            val puzzle = PuzzleRepository.pick(CognitiveDifficulty.HARD, seed = i * 131L, context = mockContext)
            familiesSeen.add(puzzle.family)
        }
        assertEquals("HARD should cover all 6 families", PuzzleFamily.values().toSet(), familiesSeen)
    }

    @Test
    fun `malformed rows are skipped without throwing`() {
        assertEquals(null, PuzzleRepository.parseLine("invalid,line"))
        assertEquals(null, PuzzleRepository.parseLine("id,fen,moves,not_a_rating,theme"))
        assertEquals(null, PuzzleRepository.parseLine(",,,,,"))
    }

    @Test
    fun `corrupted assets return fallback puzzle`() = runBlocking {
        PuzzleRepository.assetOpener = { _, _ -> ByteArrayInputStream("corrupted data not gzip".toByteArray()) }
        val fallback = PuzzleRepository.pick(CognitiveDifficulty.STANDARD, seed = 1L, context = mockContext)
        assertEquals(PuzzleRepository.FALLBACK.puzzleId, fallback.puzzleId)
    }

    @Test
    fun `recent history avoids repeating last 3 families and last 30 puzzle IDs`() = runBlocking {
        PuzzleRepository.load(mockContext)
        mockPrefs.clear()
        val recentFamiliesWindow = mutableListOf<PuzzleFamily>()
        val pickedIds = mutableListOf<String>()

        for (i in 1..30) {
            val p = PuzzleRepository.pick(CognitiveDifficulty.STANDARD, seed = i.toLong() * 1000L, context = mockContext)
            assertFalse("Family ${p.family} repeated within last 3 picks: $recentFamiliesWindow", p.family in recentFamiliesWindow)
            recentFamiliesWindow.add(p.family)
            if (recentFamiliesWindow.size > PuzzleRepository.RECENT_FAMILY_SIZE) {
                recentFamiliesWindow.removeAt(0)
            }
            assertFalse("ID ${p.puzzleId} repeated within 30 picks", p.puzzleId in pickedIds)
            pickedIds.add(p.puzzleId)
        }
        assertEquals(30, pickedIds.toSet().size)
    }
}

/**
 * Minimal in-memory [SharedPreferences] implementation for JVM unit tests.
 */
class MockSharedPreferences : SharedPreferences {
    private val data = mutableMapOf<String, Any>()

    fun clear() {
        data.clear()
    }

    override fun getAll(): MutableMap<String, *> = data

    override fun getString(key: String?, defValue: String?): String? =
        data[key] as? String ?: defValue

    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
        @Suppress("UNCHECKED_CAST") (data[key] as? MutableSet<String>) ?: defValues

    override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
    override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
    override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
    override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
    override fun contains(key: String?): Boolean = data.containsKey(key)

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val temp = mutableMapOf<String, Any?>()

        override fun putString(key: String?, value: String?): SharedPreferences.Editor {
            if (key != null && value != null) temp[key] = value
            return this
        }

        override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor {
            if (key != null && values != null) temp[key] = values
            return this
        }

        override fun putInt(key: String?, value: Int): SharedPreferences.Editor {
            if (key != null) temp[key] = value
            return this
        }

        override fun putLong(key: String?, value: Long): SharedPreferences.Editor {
            if (key != null) temp[key] = value
            return this
        }

        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor {
            if (key != null) temp[key] = value
            return this
        }

        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor {
            if (key != null) temp[key] = value
            return this
        }

        override fun remove(key: String?): SharedPreferences.Editor {
            if (key != null) temp[key] = null
            return this
        }

        override fun clear(): SharedPreferences.Editor {
            temp.clear()
            return this
        }

        override fun commit(): Boolean {
            apply()
            return true
        }

        override fun apply() {
            for ((k, v) in temp) {
                if (v == null) data.remove(k) else data[k] = v
            }
        }
    }

    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
}
