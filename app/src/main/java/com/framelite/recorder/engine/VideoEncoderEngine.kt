package com.framelite.recorder.engine

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.view.Surface
import com.framelite.recorder.model.RecordingConfig
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Zero-copy hardware video encoder.
 * VirtualDisplay renders directly into [inputSurface] (GPU gralloc buffers).
 * Asynchronous [MediaCodec.Callback] events dispatch serially on a dedicated high-priority
 * [HandlerThread] (`FrameLite-VideoEnc`) and stream compressed packets straight to [MuxerSyncController].
 */
class VideoEncoderEngine(
    private val config: RecordingConfig,
    private val muxerSync: MuxerSyncController,
    private val onError: (String) -> Unit
) {
    companion object {
        private const val TAG = "VideoEncoderEngine"
        private const val VIDEO_ENCODER_THREAD_NAME = "FrameLite-VideoEnc"
        private const val EOS_DRAIN_TIMEOUT_MS = 2_000L
        private const val HANDLER_JOIN_TIMEOUT_MS = 500L
        internal const val MAX_CODEC_LATENCY_US = 2_000_000L
        internal const val MIN_CODEC_SKEW_US = -50_000L

        /**
         * Low-latency queue minimization (API 30+) is enabled for high-FPS (60+ FPS) modes
         * and omitted on 30 FPS Battery Saver to avoid extra encoder power draw.
         */
        fun shouldEnableLowLatency(fps: Int): Boolean = fps >= 60

        /**
         * Validates hardware encoder presentation timestamps against the monotonic capture clock.
         * Falls back to [nowUs] if the codec omits PTS (`<= 0`), drifts into the future past
         * [MIN_CODEC_SKEW_US], or lags behind [MAX_CODEC_LATENCY_US].
         */
        internal fun resolveCaptureTimestampUs(rawPtsUs: Long, nowUs: Long): Long {
            val deltaUs = nowUs - rawPtsUs
            return if (
                rawPtsUs > 0L &&
                deltaUs >= MIN_CODEC_SKEW_US &&
                deltaUs <= MAX_CODEC_LATENCY_US
            ) {
                rawPtsUs
            } else {
                nowUs
            }
        }

        /**
         * Enforces strict monotonic progression (`> lastPtsUs`) after pause-compensated normalization.
         */
        internal fun clampMonotonicPtsUs(normalizedPtsUs: Long, lastPtsUs: Long): Long =
            if (lastPtsUs >= 0L && normalizedPtsUs <= lastPtsUs) {
                lastPtsUs + 1L
            } else {
                normalizedPtsUs
            }

        /**
         * Queries hardware encoder [MediaCodecInfo.VideoCapabilities] for support of the
         * 16-pixel-aligned resolution at [fps]. For [fps] <= 60, returns true as a baseline
         * fallback unless a matching hardware encoder explicitly reports unsupported.
         * For [fps] > 60 (e.g. 90/120 FPS), requires a matching hardware encoder to support
         * [MediaCodecInfo.VideoCapabilities.areSizeAndRateSupported].
         */
        fun isFrameRateSupported(
            width: Int,
            height: Int,
            fps: Int,
            useHevc: Boolean = false
        ): Boolean {
            if (width <= 0 || height <= 0 || fps <= 0) return false
            val alignedW = (width and 15.inv()).coerceAtLeast(16)
            val alignedH = (height and 15.inv()).coerceAtLeast(16)

            val codecInfos = try {
                MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            } catch (_: Exception) {
                return fps <= 60
            } ?: return fps <= 60

            if (useHevc) {
                when (
                    checkMimeFrameRateSupport(
                        codecInfos = codecInfos,
                        mimeType = MediaFormat.MIMETYPE_VIDEO_HEVC,
                        alignedWidth = alignedW,
                        alignedHeight = alignedH,
                        fps = fps
                    )
                ) {
                    true -> return true
                    false -> return false
                    null -> Unit // No hardware HEVC encoder available; falls back to AVC
                }
            }

            return checkMimeFrameRateSupport(
                codecInfos = codecInfos,
                mimeType = MediaFormat.MIMETYPE_VIDEO_AVC,
                alignedWidth = alignedW,
                alignedHeight = alignedH,
                fps = fps
            ) ?: (fps <= 60)
        }

        private fun checkMimeFrameRateSupport(
            codecInfos: Array<MediaCodecInfo>,
            mimeType: String,
            alignedWidth: Int,
            alignedHeight: Int,
            fps: Int
        ): Boolean? {
            var hasExplicitCapabilities = false
            for (info in codecInfos) {
                if (!info.isEncoder || !info.isHardwareAccelerated) continue
                var matchedType: String? = null
                val types = info.supportedTypes ?: continue
                for (type in types) {
                    if (type.equals(mimeType, ignoreCase = true)) {
                        matchedType = type
                        break
                    }
                }
                if (matchedType == null) continue

                val videoCaps = try {
                    info.getCapabilitiesForType(matchedType)?.videoCapabilities
                } catch (_: Exception) {
                    null
                } ?: continue

                hasExplicitCapabilities = true
                val supported = try {
                    videoCaps.areSizeAndRateSupported(alignedWidth, alignedHeight, fps.toDouble())
                } catch (_: Exception) {
                    false
                }
                if (supported) {
                    return true
                }
            }
            return if (hasExplicitCapabilities) false else null
        }
    }

    @Volatile
    private var encoder: MediaCodec? = null

    @Volatile
    var inputSurface: Surface? = null
        private set

    @Volatile
    var activeMimeType: String = MediaFormat.MIMETYPE_VIDEO_AVC
        private set

    @Volatile
    var activeInitialBitrateBps: Int = config.videoBitrateBps
        private set

    private val isRunning = AtomicBoolean(false)
    private val isStopping = AtomicBoolean(false)

    @Volatile
    private var encoderThread: HandlerThread? = null

    @Volatile
    private var eosLatch: CountDownLatch? = null

    // Serialized on VIDEO_ENCODER_THREAD_NAME; reset before codec.start().
    private var lastPtsUs: Long = -1L

    private val bitrateBundleLock = Any()
    private val bitrateParamsBundle = Bundle(1)

    private val syncFrameBundleLock = Any()
    private val syncFrameParamsBundle = Bundle(1).apply {
        putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
    }

    // Pre-allocated single callback instance (zero hot-loop allocations).
    private val codecCallback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
            // No-op: VirtualDisplay renders directly into MediaCodec's Surface input.
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            if (!isRunning.get()) return
            val activeCodec = encoder
            if (activeCodec != null && activeCodec !== codec) return
            try {
                muxerSync.addVideoTrack(format)
            } catch (e: Exception) {
                if (isRunning.get() && !isStopping.get()) {
                    Log.e(TAG, "Video output format error", e)
                    onError("Video encoding failed: ${e.message}")
                }
            }
        }

        override fun onOutputBufferAvailable(
            codec: MediaCodec,
            index: Int,
            info: MediaCodec.BufferInfo
        ) {
            val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
            if (!isRunning.get()) {
                releaseOutputBufferSafely(codec, index)
                if (isEos) {
                    eosLatch?.countDown()
                }
                return
            }

            val activeCodec = encoder
            if (activeCodec != null && activeCodec !== codec) {
                releaseOutputBufferSafely(codec, index)
                return
            }

            var bufferReleased = false
            try {
                if (index >= 0) {
                    val encodedData = codec.getOutputBuffer(index)
                    if (encodedData != null && info.size > 0) {
                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        if (!isConfig && !muxerSync.isPaused) {
                            encodedData.position(info.offset)
                            encodedData.limit(info.offset + info.size)

                            val captureUs = resolveCaptureTimestampUs(
                                rawPtsUs = info.presentationTimeUs,
                                nowUs = System.nanoTime() / 1_000L
                            )
                            val normalizedPts = clampMonotonicPtsUs(
                                normalizedPtsUs = muxerSync.normalizePtsUs(captureUs),
                                lastPtsUs = lastPtsUs
                            )
                            info.presentationTimeUs = normalizedPts

                            if (muxerSync.writeVideoSample(encodedData, info)) {
                                lastPtsUs = normalizedPts
                            }
                        }
                    }
                    codec.releaseOutputBuffer(index, false)
                    bufferReleased = true
                }
            } catch (e: IllegalStateException) {
                if (isRunning.get() && !isStopping.get()) {
                    Log.e(TAG, "Video encoder callback illegal state", e)
                    onError("Video encoding failed: ${e.message}")
                }
            } catch (e: Exception) {
                if (isRunning.get() && !isStopping.get()) {
                    Log.e(TAG, "Video encoder callback error", e)
                    onError("Video encoding failed: ${e.message}")
                }
            } finally {
                if (!bufferReleased) {
                    releaseOutputBufferSafely(codec, index)
                }
                if (isEos) {
                    eosLatch?.countDown()
                }
            }
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            val activeCodec = encoder
            if (activeCodec != null && activeCodec !== codec) return
            if (isStopping.get() || isRunning.get()) {
                eosLatch?.countDown()
            }
            if (isRunning.get() && !isStopping.get()) {
                Log.e(TAG, "Video encoder async error", e)
                onError("Video encoding failed: ${e.message}")
            }
        }
    }

    fun prepareAndStart(): Surface {
        lastPtsUs = -1L
        isStopping.set(false)
        isRunning.set(false)
        eosLatch = CountDownLatch(1)

        val thread = HandlerThread(
            VIDEO_ENCODER_THREAD_NAME,
            Process.THREAD_PRIORITY_URGENT_DISPLAY
        )
        thread.start()

        try {
            val handler = Handler(thread.looper)
            encoderThread = thread

            val (codec, surface) = createEncoderWithFallback(handler)
            encoder = codec
            inputSurface = surface
            return surface
        } catch (t: Throwable) {
            isRunning.set(false)
            encoder = null
            inputSurface = null
            eosLatch = null
            encoderThread = null
            cleanupHandlerThread(thread)
            throw t
        }
    }

    /**
     * Requests an immediate IDR keyframe from the running encoder using a pre-allocated [Bundle].
     * Typically invoked by ScreenRecordService when resuming after pause.
     */
    fun requestSyncFrame() {
        if (!isRunning.get() || isStopping.get()) return
        val codec = encoder ?: return
        try {
            synchronized(syncFrameBundleLock) {
                syncFrameParamsBundle.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                codec.setParameters(syncFrameParamsBundle)
            }
        } catch (e: Exception) {
            Log.w(TAG, "requestSyncFrame ignored: ${e.message}")
        }
    }

    /**
     * Dynamically adjusts target video bitrate on the running encoder using a pre-allocated
     * [Bundle]. Typically invoked by ScreenRecordService on thermal throttle or cooldown restore.
     */
    fun updateBitrate(newBitrateBps: Int) {
        if (!isRunning.get() || isStopping.get()) return
        val codec = encoder ?: return
        if (newBitrateBps <= 0) return
        try {
            synchronized(bitrateBundleLock) {
                bitrateParamsBundle.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, newBitrateBps)
                codec.setParameters(bitrateParamsBundle)
            }
        } catch (e: Exception) {
            Log.w(TAG, "updateBitrate ignored: ${e.message}")
        }
    }

    private fun createEncoderWithFallback(handler: Handler): Pair<MediaCodec, Surface> {
        if (config.useHevc) {
            if (hasHardwareEncoder(MediaFormat.MIMETYPE_VIDEO_HEVC)) {
                try {
                    return createConfiguredEncoder(MediaFormat.MIMETYPE_VIDEO_HEVC, handler)
                } catch (e: Exception) {
                    Log.w(
                        TAG,
                        "HEVC encoder configuration failed; falling back to AVC (${e.message})"
                    )
                }
            } else {
                Log.w(TAG, "No hardware HEVC encoder found; falling back to AVC")
            }
        }
        return createConfiguredEncoder(MediaFormat.MIMETYPE_VIDEO_AVC, handler)
    }

    private fun hasHardwareEncoder(mimeType: String): Boolean {
        val codecInfos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos ?: return false
        for (info in codecInfos) {
            if (!info.isEncoder || !info.isHardwareAccelerated) continue
            val types = info.supportedTypes ?: continue
            for (type in types) {
                if (type.equals(mimeType, ignoreCase = true)) {
                    return true
                }
            }
        }
        return false
    }

    private fun createConfiguredEncoder(
        targetMimeType: String,
        handler: Handler
    ): Pair<MediaCodec, Surface> {
        val safeFps = config.fps.coerceAtLeast(1)
        val resolvedBitrate = config.resolveEncoderBitrateBps(
            isHevcActive = (targetMimeType == MediaFormat.MIMETYPE_VIDEO_HEVC)
        )
        val format = MediaFormat.createVideoFormat(
            targetMimeType,
            config.alignedWidth,
            config.alignedHeight
        ).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, resolvedBitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, safeFps)
            setInteger(MediaFormat.KEY_CAPTURE_RATE, safeFps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)

            // Minimize internal encoder frame queue to keep RAM flat on >= 60 FPS (API 30+)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && shouldEnableLowLatency(safeFps)) {
                setInteger(MediaFormat.KEY_LATENCY, 0)
            }

            // Repeat last frame according to resolved CFR/VFR frame pacing policy if UI is static
            setLong(
                MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER,
                config.framePacingMode.repeatPreviousFrameAfterUs(safeFps)
            )
        }

        var codec: MediaCodec? = null
        var surface: Surface? = null
        try {
            codec = MediaCodec.createEncoderByType(targetMimeType)
            // Must register async callback BEFORE configure() for both HEVC and AVC paths.
            codec.setCallback(codecCallback, handler)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = codec.createInputSurface()
            activeMimeType = targetMimeType
            activeInitialBitrateBps = resolvedBitrate
            lastPtsUs = -1L
            eosLatch = CountDownLatch(1)
            encoder = codec
            isRunning.set(true)
            codec.start()
            return codec to surface
        } catch (e: Exception) {
            isRunning.set(false)
            if (encoder === codec) {
                encoder = null
            }
            try {
                surface?.release()
            } catch (_: Exception) { }
            try {
                codec?.release()
            } catch (_: Exception) { }
            throw e
        }
    }

    private fun releaseOutputBufferSafely(codec: MediaCodec, index: Int) {
        if (index < 0) return
        try {
            codec.releaseOutputBuffer(index, false)
        } catch (_: Exception) {
        }
    }

    private fun cleanupHandlerThread(thread: HandlerThread) {
        try {
            thread.quitSafely()
        } catch (e: Exception) {
            Log.w(TAG, "HandlerThread quitSafely warning: ${e.message}")
        }
        if (Thread.currentThread() !== thread) {
            try {
                thread.join(HANDLER_JOIN_TIMEOUT_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    fun stopAndRelease() {
        if (!isStopping.compareAndSet(false, true)) return

        val codec = encoder
        val thread = encoderThread
        val latch = eosLatch

        var eosSignaled = false
        if (codec != null) {
            try {
                codec.signalEndOfInputStream()
                eosSignaled = true
            } catch (e: Exception) {
                Log.w(TAG, "signalEndOfInputStream ignored: ${e.message}")
            }
        }

        if (eosSignaled && latch != null && Thread.currentThread() !== thread) {
            try {
                if (!latch.await(EOS_DRAIN_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                    Log.w(
                        TAG,
                        "Video EOS drain timed out after ${EOS_DRAIN_TIMEOUT_MS}ms; stopping encoder"
                    )
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        isRunning.set(false)

        try {
            codec?.stop()
        } catch (e: Exception) {
            Log.w(TAG, "MediaCodec stop warning: ${e.message}")
        }
        try {
            codec?.release()
        } catch (e: Exception) {
            Log.w(TAG, "MediaCodec release warning: ${e.message}")
        }

        if (thread != null) {
            cleanupHandlerThread(thread)
        }

        encoder = null
        encoderThread = null
        eosLatch = null

        try {
            inputSurface?.release()
        } catch (_: Exception) { }
        inputSurface = null
    }
}
