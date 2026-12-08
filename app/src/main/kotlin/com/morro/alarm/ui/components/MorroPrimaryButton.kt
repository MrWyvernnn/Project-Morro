package com.morro.alarm.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.morro.alarm.ui.motion.pressScale
import com.morro.alarm.ui.theme.MorroColors
import com.morro.alarm.ui.theme.MorroSpring
import com.morro.alarm.ui.theme.lerpColor
import com.morro.alarm.ui.theme.morroColors
import com.morro.alarm.ui.theme.morroShapes
import com.morro.alarm.ui.theme.morroTypography

/**
 * MorroPrimaryButton — the one filled action on a screen.
 *
 * On a black interface the most deliberate primary is not a colour, it is light: a warm off-white
 * fill with near-black text. It reads as the brightest thing on the screen without adding a hue.
 *
 * Press feel: the button snaps to 0.97 on touch-down, then settles back on a critically damped
 * spring. No overshoot — everyday UI should not bounce; the single success pulse is the only place
 * bounce lives.
 */
@Composable
fun MorroPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    val colors = morroColors()
    val shapes = morroShapes()
    val typo = morroTypography()
    val haptics = LocalHapticFeedback.current

    val interactionSource = remember { MutableInteractionSource() }
    val pressedState = interactionSource.collectIsPressedAsState()

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(52.dp)
            .pressScale(
                interactionSource = interactionSource,
                enabled = enabled,
                releaseSpec = MorroSpring.FloatSpringPlayful
            )
            .graphicsLayer {
                translationY = if (pressedState.value && enabled) 1f else 0f
            }
            .clip(shapes.Button)
            .drawBehind {
                val fill = when {
                    !enabled -> colors.surfaceElevated
                    pressedState.value -> lerpColor(colors.textPrimary, Color(0xFFDFD3BC), 0.55f)
                    else -> colors.textPrimary
                }
                drawRect(fill)
            }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onClick()
                }
            ),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            style = typo.titleMedium.copy(fontWeight = FontWeight.Medium),
            color = if (enabled) MorroColors.Canvas else colors.textTertiary,
            fontSize = 15.sp,
            textAlign = TextAlign.Center
        )
    }
}
