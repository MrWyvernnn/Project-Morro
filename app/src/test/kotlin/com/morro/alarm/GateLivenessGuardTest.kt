package com.morro.alarm

import com.morro.alarm.GateLivenessGuard.LIVENESS_THRESHOLD_MS
import com.morro.alarm.GateLivenessGuard.MAX_RELAUNCH_ATTEMPTS
import com.morro.alarm.GateLivenessGuard.capReached
import com.morro.alarm.GateLivenessGuard.relaunchNeeded
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [GateLivenessGuard.relaunchNeeded] and [GateLivenessGuard.capReached].
 *
 * All tests are pure JVM — no Android imports required.
 */
class GateLivenessGuardTest {

    @Test
    fun `returns false when not ringing`() {
        assertFalse(
            relaunchNeeded(
                isRinging = false,
                resumedAt = 0L,
                pausedAt = 5000L,
                now = 10000L,
            )
        )
    }

    @Test
    fun `returns false when gate is on screen (never paused)`() {
        assertFalse(
            relaunchNeeded(
                isRinging = true,
                resumedAt = 1000L,
                pausedAt = 0L,
                now = 5000L,
            )
        )
    }

    @Test
    fun `returns false when gate resumed more recently than paused`() {
        assertFalse(
            relaunchNeeded(
                isRinging = true,
                resumedAt = 3000L,
                pausedAt = 2000L,
                now = 5000L,
            )
        )
    }

    @Test
    fun `returns false when gate paused but threshold not yet elapsed`() {
        val pausedAt = 5000L
        val now = pausedAt + LIVENESS_THRESHOLD_MS - 1
        assertFalse(
            relaunchNeeded(
                isRinging = true,
                resumedAt = 2000L,
                pausedAt = pausedAt,
                now = now,
            )
        )
    }

    @Test
    fun `returns true when gate absent for threshold duration`() {
        val pausedAt = 5000L
        val now = pausedAt + LIVENESS_THRESHOLD_MS
        assertTrue(
            relaunchNeeded(
                isRinging = true,
                resumedAt = 2000L,
                pausedAt = pausedAt,
                now = now,
            )
        )
    }

    @Test
    fun `returns true when gate never resumed after pause`() {
        val pausedAt = 1000L
        val now = pausedAt + LIVENESS_THRESHOLD_MS + 500L
        assertTrue(
            relaunchNeeded(
                isRinging = true,
                resumedAt = 0L,
                pausedAt = pausedAt,
                now = now,
            )
        )
    }

    @Test
    fun `returns true when ring started and gate never resumed past threshold`() {
        val ringStartedAt = 20_000L
        assertFalse(
            relaunchNeeded(
                isRinging = true,
                resumedAt = 0L,
                pausedAt = 0L,
                now = ringStartedAt + LIVENESS_THRESHOLD_MS - 1,
                ringStartedAt = ringStartedAt,
            )
        )
        assertTrue(
            relaunchNeeded(
                isRinging = true,
                resumedAt = 0L,
                pausedAt = 0L,
                now = ringStartedAt + LIVENESS_THRESHOLD_MS,
                ringStartedAt = ringStartedAt,
            )
        )
    }

    @Test
    fun `ignores stale resumedAt and pausedAt from prior ring`() {
        // Stale timestamps from a previous ring (5s, 6s) must not leak into new ring at 50s.
        assertFalse(
            relaunchNeeded(
                isRinging = true,
                resumedAt = 5_000L,
                pausedAt = 6_000L,
                now = 50_500L,
                ringStartedAt = 50_000L,
            )
        )
        assertTrue(
            relaunchNeeded(
                isRinging = true,
                resumedAt = 5_000L,
                pausedAt = 0L,
                now = 50_000L + LIVENESS_THRESHOLD_MS,
                ringStartedAt = 50_000L,
            )
        )
    }

    @Test
    fun `returns false when both timestamps are unset and no ringStartedAt`() {
        assertFalse(
            relaunchNeeded(
                isRinging = true,
                resumedAt = 0L,
                pausedAt = 0L,
                now = 100_000L,
            )
        )
    }

    @Test
    fun `returns false when cap reached even if threshold elapsed`() {
        val pausedAt = 5000L
        val now = pausedAt + LIVENESS_THRESHOLD_MS + 10_000L
        assertFalse(
            relaunchNeeded(
                isRinging = true,
                resumedAt = 2000L,
                pausedAt = pausedAt,
                now = now,
                failedAttempts = MAX_RELAUNCH_ATTEMPTS,
            )
        )
    }

    @Test
    fun `returns true just below cap`() {
        val pausedAt = 5000L
        val now = pausedAt + LIVENESS_THRESHOLD_MS + 1L
        assertTrue(
            relaunchNeeded(
                isRinging = true,
                resumedAt = 2000L,
                pausedAt = pausedAt,
                now = now,
                failedAttempts = MAX_RELAUNCH_ATTEMPTS - 1,
            )
        )
    }

    @Test
    fun `capReached matches MAX_RELAUNCH_ATTEMPTS boundary`() {
        assertFalse(capReached(MAX_RELAUNCH_ATTEMPTS - 1))
        assertTrue(capReached(MAX_RELAUNCH_ATTEMPTS))
        assertTrue(capReached(MAX_RELAUNCH_ATTEMPTS + 3))
    }
}
