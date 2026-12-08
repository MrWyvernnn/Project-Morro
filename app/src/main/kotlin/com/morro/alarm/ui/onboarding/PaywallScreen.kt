package com.morro.alarm.ui.onboarding

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Devices
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.morro.alarm.ui.components.MorroGhostMascot
import com.morro.alarm.ui.components.MorroPrimaryButton
import com.morro.alarm.ui.components.MorroSky
import com.morro.alarm.ui.components.MorroSkyScrim
import com.morro.alarm.ui.motion.MorroMotion
import com.morro.alarm.ui.motion.pressScale
import com.morro.alarm.ui.motion.rememberReducedMotion
import com.morro.alarm.ui.motion.staggeredReveal
import com.morro.alarm.ui.theme.MorroSpring
import com.morro.alarm.ui.theme.MorroTheme
import com.morro.alarm.ui.theme.morroColors
import com.morro.alarm.ui.theme.morroGlassBorder
import com.morro.alarm.ui.theme.morroHairline
import com.morro.alarm.ui.theme.morroShapes
import com.morro.alarm.ui.theme.morroTypography

/**
 * One plan. Names and prices are sample layout copy until Play Billing lands in Slice 4.
 *
 * Internal rather than private so `PaywallPlansTest` holds the offer to its shape
 * (three plans, Free first, at most one highlighted) without starting a device.
 */
@Immutable
internal data class Plan(
    val name: String,
    val price: String,
    val period: String,
    val blurb: String,
    val popular: Boolean = false,
)

internal val PaywallPlans: List<Plan> = listOf(
    Plan(
        name = "Free",
        price = "$0",
        period = "forever",
        blurb = "One alarm, your voice promise, and Math, Chess & Sudoku gates."
    ),
    Plan(
        name = "Plus",
        price = "$2.99",
        period = "per month",
        blurb = "Adds Photo hunt, QR room scan, and 3-min Wake-up check.",
        popular = true
    ),
    Plan(
        name = "Pro",
        price = "$19.99",
        period = "per year",
        blurb = "Every gate and safety check unlocked · equivalent to $1.67/mo."
    )
)

@Immutable
private data class PlanCardDetails(
    val badge: String?,
    val secondaryPriceLine: String,
    val highlightPill: String,
    val features: List<String>,
)

private fun detailsForPlan(index: Int): PlanCardDetails = when (index) {
    0 -> PlanCardDetails(
        badge = null,
        secondaryPriceLine = "No card required",
        highlightPill = "4 core wake-up gates",
        features = listOf(
            "Lock-screen & boot-safe alarm",
            "15s daily voice commitment",
            "Math, Chess & Sudoku gates",
            "100% local · zero accounts"
        )
    )
    1 -> PlanCardDetails(
        badge = "Most chosen",
        secondaryPriceLine = "Cancel anytime in Google Play",
        highlightPill = "All 6 wake-up gates",
        features = listOf(
            "Everything in Free",
            "Photo object hunt (30 targets)",
            "QR / barcode room scan",
            "3-min Wake-up check safety net"
        )
    )
    else -> PlanCardDetails(
        badge = "Save 44%",
        secondaryPriceLine = "Equivalent to $1.67/month",
        highlightPill = "Billed once per year",
        features = listOf(
            "Everything in Plus",
            "Photo hunt & QR room scan",
            "3-min Wake-up check included",
            "Play entitlement · local data only"
        )
    )
}

/**
 * Paywall — single-card segmented layout styled in Morro's warm-monochrome tokens.
 *
 * Structure:
 *  - Morro top bar with mini companion Ghost Mascot (`Poke` interaction) and quiet `Skip`.
 *  - Clean editorial heading (`Choose your plan` / `Simple, transparent pricing`).
 *  - GPU-translated 3-tab segmented switcher (`Free | Plus | Pro`) with critically damped spring.
 *  - Single focused detail card with big monospace price, concise chip, hairline rule, and check list.
 *  - Pinned bottom `MorroPrimaryButton` CTA above system navigation insets.
 */
@Composable
fun PaywallScreen(
    onContinue: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = morroColors()
    val typo = morroTypography()
    val shapes = morroShapes()
    val reducedMotion = rememberReducedMotion()
    var selected by rememberSaveable { mutableIntStateOf(0) }
    var headerPokeSignal by rememberSaveable { mutableIntStateOf(0) }

    val horizontalCutout = WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)
    val topBarInsets = WindowInsets.statusBars.union(horizontalCutout)
    val bottomBarInsets = WindowInsets.navigationBars.union(horizontalCutout)

    val ctaLabel = remember(selected) {
        when (selected) {
            0 -> "Continue with Free"
            1 -> "Unlock Plus · ${PaywallPlans[1].price}/mo"
            else -> "Unlock Pro · ${PaywallPlans[2].price}/yr"
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(colors.canvas)
    ) {
        MorroSky(intensity = 0.50f)
        MorroSkyScrim(alpha = 0.84f)

        Column(modifier = Modifier.fillMaxSize()) {
            // Top bar: mini companion mascot + Poke chip + quiet Skip
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(topBarInsets)
                    .padding(horizontal = 20.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val pokeInteraction = remember { MutableInteractionSource() }
                val haptics = LocalHapticFeedback.current
                Row(verticalAlignment = Alignment.CenterVertically) {
                    MorroGhostMascot(
                        modifier = Modifier.size(width = 40.dp, height = 46.dp),
                        happy = true,
                        pokeSignal = headerPokeSignal
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Box(
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .pressScale(
                                interactionSource = pokeInteraction,
                                releaseSpec = MorroSpring.FloatSpringPlayful
                            )
                            .clickable(
                                interactionSource = pokeInteraction,
                                indication = null,
                                role = Role.Button,
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    headerPokeSignal++
                                }
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (headerPokeSignal == 0) "Poke" else "Hehe! ($headerPokeSignal)",
                            style = typo.labelLarge,
                            color = colors.honey,
                            modifier = Modifier
                                .clip(shapes.Chip)
                                .background(colors.surfaceCard.copy(alpha = 0.82f))
                                .morroGlassBorder(radius = 12.dp, topAlpha = 0.22f, bottomAlpha = 0.04f)
                                .padding(horizontal = 12.dp, vertical = 6.dp)
                        )
                    }
                }
                TextButton(
                    onClick = onContinue,
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text(
                        text = "Skip",
                        style = typo.labelLarge,
                        color = colors.textSecondary
                    )
                }
            }

            // Scrollable centered content column
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .windowInsetsPadding(horizontalCutout)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Column(
                    modifier = Modifier
                        .widthIn(max = 520.dp)
                        .fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Spacer(modifier = Modifier.height(10.dp))

                    Text(
                        text = "Choose your plan",
                        style = typo.labelLarge,
                        color = colors.textTertiary,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.staggeredReveal(0)
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Simple, transparent pricing",
                        style = typo.displayLarge,
                        color = colors.textPrimary,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.staggeredReveal(1)
                    )

                    Spacer(modifier = Modifier.height(20.dp))

                    PaywallPlanSegmentedBar(
                        plans = PaywallPlans,
                        selectedIndex = selected,
                        reducedMotion = reducedMotion,
                        onSelect = { selected = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .staggeredReveal(2)
                    )

                    Spacer(modifier = Modifier.height(16.dp))

                    // Single focused plan card matching reference hierarchy in Morro tokens
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .staggeredReveal(3)
                            .clip(shapes.Card)
                            .background(colors.surfaceCard)
                            .morroGlassBorder(
                                radius = 16.dp,
                                topAlpha = 0.22f,
                                bottomAlpha = 0.05f
                            )
                    ) {
                        AnimatedContent(
                            targetState = selected,
                            contentKey = { it },
                            transitionSpec = {
                                MorroMotion.directionalContentTransform(
                                    reducedMotion = reducedMotion,
                                    forward = targetState >= initialState
                                )
                            },
                            label = "paywallPlanCard"
                        ) { planIdx ->
                            PaywallPlanCardContent(
                                plan = PaywallPlans[planIdx],
                                details = detailsForPlan(planIdx),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(20.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(20.dp))
                }
            }

            // Bottom CTA dock anchored safely above navigation bar / gesture inset
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(bottomBarInsets)
                    .padding(horizontal = 24.dp, vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Column(
                    modifier = Modifier
                        .widthIn(max = 520.dp)
                        .fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    MorroPrimaryButton(
                        text = ctaLabel,
                        onClick = onContinue,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Lock,
                            contentDescription = null,
                            tint = colors.textTertiary,
                            modifier = Modifier.size(12.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Sample layout only · Nothing is charged in this build",
                            style = typo.labelSmall,
                            color = colors.textTertiary,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PaywallPlanSegmentedBar(
    plans: List<Plan>,
    selectedIndex: Int,
    reducedMotion: Boolean,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = morroColors()
    val shapes = morroShapes()
    val typo = morroTypography()
    val haptics = LocalHapticFeedback.current

    val indicatorPosition by animateFloatAsState(
        targetValue = selectedIndex.toFloat(),
        animationSpec = if (reducedMotion) snap() else MorroMotion.TabSlideSpring,
        label = "segmentedIndicator"
    )

    BoxWithConstraints(
        modifier = modifier
            .clip(shapes.Card)
            .background(colors.surfaceCard)
            .morroHairline(radius = 16.dp, color = colors.borderSubtle)
            .padding(4.dp)
    ) {
        val density = LocalDensity.current
        val count = plans.size.coerceAtLeast(1)
        val slotWidthDp = maxWidth / count
        val slotWidthPx = with(density) { slotWidthDp.toPx() }

        // Sliding GPU-translated selection pill — zero layout/recomposition on frame updates
        Box(
            modifier = Modifier
                .width(slotWidthDp)
                .height(48.dp)
                .graphicsLayer {
                    translationX = indicatorPosition * slotWidthPx
                }
                .clip(shapes.Button)
                .background(colors.surfaceElevated)
                .morroHairline(radius = 12.dp, color = colors.borderActive)
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .selectableGroup()
        ) {
            plans.forEachIndexed { index, plan ->
                val isSelected = index == selectedIndex
                val labelColor by animateColorAsState(
                    targetValue = if (isSelected) colors.textPrimary else colors.textSecondary,
                    animationSpec = if (reducedMotion) snap() else tween(MorroMotion.ExpanderMillis),
                    label = "tabLabelColor_$index"
                )
                val interactionSource = remember(index) { MutableInteractionSource() }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .clip(shapes.Button)
                        .semantics { this.selected = isSelected }
                        .selectable(
                            selected = isSelected,
                            interactionSource = interactionSource,
                            indication = ripple(color = colors.textPrimary),
                            role = Role.Tab,
                            onClick = {
                                if (!isSelected) {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onSelect(index)
                                }
                            }
                        )
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Text(
                            text = plan.name,
                            style = typo.titleMedium.copy(
                                fontWeight = if (isSelected) FontWeight.Medium else FontWeight.Normal
                            ),
                            color = labelColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (plan.popular) {
                            Spacer(modifier = Modifier.width(6.dp))
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(colors.honey)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PaywallPlanCardContent(
    plan: Plan,
    details: PlanCardDetails,
    modifier: Modifier = Modifier,
) {
    val colors = morroColors()
    val shapes = morroShapes()
    val typo = morroTypography()

    Column(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = plan.name,
                style = typo.headlineLarge,
                color = colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (details.badge != null) {
                Box(
                    modifier = Modifier
                        .clip(shapes.Chip)
                        .background(colors.surfaceElevated)
                        .morroHairline(
                            radius = 12.dp,
                            color = if (plan.popular) colors.borderActive else colors.borderSubtle
                        )
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = details.badge,
                        style = typo.labelLarge,
                        color = if (plan.popular) colors.honey else colors.textSecondary,
                        maxLines = 1
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        Text(
            text = plan.blurb,
            style = typo.bodyMedium,
            color = colors.textSecondary,
            minLines = 2
        )

        Spacer(modifier = Modifier.height(18.dp))

        Row(
            verticalAlignment = Alignment.Bottom
        ) {
            Text(
                text = plan.price,
                style = typo.displayHero.copy(fontFamily = FontFamily.Monospace),
                color = colors.textPrimary,
                maxLines = 1
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = "/${plan.period}",
                style = typo.bodyMedium,
                color = colors.textTertiary,
                modifier = Modifier.padding(bottom = 6.dp)
            )
        }

        Spacer(modifier = Modifier.height(4.dp))

        Text(
            text = details.secondaryPriceLine,
            style = typo.bodyMedium,
            color = colors.textTertiary
        )

        Spacer(modifier = Modifier.height(14.dp))

        Box(
            modifier = Modifier
                .clip(shapes.Chip)
                .background(colors.surfaceElevated)
                .morroHairline(radius = 12.dp, color = colors.borderSubtle)
                .padding(horizontal = 12.dp, vertical = 7.dp)
        ) {
            Text(
                text = details.highlightPill,
                style = typo.labelLarge.copy(fontFamily = FontFamily.Monospace),
                color = colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        Spacer(modifier = Modifier.height(18.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(colors.borderSubtle)
        )

        Spacer(modifier = Modifier.height(16.dp))

        Column(
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            details.features.forEach { feature ->
                PaywallFeatureRow(text = feature)
            }
        }
    }
}

@Composable
private fun PaywallFeatureRow(
    text: String,
    modifier: Modifier = Modifier,
) {
    val colors = morroColors()
    val typo = morroTypography()

    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = Icons.Filled.Check,
            contentDescription = null,
            tint = colors.success,
            modifier = Modifier.size(16.dp)
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = text,
            style = typo.bodyLarge,
            color = colors.textPrimary,
            modifier = Modifier.weight(1f)
        )
    }
}

@Preview(name = "Phone", showBackground = true, backgroundColor = 0xFF000000)
@Preview(name = "Tablet", device = Devices.TABLET, showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun PaywallScreenPreview() {
    MorroTheme {
        PaywallScreen(onContinue = {})
    }
}
