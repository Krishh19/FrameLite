package com.framelite.recorder.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LosslessVideoTrimmerTest {

    @Test
    fun `validateAndClampRangeUs converts valid millisecond bounds to microseconds`() {
        val range = LosslessVideoTrimmer.validateAndClampRangeUs(
            startMs = 2_500L,
            endMs = 9_000L,
            totalDurationMs = 15_000L
        )
        assertEquals(2_500_000L, range.startUs)
        assertEquals(9_000_000L, range.endUs)
        assertEquals(6_500_000L, range.durationUs)
    }

    @Test
    fun `validateAndClampRangeUs clamps negative start and out of bounds end`() {
        val range = LosslessVideoTrimmer.validateAndClampRangeUs(
            startMs = -1_500L,
            endMs = 25_000L,
            totalDurationMs = 12_000L
        )
        assertEquals(0L, range.startUs)
        assertEquals(12_000_000L, range.endUs)
        assertEquals(12_000_000L, range.durationUs)
    }

    @Test
    fun `validateAndClampRangeUs enforces end greater than start and minimum duration`() {
        assertThrows(IllegalArgumentException::class.java) {
            LosslessVideoTrimmer.validateAndClampRangeUs(
                startMs = 5_000L,
                endMs = 5_000L,
                totalDurationMs = 10_000L
            )
        }

        assertThrows(IllegalArgumentException::class.java) {
            LosslessVideoTrimmer.validateAndClampRangeUs(
                startMs = 7_000L,
                endMs = 3_000L,
                totalDurationMs = 10_000L
            )
        }

        assertThrows(IllegalArgumentException::class.java) {
            LosslessVideoTrimmer.validateAndClampRangeUs(
                startMs = 2_000L,
                endMs = 2_999L,
                totalDurationMs = 10_000L,
                minDurationMs = 1_000L
            )
        }

        // Exact minimum boundary passes cleanly
        val exactMin = LosslessVideoTrimmer.validateAndClampRangeUs(
            startMs = 2_000L,
            endMs = 3_000L,
            totalDurationMs = 10_000L,
            minDurationMs = 1_000L
        )
        assertEquals(1_000_000L, exactMin.durationUs)
    }

    @Test
    fun `normalizeSamplePtsUs anchors at zero and preserves strict monotonicity`() {
        val anchorUs = 5_000_000L

        val first = LosslessVideoTrimmer.normalizeSamplePtsUs(
            samplePtsUs = 5_000_000L,
            anchorSyncPtsUs = anchorUs
        )
        assertEquals(0L, first)

        // Pre-anchor audio/video sample clamps to 0 unless preceded by lastNormalizedPtsUs
        val preAnchor = LosslessVideoTrimmer.normalizeSamplePtsUs(
            samplePtsUs = 4_950_000L,
            anchorSyncPtsUs = anchorUs
        )
        assertEquals(0L, preAnchor)

        // Normal progression relative to anchor
        val second = LosslessVideoTrimmer.normalizeSamplePtsUs(
            samplePtsUs = 5_016_666L,
            anchorSyncPtsUs = anchorUs,
            lastNormalizedPtsUs = first
        )
        assertEquals(16_666L, second)

        // Duplicate or slightly regressed sample PTS increments monotonically
        val nonDecreasing = LosslessVideoTrimmer.normalizeSamplePtsUs(
            samplePtsUs = 5_016_666L,
            anchorSyncPtsUs = anchorUs,
            lastNormalizedPtsUs = second
        )
        assertEquals(16_667L, nonDecreasing)
    }

    @Test
    fun `buildTrimmedDisplayName appends trimmed suffix cleanly`() {
        assertEquals(
            "FrameLite_20261217_60fps_trimmed.mp4",
            LosslessVideoTrimmer.buildTrimmedDisplayName("FrameLite_20261217_60fps.mp4")
        )
        assertEquals(
            "Clip_trimmed.mp4",
            LosslessVideoTrimmer.buildTrimmedDisplayName("  Clip.MP4  ")
        )
        assertEquals(
            "CustomName_trimmed.mp4",
            LosslessVideoTrimmer.buildTrimmedDisplayName("CustomName")
        )
        assertEquals(
            "FrameLite_trimmed.mp4",
            LosslessVideoTrimmer.buildTrimmedDisplayName("   ")
        )
    }
}
