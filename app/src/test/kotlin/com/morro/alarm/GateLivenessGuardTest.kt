package com.morro.alarm

import android.content.SharedPreferences
import com.morro.alarm.GateLivenessGuard.LIVENESS_THRESHOLD_MS
import com.morro.alarm.GateLivenessGuard.MAX_RELAUNCH_ATTEMPTS
import com.morro.alarm.GateLivenessGuard.WatchdogAction
import com.morro.alarm.GateLivenessGuard.capReached
import com.morro.alarm.GateLivenessGuard.didRelaunchSucceed
import com.morro.alarm.GateLivenessGuard.isFsiRelaunchSuppressed
import com.morro.alarm.GateLivenessGuard.nextFailureCount
import com.morro.alarm.GateLivenessGuard.relaunchNeeded
import com.morro.alarm.GateLivenessGuard.resolveRingStartedAt
import com.morro.alarm.GateLivenessGuard.shouldResetFailureCount
import com.morro.alarm.GateLivenessGuard.shouldTeardownAfterRelaunch
import com.morro.alarm.GateLivenessGuard.shouldTeardownOnRefusal
import com.morro.alarm.GateLivenessGuard.shouldTeardownOnStopIntent
import com.morro.alarm.GateLivenessGuard.tryRunCoalesced
import com.morro.alarm.GateLivenessGuard.watchdogAction
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    // ── Relaunch outcome verification (resumedAt heartbeat) ──────────────

    @Test
    fun `relaunch outcome verification succeeds only when resumedAt advances`() {
        assertTrue(didRelaunchSucceed(resumedAtBefore = 0L, resumedAtAfter = 1200L))
        assertTrue(didRelaunchSucceed(resumedAtBefore = 5000L, resumedAtAfter = 6250L))
        assertFalse(didRelaunchSucceed(resumedAtBefore = 5000L, resumedAtAfter = 5000L))
        assertFalse(didRelaunchSucceed(resumedAtBefore = 5000L, resumedAtAfter = 0L))
        assertFalse(didRelaunchSucceed(resumedAtBefore = 0L, resumedAtAfter = 0L))
    }

    @Test
    fun `five successful relaunches never trip the cap`() {
        var failures = 0
        var resumedAt = 1000L
        repeat(10) { cycle ->
            val before = resumedAt
            val after = before + 1500L + cycle
            val ok = didRelaunchSucceed(resumedAtBefore = before, resumedAtAfter = after)
            assertTrue(ok)
            failures = nextFailureCount(failures, ok)
            resumedAt = after
            assertEquals(0, failures)
            assertFalse(capReached(failures))
        }
    }

    @Test
    fun `five failed relaunches trip cap and later verified resume resets to 0 and re-arms`() {
        val ringStart = 10_000L
        var failures = 0
        val preResumedAt = 10_500L

        // Bury 5 times where resumedAt never advances -> cap is tripped.
        repeat(MAX_RELAUNCH_ATTEMPTS) {
            val ok = didRelaunchSucceed(resumedAtBefore = preResumedAt, resumedAtAfter = preResumedAt)
            assertFalse(ok)
            failures = nextFailureCount(failures, ok)
        }
        assertEquals(MAX_RELAUNCH_ATTEMPTS, failures)
        assertTrue(capReached(failures))
        assertFalse(
            relaunchNeeded(
                isRinging = true,
                resumedAt = preResumedAt,
                pausedAt = 11_000L,
                now = 15_000L,
                failedAttempts = failures,
                ringStartedAt = ringStart,
            )
        )

        // Later, user taps notification / resumes gate: resumedAt advances & clears pausedAt.
        val recoveredAt = 20_000L
        assertTrue(
            shouldResetFailureCount(
                isRinging = true,
                resumedAt = recoveredAt,
                pausedAt = 0L,
                ringStartedAt = ringStart,
                failedAttempts = failures,
            )
        )
        failures = 0
        assertFalse(capReached(failures))

        // Gate is buried AGAIN later -> defense is re-armed and triggers relaunch!
        val secondPauseAt = 25_000L
        assertTrue(
            relaunchNeeded(
                isRinging = true,
                resumedAt = recoveredAt,
                pausedAt = secondPauseAt,
                now = secondPauseAt + LIVENESS_THRESHOLD_MS,
                failedAttempts = failures,
                ringStartedAt = ringStart,
            )
        )
    }

    // ── Stale refusal isolation ────────────────────────────────────────────

    @Test
    fun `refusal for retired ring A while ring B is active leaves B watchdogs and floor intact`() {
        assertFalse(
            shouldTeardownOnRefusal(
                refusedRingId = "ring-A",
                currentActiveRingId = "ring-B",
                persistedRingActive = true,
                currentPersistedRingId = "ring-B",
                releasedRingId = "ring-A",
            )
        )
        // Even if in-process activeRingId is null across restart while persisted ring-B is active:
        assertFalse(
            shouldTeardownOnRefusal(
                refusedRingId = "ring-A",
                currentActiveRingId = null,
                persistedRingActive = true,
                currentPersistedRingId = "ring-B",
                releasedRingId = "ring-A",
            )
        )
        // Teardown IS allowed when the refused ring itself is the only ring (or nothing active):
        assertTrue(
            shouldTeardownOnRefusal(
                refusedRingId = "ring-A",
                currentActiveRingId = "ring-A",
                persistedRingActive = false,
                currentPersistedRingId = "ring-A",
                releasedRingId = "ring-A",
            )
        )
    }

    // ── RingStartStore persistence across restart ──────────────────────────

    @Test
    fun `ring start time survives simulated service restart for same ringId`() {
        val prefs = InMemoryPrefs()
        val store1 = RingStartStore(prefs)
        val initialStart = store1.captureOrRestore(ringId = "ring-1", nowElapsedMs = 10_000L)
        assertEquals(10_000L, initialStart)

        // Simulated service restart / redelivered intent at t=50_000ms for SAME ringId:
        val store2 = RingStartStore(prefs)
        val restoredStart = store2.captureOrRestore(ringId = "ring-1", nowElapsedMs = 50_000L)
        assertEquals("Restart must preserve original ring start time", 10_000L, restoredStart)

        // Pure resolver also ignores stale persisted start when a brand-new ring-2 starts:
        assertEquals(
            80_000L,
            resolveRingStartedAt(
                ringId = "ring-2",
                persistedRingId = "ring-1",
                persistedStartedAt = 10_000L,
                nowElapsedMs = 80_000L,
            )
        )
        val newRingStart = store2.captureOrRestore(ringId = "ring-2", nowElapsedMs = 80_000L)
        assertEquals(80_000L, newRingStart)
    }

    @Test
    fun `watchdogAction returns NOOP START or RESTART by bound ringId and active state`() {
        assertEquals(
            WatchdogAction.START,
            watchdogAction(boundRingId = null, incomingRingId = "ring-A", jobActive = false),
        )
        assertEquals(
            WatchdogAction.START,
            watchdogAction(boundRingId = "ring-A", incomingRingId = "ring-A", jobActive = false),
        )
        assertEquals(
            WatchdogAction.NOOP,
            watchdogAction(boundRingId = "ring-A", incomingRingId = "ring-A", jobActive = true),
        )
        assertEquals(
            WatchdogAction.RESTART,
            watchdogAction(boundRingId = "ring-A", incomingRingId = "ring-B", jobActive = true),
        )
        assertEquals(
            WatchdogAction.RESTART,
            watchdogAction(boundRingId = null, incomingRingId = "ring-B", jobActive = true),
        )
    }

    @Test
    fun `coalesced relaunch skips without mutating failure counter when mutex is held`() = runBlocking {
        val prefs = InMemoryPrefs()
        val counterKey = "relaunch_failed_count"
        prefs.edit().putInt(counterKey, 2).commit()

        val mutex = Mutex()
        assertTrue(mutex.tryLock())
        var coalescedCalled = false
        var blockExecuted = false
        try {
            val result = tryRunCoalesced(
                mutex = mutex,
                onCoalesced = { coalescedCalled = true },
            ) {
                blockExecuted = true
                prefs.edit().putInt(counterKey, 3).commit()
                false
            }
            assertNull("Coalesced invocation must return null when mutex is held", result)
            assertTrue(coalescedCalled)
            assertFalse(blockExecuted)
            assertEquals(
                "Coalesced relaunch must leave persisted failure counter untouched",
                2,
                prefs.getInt(counterKey, -1),
            )
        } finally {
            mutex.unlock()
        }

        // Once unlocked, a subsequent relaunch acquires and updates normally.
        val uncontended = tryRunCoalesced(mutex = mutex) {
            prefs.edit().putInt(counterKey, 3).commit()
            false
        }
        assertEquals(false, uncontended)
        assertEquals(3, prefs.getInt(counterKey, -1))
    }

    @Test
    fun `shouldTeardownOnStopIntent rejects stop for ring A when ring B is active`() {
        assertFalse(
            shouldTeardownOnStopIntent(
                stopRingId = "ring-A",
                currentActiveRingId = "ring-B",
            )
        )
        assertFalse(
            shouldTeardownOnStopIntent(
                stopRingId = null,
                currentActiveRingId = "ring-B",
            )
        )
        assertTrue(
            shouldTeardownOnStopIntent(
                stopRingId = "ring-B",
                currentActiveRingId = "ring-B",
            )
        )
        assertTrue(
            shouldTeardownOnStopIntent(
                stopRingId = "ring-A",
                currentActiveRingId = null,
            )
        )
    }

    @Test
    fun `isFsiRelaunchSuppressed suppresses when FSI revoked or latched for active ring`() {
        assertTrue(
            isFsiRelaunchSuppressed(
                canUseFsi = false,
                latchedRevokedRingId = null,
                ringId = "ring-A",
            )
        )
        assertTrue(
            isFsiRelaunchSuppressed(
                canUseFsi = true,
                latchedRevokedRingId = "ring-A",
                ringId = "ring-A",
            )
        )
        assertFalse(
            isFsiRelaunchSuppressed(
                canUseFsi = true,
                latchedRevokedRingId = "ring-A",
                ringId = "ring-B",
            )
        )
        assertFalse(
            isFsiRelaunchSuppressed(
                canUseFsi = true,
                latchedRevokedRingId = null,
                ringId = "ring-B",
            )
        )
    }

    @Test
    fun `FsiRevokedLatchStore records and commits at most once across ten triggers for same ringId`() {
        val prefs = InMemoryPrefs()
        val latch = FsiRevokedLatchStore(prefs)
        val recordedRings = mutableListOf<String>()

        repeat(10) {
            val latched = latch.latchIfFirst("ring-A") {
                recordedRings.add("ring-A")
            }
            if (it == 0) {
                assertTrue("First latch for ring-A must return true", latched)
            } else {
                assertFalse("Subsequent latches for ring-A must early-return false", latched)
            }
        }

        assertEquals(listOf("ring-A"), recordedRings)
        assertEquals("ring-A", latch.latchedRingId())
        assertEquals("Only one commit must occur across ten triggers", 1, prefs.commitCount)

        // A new ring latches once and records once without being blocked by ring-A's latch.
        assertTrue(latch.latchIfFirst("ring-B") { recordedRings.add("ring-B") })
        assertFalse(latch.latchIfFirst("ring-B") { recordedRings.add("ring-B") })
        assertEquals(listOf("ring-A", "ring-B"), recordedRings)
        assertEquals(2, prefs.commitCount)
    }

    @Test
    fun `generic teardown preserves RingStartStore and FsiRevokedLatchStore across same-ring redelivery`() {
        val prefs = InMemoryPrefs()
        val startStore = RingStartStore(prefs)
        val latchStore = FsiRevokedLatchStore(prefs)

        val initialStart = startStore.captureOrRestore(ringId = "ring-same", nowElapsedMs = 25_000L)
        assertEquals(25_000L, initialStart)
        assertTrue(latchStore.latchIfFirst("ring-same"))

        // Generic teardown (cancelFloorWatchdog) does NOT clear RingStartStore or FsiRevokedLatchStore.
        // Simulating redelivery for the exact same ringId 30s later:
        val redeliveredStart = RingStartStore(prefs).captureOrRestore(ringId = "ring-same", nowElapsedMs = 55_000L)
        assertEquals(
            "Redelivery after generic teardown must preserve original ringStartedAt",
            25_000L,
            redeliveredStart,
        )
        assertEquals("ring-same", FsiRevokedLatchStore(prefs).latchedRingId())

        // Explicit retirement clears both stores cleanly.
        startStore.clear()
        latchStore.clear()
        assertEquals(null, latchStore.latchedRingId())
        assertEquals(70_000L, RingStartStore(prefs).captureOrRestore(ringId = "ring-same", nowElapsedMs = 70_000L))
    }

    @Test
    fun `coalesced relaunch returns null and skips counter write and liveness teardown even at cap`() = runBlocking {
        val prefs = InMemoryPrefs()
        val counterKey = "relaunch_failed_count"
        // Simulate in-flight attempt having just hit MAX_RELAUNCH_ATTEMPTS while a concurrent event lands.
        prefs.edit().putInt(counterKey, MAX_RELAUNCH_ATTEMPTS).commit()

        val mutex = Mutex()
        assertTrue(mutex.tryLock())
        var cancelLivenessCalled = false
        try {
            val outcome = tryRunCoalesced(mutex = mutex) {
                prefs.edit().putInt(counterKey, MAX_RELAUNCH_ATTEMPTS + 1).commit()
                false
            }
            assertNull("Coalesced invocation must return null rather than false", outcome)
            assertEquals(MAX_RELAUNCH_ATTEMPTS, prefs.getInt(counterKey, -1))

            if (shouldTeardownAfterRelaunch(
                    outcome = outcome,
                    canUseFsi = true,
                    latchedRevokedRingId = null,
                    ringId = "ring-1",
                    failedAttempts = prefs.getInt(counterKey, 0),
                )
            ) {
                cancelLivenessCalled = true
            }
            assertFalse("Coalesced call (null) must never trigger cancelLivenessWatchdog", cancelLivenessCalled)
        } finally {
            mutex.unlock()
        }

        // By contrast, a non-null false at cap DOES trigger teardown.
        assertTrue(
            shouldTeardownAfterRelaunch(
                outcome = false,
                canUseFsi = true,
                latchedRevokedRingId = null,
                ringId = "ring-1",
                failedAttempts = MAX_RELAUNCH_ATTEMPTS,
            )
        )
        // Verified recovery (true) never triggers teardown even at cap.
        assertFalse(
            shouldTeardownAfterRelaunch(
                outcome = true,
                canUseFsi = true,
                latchedRevokedRingId = null,
                ringId = "ring-1",
                failedAttempts = MAX_RELAUNCH_ATTEMPTS,
            )
        )
    }

    private class InMemoryPrefs : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()
        var commitCount = 0
            private set
        override fun getAll(): MutableMap<String, *> = data
        override fun getString(k: String?, d: String?): String? = data[k] as? String ?: d
        override fun getStringSet(k: String?, d: MutableSet<String>?): MutableSet<String>? = d
        override fun getInt(k: String?, d: Int): Int = data[k] as? Int ?: d
        override fun getLong(k: String?, d: Long): Long = data[k] as? Long ?: d
        override fun getFloat(k: String?, d: Float): Float = data[k] as? Float ?: d
        override fun getBoolean(k: String?, d: Boolean): Boolean = data[k] as? Boolean ?: d
        override fun contains(k: String?): Boolean = data.containsKey(k)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private val removed = mutableSetOf<String>()
            override fun putString(k: String?, v: String?) = apply { if (k != null) pending[k] = v }
            override fun putStringSet(k: String?, v: MutableSet<String>?) = apply { if (k != null) pending[k] = v }
            override fun putInt(k: String?, v: Int) = apply { if (k != null) pending[k] = v }
            override fun putLong(k: String?, v: Long) = apply { if (k != null) pending[k] = v }
            override fun putFloat(k: String?, v: Float) = apply { if (k != null) pending[k] = v }
            override fun putBoolean(k: String?, v: Boolean) = apply { if (k != null) pending[k] = v }
            override fun remove(k: String?) = apply { if (k != null) removed.add(k) }
            override fun clear() = apply { data.clear(); pending.clear() }
            override fun commit(): Boolean {
                commitCount++
                apply()
                return true
            }
            override fun apply() {
                removed.forEach { data.remove(it) }
                data.putAll(pending)
            }
        }
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }
}
