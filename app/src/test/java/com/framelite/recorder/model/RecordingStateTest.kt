package com.framelite.recorder.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class RecordingStateTest {

    @Test
    fun `recording state variants preserve payloads and equality`() {
        val idle = RecordingState.Idle
        val countdown = RecordingState.Countdown(remainingSeconds = 3)
        val recording = RecordingState.Recording(elapsedSeconds = 42L)
        val paused = RecordingState.Paused(elapsedSeconds = 42L)
        val stopping = RecordingState.Stopping
        val error = RecordingState.Error("Encoder init failed")

        assertEquals(3, countdown.remainingSeconds)
        assertEquals(42L, recording.elapsedSeconds)
        assertEquals(42L, paused.elapsedSeconds)
        assertEquals("Encoder init failed", error.message)
        assertNotEquals(countdown as RecordingState, recording as RecordingState)
        assertNotEquals(recording as RecordingState, paused as RecordingState)
        assertNotEquals(idle as RecordingState, stopping as RecordingState)
        assertEquals(RecordingState.Recording(), RecordingState.Recording(0L))
        assertEquals(RecordingState.Paused(), RecordingState.Paused(0L))
    }
}
