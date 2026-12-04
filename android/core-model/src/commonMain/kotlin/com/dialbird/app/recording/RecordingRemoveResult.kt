package com.dialbird.app.recording

sealed class RecordingRemoveResult {
    data object Removed : RecordingRemoveResult()
    data object BlockedActive : RecordingRemoveResult()
    data class StorageDeleteFailed(val storage: String, val reason: String) : RecordingRemoveResult()
    data object NasTargetMismatch : RecordingRemoveResult()
}
