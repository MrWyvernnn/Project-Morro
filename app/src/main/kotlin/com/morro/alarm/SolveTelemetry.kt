package com.morro.alarm

import android.content.Context
import android.content.SharedPreferences

/**
 * One recorded gate solve entry stored strictly locally in SharedPreferences.
 *
 * 100% offline — no analytics, no network, no identifiers. Used only for local
 * solve diagnostics across wake-up gates.
 */
data class SolveTelemetryEntry(
    val family: String,
    val elapsedMs: Long,
    val wrongAttempts: Int,
    val hintUsed: Boolean,
    val timestamp: Long,
)

/**
 * 30-slot local ring buffer tracking solve duration, wrong attempts, and hints across
 * wake-up gates in `SharedPreferences` (`morro_prefs`).
 *
 * Holds no Context or Activity reference.
 */
object SolveTelemetry {

    internal const val TELEMETRY_CAPACITY = 30
    private const val PREFS_NAME = "morro_prefs"

    private const val KEY_HEAD = "telemetry_v1_head"
    private const val KEY_COUNT = "telemetry_v1_count"
    private const val SLOT_PREFIX = "telemetry_v1_"

    private const val FIELD_FAMILY = ".family"
    private const val FIELD_ELAPSED_MS = ".elapsed_ms"
    private const val FIELD_WRONG_ATTEMPTS = ".wrong_attempts"
    private const val FIELD_HINT_USED = ".hint_used"
    private const val FIELD_TIMESTAMP = ".timestamp"

    internal var prefsOpener: ((Context, String) -> SharedPreferences)? = null

    private fun getPrefs(context: Context): SharedPreferences? =
        try {
            prefsOpener?.invoke(context, PREFS_NAME)
                ?: (context.applicationContext ?: context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        } catch (_: Throwable) {
            null
        }

    /** Records one completed gate into the 30-slot ring buffer. */
    fun record(
        context: Context,
        family: String,
        elapsedMs: Long,
        wrongAttempts: Int,
        hintUsed: Boolean,
        atMillis: Long = System.currentTimeMillis(),
    ) {
        val prefs = getPrefs(context) ?: return
        val prevCount = prefs.getInt(KEY_COUNT, 0).coerceIn(0, TELEMETRY_CAPACITY)
        val prevHead = prefs.getInt(KEY_HEAD, 0)
        val newHead = nextTelemetryHead(prevHead, prevCount, TELEMETRY_CAPACITY)
        val slot = "$SLOT_PREFIX$newHead"

        prefs.edit()
            .putString(slot + FIELD_FAMILY, family.ifBlank { "UNKNOWN" })
            .putLong(slot + FIELD_ELAPSED_MS, elapsedMs.coerceAtLeast(0L))
            .putInt(slot + FIELD_WRONG_ATTEMPTS, wrongAttempts.coerceAtLeast(0))
            .putBoolean(slot + FIELD_HINT_USED, hintUsed)
            .putLong(slot + FIELD_TIMESTAMP, atMillis)
            .putInt(KEY_HEAD, newHead)
            .putInt(KEY_COUNT, minOf(prevCount + 1, TELEMETRY_CAPACITY))
            .apply()
    }

    /** Returns recorded entries, newest first. */
    fun entries(context: Context): List<SolveTelemetryEntry> {
        val prefs = getPrefs(context) ?: return emptyList()
        val count = prefs.getInt(KEY_COUNT, 0).coerceIn(0, TELEMETRY_CAPACITY)
        if (count == 0) return emptyList()
        val head = prefs.getInt(KEY_HEAD, 0)
        return telemetrySlotOrder(head, count, TELEMETRY_CAPACITY).mapNotNull { index ->
            val slot = "$SLOT_PREFIX$index"
            val fam = prefs.getString(slot + FIELD_FAMILY, null) ?: return@mapNotNull null
            SolveTelemetryEntry(
                family = fam,
                elapsedMs = prefs.getLong(slot + FIELD_ELAPSED_MS, 0L),
                wrongAttempts = prefs.getInt(slot + FIELD_WRONG_ATTEMPTS, 0),
                hintUsed = prefs.getBoolean(slot + FIELD_HINT_USED, false),
                timestamp = prefs.getLong(slot + FIELD_TIMESTAMP, 0L),
            )
        }
    }

    /** Wipes all telemetry slots (unit tests only). */
    internal fun clear(context: Context) {
        val prefs = getPrefs(context) ?: return
        val editor = prefs.edit()
        for (index in 0 until TELEMETRY_CAPACITY) {
            val slot = "$SLOT_PREFIX$index"
            editor.remove(slot + FIELD_FAMILY)
            editor.remove(slot + FIELD_ELAPSED_MS)
            editor.remove(slot + FIELD_WRONG_ATTEMPTS)
            editor.remove(slot + FIELD_HINT_USED)
            editor.remove(slot + FIELD_TIMESTAMP)
        }
        editor.remove(KEY_HEAD)
        editor.remove(KEY_COUNT)
        editor.apply()
    }
}

internal fun nextTelemetryHead(head: Int, count: Int, capacity: Int): Int =
    if (count == 0) 0 else Math.floorMod(head - 1, capacity)

internal fun telemetrySlotOrder(head: Int, count: Int, capacity: Int): List<Int> =
    (0 until count).map { offset -> Math.floorMod(head + offset, capacity) }
