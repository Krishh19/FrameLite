package com.framelite.recorder.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ZeroAllocAudioMixerTest {

    @Test
    fun `mixQ8InPlace scales primary and secondary by Q8 gain and sums accurately`() {
        val primary = shortArrayOf(1000, -1000, 256, -256)
        val secondary = shortArrayOf(500, -500, 512, 256)
        val out = ShortArray(4)

        val count = ZeroAllocAudioMixer.mixQ8InPlace(
            primary = primary,
            primaryCount = 4,
            secondary = secondary,
            secondaryCount = 4,
            out = out,
            primaryGainQ8 = ZeroAllocAudioMixer.GAIN_Q8,
            secondaryGainQ8 = ZeroAllocAudioMixer.GAIN_Q8
        )

        assertEquals(4, count)
        // (1000 * 204) shr 8 = 796; (500 * 204) shr 8 = 398 -> 1194
        assertEquals(1194.toShort(), out[0])
        // (-1000 * 204) shr 8 = -797; (-500 * 204) shr 8 = -399 -> -1196
        assertEquals((-1196).toShort(), out[1])
        // (256 * 204) shr 8 = 204; (512 * 204) shr 8 = 408 -> 612
        assertEquals(612.toShort(), out[2])
        // (-256 * 204) shr 8 = -204; (256 * 204) shr 8 = 204 -> 0
        assertEquals(0.toShort(), out[3])
    }

    @Test
    fun `mixQ8InPlace clamps positive and negative overflow to Short bounds`() {
        val primary = shortArrayOf(Short.MAX_VALUE, Short.MIN_VALUE, 30_000, -30_000)
        val secondary = shortArrayOf(Short.MAX_VALUE, Short.MIN_VALUE, 30_000, -30_000)
        val out = ShortArray(4)

        val count = ZeroAllocAudioMixer.mixQ8InPlace(
            primary = primary,
            primaryCount = 4,
            secondary = secondary,
            secondaryCount = 4,
            out = out,
            primaryGainQ8 = ZeroAllocAudioMixer.GAIN_Q8,
            secondaryGainQ8 = ZeroAllocAudioMixer.GAIN_Q8
        )

        assertEquals(4, count)
        assertEquals(Short.MAX_VALUE, out[0])
        assertEquals(Short.MIN_VALUE, out[1])
        assertEquals(Short.MAX_VALUE, out[2])
        assertEquals(Short.MIN_VALUE, out[3])
    }

    @Test
    fun `mixQ8InPlace clamps even under unity Q8 gain 256`() {
        val primary = shortArrayOf(25_000, -25_000)
        val secondary = shortArrayOf(25_000, -25_000)
        val out = ShortArray(2)

        ZeroAllocAudioMixer.mixQ8InPlace(
            primary = primary,
            primaryCount = 2,
            secondary = secondary,
            secondaryCount = 2,
            out = out,
            primaryGainQ8 = 256,
            secondaryGainQ8 = 256
        )

        assertEquals(Short.MAX_VALUE, out[0])
        assertEquals(Short.MIN_VALUE, out[1])
    }

    @Test
    fun `mixQ8InPlace treats missing secondary samples as silence`() {
        val primary = shortArrayOf(2560, 2560, 2560, 2560)
        val secondary = shortArrayOf(2560, 2560)
        val out = ShortArray(4)

        val count = ZeroAllocAudioMixer.mixQ8InPlace(
            primary = primary,
            primaryCount = 4,
            secondary = secondary,
            secondaryCount = 1, // only index 0 has secondary audio
            out = out,
            primaryGainQ8 = 256,
            secondaryGainQ8 = 256
        )

        assertEquals(4, count)
        assertEquals(5120.toShort(), out[0])
        assertEquals(2560.toShort(), out[1])
        assertEquals(2560.toShort(), out[2])
        assertEquals(2560.toShort(), out[3])
    }

    @Test
    fun `mixQ8InPlace works safely in place and bounds counts`() {
        val primaryAndOut = shortArrayOf(1024, -1024, 512, 999)
        val secondary = shortArrayOf(1024, -1024)

        val count = ZeroAllocAudioMixer.mixQ8InPlace(
            primary = primaryAndOut,
            primaryCount = 10, // exceeds array size -> clamped to 4
            secondary = secondary,
            secondaryCount = -5, // negative -> clamped to 0
            out = primaryAndOut,
            primaryGainQ8 = 128,
            secondaryGainQ8 = 256
        )

        assertEquals(4, count)
        assertEquals(512.toShort(), primaryAndOut[0])
        assertEquals((-512).toShort(), primaryAndOut[1])
        assertEquals(256.toShort(), primaryAndOut[2])
        assertEquals(499.toShort(), primaryAndOut[3])
    }

    @Test
    fun `audioPtsTracker maintains steady 48kHz pacing and slews minor clock drift`() {
        val tracker = AudioPtsTracker(sampleRate = 48_000)
        val chunkUs = (1024L * 1_000_000L) / 48_000L // 21_333 us

        val pts0 = tracker.nextChunkPtsUs(1024, captureEndClockUs = chunkUs)
        assertEquals(0L, pts0)
        tracker.commitSamples(1024, pts0)

        val pts1 = tracker.nextChunkPtsUs(1024, captureEndClockUs = chunkUs * 2)
        assertEquals(chunkUs, pts1)
        tracker.commitSamples(1024, pts1)

        // Simulate 12ms positive drift (> 8ms threshold, < 30ms snap threshold)
        val pts2 = tracker.nextChunkPtsUs(1024, captureEndClockUs = chunkUs * 3 + 12_000L)
        assertTrue("Expected slewed PTS ahead of nominal", pts2 > (2048L * 1_000_000L) / 48_000L)
        assertTrue("Expected slew rather than full 12ms jump", pts2 < (2048L * 1_000_000L) / 48_000L + 12_000L)
        tracker.commitSamples(1024, pts2)
        assertEquals(pts2, tracker.lastQueuedPtsUs())
    }

    @Test
    fun `audioPtsTracker stays strictly monotonic across large backward jumps and resets cleanly`() {
        val tracker = AudioPtsTracker(sampleRate = 48_000)
        val pts0 = tracker.nextChunkPtsUs(1024, captureEndClockUs = 50_000L)
        tracker.commitSamples(1024, pts0)

        // Backward jump > 30ms triggers snap, clamped by monotonic floor
        val pts1 = tracker.nextChunkPtsUs(1024, captureEndClockUs = 21_333L)
        assertTrue(pts1 > pts0)

        tracker.reset()
        assertEquals(-1L, tracker.lastQueuedPtsUs())
        val freshPts = tracker.nextChunkPtsUs(1024, captureEndClockUs = 21_333L)
        assertEquals(0L, freshPts)
    }
}
