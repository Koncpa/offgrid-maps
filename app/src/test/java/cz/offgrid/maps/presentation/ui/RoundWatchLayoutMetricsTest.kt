package cz.offgrid.maps.presentation.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

/**
 * Geometric regression tests verifying Wear OS App Quality Guidelines (Watch Shapes)
 * across all standard round display diameters (192 dp Small Round through 240 dp Large Round)
 * as well as square watch displays.
 */
class RoundWatchLayoutMetricsTest {

    private val roundWatchDiametersDp = listOf(192, 200, 213, 225, 227, 240)

    /**
     * Exact maximum radial distance from the center of a circle of diameter [diameterDp]
     * to a centered rounded rectangle of width [widthDp], corner radius [cornerRadiusDp],
     * placed [edgeInsetDp] away from the top (or bottom) edge of the circular display.
     */
    private fun maxRadiusForCenteredBox(
        diameterDp: Double,
        edgeInsetDp: Double,
        widthDp: Double,
        cornerRadiusDp: Double
    ): Double {
        val radius = diameterDp / 2.0
        val dx = (widthDp / 2.0 - cornerRadiusDp).coerceAtLeast(0.0)
        val dy = radius - edgeInsetDp - cornerRadiusDp
        return hypot(dx, dy) + cornerRadiusDp
    }

    /**
     * Exact maximum radial distance from the center of a circle of diameter [diameterDp]
     * to either of two symmetrical circular buttons of diameter [buttonSizeDp], separated
     * by [spacingDp], placed [bottomInsetDp] above the bottom edge of the display.
     */
    private fun maxRadiusForBottomCirclePair(
        diameterDp: Double,
        bottomInsetDp: Double,
        buttonSizeDp: Double,
        spacingDp: Double
    ): Double {
        val screenRadius = diameterDp / 2.0
        val btnRadius = buttonSizeDp / 2.0
        val centerX = spacingDp / 2.0 + btnRadius
        val centerYFromScreenCenter = screenRadius - (bottomInsetDp + btnRadius)
        return hypot(centerX, centerYFromScreenCenter) + btnRadius
    }

    @Test
    fun topStatusPill_fitsStrictlyInsideAllRoundWatchDisplays() {
        for (diameter in roundWatchDiametersDp) {
            val m = computeRoundWatchLayoutMetrics(screenWidthDp = diameter, isRound = true)
            val radius = diameter / 2.0

            // Even the unrounded outer bounding box stays inside the physical glass edge
            val sharpRadius = maxRadiusForCenteredBox(
                diameterDp = diameter.toDouble(),
                edgeInsetDp = m.topPillTopPaddingDp.toDouble(),
                widthDp = m.topPillMaxWidthDp.toDouble(),
                cornerRadiusDp = 0.0
            )
            assertTrue(
                "Top pill sharp box clips on ${diameter}dp round watch ($sharpRadius >= $radius)",
                sharpRadius < radius
            )

            // Actual capsule pill (height ~20 dp -> corner radius 10 dp) maintains >= 4 dp bezel clearance
            val capsuleRadius = maxRadiusForCenteredBox(
                diameterDp = diameter.toDouble(),
                edgeInsetDp = m.topPillTopPaddingDp.toDouble(),
                widthDp = m.topPillMaxWidthDp.toDouble(),
                cornerRadiusDp = 10.0
            )
            assertTrue(
                "Top capsule pill needs >= 4dp margin on ${diameter}dp watch (margin=${radius - capsuleRadius})",
                radius - capsuleRadius >= 4.0
            )
        }
    }

    @Test
    fun secondarySubPill_fitsInsideBezelAndDoesNotOverlapZoomButtons() {
        for (diameter in roundWatchDiametersDp) {
            val m = computeRoundWatchLayoutMetrics(screenWidthDp = diameter, isRound = true)
            val radius = diameter / 2.0

            val sharpRadius = maxRadiusForCenteredBox(
                diameterDp = diameter.toDouble(),
                edgeInsetDp = m.subPillTopPaddingDp.toDouble(),
                widthDp = m.subPillMaxWidthDp.toDouble(),
                cornerRadiusDp = 0.0
            )
            assertTrue(
                "Sub-pill needs >= 8dp margin on ${diameter}dp watch (margin=${radius - sharpRadius})",
                radius - sharpRadius >= 8.0
            )

            val subPillBottom = m.subPillTopPaddingDp + 18.0
            val zoomButtonTop = radius - m.buttonSizeDp / 2.0
            assertTrue(
                "Sub-pill overlaps center zoom buttons on ${diameter}dp watch ($subPillBottom >= $zoomButtonTop)",
                subPillBottom + 15.0 < zoomButtonTop
            )
        }
    }

    @Test
    fun fourCircularButtonsAndBottomBanner_fitInsideBezelWithoutOverlap() {
        for (diameter in roundWatchDiametersDp) {
            val m = computeRoundWatchLayoutMetrics(screenWidthDp = diameter, isRound = true)
            val radius = diameter / 2.0

            // Left / right zoom buttons keep >= 10 dp clearance from circular rim
            assertTrue(
                "Side zoom button clearance < 10dp on ${diameter}dp watch",
                m.sideButtonInsetDp >= 10
            )

            // Bottom REC / GPS circular buttons keep >= 10 dp clearance from circular rim
            val bottomBtnMaxRadius = maxRadiusForBottomCirclePair(
                diameterDp = diameter.toDouble(),
                bottomInsetDp = m.bottomBarPaddingDp.toDouble(),
                buttonSizeDp = m.buttonSizeDp.toDouble(),
                spacingDp = m.bottomBarSpacingDp.toDouble()
            )
            assertTrue(
                "Bottom buttons need >= 10dp bezel margin on ${diameter}dp watch (margin=${radius - bottomBtnMaxRadius})",
                radius - bottomBtnMaxRadius >= 10.0
            )

            // Bottom summary / download banner stays well inside bezel AND between bottom & zoom buttons
            val bannerSharpRadius = maxRadiusForCenteredBox(
                diameterDp = diameter.toDouble(),
                edgeInsetDp = m.bottomBannerPaddingDp.toDouble(),
                widthDp = m.bottomBannerMaxWidthDp.toDouble(),
                cornerRadiusDp = 0.0
            )
            assertTrue(
                "Bottom banner needs >= 15dp bezel margin on ${diameter}dp watch (margin=${radius - bannerSharpRadius})",
                radius - bannerSharpRadius >= 15.0
            )

            val bottomButtonsTop = m.bottomBarPaddingDp + m.buttonSizeDp
            val bannerTopFromBottom = m.bottomBannerPaddingDp + 20.0
            val zoomButtonBottomFromBottom = radius - m.buttonSizeDp / 2.0
            assertTrue(
                "Bottom banner overlaps REC/GPS buttons on ${diameter}dp watch",
                m.bottomBannerPaddingDp >= bottomButtonsTop + 3
            )
            assertTrue(
                "Bottom banner overlaps side zoom buttons on ${diameter}dp watch ($bannerTopFromBottom >= $zoomButtonBottomFromBottom)",
                bannerTopFromBottom + 3.0 < zoomButtonBottomFromBottom
            )
        }
    }

    @Test
    fun overlayListContent_fitsStrictlyInsideAllRoundWatchDisplays() {
        for (diameter in roundWatchDiametersDp) {
            val m = computeRoundWatchLayoutMetrics(screenWidthDp = diameter, isRound = true)
            val radius = diameter / 2.0
            val contentWidth = (diameter - 2 * m.overlayHorizontalPaddingDp).toDouble()

            assertTrue(
                "Overlay content width too narrow for 3-tab switcher on ${diameter}dp watch ($contentWidth)",
                contentWidth >= 145.0
            )

            // Top resting item (tab switcher) stays strictly inside bezel even as a sharp rectangle
            val topSharpRadius = maxRadiusForCenteredBox(
                diameterDp = diameter.toDouble(),
                edgeInsetDp = m.overlayTopPaddingDp.toDouble(),
                widthDp = contentWidth,
                cornerRadiusDp = 0.0
            )
            assertTrue(
                "Overlay top item clips on ${diameter}dp watch (margin=${radius - topSharpRadius})",
                radius - topSharpRadius >= 3.5
            )

            // Bottom resting item (Close / Clear GPX) stays strictly inside bezel with >= 6.5 dp margin
            val bottomSharpRadius = maxRadiusForCenteredBox(
                diameterDp = diameter.toDouble(),
                edgeInsetDp = m.overlayBottomPaddingDp.toDouble(),
                widthDp = contentWidth,
                cornerRadiusDp = 0.0
            )
            assertTrue(
                "Overlay bottom item clips on ${diameter}dp watch (margin=${radius - bottomSharpRadius})",
                radius - bottomSharpRadius >= 6.5
            )
        }
    }

    @Test
    fun squareWatchLayout_usesCompactNonRoundMargins() {
        val m = computeRoundWatchLayoutMetrics(screenWidthDp = 200, isRound = false)
        assertFalse(m.isRound)
        assertTrue(m.isCompactWatch)
        assertEquals(6, m.topPillTopPaddingDp)
        assertEquals(184, m.topPillMaxWidthDp)
        assertEquals(10, m.overlayHorizontalPaddingDp)
        assertEquals(12, m.overlayTopPaddingDp)
        assertEquals(16, m.overlayBottomPaddingDp)
    }

    @Test
    fun extremeSmallInputWidth_isSafelyClamped() {
        val m = computeRoundWatchLayoutMetrics(screenWidthDp = 0, isRound = true)
        assertTrue(m.isRound)
        assertTrue(m.isCompactWatch)
        assertTrue(m.topPillMaxWidthDp >= 80)
        assertTrue(m.overlayHorizontalPaddingDp >= 20)
        assertTrue(m.overlayTopPaddingDp >= 42)
        assertTrue(m.overlayBottomPaddingDp >= 48)
    }
}
