package com.framelite.recorder.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class CaptureResizeTest {

    private fun assertValidAlignedBounds(
        fitted: FittedCaptureSize,
        maxEncoderWidth: Int,
        maxEncoderHeight: Int
    ) {
        val safeMaxW = maxEncoderWidth.coerceAtLeast(16)
        val safeMaxH = maxEncoderHeight.coerceAtLeast(16)
        assertTrue("width >= 16: ${fitted.width}", fitted.width >= 16)
        assertTrue("height >= 16: ${fitted.height}", fitted.height >= 16)
        assertTrue("width <= $safeMaxW: ${fitted.width}", fitted.width <= safeMaxW)
        assertTrue("height <= $safeMaxH: ${fitted.height}", fitted.height <= safeMaxH)
        assertEquals("width must be 16px aligned", 0, fitted.width % 16)
        assertEquals("height must be 16px aligned", 0, fitted.height % 16)
    }

    @Test
    fun `portrait encoder preserves aspect ratio on rotation to landscape`() {
        // Portrait 1080p encoder (1072x2400) receives landscape content (2400x1080)
        val fitted = CaptureLaunchHelper.computeAspectFittedBounds(
            contentWidth = 2400,
            contentHeight = 1080,
            maxEncoderWidth = 1072,
            maxEncoderHeight = 2400
        )

        assertValidAlignedBounds(fitted, maxEncoderWidth = 1072, maxEncoderHeight = 2400)
        assertEquals(1072, fitted.width)
        assertEquals(480, fitted.height)
        assertTrue("must remain landscape", fitted.width > fitted.height)

        val expectedRatio = 2400.0 / 1080.0
        val actualRatio = fitted.width.toDouble() / fitted.height.toDouble()
        assertTrue("aspect ratio drift too high: $actualRatio vs $expectedRatio", abs(actualRatio - expectedRatio) < 0.05)
    }

    @Test
    fun `landscape encoder preserves aspect ratio on rotation to portrait`() {
        // Landscape 1080p encoder (2400x1072) receives portrait content (1080x2400)
        val fitted = CaptureLaunchHelper.computeAspectFittedBounds(
            contentWidth = 1080,
            contentHeight = 2400,
            maxEncoderWidth = 2400,
            maxEncoderHeight = 1072
        )

        assertValidAlignedBounds(fitted, maxEncoderWidth = 2400, maxEncoderHeight = 1072)
        assertEquals(480, fitted.width)
        assertEquals(1072, fitted.height)
        assertTrue("must remain portrait", fitted.height > fitted.width)

        val expectedRatio = 1080.0 / 2400.0
        val actualRatio = fitted.width.toDouble() / fitted.height.toDouble()
        assertTrue("aspect ratio drift too high: $actualRatio vs $expectedRatio", abs(actualRatio - expectedRatio) < 0.05)
    }

    @Test
    fun `split screen single-app bounds fit inside portrait and landscape encoders`() {
        // Portrait top/bottom split screen (1080x1180) inside 1072x2400 encoder
        val portraitSplit = CaptureLaunchHelper.computeAspectFittedBounds(
            contentWidth = 1080,
            contentHeight = 1180,
            maxEncoderWidth = 1072,
            maxEncoderHeight = 2400
        )
        assertValidAlignedBounds(portraitSplit, maxEncoderWidth = 1072, maxEncoderHeight = 2400)
        assertEquals(1072, portraitSplit.width)
        assertEquals(1168, portraitSplit.height)

        // Side-by-side split screen (1190x1080) inside 2400x1072 encoder
        val landscapeSplit = CaptureLaunchHelper.computeAspectFittedBounds(
            contentWidth = 1190,
            contentHeight = 1080,
            maxEncoderWidth = 2400,
            maxEncoderHeight = 1072
        )
        assertValidAlignedBounds(landscapeSplit, maxEncoderWidth = 2400, maxEncoderHeight = 1072)
        assertEquals(1168, landscapeSplit.width)
        assertEquals(1072, landscapeSplit.height)
    }

    @Test
    fun `square content stays square and 16px aligned`() {
        val portraitEncoderSquare = CaptureLaunchHelper.computeAspectFittedBounds(
            contentWidth = 1080,
            contentHeight = 1080,
            maxEncoderWidth = 1072,
            maxEncoderHeight = 2400
        )
        assertValidAlignedBounds(portraitEncoderSquare, maxEncoderWidth = 1072, maxEncoderHeight = 2400)
        assertEquals(1072, portraitEncoderSquare.width)
        assertEquals(1072, portraitEncoderSquare.height)

        val smallSquareScaled = CaptureLaunchHelper.computeAspectFittedBounds(
            contentWidth = 540,
            contentHeight = 540,
            maxEncoderWidth = 720,
            maxEncoderHeight = 1600
        )
        assertValidAlignedBounds(smallSquareScaled, maxEncoderWidth = 720, maxEncoderHeight = 1600)
        assertEquals(720, smallSquareScaled.width)
        assertEquals(720, smallSquareScaled.height)
    }

    @Test
    fun `non-16-aligned content and encoder bounds always round down to 16px multiples`() {
        val oddBounds = CaptureLaunchHelper.computeAspectFittedBounds(
            contentWidth = 1081,
            contentHeight = 1923,
            maxEncoderWidth = 1085,
            maxEncoderHeight = 1925
        )
        assertValidAlignedBounds(oddBounds, maxEncoderWidth = 1085, maxEncoderHeight = 1925)
        assertEquals(1072, oddBounds.width)
        assertEquals(1904, oddBounds.height)

        val exact16Bounds = CaptureLaunchHelper.computeAspectFittedBounds(
            contentWidth = 1280,
            contentHeight = 720,
            maxEncoderWidth = 1280,
            maxEncoderHeight = 720
        )
        assertValidAlignedBounds(exact16Bounds, maxEncoderWidth = 1280, maxEncoderHeight = 720)
        assertEquals(1280, exact16Bounds.width)
        assertEquals(720, exact16Bounds.height)

        // Extreme aspect ratio still respects 16px minimum floor
        val ultraWide = CaptureLaunchHelper.computeAspectFittedBounds(
            contentWidth = 10000,
            contentHeight = 16,
            maxEncoderWidth = 1072,
            maxEncoderHeight = 2400
        )
        assertValidAlignedBounds(ultraWide, maxEncoderWidth = 1072, maxEncoderHeight = 2400)
        assertEquals(1072, ultraWide.width)
        assertEquals(16, ultraWide.height)
    }

    @Test
    fun `zero or negative dimensions and tiny encoder bounds are guarded safely`() {
        val zeroContent = CaptureLaunchHelper.computeAspectFittedBounds(
            contentWidth = 0,
            contentHeight = 0,
            maxEncoderWidth = 1072,
            maxEncoderHeight = 2400
        )
        assertValidAlignedBounds(zeroContent, maxEncoderWidth = 1072, maxEncoderHeight = 2400)
        assertEquals(1072, zeroContent.width)
        assertEquals(2400, zeroContent.height)

        val negativeWidth = CaptureLaunchHelper.computeAspectFittedBounds(
            contentWidth = -400,
            contentHeight = 1080,
            maxEncoderWidth = 1080,
            maxEncoderHeight = 1920
        )
        assertValidAlignedBounds(negativeWidth, maxEncoderWidth = 1080, maxEncoderHeight = 1920)
        assertEquals(1072, negativeWidth.width)
        assertEquals(1920, negativeWidth.height)

        val negativeHeight = CaptureLaunchHelper.computeAspectFittedBounds(
            contentWidth = 1080,
            contentHeight = -1,
            maxEncoderWidth = 720,
            maxEncoderHeight = 1600
        )
        assertValidAlignedBounds(negativeHeight, maxEncoderWidth = 720, maxEncoderHeight = 1600)
        assertEquals(720, negativeHeight.width)
        assertEquals(1600, negativeHeight.height)

        val tinyEncoder = CaptureLaunchHelper.computeAspectFittedBounds(
            contentWidth = 0,
            contentHeight = -10,
            maxEncoderWidth = 0,
            maxEncoderHeight = -20
        )
        assertValidAlignedBounds(tinyEncoder, maxEncoderWidth = 16, maxEncoderHeight = 16)
        assertEquals(16, tinyEncoder.width)
        assertEquals(16, tinyEncoder.height)

        val sub16Encoder = CaptureLaunchHelper.computeAspectFittedBounds(
            contentWidth = 1920,
            contentHeight = 1080,
            maxEncoderWidth = 8,
            maxEncoderHeight = 12
        )
        assertValidAlignedBounds(sub16Encoder, maxEncoderWidth = 16, maxEncoderHeight = 16)
        assertEquals(16, sub16Encoder.width)
        assertEquals(16, sub16Encoder.height)
    }

    @Test
    fun `resolveVirtualDisplayResizeBounds keeps exact encoder size for matching fullscreen aspect`() {
        // 1080x2400 phone with 1072x2400 encoder must NOT shrink VirtualDisplay to 1072x2368
        val fhdPortrait = CaptureLaunchHelper.resolveVirtualDisplayResizeBounds(
            contentWidth = 1080,
            contentHeight = 2400,
            initialContentWidth = 1080,
            initialContentHeight = 2400,
            maxEncoderWidth = 1072,
            maxEncoderHeight = 2400
        )
        assertEquals(1072, fhdPortrait.width)
        assertEquals(2400, fhdPortrait.height)

        // 1440x3120 screen scaled to 1080x2340 config (1072x2336 encoder) keeps 1072x2336
        val qhdScaled = CaptureLaunchHelper.resolveVirtualDisplayResizeBounds(
            contentWidth = 1440,
            contentHeight = 3120,
            initialContentWidth = 1080,
            initialContentHeight = 2340,
            maxEncoderWidth = 1072,
            maxEncoderHeight = 2336
        )
        assertEquals(1072, qhdScaled.width)
        assertEquals(2336, qhdScaled.height)

        // 1220x2712 screen with integer division rounding to 1080x2400 keeps 1072x2400
        val fractionalScaled = CaptureLaunchHelper.resolveVirtualDisplayResizeBounds(
            contentWidth = 1220,
            contentHeight = 2712,
            initialContentWidth = 1080,
            initialContentHeight = 2400,
            maxEncoderWidth = 1072,
            maxEncoderHeight = 2400
        )
        assertEquals(1072, fractionalScaled.width)
        assertEquals(2400, fractionalScaled.height)
    }

    @Test
    fun `resolveVirtualDisplayResizeBounds still fits rotation and split screen changes`() {
        val rotatedLandscape = CaptureLaunchHelper.resolveVirtualDisplayResizeBounds(
            contentWidth = 2400,
            contentHeight = 1080,
            initialContentWidth = 1080,
            initialContentHeight = 2400,
            maxEncoderWidth = 1072,
            maxEncoderHeight = 2400
        )
        assertEquals(1072, rotatedLandscape.width)
        assertEquals(480, rotatedLandscape.height)

        val splitScreen = CaptureLaunchHelper.resolveVirtualDisplayResizeBounds(
            contentWidth = 1080,
            contentHeight = 1180,
            initialContentWidth = 1080,
            initialContentHeight = 2400,
            maxEncoderWidth = 1072,
            maxEncoderHeight = 2400
        )
        assertEquals(1072, splitScreen.width)
        assertEquals(1168, splitScreen.height)
    }
}
