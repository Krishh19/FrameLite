package com.framelite.recorder.model

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream

class SavedRecordingTest {

    private fun sample(
        durationMs: Long = 65_000L,
        sizeBytes: Long = 10_485_760L,
        width: Int = 1072,
        height: Int = 2400
    ) = SavedRecording(
        id = 101L,
        contentUriString = "content://media/external/video/media/101",
        displayName = "FrameLite_20261217.mp4",
        durationMs = durationMs,
        sizeBytes = sizeBytes,
        width = width,
        height = height,
        dateAddedSeconds = 1_765_980_000L
    )

    @Test
    fun `formattedDuration formats mm ss and hh mm ss cleanly`() {
        assertEquals("00:00", sample(durationMs = -500L).formattedDuration())
        assertEquals("01:05", sample(durationMs = 65_000L).formattedDuration())
        assertEquals("01:01:05", sample(durationMs = 3_665_000L).formattedDuration())
    }

    @Test
    fun `formattedSize formats bytes KB MB and GB cleanly`() {
        assertEquals("0 B", sample(sizeBytes = -10L).formattedSize())
        assertEquals("512 B", sample(sizeBytes = 512L).formattedSize())
        assertEquals("2.5 KB", sample(sizeBytes = 2_560L).formattedSize())
        assertEquals("10.0 MB", sample(sizeBytes = 10L * 1024L * 1024L).formattedSize())
        assertEquals("1.50 GB", sample(sizeBytes = (1.5 * 1024.0 * 1024.0 * 1024.0).toLong()).formattedSize())
    }

    @Test
    fun `formattedResolution hides invalid dimensions`() {
        assertEquals("1072x2400", sample(width = 1072, height = 2400).formattedResolution())
        assertEquals("", sample(width = 0, height = 2400).formattedResolution())
        assertEquals("", sample(width = 1072, height = -1).formattedResolution())
    }

    @Test
    fun `savedRecording survives Java serialization`() {
        val original = sample()
        val bytes = ByteArrayOutputStream().use { baos ->
            ObjectOutputStream(baos).use { oos -> oos.writeObject(original) }
            baos.toByteArray()
        }
        ObjectInputStream(ByteArrayInputStream(bytes)).use { ois ->
            assertEquals(original, ois.readObject() as SavedRecording)
        }
    }
}
