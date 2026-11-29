package com.morro.alarm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RingRecoveryTest {

    @Test
    fun `recoveryNeeded returns true only when ringing and not already active`() {
        assertTrue(recoveryNeeded(isRinging = true, ringAlreadyActive = false))
        assertFalse(recoveryNeeded(isRinging = true, ringAlreadyActive = true))
        assertFalse(recoveryNeeded(isRinging = false, ringAlreadyActive = false))
        assertFalse(recoveryNeeded(isRinging = false, ringAlreadyActive = true))
    }

    @Test
    fun `shouldStartWatchdogForRing blocks redelivered or recovered intents after gate solved or dismissed`() {
        // Gate solved -> releasedRingId == ringId -> redelivered intent must NOT restart watchdog
        assertFalse(
            shouldStartWatchdogForRing(
                ringId = "ring-A",
                releasedRingId = "ring-A",
                isRecovery = false,
                persistedRingActive = true,
            )
        )
        // Dismissed ring -> stale recovery intent must NOT restart watchdog
        assertFalse(
            shouldStartWatchdogForRing(
                ringId = "ring-A",
                releasedRingId = null,
                isRecovery = true,
                persistedRingActive = false,
            )
        )
        // Legitimate active recovery for an unsolved ring is permitted
        assertTrue(
            shouldStartWatchdogForRing(
                ringId = "ring-A",
                releasedRingId = "ring-yesterday",
                isRecovery = true,
                persistedRingActive = true,
            )
        )
        // New morning ring with fresh ID starts normally even if yesterday's ring was released
        assertTrue(
            shouldStartWatchdogForRing(
                ringId = "ring-B",
                releasedRingId = "ring-A",
                isRecovery = false,
                persistedRingActive = false,
            )
        )
    }
}
