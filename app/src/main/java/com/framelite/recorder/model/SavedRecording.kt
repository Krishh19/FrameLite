package com.framelite.recorder.model

import java.io.Serializable
import java.util.Locale

data class SavedRecording(
    val id: Long,
    val contentUriString: String,
    val displayName: String,
    val durationMs: Long,
    val sizeBytes: Long,
    val width: Int,
    val height: Int,
    val dateAddedSeconds: Long
) : Serializable {

    fun formattedDuration(): String {
        val totalSeconds = durationMs.coerceAtLeast(0L) / 1_000L
        val hours = totalSeconds / 3_600L
        val minutes = (totalSeconds % 3_600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    fun formattedSize(): String {
        val safeBytes = sizeBytes.coerceAtLeast(0L)
        return when {
            safeBytes < 1_024L -> "$safeBytes B"
            safeBytes < 1_024L * 1_024L -> String.format(Locale.US, "%.1f KB", safeBytes / 1_024.0)
            safeBytes < 1_024L * 1_024L * 1_024L -> String.format(Locale.US, "%.1f MB", safeBytes / (1_024.0 * 1_024.0))
            else -> String.format(Locale.US, "%.2f GB", safeBytes / (1_024.0 * 1_024.0 * 1_024.0))
        }
    }

    fun formattedResolution(): String =
        if (width > 0 && height > 0) "${width}x${height}" else ""

    companion object {
        private const val serialVersionUID: Long = 1L
    }
}
