package com.framelite.recorder.engine

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure pause-compensated monotonic timestamp normalizer (microseconds).
 * Shared by video and audio pipelines so A/V presentation timestamps stay aligned
 * across pause/resume cycles with zero heap allocations on hot paths.
 */
class MonotonicPtsClock {
    private val lock = Any()
    private var hasBaseTime = false
    private var baseTimeUs = 0L
    private var totalPausedUs = 0L
    private var pauseStartUs = -1L
    private var hasPauseStart = false

    @Volatile
    var isPaused: Boolean = false
        private set

    fun setPaused(paused: Boolean, nowUs: Long = System.nanoTime() / 1_000L) {
        synchronized(lock) {
            if (this.isPaused == paused) return
            if (paused) {
                pauseStartUs = nowUs
                hasPauseStart = true
                this.isPaused = true
            } else {
                if ((hasPauseStart || pauseStartUs >= 0L) && hasBaseTime) {
                    totalPausedUs += (nowUs - pauseStartUs).coerceAtLeast(0L)
                }
                pauseStartUs = -1L
                hasPauseStart = false
                this.isPaused = false
            }
        }
    }

    fun normalizeTimestampUs(rawNowUs: Long): Long {
        synchronized(lock) {
            if (!hasBaseTime) {
                if (isPaused) return 0L
                baseTimeUs = rawNowUs
                hasBaseTime = true
                return 0L
            }
            val effectiveNowUs = if (isPaused && (hasPauseStart || pauseStartUs >= 0L) && rawNowUs > pauseStartUs) {
                pauseStartUs
            } else {
                rawNowUs
            }
            return (effectiveNowUs - baseTimeUs - totalPausedUs).coerceAtLeast(0L)
        }
    }

    fun currentNormalizedPtsUs(): Long = normalizeTimestampUs(System.nanoTime() / 1_000L)

    fun totalPausedDurationUs(): Long {
        synchronized(lock) {
            return totalPausedUs
        }
    }
}

/**
 * Coordinates MediaMuxer lifecycle and monotonic A/V timestamps across Pause/Resume cycles.
 * Buffers pre-start packets until all expected tracks report INFO_OUTPUT_FORMAT_CHANGED,
 * flushes them atomically inside tryStartMuxerLocked(), and performs zero allocations once started.
 */
class MuxerSyncController(
    fileDescriptor: FileDescriptor,
    private val expectAudioTrack: Boolean
) {
    companion object {
        private const val TAG = "MuxerSyncController"
        private const val MAX_PRE_START_SAMPLES = 256
    }

    private class PendingSample(
        val isVideo: Boolean,
        val data: ByteBuffer,
        val size: Int,
        val presentationTimeUs: Long,
        val flags: Int
    )

    private val muxer = MediaMuxer(fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private val lock = Any()
    private val ptsClock = MonotonicPtsClock()

    private var videoTrackIndex = -1
    private var audioTrackIndex = -1

    private val isMuxerStarted = AtomicBoolean(false)
    private val isReleased = AtomicBoolean(false)
    private var samplesWritten = 0L

    // Pre-start buffer only used before muxer.start(); cleared and nulled immediately on start.
    private var pendingSamples: ArrayList<PendingSample>? = ArrayList(32)
    private val flushBufferInfo = MediaCodec.BufferInfo()

    val isPaused: Boolean
        get() = ptsClock.isPaused

    fun setPaused(paused: Boolean) {
        ptsClock.setPaused(paused)
    }

    /**
     * Normalizes a raw CLOCK_MONOTONIC microsecond timestamp relative to recording start,
     * excluding cumulative pause duration.
     */
    fun normalizePtsUs(monotonicNowUs: Long): Long = ptsClock.normalizeTimestampUs(monotonicNowUs)

    /**
     * Returns normalized presentation timestamp in microseconds relative to recording start,
     * excluding any time spent paused.
     */
    fun currentNormalizedPtsUs(): Long = ptsClock.currentNormalizedPtsUs()

    fun totalPausedDurationUs(): Long = ptsClock.totalPausedDurationUs()

    fun addVideoTrack(format: MediaFormat): Int {
        synchronized(lock) {
            if (isReleased.get()) return -1
            if (videoTrackIndex == -1) {
                videoTrackIndex = muxer.addTrack(format)
                tryStartMuxerLocked()
            }
            return videoTrackIndex
        }
    }

    fun addAudioTrack(format: MediaFormat): Int {
        synchronized(lock) {
            if (isReleased.get()) return -1
            if (audioTrackIndex == -1) {
                audioTrackIndex = muxer.addTrack(format)
                tryStartMuxerLocked()
            }
            return audioTrackIndex
        }
    }

    private fun tryStartMuxerLocked() {
        if (isMuxerStarted.get() || isReleased.get()) return
        val videoReady = videoTrackIndex >= 0
        val audioReady = !expectAudioTrack || audioTrackIndex >= 0
        if (videoReady && audioReady) {
            muxer.start()
            isMuxerStarted.set(true)
            flushPendingSamplesLocked()
            Log.i(
                TAG,
                "MediaMuxer started (videoTrack=$videoTrackIndex, audioTrack=$audioTrackIndex, flushedSamples=$samplesWritten)"
            )
        }
    }

    private fun flushPendingSamplesLocked() {
        val queue = pendingSamples ?: return
        for (i in 0 until queue.size) {
            val sample = queue[i]
            val trackIndex = if (sample.isVideo) videoTrackIndex else audioTrackIndex
            if (trackIndex >= 0 && sample.size > 0) {
                flushBufferInfo.set(0, sample.size, sample.presentationTimeUs, sample.flags)
                muxer.writeSampleData(trackIndex, sample.data, flushBufferInfo)
                samplesWritten++
            }
        }
        queue.clear()
        pendingSamples = null
    }

    private fun bufferPendingSampleLocked(
        isVideo: Boolean,
        buffer: ByteBuffer,
        info: MediaCodec.BufferInfo
    ): Boolean {
        if (info.size <= 0) return false
        val queue = pendingSamples ?: return false

        if (queue.size >= MAX_PRE_START_SAMPLES) {
            if (isVideo && (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) {
                queue.removeAll { it.isVideo }
            }
            if (queue.size >= MAX_PRE_START_SAMPLES) {
                Log.w(TAG, "Pre-start sample queue full; dropping ${if (isVideo) "video" else "audio"} sample")
                return false
            }
        }

        val copy = ByteBuffer.allocate(info.size)
        val savedPos = buffer.position()
        val savedLimit = buffer.limit()
        buffer.position(info.offset)
        buffer.limit(info.offset + info.size)
        copy.put(buffer)
        copy.flip()
        buffer.position(savedPos)
        buffer.limit(savedLimit)

        queue.add(
            PendingSample(
                isVideo = isVideo,
                data = copy,
                size = info.size,
                presentationTimeUs = info.presentationTimeUs,
                flags = info.flags
            )
        )
        return true
    }

    fun writeVideoSample(buffer: ByteBuffer, info: MediaCodec.BufferInfo): Boolean {
        if (isPaused || isReleased.get()) return false
        synchronized(lock) {
            if (isPaused || isReleased.get()) return false
            if (!isMuxerStarted.get()) {
                return bufferPendingSampleLocked(isVideo = true, buffer = buffer, info = info)
            }
            if (videoTrackIndex >= 0 && info.size > 0) {
                muxer.writeSampleData(videoTrackIndex, buffer, info)
                samplesWritten++
                return true
            }
            return false
        }
    }

    fun writeAudioSample(buffer: ByteBuffer, info: MediaCodec.BufferInfo): Boolean {
        if (isPaused || isReleased.get()) return false
        synchronized(lock) {
            if (isPaused || isReleased.get()) return false
            if (!isMuxerStarted.get()) {
                return bufferPendingSampleLocked(isVideo = false, buffer = buffer, info = info)
            }
            if (audioTrackIndex >= 0 && info.size > 0) {
                muxer.writeSampleData(audioTrackIndex, buffer, info)
                samplesWritten++
                return true
            }
            return false
        }
    }

    fun stopAndRelease() {
        if (!isReleased.compareAndSet(false, true)) return
        synchronized(lock) {
            pendingSamples?.clear()
            pendingSamples = null
            try {
                if (isMuxerStarted.getAndSet(false) && samplesWritten > 0L) {
                    muxer.stop()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error stopping MediaMuxer cleanly", e)
            } finally {
                try {
                    muxer.release()
                } catch (e: Exception) {
                    Log.e(TAG, "Error releasing MediaMuxer", e)
                }
            }
        }
    }
}
