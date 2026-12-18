package com.framelite.recorder.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test
    fun `mixQ8InPlace supports asymmetric gains and 150 percent boost with clamping`() {
        val primary = shortArrayOf(1024, -1024, 25_000, -25_000)
        val secondary = shortArrayOf(1024, -512, 10_000, -10_000)
        val out = ShortArray(4)

        // Asymmetric: primary 150% (306 Q8 -> ~1.195x), secondary 50% (102 Q8 -> ~0.398x)
        val count = ZeroAllocAudioMixer.mixQ8InPlace(
            primary = primary,
            primaryCount = 4,
            secondary = secondary,
            secondaryCount = 4,
            out = out,
            primaryGainQ8 = 306,
            secondaryGainQ8 = 102
        )

        assertEquals(4, count)
        // (1024 * 306) shr 8 = 1224; (1024 * 102) shr 8 = 408 -> 1632
        assertEquals(1632.toShort(), out[0])
        // (-1024 * 306) shr 8 = -1224; (-512 * 102) shr 8 = -204 -> -1428
        assertEquals((-1428).toShort(), out[1])
        // (25000 * 306) shr 8 = 29882; (10000 * 102) shr 8 = 3984 -> 33866 -> clamped 32767
        assertEquals(Short.MAX_VALUE, out[2])
        // (-25000 * 306) shr 8 = -29883; (-10000 * 102) shr 8 = -3985 -> -33868 -> clamped -32768
        assertEquals(Short.MIN_VALUE, out[3])
    }

    @Test
    fun `mixQ8InPlace handles muted primary or muted secondary zero gain cleanly`() {
        val mic = shortArrayOf(2048, -4096, 30_000, -30_000)
        val internal = shortArrayOf(1024, 512, -2048, 256)
        val out = ShortArray(4)

        // Mic muted (primaryGainQ8 = 0) while internal audio stays active at 100% (204 Q8)
        ZeroAllocAudioMixer.mixQ8InPlace(
            primary = mic,
            primaryCount = 4,
            secondary = internal,
            secondaryCount = 4,
            out = out,
            primaryGainQ8 = 0,
            secondaryGainQ8 = ZeroAllocAudioMixer.GAIN_Q8
        )
        assertEquals(((1024 * 204) shr 8).toShort(), out[0])
        assertEquals(((512 * 204) shr 8).toShort(), out[1])
        assertEquals(((-2048 * 204) shr 8).toShort(), out[2])
        assertEquals(((256 * 204) shr 8).toShort(), out[3])

        // Internal muted (secondaryGainQ8 = 0) while mic stays active at max gain 384 Q8 (1.5x)
        ZeroAllocAudioMixer.mixQ8InPlace(
            primary = mic,
            primaryCount = 4,
            secondary = internal,
            secondaryCount = 4,
            out = out,
            primaryGainQ8 = 384,
            secondaryGainQ8 = 0
        )
        assertEquals(((2048 * 384) shr 8).toShort(), out[0])
        assertEquals(((-4096 * 384) shr 8).toShort(), out[1])
        assertEquals(Short.MAX_VALUE, out[2]) // (30000 * 384) shr 8 = 45000 -> 32767
        assertEquals(Short.MIN_VALUE, out[3]) // (-30000 * 384) shr 8 = -45000 -> -32768

        // Both muted (gain = 0) -> pure silence
        ZeroAllocAudioMixer.mixQ8InPlace(
            primary = mic,
            primaryCount = 4,
            secondary = internal,
            secondaryCount = 4,
            out = out,
            primaryGainQ8 = 0,
            secondaryGainQ8 = 0
        )
        for (sample in out) {
            assertEquals(0.toShort(), sample)
        }
    }

    @Test
    fun `audioPtsTracker returns NONE in deadband and slew band without insert or drop`() {
        val tracker = AudioPtsTracker(sampleRate = 48_000)
        val chunkUs = (1024L * 1_000_000L) / 48_000L // 21_333 us

        val pts0 = tracker.nextChunkPtsUs(1024, captureEndClockUs = chunkUs)
        assertEquals(DriftCorrection.NONE, tracker.lastCorrection)
        tracker.commitSamples(1024, pts0)

        // +8_000 us drift stays in deadband (exact nominal PTS, no slew)
        val correctionDeadband = tracker.evaluateChunk(1024, captureEndClockUs = chunkUs * 2 + 8_000L)
        assertEquals(DriftCorrection.NONE, correctionDeadband)
        assertEquals(chunkUs, tracker.pendingPtsUs)
        tracker.commitSamples(1024, tracker.pendingPtsUs)

        // +39_999 us drift (< 40ms threshold) slews gently without inserting silent chunk
        val nominal2 = (2048L * 1_000_000L) / 48_000L
        val correctionSlew = tracker.evaluateChunk(1024, captureEndClockUs = nominal2 + chunkUs + 39_999L)
        assertEquals(DriftCorrection.NONE, correctionSlew)
        assertEquals(nominal2 + 39_999L / 8L, tracker.pendingPtsUs)
    }

    @Test
    fun `audioPtsTracker emits INSERT_SILENT_CHUNK when audio lags wall clock by at least 40ms`() {
        val tracker = AudioPtsTracker(sampleRate = 48_000)
        val chunkUs = (1024L * 1_000_000L) / 48_000L

        val pts0 = tracker.nextChunkPtsUs(1024, captureEndClockUs = chunkUs)
        tracker.commitSamples(1024, pts0)

        val pts1 = tracker.nextChunkPtsUs(1024, captureEndClockUs = chunkUs * 2)
        tracker.commitSamples(1024, pts1)

        // Audio lags wall-clock by exactly +40_000 us -> INSERT_SILENT_CHUNK
        val nominal2 = (2048L * 1_000_000L) / 48_000L
        val clockEnd2 = nominal2 + chunkUs + 40_000L
        val correction = tracker.evaluateChunk(1024, captureEndClockUs = clockEnd2)
        assertEquals(DriftCorrection.INSERT_SILENT_CHUNK, correction)

        val silentPts = tracker.pendingPtsUs
        assertTrue(silentPts > pts1)
        tracker.commitSamples(1024, silentPts)

        val postInsertPts = tracker.nextChunkPtsUsAfterSilentInsert(1024, captureEndClockUs = clockEnd2)
        assertTrue("Current chunk PTS must remain strictly after inserted silent chunk", postInsertPts > silentPts)
        tracker.commitSamples(1024, postInsertPts)
        assertEquals(postInsertPts, tracker.lastQueuedPtsUs())
    }

    @Test
    fun `audioPtsTracker emits DROP_CURRENT_CHUNK when audio runs ahead by at least 40ms`() {
        val tracker = AudioPtsTracker(sampleRate = 48_000)
        val chunkUs = (1024L * 1_000_000L) / 48_000L

        // Anchor around 100_000 us so negative clock deltas stay >= 0
        val baseUs = 100_000L
        val pts0 = tracker.nextChunkPtsUs(1024, captureEndClockUs = baseUs + chunkUs)
        tracker.commitSamples(1024, pts0)

        val pts1 = tracker.nextChunkPtsUs(1024, captureEndClockUs = baseUs + chunkUs * 2)
        tracker.commitSamples(1024, pts1)

        // Nominal pts2 would be baseUs + chunkUs*2. Simulate captureStartClockUs 40_000 us earlier -> -40_000 us drift
        val nominal2 = baseUs + (2048L * 1_000_000L) / 48_000L
        val aheadClockEnd = nominal2 + chunkUs - 40_000L
        val correction = tracker.evaluateChunk(1024, captureEndClockUs = aheadClockEnd)
        assertEquals(DriftCorrection.DROP_CURRENT_CHUNK, correction)

        // Caller drops this chunk (no commitSamples); next chunk arrives 1 chunk later on wall clock
        val nextCorrection = tracker.evaluateChunk(1024, captureEndClockUs = aheadClockEnd + chunkUs)
        assertEquals(DriftCorrection.NONE, nextCorrection)
        assertTrue("Next committed chunk PTS must stay strictly monotonic", tracker.pendingPtsUs > pts1)
    }

    @Test
    fun `audioPtsTracker enforces cooldown across sustained drift and preserves strict monotonic PTS`() {
        val tracker = AudioPtsTracker(sampleRate = 48_000)
        val chunkUs = (1024L * 1_000_000L) / 48_000L
        val cooldown = AudioPtsTracker.DRIFT_CORRECTION_COOLDOWN_CHUNKS

        var lastCommittedPts = tracker.nextChunkPtsUs(1024, captureEndClockUs = 1_000_000L + chunkUs)
        tracker.commitSamples(1024, lastCommittedPts)

        // Sustained +150ms lag (wall clock jumps ahead by 150ms relative to samples fed)
        var wallClockEndUs = 1_000_000L + chunkUs * 2 + 150_000L
        val firstLagAction = tracker.evaluateChunk(1024, wallClockEndUs)
        assertEquals(DriftCorrection.INSERT_SILENT_CHUNK, firstLagAction)
        assertTrue(tracker.pendingPtsUs > lastCommittedPts)
        tracker.commitSamples(1024, tracker.pendingPtsUs)
        lastCommittedPts = tracker.pendingPtsUs
        val currentPts = tracker.nextChunkPtsUsAfterSilentInsert(1024, wallClockEndUs)
        assertTrue(currentPts > lastCommittedPts)
        tracker.commitSamples(1024, currentPts)
        lastCommittedPts = currentPts

        // During cooldown, sustained >=40ms lag must not burst additional silent insertions
        for (i in 0 until cooldown) {
            wallClockEndUs += chunkUs
            val duringCooldown = tracker.evaluateChunk(1024, wallClockEndUs)
            assertEquals("Expected NONE during cooldown chunk $i", DriftCorrection.NONE, duringCooldown)
            assertTrue(tracker.pendingPtsUs > lastCommittedPts)
            tracker.commitSamples(1024, tracker.pendingPtsUs)
            lastCommittedPts = tracker.pendingPtsUs
        }

        // Once cooldown expires, remaining >=40ms lag triggers another single INSERT_SILENT_CHUNK
        wallClockEndUs += chunkUs
        val afterCooldownLagAction = tracker.evaluateChunk(1024, wallClockEndUs)
        assertEquals(DriftCorrection.INSERT_SILENT_CHUNK, afterCooldownLagAction)

        // Reset and verify sustained -150ms lead cooldown for DROP_CURRENT_CHUNK
        tracker.reset()
        lastCommittedPts = tracker.nextChunkPtsUs(1024, captureEndClockUs = 2_000_000L + chunkUs)
        tracker.commitSamples(1024, lastCommittedPts)

        var aheadClockEndUs = 2_000_000L + chunkUs * 2 - 150_000L
        assertEquals(DriftCorrection.DROP_CURRENT_CHUNK, tracker.evaluateChunk(1024, aheadClockEndUs))

        for (i in 0 until cooldown) {
            aheadClockEndUs += chunkUs
            val duringCooldown = tracker.evaluateChunk(1024, aheadClockEndUs)
            assertEquals("Expected NONE during drop cooldown chunk $i", DriftCorrection.NONE, duringCooldown)
            assertTrue(tracker.pendingPtsUs > lastCommittedPts)
            tracker.commitSamples(1024, tracker.pendingPtsUs)
            lastCommittedPts = tracker.pendingPtsUs
        }

        aheadClockEndUs += chunkUs
        assertEquals(DriftCorrection.DROP_CURRENT_CHUNK, tracker.evaluateChunk(1024, aheadClockEndUs))
    }

    @Test
    fun `isSilentPcmChunk evaluates only sampleCount elements`() {
        val zeros = ShortArray(1024)
        assertTrue(ZeroAllocAudioMixer.isSilentPcmChunk(zeros, 1024))
        assertTrue(ZeroAllocAudioMixer.isSilentPcmChunk(zeros, 0))
        assertTrue(ZeroAllocAudioMixer.isSilentPcmChunk(zeros, -1))

        val staleTail = ShortArray(1024).apply {
            this[16] = 42
        }
        assertTrue("Stale samples beyond sampleCount must be ignored", ZeroAllocAudioMixer.isSilentPcmChunk(staleTail, 16))
        assertFalse(ZeroAllocAudioMixer.isSilentPcmChunk(staleTail, 17))
        assertFalse(ZeroAllocAudioMixer.isSilentPcmChunk(staleTail, 5000))
    }

    @Test
    fun `silentInternalAudioTracker triggers once at 235 consecutive silent chunks`() {
        val tracker = SilentInternalAudioTracker()
        val silent = ShortArray(ZeroAllocAudioMixer.SAMPLES_PER_CHUNK)

        for (i in 1 until ZeroAllocAudioMixer.SILENT_INTERNAL_CHUNK_THRESHOLD) {
            val count = if (i % 5 == 0) 0 else silent.size
            assertFalse("Must not trigger on chunk $i", tracker.onInternalAudioChunk(silent, count, isPaused = false))
            assertEquals(i, tracker.consecutiveSilentInternalChunks)
            assertFalse(tracker.silentInternalHintSent)
        }

        // Chunk #235 triggers once
        assertTrue(tracker.onInternalAudioChunk(silent, silent.size, isPaused = false))
        assertEquals(ZeroAllocAudioMixer.SILENT_INTERNAL_CHUNK_THRESHOLD, tracker.consecutiveSilentInternalChunks)
        assertTrue(tracker.silentInternalHintSent)

        // Subsequent silent chunks never re-trigger in the same session
        for (i in 0 until 20) {
            assertFalse(tracker.onInternalAudioChunk(silent, silent.size, isPaused = false))
        }

        // Reset restores clean per-session detection
        tracker.reset()
        assertEquals(0, tracker.consecutiveSilentInternalChunks)
        assertFalse(tracker.silentInternalHintSent)
    }

    @Test
    fun `silentInternalAudioTracker resets counter on any non-zero sample`() {
        val tracker = SilentInternalAudioTracker()
        val silent = ShortArray(ZeroAllocAudioMixer.SAMPLES_PER_CHUNK)
        val nonZeroTail = ShortArray(ZeroAllocAudioMixer.SAMPLES_PER_CHUNK).apply {
            this[lastIndex] = -1
        }

        repeat(234) {
            assertFalse(tracker.onInternalAudioChunk(silent, silent.size, isPaused = false))
        }
        assertEquals(234, tracker.consecutiveSilentInternalChunks)

        // Any non-zero internal sample immediately resets counter
        assertFalse(tracker.onInternalAudioChunk(nonZeroTail, nonZeroTail.size, isPaused = false))
        assertEquals(0, tracker.consecutiveSilentInternalChunks)
        assertFalse(tracker.silentInternalHintSent)

        // Must now observe full 235 consecutive silent chunks again to trigger
        repeat(234) {
            assertFalse(tracker.onInternalAudioChunk(silent, silent.size, isPaused = false))
        }
        assertTrue(tracker.onInternalAudioChunk(silent, silent.size, isPaused = false))
    }

    @Test
    fun `silentInternalAudioTracker does not increment or trigger while paused`() {
        val tracker = SilentInternalAudioTracker()
        val silent = ShortArray(ZeroAllocAudioMixer.SAMPLES_PER_CHUNK)

        // Pausing from start for > 5 seconds (500 chunks) must never trigger
        repeat(500) {
            assertFalse(tracker.onInternalAudioChunk(silent, silent.size, isPaused = true))
        }
        assertEquals(0, tracker.consecutiveSilentInternalChunks)
        assertFalse(tracker.silentInternalHintSent)

        // Accumulate 100 active silent chunks, then pause for another 300 chunks
        repeat(100) {
            assertFalse(tracker.onInternalAudioChunk(silent, silent.size, isPaused = false))
        }
        assertEquals(100, tracker.consecutiveSilentInternalChunks)

        repeat(300) {
            assertFalse(tracker.onInternalAudioChunk(silent, silent.size, isPaused = true))
        }
        assertEquals(100, tracker.consecutiveSilentInternalChunks)
        assertFalse(tracker.silentInternalHintSent)

        // Remaining 135 active silent chunks complete threshold cleanly
        repeat(134) {
            assertFalse(tracker.onInternalAudioChunk(silent, silent.size, isPaused = false))
        }
        assertTrue(tracker.onInternalAudioChunk(silent, silent.size, isPaused = false))
        assertTrue(tracker.silentInternalHintSent)
    }

    @Test
    fun `silentChunkPacer advances at steady 48kHz intervals and resets after overrun`() {
        val pacer = SilentChunkPacer()
        val chunkNs = (1024L * 1_000_000_000L) / 48_000L

        val d0 = pacer.nextDeadlineNs(sampleRate = 48_000, chunkSamples = 1024, nowNs = 1_000_000L)
        assertEquals(1_000_000L + chunkNs, d0)
        pacer.recordPacedSamples(1024)

        val d1 = pacer.nextDeadlineNs(sampleRate = 48_000, chunkSamples = 1024, nowNs = d0)
        assertEquals(1_000_000L + (2048L * 1_000_000_000L) / 48_000L, d1)
        pacer.recordPacedSamples(1024)

        // Simulated overrun resets pacing origin cleanly to nowNs
        val overrunNow = d1 + 100_000_000L
        val d2 = pacer.nextDeadlineNs(sampleRate = 48_000, chunkSamples = 1024, nowNs = overrunNow)
        assertEquals(overrunNow + chunkNs, d2)
    }
}
