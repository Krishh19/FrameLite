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
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

/**
 * Pure sample-based audio PTS tracker anchored to [MonotonicPtsClock] / [MuxerSyncController].
 * Prevents burst-drain timestamp collapses while gently slewing crystal clock drift so
 * A/V sync stays within +/-15 ms over 60+ minute sessions with zero hot-loop allocations.
 */
internal class AudioPtsTracker(private val sampleRate: Int) {
    private var hasAnchor = false
    private var anchorUs = 0L
    private var totalSamplesFed = 0L
    private var lastInputPtsUs = -1L

    fun reset() {
        hasAnchor = false
        anchorUs = 0L
        totalSamplesFed = 0L
        lastInputPtsUs = -1L
    }

    fun nextChunkPtsUs(sampleCount: Int, captureEndClockUs: Long): Long {
        val safeRate = if (sampleRate > 0) sampleRate else 48_000
        val chunkDurationUs = (sampleCount.toLong() * 1_000_000L) / safeRate
        val captureStartClockUs = (captureEndClockUs - chunkDurationUs).coerceAtLeast(0L)

        if (!hasAnchor) {
            anchorUs = captureStartClockUs
            totalSamplesFed = 0L
            hasAnchor = true
        }

        var ptsUs = anchorUs + (totalSamplesFed * 1_000_000L) / safeRate
        val driftUs = captureStartClockUs - ptsUs
        if (driftUs > 30_000L || driftUs < -30_000L) {
            anchorUs += driftUs
            ptsUs = anchorUs + (totalSamplesFed * 1_000_000L) / safeRate
        } else if (driftUs > 8_000L || driftUs < -8_000L) {
            anchorUs += driftUs / 8L
            ptsUs = anchorUs + (totalSamplesFed * 1_000_000L) / safeRate
        }

        if (lastInputPtsUs >= 0L && ptsUs <= lastInputPtsUs) {
            ptsUs = lastInputPtsUs + 1L
        }
        return ptsUs
    }

    fun commitSamples(sampleCount: Int, queuedPtsUs: Long) {
        totalSamplesFed += sampleCount.toLong()
        lastInputPtsUs = queuedPtsUs
    }

    fun lastQueuedPtsUs(): Long = lastInputPtsUs
}

/**
 * Zero-allocation PCM audio capture & fixed-point mixer.
 * - Pre-allocates three small ShortArray buffers (~6 KB total) for the entire session.
 * - Uses blocking read on Mic as the master sample clock, or non-blocking + monotonic silent
 *   pacing in INTERNAL_ONLY mode so silent screens never deadlock audioThread.
 * - Writes mixed PCM directly into MediaCodec input ByteBuffers (LITTLE_ENDIAN putShort) with 0 allocations.
 */
class ZeroAllocAudioMixer(
    private val config: RecordingConfig,
    private val mediaProjection: MediaProjection,
    private val muxerSync: MuxerSyncController,
    private val onError: (String) -> Unit
) {
    companion object {
        private const val TAG = "ZeroAllocAudioMixer"
        const val SAMPLES_PER_CHUNK = 1024 // ~21.3 ms at 48 kHz
        const val GAIN_Q8 = 204 // 204 / 256 ≈ 0.80x headroom to prevent sum clipping
        private const val MAX_GAIN_Q8 = 384
        private const val UNITY_GAIN_Q8 = 256
        private const val TIMEOUT_US = 5_000L
        private const val EOS_DRAIN_TIMEOUT_NS = 500_000_000L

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
    private var audioThread: Thread? = null

    private val micGainQ8 = config.micGainQ8.coerceIn(0, MAX_GAIN_Q8)
    private val internalGainQ8 = config.internalAudioGainQ8.coerceIn(0, MAX_GAIN_Q8)

    @Volatile
    private var micMuted: Boolean = false

    private var micRecord: AudioRecord? = null
    private var internalRecord: AudioRecord? = null
    private var aacEncoder: MediaCodec? = null

    // Pre-allocated primitive PCM buffers (~6 KB total heap footprint)
    private val primaryBuf = ShortArray(SAMPLES_PER_CHUNK)
    private val secondaryBuf = ShortArray(SAMPLES_PER_CHUNK)
    private val mixBuf = ShortArray(SAMPLES_PER_CHUNK)

    private val paceLock = ReentrantLock()
    private val paceCondition = paceLock.newCondition()
    private var internalPaceOriginNs = 0L
    private var internalPacedSamples = 0L

    private val ptsTracker = AudioPtsTracker(config.audioSampleRate)
    private var lastOutputPtsUs = -1L

    fun setMicMuted(muted: Boolean) {
        micMuted = muted
    }

    fun isMicMuted(): Boolean = micMuted

    @SuppressLint("MissingPermission")
    fun prepareAndStart() {
        if (!config.hasAudio) return

        val sampleRate = config.audioSampleRate
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBufferSize = AudioRecord.getMinBufferSize(sampleRate, channelConfig, encoding)
            .coerceAtLeast(SAMPLES_PER_CHUNK * 2) * 2

        try {
            if (config.usesMicrophone) {
                val mic = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION, // Enables hardware AEC
                    sampleRate,
                    channelConfig,
                    encoding,
                    minBufferSize
                )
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
            lastOutputPtsUs = -1L
            internalPaceOriginNs = 0L
            internalPacedSamples = 0L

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
                    val ptsUs = ptsTracker.nextChunkPtsUs(samplesRead, captureEndClockUs)
                    feedEncoder(codec, samplesRead, ptsUs)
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
                val mic = micRecord ?: return 0
                val read = mic.read(mixBuf, 0, SAMPLES_PER_CHUNK)
                if (read <= 0) return 0
                if (micMuted) {
                    for (i in 0 until read) {
                        mixBuf[i] = 0
                    }
                    read
                } else if (micGainQ8 != UNITY_GAIN_Q8) {
                    mixQ8InPlace(
                        primary = mixBuf,
                        primaryCount = read,
                        secondary = mixBuf,
                        secondaryCount = 0,
                        out = mixBuf,
                        primaryGainQ8 = micGainQ8,
                        secondaryGainQ8 = 0
                    )
                } else {
                    read
                }
            }
            AudioCaptureMode.INTERNAL_ONLY -> {
                val read = captureInternalWithSilentPacing()
                if (read > 0 && internalGainQ8 != UNITY_GAIN_Q8) {
                    mixQ8InPlace(
                        primary = mixBuf,
                        primaryCount = read,
                        secondary = mixBuf,
                        secondaryCount = 0,
                        out = mixBuf,
                        primaryGainQ8 = internalGainQ8,
                        secondaryGainQ8 = 0
                    )
                } else {
                    read
                }
            }
            AudioCaptureMode.INTERNAL_AND_MIC -> {
                val mic = micRecord ?: return 0
                val internal = internalRecord ?: return 0

                // 1. Blocking read on Mic acts as steady 48 kHz sample clock
                val micRead = mic.read(primaryBuf, 0, SAMPLES_PER_CHUNK)
                if (micRead <= 0) return 0

                // 2. Non-blocking read on Internal audio prevents deadlock when system is silent
                val sysRead = internal.read(secondaryBuf, 0, micRead, AudioRecord.READ_NON_BLOCKING)
                    .coerceAtLeast(0)

                // 3. In-place Q8 Int32 mixing with saturation clamping (0 heap allocations)
                mixQ8InPlace(
                    primary = primaryBuf,
                    primaryCount = micRead,
                    secondary = secondaryBuf,
                    secondaryCount = sysRead,
                    out = mixBuf,
                    primaryGainQ8 = if (micMuted) 0 else micGainQ8,
                    secondaryGainQ8 = internalGainQ8
                )
            }
        }
    }

    private fun captureInternalWithSilentPacing(): Int {
        val internal = internalRecord ?: return 0
        val sampleRate = config.audioSampleRate.coerceAtLeast(1)

        // Drain any already-queued playback audio immediately without blocking
        val immediateRead = internal.read(mixBuf, 0, SAMPLES_PER_CHUNK, AudioRecord.READ_NON_BLOCKING)
        if (immediateRead > 0) {
            internalPaceOriginNs = System.nanoTime()
            internalPacedSamples = 0L
            return immediateRead
        }
        if (immediateRead < 0) {
            return 0
        }

        val nowNs = System.nanoTime()
        if (internalPaceOriginNs == 0L) {
            internalPaceOriginNs = nowNs
            internalPacedSamples = 0L
        }
        val nextSampleIndex = internalPacedSamples + SAMPLES_PER_CHUNK
        var targetDeadlineNs = internalPaceOriginNs + (nextSampleIndex * 1_000_000_000L) / sampleRate
        if (targetDeadlineNs < nowNs) {
            internalPaceOriginNs = nowNs
            internalPacedSamples = 0L
            targetDeadlineNs = nowNs + (SAMPLES_PER_CHUNK.toLong() * 1_000_000_000L) / sampleRate
        }

        waitUntilNs(targetDeadlineNs)
        if (!isRunning.get()) return 0

        val retryRead = internal.read(mixBuf, 0, SAMPLES_PER_CHUNK, AudioRecord.READ_NON_BLOCKING)
        if (retryRead > 0) {
            internalPaceOriginNs = System.nanoTime()
            internalPacedSamples = 0L
            return retryRead
        }
        if (retryRead < 0) {
            return 0
        }

        // Screen is silent: emit zero-filled chunk at 48 kHz pace (0 heap allocations)
        for (i in 0 until SAMPLES_PER_CHUNK) {
            mixBuf[i] = 0
        }
        internalPacedSamples += SAMPLES_PER_CHUNK
        return SAMPLES_PER_CHUNK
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

    private fun feedEncoder(codec: MediaCodec, sampleCount: Int, ptsUs: Long) {
        val inputIndex = codec.dequeueInputBuffer(TIMEOUT_US)
        if (inputIndex >= 0) {
            val inputBuffer = codec.getInputBuffer(inputIndex) ?: return
            inputBuffer.clear()
            inputBuffer.order(ByteOrder.LITTLE_ENDIAN)
            val count = minOf(sampleCount, inputBuffer.capacity() / 2)
            for (i in 0 until count) {
                inputBuffer.putShort(mixBuf[i])
            }
            codec.queueInputBuffer(inputIndex, 0, count * 2, ptsUs, 0)
            ptsTracker.commitSamples(count, ptsUs)
        }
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
        stopAudioRecordSafely(micRecord)
        stopAudioRecordSafely(internalRecord)

        try {
            audioThread?.join(1_500L)
        } catch (e: InterruptedException) {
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

    private fun releaseAudioResources() {
        try {
            micRecord?.release()
        } catch (_: Exception) { }
        micRecord = null

        try {
            internalRecord?.release()
        } catch (_: Exception) { }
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
