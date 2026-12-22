package dev.indoormap.capture

enum class Mode { PHOTO, VIDEO }
data class SessionSummary(val id: String, val site: String, val status: String, val takenAt: Long)
data class RecorderState(
    val sessionId: String? = null,
    val recording: Boolean = false,
    val mode: Mode = Mode.VIDEO,
    val startNs: Long = 0,
    val startUtc: Long = 0,
    val videoNs: Long = 0,
    val stopping: Boolean = false,
    val photoPending: Boolean = false,
    val sampleCount: Long = 0,
    val readings: String = "",
    val photoCount: Int = 0,
    val landmarkCount: Int = 0,
    val audioRecording: Boolean = false,
    val message: String = "",
    val sessions: List<SessionSummary> = emptyList(),
)
