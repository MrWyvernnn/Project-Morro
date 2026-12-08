package com.morro.alarm.ui.motion

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.ui.unit.IntSize
import kotlin.math.abs

/**
 * MorroMotion — the only place motion numbers live.
 *
 * Rules carried by these tokens:
 *  - Entrances ease out (fast start, long settle) so content arrives rather than slides in.
 *  - Exits are 20% shorter than their entrance and accelerate away.
 *  - Everyday UI never overshoots: the press spring is critically damped. Bounce is reserved for a
 *    single success pulse.
 *  - Lists stagger by 30ms per row, capped at six rows, so a long list never takes longer than
 *    180ms to settle.
 *  - Nothing animates while a finger is down except a direct, un-tweened scale snap.
 */
object MorroMotion {
    const val EnterMillis = 220
    const val MoveMillis = 260
    const val ExpanderMillis = 180
    const val PressMillis = 90
    const val ShakeStepMillis = 40
    const val SuccessPulseMillis = 320
    const val ShimmerMillis = 1_200

    /** Horizontal shake pattern (in dp) for wrong cognitive gate attempts. */
    val WrongShakeOffsetsDp = floatArrayOf(4f, -4f, 2.5f, -2.5f, 0f)

    const val StaggerMillis = 30L
    const val MaxStaggerSteps = 6

    val EnterEasing: Easing = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)
    val ExitEasing: Easing = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)
    val MoveEasing: Easing = FastOutSlowInEasing

    /** Critically damped: returns to rest without a single frame of overshoot. */
    val PressRelease: SpringSpec<Float> = spring(dampingRatio = 1f, stiffness = 900f)

    /** Critically damped spring for interruptible segmented indicator & tab motion. */
    val TabSlideSpring: SpringSpec<Float> = spring(dampingRatio = 1f, stiffness = 460f)

    /** Critically damped size transform spring for container height changes without clipping. */
    val LayoutSizeSpring: SpringSpec<IntSize> = spring(dampingRatio = 1f, stiffness = 322f)

    const val PressedScale = 0.97f
    const val RowPressedScale = 0.985f

    /** Exits run at 80% of the matching entrance. */
    fun exitMillis(enterMillis: Int): Int = (enterMillis * 0.8f).toInt()

    /**
     * Directional horizontal crossfade + subtle slide for tab/plan switches,
     * collapsing to a zero-duration swap when [reducedMotion] is enabled.
     */
    fun directionalContentTransform(
        reducedMotion: Boolean,
        forward: Boolean,
    ): ContentTransform {
        if (reducedMotion) {
            return ContentTransform(
                targetContentEnter = fadeIn(snap()),
                initialContentExit = fadeOut(snap()),
                sizeTransform = SizeTransform(clip = false) { _, _ -> snap() }
            )
        }
        val sign = if (forward) 1 else -1
        val exitMs = exitMillis(EnterMillis)
        return ContentTransform(
            targetContentEnter = fadeIn(tween(EnterMillis, easing = EnterEasing)) +
                slideInHorizontally(
                    animationSpec = tween(MoveMillis, easing = EnterEasing),
                    initialOffsetX = { fullWidth -> sign * (fullWidth / 12) }
                ),
            initialContentExit = fadeOut(tween(exitMs, easing = ExitEasing)) +
                slideOutHorizontally(
                    animationSpec = tween(exitMs, easing = ExitEasing),
                    targetOffsetX = { fullWidth -> -sign * (fullWidth / 16) }
                ),
            sizeTransform = SizeTransform(clip = false) { _, _ -> LayoutSizeSpring }
        )
    }

    /** 30ms per row, capped so the last row never waits more than six steps. */
    fun staggerDelayMs(index: Int): Long =
        index.coerceIn(0, MaxStaggerSteps - 1) * StaggerMillis

    /**
     * Apple's rubber-band curve: resistance grows the further past the bound a drag goes.
     * At the bound the element stops moving 1:1 and starts yielding progressively.
     */
    fun rubberBand(overshootPx: Float, dimensionPx: Float, constant: Float = 0.55f): Float {
        if (dimensionPx <= 0f) return 0f
        return (overshootPx * dimensionPx * constant) /
            (dimensionPx + constant * abs(overshootPx))
    }
}
