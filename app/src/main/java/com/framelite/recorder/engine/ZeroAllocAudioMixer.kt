package com.framelite.recorder.engine

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.util.Log
import com.framelite.recorder.model.AudioCaptureMode
import com.framelite.recorder.model.RecordingConfig
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

/**
 * Drift correction action emitted by [AudioPtsTracker] without heap allocations.
 */
internal enum class DriftCorrection {
    NONE,
    INSERT_SILENT_CHUNK,
    DROP_CURRENT_CHUNK
}

/**
 * Pure sample-based audio PTS tracker anchored to [MonotonicPtsClock] / [MuxerSyncController].
 * Slews gentle crystal clock drift in (8 ms, 40 ms) and emits rate-limited chunk
 * insert/drop corrections at +/-40 ms while preserving strict monotonicity and zero allocations.
 */
internal class AudioPtsTracker(private val sampleRate: Int) {
    companion object {
        const val DRIFT_SLEW_THRESHOLD_US = 8_000L
        const val DRIFT_CORRECTION_THRESHOLD_US = 40_000L
        const val DRIFT_CORRECTION_COOLDOWN_CHUNKS = 10
    }

    private var hasAnchor = false
    private var anchorUs = 0L
    private var totalSamplesFed = 0L
    private var lastInputPtsUs = -1L
    private var driftCooldownChunks = 0

    var pendingPtsUs: Long = 0L
        private set

    var lastCorrection: DriftCorrection = DriftCorrection.NONE
        private set

    fun reset() {
        hasAnchor = false
        anchorUs = 0L
        totalSamplesFed = 0L
        lastInputPtsUs = -1L
        driftCooldownChunks = 0
        pendingPtsUs = 0L
        lastCorrection = DriftCorrection.NONE
    }

    /**
     * Evaluates wall-clock drift for the next captured chunk:
     * - `driftUs = captureStartClockUs - nominalPtsUs`
     * - Positive drift >= +40 ms: audio lags behind wall-clock -> [DriftCorrection.INSERT_SILENT_CHUNK]
     * - Negative drift <= -40 ms: audio runs ahead of wall-clock -> [DriftCorrection.DROP_CURRENT_CHUNK]
     * - (8 ms, 40 ms): gentle `driftUs / 8` slew
     */
    fun evaluateChunk(sampleCount: Int, captureEndClockUs: Long): DriftCorrection {
        val safeRate = safeSampleRate()
        val captureStartClockUs = computeCaptureStartClockUs(sampleCount, captureEndClockUs, safeRate)

        if (!hasAnchor) {
            anchorUs = captureStartClockUs
            totalSamplesFed = 0L
            hasAnchor = true
        }

        var ptsUs = anchorUs + (totalSamplesFed * 1_000_000L) / safeRate
        val driftUs = captureStartClockUs - ptsUs

        var correction = DriftCorrection.NONE
        if (driftUs >= DRIFT_CORRECTION_THRESHOLD_US) {
            if (driftCooldownChunks == 0) {
                correction = DriftCorrection.INSERT_SILENT_CHUNK
                driftCooldownChunks = DRIFT_CORRECTION_COOLDOWN_CHUNKS
            } else {
                driftCooldownChunks--
            }
        } else if (driftUs <= -DRIFT_CORRECTION_THRESHOLD_US) {
            if (driftCooldownChunks == 0) {
                correction = DriftCorrection.DROP_CURRENT_CHUNK
                driftCooldownChunks = DRIFT_CORRECTION_COOLDOWN_CHUNKS
            } else {
                driftCooldownChunks--
            }
        } else {
            if (driftCooldownChunks > 0) {
                driftCooldownChunks--
            }
            if (driftUs > DRIFT_SLEW_THRESHOLD_US || driftUs < -DRIFT_SLEW_THRESHOLD_US) {
                anchorUs += driftUs / 8L
                ptsUs = anchorUs + (totalSamplesFed * 1_000_000L) / safeRate
            }
        }

        ptsUs = clampMonotonicPtsUs(ptsUs)
        pendingPtsUs = ptsUs
        lastCorrection = correction
        return correction
    }

    /**
     * Computes a monotonic PTS for the current captured chunk immediately after inserting
     * a silent catch-up chunk, without consuming an extra cooldown tick.
     */
    fun nextChunkPtsUsAfterSilentInsert(sampleCount: Int, captureEndClockUs: Long): Long {
        val safeRate = safeSampleRate()
        val captureStartClockUs = computeCaptureStartClockUs(sampleCount, captureEndClockUs, safeRate)

        var ptsUs = anchorUs + (totalSamplesFed * 1_000_000L) / safeRate
        val driftUs = captureStartClockUs - ptsUs
        if ((driftUs > DRIFT_SLEW_THRESHOLD_US && driftUs < DRIFT_CORRECTION_THRESHOLD_US) ||
            (driftUs < -DRIFT_SLEW_THRESHOLD_US && driftUs > -DRIFT_CORRECTION_THRESHOLD_US)
        ) {
            anchorUs += driftUs / 8L
            ptsUs = anchorUs + (totalSamplesFed * 1_000_000L) / safeRate
        }
        ptsUs = clampMonotonicPtsUs(ptsUs)
        pendingPtsUs = ptsUs
        return ptsUs
    }

    private fun safeSampleRate(): Int = if (sampleRate > 0) sampleRate else 48_000

    private fun computeCaptureStartClockUs(
        sampleCount: Int,
        captureEndClockUs: Long,
        safeRate: Int
    ): Long {
        val chunkDurationUs = (sampleCount.coerceAtLeast(0).toLong() * 1_000_000L) / safeRate
        return (captureEndClockUs - chunkDurationUs).coerceAtLeast(0L)
    }

    private fun clampMonotonicPtsUs(ptsUs: Long): Long =
        if (lastInputPtsUs >= 0L && ptsUs <= lastInputPtsUs) lastInputPtsUs + 1L else ptsUs

    fun nextChunkPtsUs(sampleCount: Int, captureEndClockUs: Long): Long {
        evaluateChunk(sampleCount, captureEndClockUs)
        return pendingPtsUs
    }

    fun commitSamples(sampleCount: Int, queuedPtsUs: Long) {
        totalSamplesFed += sampleCount.coerceAtLeast(0).toLong()
        lastInputPtsUs = queuedPtsUs
    }

    fun lastQueuedPtsUs(): Long = lastInputPtsUs
}

/**
 * Pure JVM-testable tracker that detects sustained all-zero internal audio chunks
 * (e.g., apps setting `allowAudioPlaybackCapture="false"`) without counting pause time.
 */
internal class SilentInternalAudioTracker(
    thresholdChunks: Int = ZeroAllocAudioMixer.SILENT_INTERNAL_CHUNK_THRESHOLD
) {
    private val safeThreshold = thresholdChunks.coerceAtLeast(1)

    var consecutiveSilentInternalChunks: Int = 0
        private set

    var silentInternalHintSent: Boolean = false
        private set

    fun reset() {
        consecutiveSilentInternalChunks = 0
        silentInternalHintSent = false
    }

    /**
     * Evaluates raw internal PCM samples before gain scaling.
     * Returns true once per session when [thresholdChunks] consecutive silent chunks
     * are observed while active (`!isPaused`).
     */
    fun onInternalAudioChunk(samples: ShortArray, sampleCount: Int, isPaused: Boolean): Boolean {
        if (isPaused || silentInternalHintSent) return false
        if (ZeroAllocAudioMixer.isSilentPcmChunk(samples, sampleCount)) {
            consecutiveSilentInternalChunks++
            if (consecutiveSilentInternalChunks >= safeThreshold) {
                silentInternalHintSent = true
                return true
            }
        } else {
            consecutiveSilentInternalChunks = 0
        }
        return false
    }
}

/**
 * Zero-allocation monotonic 48 kHz deadline pacer shared by silent internal capture
 * and microphone route-switch fallback.
 */
internal class SilentChunkPacer {
    private var hasOrigin = false
    private var originNs = 0L
    private var pacedSamples = 0L

    fun reset() {
        hasOrigin = false
        originNs = 0L
        pacedSamples = 0L
    }

    fun nextDeadlineNs(
        sampleRate: Int,
        chunkSamples: Int,
        nowNs: Long = System.nanoTime()
    ): Long {
        val safeRate = sampleRate.coerceAtLeast(1)
        val safeChunk = chunkSamples.coerceAtLeast(1)
        if (!hasOrigin) {
            originNs = nowNs
            pacedSamples = 0L
            hasOrigin = true
        }
        val nextSampleIndex = pacedSamples + safeChunk
        var targetDeadlineNs = originNs + (nextSampleIndex * 1_000_000_000L) / safeRate
        if (targetDeadlineNs < nowNs) {
            originNs = nowNs
            pacedSamples = 0L
            targetDeadlineNs = nowNs + (safeChunk.toLong() * 1_000_000_000L) / safeRate
        }
        return targetDeadlineNs
    }

    fun recordPacedSamples(chunkSamples: Int) {
        pacedSamples += chunkSamples.coerceAtLeast(0)
    }
}

/**
 * Pre-allocated zero-allocation descriptor identifying the active PCM output buffer
 * and sample counts for the current audio chunk.
 */
internal class ActivePcmChunk {
    var buffer: ShortArray = EMPTY_SHORT_ARRAY
        private set
    var sampleCount: Int = 0
        private set
    var validSampleCount: Int = 0
        private set

    fun set(buffer: ShortArray, sampleCount: Int, validSampleCount: Int = sampleCount) {
        this.buffer = buffer
        this.sampleCount = sampleCount
        this.validSampleCount = validSampleCount
    }

    private companion object {
        val EMPTY_SHORT_ARRAY = ShortArray(0)
    }
}

/**
 * Zero-allocation PCM audio capture & fixed-point mixer.
 * - Pre-allocates four small ShortArray buffers (~8 KB total) for the entire session.
 * - Uses blocking read on Mic as the master sample clock (with bounded route-switch recovery
 *   and silent 48 kHz fallback), or non-blocking + monotonic silent pacing in INTERNAL_ONLY mode
 *   so silent screens or route switches never deadlock or busy-spin audioThread.
 * - Writes mixed PCM directly into MediaCodec input ByteBuffers (LITTLE_ENDIAN putShort) with 0 allocations.
 */
class ZeroAllocAudioMixer(
    private val config: RecordingConfig,
    private val mediaProjection: MediaProjection,
    private val muxerSync: MuxerSyncController,
    private val onError: (String) -> Unit,
    private val onInternalAudioPossiblyBlocked: () -> Unit = {}
) {
    constructor(
        config: RecordingConfig,
        mediaProjection: MediaProjection,
        muxerSync: MuxerSyncController,
        onError: (String) -> Unit
    ) : this(config, mediaProjection, muxerSync, onError, {})

    companion object {
        private const val TAG = "ZeroAllocAudioMixer"
        const val SAMPLES_PER_CHUNK = 1024 // ~21.3 ms at 48 kHz
        const val GAIN_Q8 = 204 // 204 / 256 ≈ 0.80x headroom to prevent sum clipping
        const val UNITY_GAIN_Q8 = 256 // Exact 1.0x Q8 unity gain (zero-shift bypass)
        const val SILENT_INTERNAL_CHUNK_THRESHOLD = 235 // ~5.0 s at 1024 samples / 48 kHz
        private const val MAX_GAIN_Q8 = 384
        private const val TIMEOUT_US = 5_000L
        private const val EOS_DRAIN_TIMEOUT_NS = 500_000_000L
        private const val MAX_MIC_REINIT_RETRIES = 2
        private const val MIC_REINIT_RETRY_DELAY_NS = 40_000_000L

        /**
         * Pure zero-allocation check for whether [sampleCount] raw PCM samples are all zero.
         */
        fun isSilentPcmChunk(samples: ShortArray, sampleCount: Int): Boolean {
            val count = sampleCount.coerceIn(0, samples.size)
            for (i in 0 until count) {
                if (samples[i].toInt() != 0) return false
            }
            return true
        }

        internal fun zeroFillRange(buffer: ShortArray, startInclusive: Int, endExclusive: Int) {
            val start = startInclusive.coerceIn(0, buffer.size)
            val end = endExclusive.coerceIn(start, buffer.size)
            for (i in start until end) {
                buffer[i] = 0
            }
        }

        /**
         * Pure Q8 fixed-point single-source PCM scaling with [-32768, 32767] saturation clamping.
         * Produces bit-exact output matching [mixQ8InPlace] with a single active source while
         * avoiding secondary-buffer reads. Performs zero heap allocations.
         */
        fun scaleQ8InPlace(
            src: ShortArray,
            count: Int,
            out: ShortArray,
            gainQ8: Int = GAIN_Q8
        ): Int {
            val safeCount = count.coerceIn(0, minOf(src.size, out.size))
            if (gainQ8 == UNITY_GAIN_Q8) {
                if (src !== out) {
                    System.arraycopy(src, 0, out, 0, safeCount)
                }
                return safeCount
            }
            if (gainQ8 == 0) {
                zeroFillRange(out, 0, safeCount)
                return safeCount
            }
            for (i in 0 until safeCount) {
                val scaled = (src[i].toInt() * gainQ8) shr 8
                out[i] = scaled.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
            return safeCount
        }

        /**
         * Scales [validCount] samples from [src] into [out] using [gainQ8] and zero-pads any
         * trailing samples up to [totalCount] so 48 kHz chunk pacing remains bit-exact with
         * [mixQ8InPlace] when a non-blocking secondary read returns fewer samples than [totalCount].
         */
        internal fun scaleSingleSourceWithZeroTail(
            src: ShortArray,
            validCount: Int,
            totalCount: Int,
            out: ShortArray,
            gainQ8: Int
        ): Int {
            val safeTotal = totalCount.coerceIn(0, out.size)
            if (gainQ8 == 0) {
                zeroFillRange(out, 0, safeTotal)
                return safeTotal
            }
            val safeValid = validCount.coerceIn(0, minOf(safeTotal, src.size))
            scaleQ8InPlace(src = src, count = safeValid, out = out, gainQ8 = gainQ8)
            zeroFillRange(out, safeValid, safeTotal)
            return safeTotal
        }

        /**
         * Resolves an `INTERNAL_AND_MIC` capture chunk using single-source fast-paths when one
         * channel has zero effective gain:
         * - Primary muted/inactive + `secondaryGainQ8 == UNITY_GAIN_Q8`: selects [secondary]
         *   directly without touching [mixOut] or invoking [mixQ8InPlace].
         * - Primary muted/inactive + `secondaryGainQ8 != UNITY_GAIN_Q8`: scales only [secondary]
         *   into [mixOut] via [scaleSingleSourceWithZeroTail] without reading [primary].
         * - Secondary gain 0 + active primary: mirrors the symmetric primary-only fast-path.
         * - Otherwise runs dual-source [mixQ8InPlace].
         */
        internal fun resolveDualSourceChunk(
            primary: ShortArray,
            primaryCount: Int,
            secondary: ShortArray,
            secondaryCount: Int,
            mixOut: ShortArray,
            primaryGainQ8: Int,
            secondaryGainQ8: Int,
            outSelection: ActivePcmChunk
        ): Int {
            val count = primaryCount.coerceIn(0, minOf(primary.size, mixOut.size))
            if (count == 0) {
                outSelection.set(mixOut, 0, 0)
                return 0
            }
            val secCount = secondaryCount.coerceIn(0, minOf(count, secondary.size))

            return when {
                primaryGainQ8 == 0 -> {
                    if (secondaryGainQ8 == UNITY_GAIN_Q8) {
                        outSelection.set(secondary, count, secCount)
                    } else {
                        scaleSingleSourceWithZeroTail(
                            src = secondary,
                            validCount = secCount,
                            totalCount = count,
                            out = mixOut,
                            gainQ8 = secondaryGainQ8
                        )
                        outSelection.set(mixOut, count, count)
                    }
                    count
                }
                secondaryGainQ8 == 0 -> {
                    if (primaryGainQ8 == UNITY_GAIN_Q8) {
                        outSelection.set(primary, count, count)
                    } else {
                        scaleQ8InPlace(
                            src = primary,
                            count = count,
                            out = mixOut,
                            gainQ8 = primaryGainQ8
                        )
                        outSelection.set(mixOut, count, count)
                    }
                    count
                }
                else -> {
                    val mixed = mixQ8InPlace(
                        primary = primary,
                        primaryCount = count,
                        secondary = secondary,
                        secondaryCount = secCount,
                        out = mixOut,
                        primaryGainQ8 = primaryGainQ8,
                        secondaryGainQ8 = secondaryGainQ8
                    )
                    outSelection.set(mixOut, mixed, mixed)
                    mixed
                }
            }
        }

        /**
         * Writes [sampleCount] little-endian 16-bit PCM samples into [dest] with zero heap
         * allocations (never calling `.asShortBuffer()`). Copies up to [validSampleCount] samples
         * from [sourceBuf] and zero-pads any remaining tail up to [sampleCount].
         */
        internal fun writePcmLittleEndian(
            dest: ByteBuffer,
            sourceBuf: ShortArray,
            sampleCount: Int,
            validSampleCount: Int = sampleCount
        ): Int {
            dest.clear()
            dest.order(ByteOrder.LITTLE_ENDIAN)
            val maxCapacitySamples = (dest.capacity() / 2).coerceAtLeast(0)
            val count = sampleCount.coerceIn(0, maxCapacitySamples)
            val directCount = validSampleCount.coerceIn(0, minOf(count, sourceBuf.size))
            for (i in 0 until directCount) {
                dest.putShort(sourceBuf[i])
            }
            for (i in directCount until count) {
                dest.putShort(0)
            }
            return count
        }

        /**
         * Pure Q8 fixed-point in-place PCM mixing with [-32768, 32767] saturation clamping.
         * Performs zero heap allocations and is directly unit-testable on the JVM.
         */
        fun mixQ8InPlace(
            primary: ShortArray,
            primaryCount: Int,
            secondary: ShortArray,
            secondaryCount: Int,
            out: ShortArray,
            primaryGainQ8: Int = GAIN_Q8,
            secondaryGainQ8: Int = GAIN_Q8
        ): Int {
            val count = primaryCount.coerceIn(0, minOf(primary.size, out.size))
            val secCount = secondaryCount.coerceIn(0, secondary.size)
            for (i in 0 until count) {
                val p = (primary[i].toInt() * primaryGainQ8) shr 8
                val s = if (i < secCount) (secondary[i].toInt() * secondaryGainQ8) shr 8 else 0
                val sum = p + s
                out[i] = sum.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
            return count
        }
    }

    private val isRunning = AtomicBoolean(false)
    private val isStopping = AtomicBoolean(false)
    private val micRouteReinitRequested = AtomicBoolean(false)
    private var audioThread: Thread? = null

    private val micGainQ8 = config.micGainQ8.coerceIn(0, MAX_GAIN_Q8)
    private val internalGainQ8 = config.internalAudioGainQ8.coerceIn(0, MAX_GAIN_Q8)

    @Volatile
    private var micMuted: Boolean = false

    @Volatile
    private var micRecord: AudioRecord? = null
    private var internalRecord: AudioRecord? = null
    private var aacEncoder: MediaCodec? = null
    private val micLifecycleLock = Any()
    private var micBufferSizeBytes = 0
    private var micFallbackActive = false
    private var micConsecutiveRecoveryFailures = 0

    // Pre-allocated primitive PCM buffers (~8 KB total heap footprint)
    private val primaryBuf = ShortArray(SAMPLES_PER_CHUNK)
    private val secondaryBuf = ShortArray(SAMPLES_PER_CHUNK)
    private val mixBuf = ShortArray(SAMPLES_PER_CHUNK)
    private val silentBuf = ShortArray(SAMPLES_PER_CHUNK)
    private val activeChunk = ActivePcmChunk()

    private val paceLock = ReentrantLock()
    private val paceCondition = paceLock.newCondition()
    private val internalPacer = SilentChunkPacer()
    private val micPacer = SilentChunkPacer()

    private val ptsTracker = AudioPtsTracker(config.audioSampleRate)
    private val silentInternalTracker = SilentInternalAudioTracker()
    private var lastOutputPtsUs = -1L

    fun setMicMuted(muted: Boolean) {
        micMuted = muted
    }

    fun isMicMuted(): Boolean = micMuted

    /**
     * Thread-safe signal from AudioDeviceCallback (main thread) requesting microphone
     * route re-initialization safely inside [audioThread].
     */
    fun onAudioRouteChanged() {
        if (!config.usesMicrophone || isStopping.get()) return
        micRouteReinitRequested.set(true)
    }

    @SuppressLint("MissingPermission")
    fun prepareAndStart() {
        if (!config.hasAudio) return

        val sampleRate = config.audioSampleRate
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBufferSize = AudioRecord.getMinBufferSize(sampleRate, channelConfig, encoding)
            .coerceAtLeast(SAMPLES_PER_CHUNK * 2) * 2
        micBufferSizeBytes = minBufferSize

        try {
            if (config.usesMicrophone) {
                val mic = constructMicRecord(sampleRate, minBufferSize)
                micRecord = mic
                if (mic.state != AudioRecord.STATE_INITIALIZED) {
                    releaseAudioResources()
                    onError("Microphone AudioRecord failed to initialize (state=${mic.state})")
                    return
                }
            }

            if (config.usesInternalAudio) {
                val playbackConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()

                val internal = AudioRecord.Builder()
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(encoding)
                            .setSampleRate(sampleRate)
                            .setChannelMask(channelConfig)
                            .build()
                    )
                    .setBufferSizeInBytes(minBufferSize)
                    .setAudioPlaybackCaptureConfig(playbackConfig)
                    .build()
                internalRecord = internal
                if (internal.state != AudioRecord.STATE_INITIALIZED) {
                    releaseAudioResources()
                    onError("Internal AudioRecord failed to initialize (state=${internal.state})")
                    return
                }
            }

            val aacFormat = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                sampleRate,
                1
            ).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, config.audioBitrateBps)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, SAMPLES_PER_CHUNK * 2)
            }

            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec.configure(aacFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            aacEncoder = codec

            micRecord?.let { mic ->
                mic.startRecording()
                if (mic.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    stopAudioRecordSafely(mic)
                    releaseAudioResources()
                    onError("Microphone AudioRecord failed to start recording")
                    return
                }
            }

            internalRecord?.let { internal ->
                internal.startRecording()
                if (internal.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    stopAudioRecordSafely(micRecord)
                    stopAudioRecordSafely(internal)
                    releaseAudioResources()
                    onError("Internal AudioRecord failed to start recording")
                    return
                }
            }

            ptsTracker.reset()
            silentInternalTracker.reset()
            internalPacer.reset()
            micPacer.reset()
            micRouteReinitRequested.set(false)
            micFallbackActive = false
            micConsecutiveRecoveryFailures = 0
            lastOutputPtsUs = -1L

            isStopping.set(false)
            isRunning.set(true)
            audioThread = Thread(::audioLoop, "FrameLite-AudioMix").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize ZeroAllocAudioMixer", e)
            stopAudioRecordSafely(micRecord)
            stopAudioRecordSafely(internalRecord)
            releaseAudioResources()
            onError("Audio initialization failed: ${e.message}")
        }
    }

    private fun audioLoop() {
        val codec = aacEncoder ?: return
        val bufferInfo = MediaCodec.BufferInfo()
        var hadFatalError = false

        try {
            while (isRunning.get()) {
                val samplesRead = captureAndMixChunk()
                if (samplesRead <= 0) continue

                if (!muxerSync.isPaused) {
                    val captureEndClockUs = muxerSync.currentNormalizedPtsUs()
                    when (ptsTracker.evaluateChunk(samplesRead, captureEndClockUs)) {
                        DriftCorrection.NONE -> {
                            feedEncoder(
                                codec = codec,
                                sourceBuf = activeChunk.buffer,
                                sampleCount = activeChunk.sampleCount,
                                ptsUs = ptsTracker.pendingPtsUs,
                                validSampleCount = activeChunk.validSampleCount
                            )
                        }
                        DriftCorrection.INSERT_SILENT_CHUNK -> {
                            val silentPtsUs = ptsTracker.pendingPtsUs
                            if (feedEncoder(codec, silentBuf, SAMPLES_PER_CHUNK, silentPtsUs)) {
                                drainAvailableAudio(codec, bufferInfo, waitTimeoutUs = 0L)
                                val currentPtsUs = ptsTracker.nextChunkPtsUsAfterSilentInsert(
                                    samplesRead,
                                    captureEndClockUs
                                )
                                feedEncoder(
                                    codec = codec,
                                    sourceBuf = activeChunk.buffer,
                                    sampleCount = activeChunk.sampleCount,
                                    ptsUs = currentPtsUs,
                                    validSampleCount = activeChunk.validSampleCount
                                )
                            } else {
                                feedEncoder(
                                    codec = codec,
                                    sourceBuf = activeChunk.buffer,
                                    sampleCount = activeChunk.sampleCount,
                                    ptsUs = silentPtsUs,
                                    validSampleCount = activeChunk.validSampleCount
                                )
                            }
                        }
                        DriftCorrection.DROP_CURRENT_CHUNK -> {
                            // Audio is >= 40ms ahead of wall-clock; drop this chunk without advancing PTS
                        }
                    }
                }

                // Drain available AAC packets immediately so codec buffers never back up
                drainAvailableAudio(codec, bufferInfo, waitTimeoutUs = 0L)
            }
        } catch (e: Exception) {
            if (isRunning.get() && !isStopping.get()) {
                hadFatalError = true
                Log.e(TAG, "Audio mixing loop failed", e)
                onError("Audio capture failed: ${e.message}")
            }
        } finally {
            if (!hadFatalError) {
                try {
                    val eosPts = ptsTracker.lastQueuedPtsUs().coerceAtLeast(0L)
                    signalEndOfStreamAndDrain(codec, bufferInfo, eosPts)
                } catch (e: Exception) {
                    Log.w(TAG, "Audio EOS drain warning: ${e.message}")
                }
            }
        }
    }

    private fun drainAvailableAudio(
        codec: MediaCodec,
        bufferInfo: MediaCodec.BufferInfo,
        waitTimeoutUs: Long
    ): Boolean {
        val sampleRate = config.audioSampleRate.coerceAtLeast(1)
        var sawEos = false
        while (true) {
            val outIndex = codec.dequeueOutputBuffer(bufferInfo, waitTimeoutUs)
            when {
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    muxerSync.addAudioTrack(codec.outputFormat)
                }
                outIndex >= 0 -> {
                    val outBuf = codec.getOutputBuffer(outIndex)
                    if (outBuf != null && bufferInfo.size > 0) {
                        val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        if (!isConfig && !muxerSync.isPaused) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)

                            var outPts = bufferInfo.presentationTimeUs
                            if (outPts == 0L && lastOutputPtsUs > 60_000L) {
                                outPts = lastOutputPtsUs + (SAMPLES_PER_CHUNK.toLong() * 1_000_000L) / sampleRate
                            }
                            if (outPts < 0L) {
                                outPts = 0L
                            }
                            if (lastOutputPtsUs >= 0L && outPts <= lastOutputPtsUs) {
                                outPts = lastOutputPtsUs + 1L
                            }
                            bufferInfo.presentationTimeUs = outPts

                            if (muxerSync.writeAudioSample(outBuf, bufferInfo)) {
                                lastOutputPtsUs = outPts
                            }
                        }
                    }
                    val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    codec.releaseOutputBuffer(outIndex, false)
                    if (isEos) {
                        sawEos = true
                        break
                    }
                }
                else -> break
            }
        }
        return sawEos
    }

    private fun signalEndOfStreamAndDrain(
        codec: MediaCodec,
        bufferInfo: MediaCodec.BufferInfo,
        eosPtsUs: Long
    ) {
        var eosQueued = false
        val deadlineNs = System.nanoTime() + EOS_DRAIN_TIMEOUT_NS
        while (System.nanoTime() < deadlineNs) {
            if (!eosQueued) {
                val inIndex = codec.dequeueInputBuffer(TIMEOUT_US)
                if (inIndex >= 0) {
                    codec.queueInputBuffer(
                        inIndex,
                        0,
                        0,
                        eosPtsUs,
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM
                    )
                    eosQueued = true
                }
            }
            if (drainAvailableAudio(codec, bufferInfo, waitTimeoutUs = TIMEOUT_US)) {
                break
            }
        }
    }

    private fun captureAndMixChunk(): Int {
        return when (config.audioMode) {
            AudioCaptureMode.NONE -> 0
            AudioCaptureMode.MIC_ONLY -> {
                val read = captureMicOrSilentFallback(mixBuf)
                if (read <= 0) return 0
                val isMuted = micMuted
                if (micFallbackActive || isMuted) {
                    if (!micFallbackActive) {
                        zeroFillChunk(mixBuf, read)
                    }
                    activeChunk.set(mixBuf, read)
                    read
                } else if (micGainQ8 != UNITY_GAIN_Q8) {
                    val scaled = scaleQ8InPlace(
                        src = mixBuf,
                        count = read,
                        out = mixBuf,
                        gainQ8 = micGainQ8
                    )
                    activeChunk.set(mixBuf, scaled)
                    scaled
                } else {
                    activeChunk.set(mixBuf, read)
                    read
                }
            }
            AudioCaptureMode.INTERNAL_ONLY -> {
                val read = captureInternalWithSilentPacing()
                if (isRunning.get() && !isStopping.get()) {
                    if (silentInternalTracker.onInternalAudioChunk(mixBuf, read, muxerSync.isPaused)) {
                        notifyInternalAudioPossiblyBlocked()
                    }
                }
                if (read <= 0) return 0
                if (internalGainQ8 != UNITY_GAIN_Q8) {
                    val scaled = scaleQ8InPlace(
                        src = mixBuf,
                        count = read,
                        out = mixBuf,
                        gainQ8 = internalGainQ8
                    )
                    activeChunk.set(mixBuf, scaled)
                    scaled
                } else {
                    activeChunk.set(mixBuf, read)
                    read
                }
            }
            AudioCaptureMode.INTERNAL_AND_MIC -> {
                val internal = internalRecord ?: return 0

                // 1. Blocking read on Mic acts as steady 48 kHz sample clock (with route fallback)
                val micRead = captureMicOrSilentFallback(primaryBuf)
                if (micRead <= 0) return 0

                // 2. Non-blocking read on Internal audio prevents deadlock when system is silent
                val sysRead = internal.read(secondaryBuf, 0, micRead, AudioRecord.READ_NON_BLOCKING)
                    .coerceIn(0, micRead)

                // 3. Check raw internal samples before gain scaling/mixing (only when not paused)
                if (isRunning.get() && !isStopping.get()) {
                    if (silentInternalTracker.onInternalAudioChunk(secondaryBuf, sysRead, muxerSync.isPaused)) {
                        notifyInternalAudioPossiblyBlocked()
                    }
                }

                // 4. Single-source fast-path or dual-source Q8 Int32 mixing (0 heap allocations)
                val effectiveMicGainQ8 = if (micMuted || micFallbackActive) 0 else micGainQ8
                resolveDualSourceChunk(
                    primary = primaryBuf,
                    primaryCount = micRead,
                    secondary = secondaryBuf,
                    secondaryCount = sysRead,
                    mixOut = mixBuf,
                    primaryGainQ8 = effectiveMicGainQ8,
                    secondaryGainQ8 = internalGainQ8,
                    outSelection = activeChunk
                )
            }
        }
    }

    private fun captureMicOrSilentFallback(targetBuf: ShortArray): Int {
        if (micRouteReinitRequested.compareAndSet(true, false)) {
            micFallbackActive = false
            micConsecutiveRecoveryFailures = 0
            if (!attemptMicReinitOnAudioThread()) {
                enterMicFallbackMode()
            }
        }

        if (micFallbackActive) {
            return paceSilentMicChunk(targetBuf)
        }

        val mic = micRecord
        var read = mic?.read(targetBuf, 0, SAMPLES_PER_CHUNK) ?: -1
        if (read > 0) {
            micConsecutiveRecoveryFailures = 0
            return read
        }

        if (!isRunning.get() || isStopping.get()) {
            return 0
        }

        if (micConsecutiveRecoveryFailures == 0) {
            micConsecutiveRecoveryFailures++
            Log.w(TAG, "Microphone read returned $read; attempting bounded AudioRecord re-init")
            if (attemptMicReinitOnAudioThread()) {
                val recoveredMic = micRecord
                read = recoveredMic?.read(targetBuf, 0, SAMPLES_PER_CHUNK) ?: -1
                if (read > 0) {
                    micConsecutiveRecoveryFailures = 0
                    return read
                }
            }
        }

        enterMicFallbackMode()
        return paceSilentMicChunk(targetBuf)
    }

    @SuppressLint("MissingPermission")
    private fun attemptMicReinitOnAudioThread(): Boolean {
        val sampleRate = config.audioSampleRate
        val bufferSizeBytes = micBufferSizeBytes.coerceAtLeast(SAMPLES_PER_CHUNK * 4)

        val staleMic = synchronized(micLifecycleLock) {
            val existing = micRecord
            micRecord = null
            existing
        }
        stopAndReleaseAudioRecordSafely(staleMic)

        for (attempt in 0..MAX_MIC_REINIT_RETRIES) {
            if (attempt > 0) {
                waitUntilNs(System.nanoTime() + MIC_REINIT_RETRY_DELAY_NS)
            }
            if (!isRunning.get() || isStopping.get()) {
                return false
            }

            // Clear right before attempt so any subsequent OS route callback triggers another pass
            micRouteReinitRequested.set(false)

            val newMic = synchronized(micLifecycleLock) {
                if (!isRunning.get() || isStopping.get()) return false
                try {
                    val candidate = constructMicRecord(sampleRate, bufferSizeBytes)
                    if (candidate.state != AudioRecord.STATE_INITIALIZED) {
                        releaseAudioRecordSafely(candidate)
                        return@synchronized null
                    }
                    candidate.startRecording()
                    if (candidate.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                        stopAndReleaseAudioRecordSafely(candidate)
                        return@synchronized null
                    }
                    micRecord = candidate
                    candidate
                } catch (e: Exception) {
                    Log.w(TAG, "Microphone re-init attempt ${attempt + 1} failed: ${e.message}")
                    null
                }
            }

            if (newMic != null) {
                micFallbackActive = false
                micPacer.reset()
                Log.i(TAG, "Microphone AudioRecord re-initialized on attempt ${attempt + 1}")
                return true
            }
        }

        return false
    }

    private fun enterMicFallbackMode() {
        val staleMic = synchronized(micLifecycleLock) {
            val existing = micRecord
            micRecord = null
            existing
        }
        stopAndReleaseAudioRecordSafely(staleMic)
        if (!micFallbackActive) {
            micFallbackActive = true
            micPacer.reset()
            Log.w(TAG, "Microphone unavailable after bounded retries; falling back to 48 kHz silent pacing")
        }
    }

    private fun paceSilentMicChunk(targetBuf: ShortArray): Int {
        val sampleRate = config.audioSampleRate.coerceAtLeast(1)
        val targetDeadlineNs = micPacer.nextDeadlineNs(sampleRate, SAMPLES_PER_CHUNK)
        waitUntilNs(targetDeadlineNs)
        if (!isRunning.get() || isStopping.get()) return 0
        zeroFillChunk(targetBuf, SAMPLES_PER_CHUNK)
        micPacer.recordPacedSamples(SAMPLES_PER_CHUNK)
        return SAMPLES_PER_CHUNK
    }

    private fun captureInternalWithSilentPacing(): Int {
        val internal = internalRecord ?: return 0
        val sampleRate = config.audioSampleRate.coerceAtLeast(1)

        // Drain any already-queued playback audio immediately without blocking
        val immediateRead = internal.read(mixBuf, 0, SAMPLES_PER_CHUNK, AudioRecord.READ_NON_BLOCKING)
        if (immediateRead > 0) {
            internalPacer.reset()
            return immediateRead
        }
        if (!isRunning.get() || isStopping.get()) return 0

        val targetDeadlineNs = internalPacer.nextDeadlineNs(sampleRate, SAMPLES_PER_CHUNK)
        waitUntilNs(targetDeadlineNs)
        if (!isRunning.get() || isStopping.get()) return 0

        val retryRead = internal.read(mixBuf, 0, SAMPLES_PER_CHUNK, AudioRecord.READ_NON_BLOCKING)
        if (retryRead > 0) {
            internalPacer.reset()
            return retryRead
        }

        // Screen is silent (or playback capture errored): emit zero-filled chunk at 48 kHz pace (0 allocations)
        zeroFillChunk(mixBuf, SAMPLES_PER_CHUNK)
        internalPacer.recordPacedSamples(SAMPLES_PER_CHUNK)
        return SAMPLES_PER_CHUNK
    }

    private fun zeroFillChunk(buffer: ShortArray, sampleCount: Int) {
        zeroFillRange(buffer, 0, sampleCount)
    }

    private fun notifyInternalAudioPossiblyBlocked() {
        try {
            onInternalAudioPossiblyBlocked()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to notify blocked internal audio hint: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun constructMicRecord(sampleRate: Int, bufferSizeBytes: Int): AudioRecord {
        return AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION, // Enables hardware AEC
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferSizeBytes
        )
    }

    private fun waitUntilNs(targetDeadlineNs: Long) {
        paceLock.lock()
        try {
            while (isRunning.get()) {
                val remainingNs = targetDeadlineNs - System.nanoTime()
                if (remainingNs <= 0L) break
                try {
                    paceCondition.awaitNanos(remainingNs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        } finally {
            paceLock.unlock()
        }
    }

    private fun feedEncoder(
        codec: MediaCodec,
        sourceBuf: ShortArray,
        sampleCount: Int,
        ptsUs: Long,
        validSampleCount: Int = sampleCount
    ): Boolean {
        val inputIndex = codec.dequeueInputBuffer(TIMEOUT_US)
        if (inputIndex >= 0) {
            val inputBuffer = codec.getInputBuffer(inputIndex) ?: return false
            val count = writePcmLittleEndian(inputBuffer, sourceBuf, sampleCount, validSampleCount)
            codec.queueInputBuffer(inputIndex, 0, count * 2, ptsUs, 0)
            ptsTracker.commitSamples(count, ptsUs)
            return true
        }
        return false
    }

    fun stopAndRelease() {
        if (!isStopping.compareAndSet(false, true)) return
        isRunning.set(false)

        paceLock.lock()
        try {
            paceCondition.signalAll()
        } finally {
            paceLock.unlock()
        }

        // Stop AudioRecords before joining audioThread so blocking reads unblock immediately
        synchronized(micLifecycleLock) {
            stopAudioRecordSafely(micRecord)
        }
        stopAudioRecordSafely(internalRecord)

        try {
            audioThread?.join(1_500L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        audioThread = null

        releaseAudioResources()
    }

    private fun stopAudioRecordSafely(record: AudioRecord?) {
        if (record == null) return
        try {
            if (record.state == AudioRecord.STATE_INITIALIZED &&
                record.recordingState == AudioRecord.RECORDSTATE_RECORDING
            ) {
                record.stop()
            }
        } catch (_: Exception) { }
    }

    private fun releaseAudioRecordSafely(record: AudioRecord?) {
        if (record == null) return
        try {
            record.release()
        } catch (_: Exception) { }
    }

    private fun stopAndReleaseAudioRecordSafely(record: AudioRecord?) {
        stopAudioRecordSafely(record)
        releaseAudioRecordSafely(record)
    }

    private fun releaseAudioResources() {
        releaseAudioRecordSafely(micRecord)
        micRecord = null

        releaseAudioRecordSafely(internalRecord)
        internalRecord = null

        try {
            aacEncoder?.stop()
        } catch (_: Exception) { }
        try {
            aacEncoder?.release()
        } catch (_: Exception) { }
        aacEncoder = null
    }
}
