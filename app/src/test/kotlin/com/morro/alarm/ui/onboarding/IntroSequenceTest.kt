package com.morro.alarm.ui.onboarding

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * The first-run order is a product rule, not an implementation detail: a returning user must never
 * see the intro again, and the unrouted PaywallScreen must not appear during onboarding right now.
 *
 * There is no sign-in step to assert here. Morro has no accounts, and the Play purchase is tied to
 * the Google account already on the device. The order test below is the guard: if an account or
 * billing step is ever introduced, it has to appear in this expected list first.
 */
class IntroSequenceTest {

    /** Every step defaults to "done", so a test only names the ones it cares about. */
    private fun step(
        splash: Boolean = true,
        questions: Boolean = true,
        personalize: Boolean = true,
        paywall: Boolean = true,
        permissions: Boolean = true,
    ): IntroStep = nextIntroStep(
        splashDone = splash,
        questionsDone = questions,
        personalizeDone = personalize,
        paywallDone = paywall,
        permissionsDone = permissions,
    )

    @Test
    fun `a returning user goes straight to the dashboard`() {
        assertEquals(IntroStep.Dashboard, step())
    }

    @Test
    fun `a fresh install starts at the splash`() {
        assertEquals(IntroStep.Splash, step(splash = false, questions = false))
    }

    @Test
    fun `the whole sequence runs in order without showing the paywall`() {
        var splash = false
        var questions = false
        var personalize = false
        val paywall = false
        var permissions = false
        val seen = mutableListOf<IntroStep>()

        // Stand in for the UI: render the current step, then mark it done, as MainActivity does.
        while (true) {
            val current = nextIntroStep(splash, questions, personalize, paywall, permissions)
            seen += current
            when (current) {
                IntroStep.Splash -> splash = true
                IntroStep.Questions -> questions = true
                IntroStep.Personalizing -> personalize = true
                IntroStep.Paywall -> error("Paywall must stay hidden while unrouted")
                IntroStep.Permissions -> permissions = true
                IntroStep.Dashboard -> break
            }
        }

        assertFalse(IntroStep.Paywall in seen)
        assertEquals(
            listOf(
                IntroStep.Splash,
                IntroStep.Questions,
                IntroStep.Personalizing,
                IntroStep.Permissions,
                IntroStep.Dashboard
            ),
            seen
        )
    }

    @Test
    fun `a fresh install asks the questions straight after the splash`() {
        assertEquals(IntroStep.Questions, step(splash = true, questions = false))
    }

    @Test
    fun `finishing the questions personalizes before permissions`() {
        assertEquals(IntroStep.Personalizing, step(personalize = false, paywall = false))
    }

    @Test
    fun `finishing personalizing goes straight to permissions even if paywallDone is false`() {
        assertEquals(
            IntroStep.Permissions,
            step(personalize = true, paywall = false, permissions = false)
        )
    }

    @Test
    fun `permissions are requested after personalizing`() {
        assertEquals(IntroStep.Permissions, step(permissions = false))
    }

    @Test
    fun `an unfinished permission step keeps the dashboard closed`() {
        assertEquals(IntroStep.Permissions, step(permissions = false, paywall = true))
    }
}
