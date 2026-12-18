package com.framelite.recorder.engine

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Surface
import com.framelite.recorder.model.RecordingConfig
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Zero-copy hardware video encoder.
 * VirtualDisplay renders directly into [inputSurface] (GPU gralloc buffers).
 * A single dedicated drain thread streams compressed packets straight to [MuxerSyncController].
 */
class VideoEncoderEngine(
    private val config: RecordingConfig,
    private val muxerSync: MuxerSyncController,
    private val onError: (String) -> Unit
) {
    companion object {
        private const val TAG = "VideoEncoderEngine"
        private const val DEQUEUE_TIMEOUT_US = 10_000L
        private const val EOS_DRAIN_TIMEOUT_NS = 1_000_000_000L
        private const val MAX_CODEC_LATENCY_US = 2_000_000L
        private const val MIN_CODEC_SKEW_US = -50_000L

        /**
         * Low-latency queue minimization (API 30+) is enabled for high-FPS (60+ FPS) modes
         * and omitted on 30 FPS Battery Saver to avoid extra encoder power draw.
         */
        fun shouldEnableLowLatency(fps: Int): Boolean = fps >= 60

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

    var activeMimeType: String = MediaFormat.MIMETYPE_VIDEO_AVC
        private set

    @Volatile
    var activeInitialBitrateBps: Int = config.videoBitrateBps
        private set

    private val isRunning = AtomicBoolean(false)
    private val isStopping = AtomicBoolean(false)
    private var drainThread: Thread? = null

    private val bitrateBundleLock = Any()
    private val bitrateParamsBundle = Bundle(1)

    private val syncFrameBundleLock = Any()
    private val syncFrameParamsBundle = Bundle(1).apply {
        putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
    }

    fun prepareAndStart(): Surface {
        val (codec, surface) = createEncoderWithFallback()
        encoder = codec
        inputSurface = surface
        isStopping.set(false)
        isRunning.set(true)

        drainThread = Thread(::drainLoop, "FrameLite-VideoDrain").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }

        return surface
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

    private fun createEncoderWithFallback(): Pair<MediaCodec, Surface> {
        if (config.useHevc) {
            if (hasHardwareEncoder(MediaFormat.MIMETYPE_VIDEO_HEVC)) {
                try {
                    return createConfiguredEncoder(MediaFormat.MIMETYPE_VIDEO_HEVC)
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
        return createConfiguredEncoder(MediaFormat.MIMETYPE_VIDEO_AVC)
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

    private fun createConfiguredEncoder(targetMimeType: String): Pair<MediaCodec, Surface> {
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
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = codec.createInputSurface()
            codec.start()
            activeMimeType = targetMimeType
            activeInitialBitrateBps = resolvedBitrate
            return codec to surface
        } catch (e: Exception) {
            try {
                surface?.release()
            } catch (_: Exception) { }
            try {
                codec?.release()
            } catch (_: Exception) { }
            throw e
        }
    }

    private fun drainLoop() {
        val codec = encoder ?: return
        val bufferInfo = MediaCodec.BufferInfo()
        var lastPtsUs = -1L
        var eosDeadlineNs = 0L

        try {
            while (isRunning.get()) {
                if (isStopping.get()) {
                    if (eosDeadlineNs == 0L) {
                        eosDeadlineNs = System.nanoTime() + EOS_DRAIN_TIMEOUT_NS
                    } else if (System.nanoTime() >= eosDeadlineNs) {
                        Log.w(TAG, "Video EOS drain timed out; stopping drain loop")
                        break
                    }
                }

                val outputIndex = codec.dequeueOutputBuffer(bufferInfo, DEQUEUE_TIMEOUT_US)
                when {
                    outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        muxerSync.addVideoTrack(codec.outputFormat)
                    }
                    outputIndex >= 0 -> {
                        val encodedData = codec.getOutputBuffer(outputIndex)
                        if (encodedData != null && bufferInfo.size > 0) {
                            val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            if (!isConfig && !muxerSync.isPaused) {
                                encodedData.position(bufferInfo.offset)
                                encodedData.limit(bufferInfo.offset + bufferInfo.size)

                                val nowUs = System.nanoTime() / 1_000L
                                val rawPtsUs = bufferInfo.presentationTimeUs
                                val deltaUs = nowUs - rawPtsUs
                                val captureUs = if (
                                    rawPtsUs > 0L &&
                                    deltaUs >= MIN_CODEC_SKEW_US &&
                                    deltaUs <= MAX_CODEC_LATENCY_US
                                ) {
                                    rawPtsUs
                                } else {
                                    nowUs
                                }

                                var normalizedPts = muxerSync.normalizePtsUs(captureUs)
                                if (lastPtsUs >= 0L && normalizedPts <= lastPtsUs) {
                                    normalizedPts = lastPtsUs + 1L
                                }
                                bufferInfo.presentationTimeUs = normalizedPts

                                if (muxerSync.writeVideoSample(encodedData, bufferInfo)) {
                                    lastPtsUs = normalizedPts
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outputIndex, false)

                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            break
                        }
                    }
                }
            }
        } catch (e: Exception) {
            if (isRunning.get() && !isStopping.get()) {
                Log.e(TAG, "Video encoder drain error", e)
                onError("Video encoding failed: ${e.message}")
            }
        }
    }

    fun stopAndRelease() {
        if (!isStopping.compareAndSet(false, true)) return
        try {
            encoder?.signalEndOfInputStream()
        } catch (e: Exception) {
            Log.w(TAG, "signalEndOfInputStream ignored: ${e.message}")
        }

        try {
            drainThread?.join(1_500L)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        isRunning.set(false)
        drainThread = null

        try {
            encoder?.stop()
        } catch (e: Exception) {
            Log.w(TAG, "MediaCodec stop warning: ${e.message}")
        }
        try {
            encoder?.release()
        } catch (e: Exception) {
            Log.w(TAG, "MediaCodec release warning: ${e.message}")
        }
        encoder = null

        try {
            inputSurface?.release()
        } catch (_: Exception) { }
        inputSurface = null
    }
}
