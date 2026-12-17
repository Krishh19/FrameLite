package com.framelite.recorder.model

sealed class RecordingState {
    data object Idle : RecordingState()
    data class Countdown(val remainingSeconds: Int) : RecordingState()
    data class Recording(val elapsedSeconds: Long = 0L) : RecordingState()
    data class Paused(val elapsedSeconds: Long = 0L) : RecordingState()
    data object Stopping : RecordingState()
    data class Error(val message: String) : RecordingState()
}
