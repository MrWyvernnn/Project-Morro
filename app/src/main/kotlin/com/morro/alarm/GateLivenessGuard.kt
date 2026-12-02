package com.morro.alarm

import android.content.SharedPreferences
import kotlinx.coroutines.sync.Mutex

/**
 * Pure decision helpers and ring-scoped start-time persistence for the gate liveness invariant.
 *
 * THE INVARIANT:
 *   While the persisted ring flag is true, a gate must be on screen.
 *   If no gate has been resumed within [LIVENESS_THRESHOLD_MS] since the last pause
 *   (or since ring start if the gate never surfaced), the foreground service must
 *   re-post the FSI notification to put one there.
 *
 * Accounting contract:
 *  - Only [didRelaunchSucceed] (`resumedAtAfter > resumedAtBefore && resumedAtAfter > 0`) counts
 *    as relaunch success; calling `notify()` or `startActivity()` without exception does not.
 *  - [nextFailureCount] increments only on confirmed failure and resets to 0 on verified success.
 *  - [shouldResetFailureCount] resets the counter whenever the gate verifiably resumes for the
 *    current ring — including after hitting [MAX_RELAUNCH_ATTEMPTS], so recovery re-arms defense.
 *  - [RingStartStore] persists `ringStartedAt` keyed by `ringId` so service restarts do not slide
 *    [START_RACE_GRACE_MS] forward.
 */
object GateLivenessGuard {

    /** If the gate has been absent this long (ms) while ringing, relaunch it. */
    const val LIVENESS_THRESHOLD_MS = 1200L

    /** Maximum consecutive failed relaunch attempts before the loop stops. */
    const val MAX_RELAUNCH_ATTEMPTS = 5

    /** Tolerance (ms) for activity `onResume` racing slightly ahead of service `onStartCommand`. */
    const val START_RACE_GRACE_MS = 1000L

    /**
     * Returns `true` when [resumedAt] belongs to this ring and is not superseded by a later pause.
     */
    fun isGateResumedForRing(
        resumedAt: Long,
        pausedAt: Long,
        ringStartedAt: Long = 0L,
    ): Boolean {
        val minValidTimestamp = if (ringStartedAt > 0L) {
            (ringStartedAt - START_RACE_GRACE_MS).coerceAtLeast(1L)
        } else {
            0L
        }
        val effectiveResumedAt = if (resumedAt >= minValidTimestamp) resumedAt else 0L
        val effectivePausedAt = if (pausedAt >= minValidTimestamp) pausedAt else 0L
        return effectiveResumedAt > 0L && (effectivePausedAt <= 0L || effectiveResumedAt >= effectivePausedAt)
    }

    /**
     * Returns `true` when the FSI relaunch invariant is violated and needs enforcement.
     */
    fun relaunchNeeded(
        isRinging: Boolean,
        resumedAt: Long,
        pausedAt: Long,
        now: Long,
        failedAttempts: Int = 0,
        ringStartedAt: Long = 0L,
    ): Boolean {
        if (!isRinging) return false
        if (failedAttempts >= MAX_RELAUNCH_ATTEMPTS) return false

        val minValidTimestamp = if (ringStartedAt > 0L) {
            (ringStartedAt - START_RACE_GRACE_MS).coerceAtLeast(1L)
        } else {
            0L
        }
        val effectiveResumedAt = if (resumedAt >= minValidTimestamp) resumedAt else 0L
        val effectivePausedAt = if (pausedAt >= minValidTimestamp) pausedAt else 0L

        if (effectiveResumedAt > 0L && (effectivePausedAt <= 0L || effectiveResumedAt >= effectivePausedAt)) {
            return false
        }

        val absentSince = when {
            effectivePausedAt > 0L -> effectivePausedAt
            ringStartedAt > 0L -> ringStartedAt
            else -> return false
        }

        return (now - absentSince) >= LIVENESS_THRESHOLD_MS
    }

    /**
     * Verifies a relaunch attempt using only the gate activity's own `onResume` heartbeat.
     *
     * Calling `nm.notify()` or `startActivity()` without throwing proves nothing on Android 10+
     * (where background launches drop silently and revoked FSI degrades to heads-up). Only an
     * advancing `KEY_GATE_RESUMED_AT` timestamp confirms the gate actually came on screen.
     */
    fun didRelaunchSucceed(resumedAtBefore: Long, resumedAtAfter: Long): Boolean =
        resumedAtAfter > 0L && resumedAtAfter > resumedAtBefore

    /**
     * Returns updated failure count: 0 on verified success, `previousFailures + 1` on confirmed
     * failure. Successful relaunches never consume [MAX_RELAUNCH_ATTEMPTS].
     */
    fun nextFailureCount(previousFailures: Int, succeeded: Boolean): Int =
        if (succeeded) 0 else (previousFailures.coerceAtLeast(0) + 1)

    /**
     * True when the failure counter should be cleared back to 0 because the gate verifiably
     * resumed for the current ring — **including when [failedAttempts] had reached the cap**.
     * A recovered gate must re-arm the liveness defense.
     */
    fun shouldResetFailureCount(
        isRinging: Boolean,
        resumedAt: Long,
        pausedAt: Long,
        ringStartedAt: Long,
        failedAttempts: Int,
    ): Boolean {
        if (!isRinging || failedAttempts <= 0) return false
        return isGateResumedForRing(resumedAt, pausedAt, ringStartedAt)
    }

    /**
     * Returns `true` if the consecutive failed-attempt cap has been reached and the
     * relaunch loop must pause until the gate is next resumed.
     */
    fun capReached(failedAttempts: Int): Boolean =
        failedAttempts >= MAX_RELAUNCH_ATTEMPTS

    /**
     * Resolves when [ringId] started without sliding forward across service restarts/redeliveries.
     */
    fun resolveRingStartedAt(
        ringId: String,
        persistedRingId: String?,
        persistedStartedAt: Long,
        nowElapsedMs: Long,
    ): Long {
        val sameRing = ringId.isNotBlank() && ringId == persistedRingId
        return if (sameRing && persistedStartedAt > 0L) persistedStartedAt else nowElapsedMs
    }

    /**
     * Guards the `onStartCommand` stale-refusal path so refusing an old/retired ring (`ring-A`)
     * NEVER tears down watchdogs or `RingFloorStore` when a different active ring (`ring-B`)
     * is currently running.
     */
    fun shouldTeardownOnRefusal(
        refusedRingId: String,
        currentActiveRingId: String?,
        persistedRingActive: Boolean,
        currentPersistedRingId: String?,
        releasedRingId: String?,
    ): Boolean {
        if (!currentActiveRingId.isNullOrBlank() && currentActiveRingId != refusedRingId) {
            return false
        }
        if (persistedRingActive &&
            !currentPersistedRingId.isNullOrBlank() &&
            currentPersistedRingId != refusedRingId &&
            currentPersistedRingId != releasedRingId
        ) {
            return false
        }
        return true
    }

    enum class WatchdogAction { NOOP, START, RESTART }

    /**
     * Decides how a ring-scoped watchdog, route callback, or broadcast receiver should handle
     * an incoming [incomingRingId] given its currently bound [boundRingId] and active state.
     */
    fun watchdogAction(
        boundRingId: String?,
        incomingRingId: String,
        jobActive: Boolean,
    ): WatchdogAction {
        if (!jobActive) return WatchdogAction.START
        return if (boundRingId == incomingRingId) WatchdogAction.NOOP else WatchdogAction.RESTART
    }

    /**
     * Decides whether an incoming `ACTION_STOP_FLOOR_WATCHDOG` intent for [stopRingId] may tear
     * down the service's active watchdogs. If an active ring is running in-process and the stop
     * intent names a different ring (or omits a ring id while another ring is active), ignore it
     * so a stale teardown cannot kill a newer ring.
     */
    fun shouldTeardownOnStopIntent(
        stopRingId: String?,
        currentActiveRingId: String?,
    ): Boolean {
        if (currentActiveRingId.isNullOrBlank()) return true
        return stopRingId == currentActiveRingId
    }

    /**
     * Returns true when repeated gate relaunch attempts (e.g., from screen on/off broadcasts)
     * must be suppressed because full-screen-intent permission is revoked or already latched
     * for [ringId].
     */
    fun isFsiRelaunchSuppressed(
        canUseFsi: Boolean,
        latchedRevokedRingId: String?,
        ringId: String,
    ): Boolean {
        if (!canUseFsi) return true
        return !latchedRevokedRingId.isNullOrBlank() && latchedRevokedRingId == ringId
    }

    /**
     * Executes [block] only if [mutex] is immediately available (`tryLock()`). When another
     * relaunch is already in flight, invokes [onCoalesced] and returns `null` without queuing or
     * mutating failure accounting.
     */
    suspend fun tryRunCoalesced(
        mutex: Mutex,
        onCoalesced: () -> Unit = {},
        block: suspend () -> Boolean,
    ): Boolean? {
        if (!mutex.tryLock()) {
            onCoalesced()
            return null
        }
        return try {
            block()
        } finally {
            mutex.unlock()
        }
    }

    /**
     * Returns `true` only when a relaunch attempt completed with a non-null verified failure
     * (`outcome == false`) AND either FSI permission is revoked/latched or [failedAttempts]
     * reached [MAX_RELAUNCH_ATTEMPTS]. A coalesced call (`outcome == null`) or verified recovery
     * (`outcome == true`) never tears down defense.
     */
    fun shouldTeardownAfterRelaunch(
        outcome: Boolean?,
        canUseFsi: Boolean,
        latchedRevokedRingId: String?,
        ringId: String,
        failedAttempts: Int,
    ): Boolean {
        if (outcome != false) return false
        return isFsiRelaunchSuppressed(canUseFsi, latchedRevokedRingId, ringId) ||
            capReached(failedAttempts)
    }
}

/**
 * Idempotent per-ring latch for revoked full-screen-intent state.
 * Guarantees at most one `MissedAlarmLog` record and one `commit()` per `ringId` across bursts
 * of liveness ticks and screen-on/off/unlock broadcasts.
 */
internal class FsiRevokedLatchStore(private val prefs: SharedPreferences) {
    companion object {
        const val KEY_FSI_REVOKED_LATCH_RING_ID = "fsi_revoked_latch_ring_id"
    }

    fun latchedRingId(): String? =
        prefs.getString(KEY_FSI_REVOKED_LATCH_RING_ID, null)?.takeIf { it.isNotBlank() }

    /**
     * Records and latches [ringId] synchronously if not already latched for [ringId].
     * Returns `true` on the first latch for [ringId], or `false` (with zero writes/callbacks) on
     * subsequent calls for the same [ringId].
     */
    fun latchIfFirst(ringId: String, onFirstLatch: () -> Unit = {}): Boolean {
        if (latchedRingId() == ringId) return false
        onFirstLatch()
        prefs.edit().putString(KEY_FSI_REVOKED_LATCH_RING_ID, ringId).commit()
        return true
    }

    fun clear() {
        prefs.edit().remove(KEY_FSI_REVOKED_LATCH_RING_ID).commit()
    }
}

/**
 * Synchronous (`commit()`) persistence for when the current ring started (`elapsedRealtime`),
 * keyed by `ringId` so a service restart or redelivered intent preserves the original start time.
 */
internal class RingStartStore(private val prefs: SharedPreferences) {
    companion object {
        const val KEY_RING_START_RING_ID = "liveness_ring_start_ring_id"
        const val KEY_RING_START_AT = "liveness_ring_start_at_ms"
    }

    fun captureOrRestore(ringId: String, nowElapsedMs: Long): Long {
        val persistedId = prefs.getString(KEY_RING_START_RING_ID, null)
        val persistedAt = prefs.getLong(KEY_RING_START_AT, 0L)
        val resolved = GateLivenessGuard.resolveRingStartedAt(
            ringId = ringId,
            persistedRingId = persistedId,
            persistedStartedAt = persistedAt,
            nowElapsedMs = nowElapsedMs,
        )
        if (persistedId != ringId || persistedAt <= 0L) {
            prefs.edit()
                .putString(KEY_RING_START_RING_ID, ringId)
                .putLong(KEY_RING_START_AT, resolved)
                .commit()
        }
        return resolved
    }

    fun clear() {
        prefs.edit()
            .remove(KEY_RING_START_RING_ID)
            .remove(KEY_RING_START_AT)
            .commit()
    }
}
