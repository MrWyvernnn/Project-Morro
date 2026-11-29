package com.morro.alarm

/**
 * Pure decision helpers for the gate liveness invariant.
 *
 * THE INVARIANT:
 *   While the persisted ring flag is true, a gate must be on screen.
 *   If no gate has been resumed within [LIVENESS_THRESHOLD_MS] since the last pause
 *   (or since ring start if the gate never surfaced), the foreground service must
 *   re-post the FSI notification to put one there.
 *
 * All helpers here are pure functions — no Android imports, no Context, no side-effects.
 */
object GateLivenessGuard {

    /** If the gate has been absent this long (ms) while ringing, relaunch it. */
    const val LIVENESS_THRESHOLD_MS = 1200L

    /** Maximum consecutive relaunch attempts before the loop stops. */
    const val MAX_RELAUNCH_ATTEMPTS = 5

    /** Tolerance (ms) for activity `onResume` racing slightly ahead of service `onStartCommand`. */
    const val START_RACE_GRACE_MS = 1000L

    /**
     * Returns `true` when the FSI relaunch invariant is violated and needs enforcement.
     *
     * @param isRinging       Whether the persisted ring flag is set.
     * @param resumedAt       elapsedRealtime ms of the last [AlarmActivity.onResume], 0 if never.
     * @param pausedAt        elapsedRealtime ms of the last [AlarmActivity.onPause], 0 if cleared on resume.
     * @param now             Current elapsedRealtime ms (monotonic).
     * @param failedAttempts  Consecutive failed relaunch attempts so far.
     * @param ringStartedAt   elapsedRealtime ms when this ring began (0 if not supplied by caller/test).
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

        // Gate is currently on screen: resumed for this ring and not subsequently paused.
        if (effectiveResumedAt > 0L && (effectivePausedAt <= 0L || effectiveResumedAt >= effectivePausedAt)) {
            return false
        }

        // Measure absence from the pause timestamp if available, otherwise from ring start
        // (covers a ring whose activity failed to surface initially, e.g. blocked BAL).
        val absentSince = when {
            effectivePausedAt > 0L -> effectivePausedAt
            ringStartedAt > 0L -> ringStartedAt
            else -> return false
        }

        return (now - absentSince) >= LIVENESS_THRESHOLD_MS
    }

    /**
     * Returns `true` if the consecutive failed-attempt cap has been reached and the
     * relaunch loop must stop (audio and notification continue; loop itself is cancelled).
     */
    fun capReached(failedAttempts: Int): Boolean =
        failedAttempts >= MAX_RELAUNCH_ATTEMPTS
}
