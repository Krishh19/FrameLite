package com.framelite.recorder.ui

import android.content.ContentResolver
import android.content.ContentValues
import android.content.res.AssetFileDescriptor
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer

/**
 * Lossless keyframe-aligned MP4 trimmer backed by Android's MediaExtractor + MediaMuxer.
 * Copies compressed video/audio samples directly without decoding or re-encoding,
 * outputting directly to a scoped MediaStore pending entry in Movies/FrameLite.
 */
object LosslessVideoTrimmer {

    const val MIN_TRIM_DURATION_MS = 1_000L
    private const val DEFAULT_COPY_BUFFER_BYTES = 2 * 1024 * 1024
    private const val MICROS_PER_MILLI = 1_000L
    private const val MAX_SAFE_DURATION_MS = Long.MAX_VALUE / MICROS_PER_MILLI

    data class TrimRangeUs(
        val startUs: Long,
        val endUs: Long
    ) {
        val durationUs: Long
            get() = endUs - startUs
    }

    sealed class TrimResult {
        data class Success(
            val outputUri: Uri,
            val outputDisplayName: String
        ) : TrimResult()

        data class Failure(
            val message: String,
            val cause: Throwable? = null
        ) : TrimResult()
    }

    /**
     * Pure range validation and clamping helper (in microseconds) for JVM unit testing.
     * Clamps [startMs] and [endMs] into [0, totalDurationMs] and enforces [minDurationMs].
     */
    fun validateAndClampRangeUs(
        startMs: Long,
        endMs: Long,
        totalDurationMs: Long = Long.MAX_VALUE,
        minDurationMs: Long = MIN_TRIM_DURATION_MS
    ): TrimRangeUs {
        val safeTotalMs = if (totalDurationMs > 0L) {
            totalDurationMs.coerceAtMost(MAX_SAFE_DURATION_MS)
        } else {
            MAX_SAFE_DURATION_MS
        }
        val safeMinMs = minDurationMs.coerceAtLeast(1L)
        val clampedStartMs = startMs.coerceIn(0L, safeTotalMs)
        val clampedEndMs = endMs.coerceIn(0L, safeTotalMs)

        require(clampedEndMs > clampedStartMs) {
            "Trim end ($clampedEndMs ms) must be greater than start ($clampedStartMs ms)"
        }
        require(clampedEndMs - clampedStartMs >= safeMinMs) {
            "Trim duration (${clampedEndMs - clampedStartMs} ms) must be at least $safeMinMs ms"
        }

        return TrimRangeUs(
            startUs = clampedStartMs * MICROS_PER_MILLI,
            endUs = clampedEndMs * MICROS_PER_MILLI
        )
    }

    /**
     * Pure presentation-timestamp normalizer relative to the anchored keyframe PTS.
     * Ensures output timestamps start at 0 us and stay monotonically increasing per track.
     */
    fun normalizeSamplePtsUs(
        samplePtsUs: Long,
        anchorSyncPtsUs: Long,
        lastNormalizedPtsUs: Long = -1L
    ): Long {
        val relativePtsUs = (samplePtsUs - anchorSyncPtsUs).coerceAtLeast(0L)
        return if (lastNormalizedPtsUs >= 0L && relativePtsUs <= lastNormalizedPtsUs) {
            lastNormalizedPtsUs + 1L
        } else {
            relativePtsUs
        }
    }

    /**
     * Builds the trimmed output filename ending with `_trimmed.mp4`.
     */
    fun buildTrimmedDisplayName(sourceDisplayName: String): String {
        val trimmedInput = sourceDisplayName.trim()
        val baseName = if (trimmedInput.endsWith(".mp4", ignoreCase = true)) {
            trimmedInput.dropLast(4)
        } else {
            trimmedInput
        }.ifBlank { "FrameLite" }
        return "${baseName}_trimmed.mp4"
    }

    suspend fun trim(
        contentResolver: ContentResolver,
        sourceUri: Uri,
        sourceDisplayName: String,
        startMs: Long,
        endMs: Long,
        totalDurationMs: Long = Long.MAX_VALUE
    ): TrimResult = withContext(Dispatchers.IO) {
        var videoAfd: AssetFileDescriptor? = null
        var audioAfd: AssetFileDescriptor? = null
        var videoPfdFallback: ParcelFileDescriptor? = null
        var audioPfdFallback: ParcelFileDescriptor? = null
        var videoExtractor: MediaExtractor? = null
        var audioExtractor: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var outputUri: Uri? = null
        var outputPfd: ParcelFileDescriptor? = null
        var trimSucceeded = false

        try {
            val vExtractor = MediaExtractor()
            videoExtractor = vExtractor
            val afd = contentResolver.openAssetFileDescriptor(sourceUri, "r")
            if (afd != null) {
                videoAfd = afd
                setExtractorDataSource(vExtractor, afd)
            } else {
                val pfd = contentResolver.openFileDescriptor(sourceUri, "r")
                    ?: return@withContext TrimResult.Failure("Unable to open source recording")
                videoPfdFallback = pfd
                vExtractor.setDataSource(pfd.fileDescriptor)
            }

            var videoTrackIndex = -1
            var audioTrackIndex = -1
            var videoFormat: MediaFormat? = null
            var audioFormat: MediaFormat? = null

            for (i in 0 until vExtractor.trackCount) {
                val format = vExtractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (videoTrackIndex < 0 && mime.startsWith("video/")) {
                    videoTrackIndex = i
                    videoFormat = format
                } else if (audioTrackIndex < 0 && mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    audioFormat = format
                }
            }

            if (videoTrackIndex < 0 || videoFormat == null) {
                return@withContext TrimResult.Failure("Source file has no video track")
            }

            val resolvedDurationMs = if (totalDurationMs in 1L until Long.MAX_VALUE) {
                totalDurationMs
            } else if (videoFormat.containsKey(MediaFormat.KEY_DURATION)) {
                (videoFormat.getLong(MediaFormat.KEY_DURATION) / MICROS_PER_MILLI).coerceAtLeast(1L)
            } else {
                Long.MAX_VALUE
            }

            val range = validateAndClampRangeUs(
                startMs = startMs,
                endMs = endMs,
                totalDurationMs = resolvedDurationMs
            )

            vExtractor.selectTrack(videoTrackIndex)
            vExtractor.seekTo(range.startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val anchorSyncPtsUs = vExtractor.sampleTime
            if (anchorSyncPtsUs < 0L || anchorSyncPtsUs > range.endUs) {
                return@withContext TrimResult.Failure("No keyframe found for selected trim range")
            }

            val outputDisplayName = buildTrimmedDisplayName(sourceDisplayName)
            val pendingValues = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, outputDisplayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/FrameLite")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val insertedUri = contentResolver.insert(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                pendingValues
            ) ?: return@withContext TrimResult.Failure("Failed to create MediaStore output entry")
            outputUri = insertedUri

            val pfd = contentResolver.openFileDescriptor(insertedUri, "w")
                ?: return@withContext TrimResult.Failure("Failed to open output file descriptor")
            outputPfd = pfd

            val mediaMuxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = mediaMuxer

            if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                mediaMuxer.setOrientationHint(videoFormat.getInteger(MediaFormat.KEY_ROTATION))
            }

            val muxerVideoTrack = mediaMuxer.addTrack(videoFormat)
            var muxerAudioTrack = -1
            if (audioTrackIndex >= 0 && audioFormat != null) {
                val aAfd = contentResolver.openAssetFileDescriptor(sourceUri, "r")
                if (aAfd != null) {
                    audioAfd = aAfd
                    val aExtractor = MediaExtractor()
                    audioExtractor = aExtractor
                    setExtractorDataSource(aExtractor, aAfd)
                    aExtractor.selectTrack(audioTrackIndex)
                    aExtractor.seekTo(anchorSyncPtsUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    muxerAudioTrack = mediaMuxer.addTrack(audioFormat)
                } else {
                    val aPfd = contentResolver.openFileDescriptor(sourceUri, "r")
                    if (aPfd != null) {
                        audioPfdFallback = aPfd
                        val aExtractor = MediaExtractor()
                        audioExtractor = aExtractor
                        aExtractor.setDataSource(aPfd.fileDescriptor)
                        aExtractor.selectTrack(audioTrackIndex)
                        aExtractor.seekTo(anchorSyncPtsUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                        muxerAudioTrack = mediaMuxer.addTrack(audioFormat)
                    }
                }
            }

            val videoMaxInput = if (videoFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                videoFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
            } else {
                0
            }
            val audioMaxInput = if (audioFormat != null && audioFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                audioFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
            } else {
                0
            }
            val bufferCapacity = maxOf(videoMaxInput, audioMaxInput, DEFAULT_COPY_BUFFER_BYTES)
            val sampleBuffer = ByteBuffer.allocateDirect(bufferCapacity)
            val bufferInfo = MediaCodec.BufferInfo()

            mediaMuxer.start()
            muxerStarted = true

            var videoDone = false
            var audioDone = audioExtractor == null || muxerAudioTrack < 0
            if (!audioDone && audioExtractor != null) {
                while (true) {
                    val aPts = audioExtractor.sampleTime
                    if (aPts < 0L || aPts > range.endUs) {
                        audioDone = true
                        break
                    }
                    if (aPts >= anchorSyncPtsUs) break
                    if (!audioExtractor.advance()) {
                        audioDone = true
                        break
                    }
                }
            }

            var lastVideoPtsUs = -1L
            var lastAudioPtsUs = -1L
            var totalSamplesWritten = 0L

            while (!videoDone || !audioDone) {
                currentCoroutineContext().ensureActive()

                val vPts = if (!videoDone) vExtractor.sampleTime else Long.MAX_VALUE
                val aPts = if (!audioDone && audioExtractor != null) audioExtractor.sampleTime else Long.MAX_VALUE

                if (vPts < 0L || vPts > range.endUs) {
                    videoDone = true
                }
                if (aPts < 0L || aPts > range.endUs) {
                    audioDone = true
                }
                if (videoDone && audioDone) break

                val writeVideo = !videoDone && (audioDone || vPts <= aPts)
                if (writeVideo) {
                    sampleBuffer.clear()
                    val sampleSize = vExtractor.readSampleData(sampleBuffer, 0)
                    if (sampleSize < 0) {
                        videoDone = true
                    } else {
                        val normalizedPts = normalizeSamplePtsUs(
                            samplePtsUs = vPts,
                            anchorSyncPtsUs = anchorSyncPtsUs,
                            lastNormalizedPtsUs = lastVideoPtsUs
                        )
                        lastVideoPtsUs = normalizedPts
                        bufferInfo.set(
                            0,
                            sampleSize,
                            normalizedPts,
                            mapSampleFlags(vExtractor.sampleFlags)
                        )
                        sampleBuffer.position(0)
                        sampleBuffer.limit(sampleSize)
                        mediaMuxer.writeSampleData(muxerVideoTrack, sampleBuffer, bufferInfo)
                        totalSamplesWritten++
                        if (!vExtractor.advance()) {
                            videoDone = true
                        }
                    }
                } else if (audioExtractor != null && muxerAudioTrack >= 0) {
                    sampleBuffer.clear()
                    val sampleSize = audioExtractor.readSampleData(sampleBuffer, 0)
                    if (sampleSize < 0) {
                        audioDone = true
                    } else {
                        val normalizedPts = normalizeSamplePtsUs(
                            samplePtsUs = aPts,
                            anchorSyncPtsUs = anchorSyncPtsUs,
                            lastNormalizedPtsUs = lastAudioPtsUs
                        )
                        lastAudioPtsUs = normalizedPts
                        bufferInfo.set(
                            0,
                            sampleSize,
                            normalizedPts,
                            mapSampleFlags(audioExtractor.sampleFlags)
                        )
                        sampleBuffer.position(0)
                        sampleBuffer.limit(sampleSize)
                        mediaMuxer.writeSampleData(muxerAudioTrack, sampleBuffer, bufferInfo)
                        totalSamplesWritten++
                        if (!audioExtractor.advance()) {
                            audioDone = true
                        }
                    }
                }
            }

            if (totalSamplesWritten <= 0L) {
                return@withContext TrimResult.Failure("No frames found inside trim range")
            }

            muxerStarted = false
            mediaMuxer.stop()
            mediaMuxer.release()
            muxer = null

            pfd.close()
            outputPfd = null

            val publishValues = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }
            contentResolver.update(insertedUri, publishValues, null, null)
            trimSucceeded = true

            TrimResult.Success(outputUri = insertedUri, outputDisplayName = outputDisplayName)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            TrimResult.Failure(e.message ?: "Failed to trim recording", e)
        } finally {
            try {
                videoExtractor?.release()
            } catch (_: Exception) { }
            try {
                audioExtractor?.release()
            } catch (_: Exception) { }
            try {
                videoAfd?.close()
            } catch (_: Exception) { }
            try {
                audioAfd?.close()
            } catch (_: Exception) { }
            try {
                videoPfdFallback?.close()
            } catch (_: Exception) { }
            try {
                audioPfdFallback?.close()
            } catch (_: Exception) { }
            muxer?.let { activeMuxer ->
                try {
                    if (muxerStarted) {
                        activeMuxer.stop()
                    }
                } catch (_: Exception) { }
                try {
                    activeMuxer.release()
                } catch (_: Exception) { }
            }
            try {
                outputPfd?.close()
            } catch (_: Exception) { }

            if (!trimSucceeded) {
                outputUri?.let { pendingUri ->
                    try {
                        contentResolver.delete(pendingUri, null, null)
                    } catch (_: Exception) { }
                }
            }
        }
    }

    private fun setExtractorDataSource(extractor: MediaExtractor, afd: AssetFileDescriptor) {
        if (afd.declaredLength >= 0L) {
            extractor.setDataSource(afd.fileDescriptor, afd.startOffset, afd.declaredLength)
        } else {
            extractor.setDataSource(afd.fileDescriptor)
        }
    }

    private fun mapSampleFlags(extractorFlags: Int): Int {
        var codecFlags = 0
        if ((extractorFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
            codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
        }
        if ((extractorFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) {
            codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
        }
        return codecFlags
    }
}
