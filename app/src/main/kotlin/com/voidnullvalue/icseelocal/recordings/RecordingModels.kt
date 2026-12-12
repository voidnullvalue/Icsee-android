package com.voidnullvalue.icseelocal.recordings

import java.security.MessageDigest
import java.time.Duration
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

val CAMERA_TIME: DateTimeFormatter =
    DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
        .withResolverStyle(java.time.format.ResolverStyle.STRICT)

fun cameraTime(value: String): LocalDateTime? = runCatching {
    // The bundled configuration spec permits an exclusive end written as 24:00:00.
    if (value.length == 19 && value.endsWith(" 24:00:00")) {
        java.time.LocalDate.parse(value.take(10)).plusDays(1).atStartOfDay()
    } else LocalDateTime.parse(value, CAMERA_TIME)
}
    .getOrNull()

fun LocalDateTime.wireTime(): String = format(CAMERA_TIME)

/** Camera-local time; deliberately has no phone timezone or UTC conversion. */
data class RecordingIdentity(
    val cameraId: String,
    val channel: Int,
    val fileName: String,
    val begin: LocalDateTime,
    val end: LocalDateTime,
    val stream: Int = 0,
) {
    init {
        require(cameraId.isNotBlank() && channel in 0..255 && stream in 0..1)
        require(
            fileName.isNotBlank() &&
                fileName.length <= 4096 &&
                fileName.none { it.isISOControl() } &&
                fileName.split('/').none { it == ".." }
        )
        require(end > begin && Duration.between(begin, end).seconds <= 172800)
    }

    val cacheKey: String
        get() {
            val fields =
                listOf(
                    cameraId,
                    channel.toString(),
                    fileName,
                    begin.toString(),
                    end.toString(),
                    stream.toString(),
                )
            val canonical = fields.joinToString("") { "${it.length}:$it" }
            return MessageDigest.getInstance("SHA-256")
                .digest(canonical.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }
}

data class RecordingSegment(
    val identity: RecordingIdentity,
    val bytes: Long?,
    val type: RecordingType = RecordingType.UNKNOWN,
) {
    init {
        require(bytes == null || bytes >= 0)
    }

    fun contains(time: LocalDateTime) = time >= identity.begin && time < identity.end
}

enum class RecordingType {
    CONTINUOUS,
    MOTION,
    ALARM,
    UNKNOWN,
}

/** Only independently confirmed intervals belong here, never filename guesses. */
data class RecordingEvent(
    val id: String,
    val begin: LocalDateTime,
    val end: LocalDateTime,
    val type: RecordingType,
) {
    init {
        require(end > begin && type in setOf(RecordingType.MOTION, RecordingType.ALARM))
    }
}

data class RecordingTimeline(
    val segments: List<RecordingSegment>,
    val events: List<RecordingEvent> = emptyList(),
) {
    fun at(time: LocalDateTime) =
        segments.filter { it.contains(time) }.minByOrNull { it.identity.begin }

    /** Cover each available instant once, even when catalogs expose overlapping aliases. */
    fun exportWindows(begin: LocalDateTime, end: LocalDateTime): List<RecordingExportWindow> {
        require(begin < end)
        val windows = mutableListOf<RecordingExportWindow>()
        var cursor = begin
        while (cursor < end) {
            val segment = at(cursor) ?: next(cursor)?.takeIf { it.identity.begin < end } ?: break
            val from = maxOf(cursor, segment.identity.begin)
            val until = minOf(end, segment.identity.end)
            windows += RecordingExportWindow(segment, from, until)
            cursor = until
        }
        return windows
    }

    fun next(time: LocalDateTime) =
        segments.filter { it.identity.begin > time }.minByOrNull { it.identity.begin }
}

data class RecordingExportWindow(
    val segment: RecordingSegment,
    val begin: LocalDateTime,
    val end: LocalDateTime,
)

fun recordingBytes(raw: String): Long? {
    val value = raw.trim()
    val kb =
        if (value.startsWith("0x", true)) value.drop(2).toLongOrNull(16) else value.toLongOrNull()
    return kb?.takeIf { it >= 0 && it <= Long.MAX_VALUE / 1024 }?.times(1024)
}

enum class CompletionReason {
    NATURAL_END,
    INTERVAL_SATISFIED,
    PREFIX,
    CANCELLED,
    CONNECTION_LOST,
    IDLE_TIMEOUT,
    BYTE_BUDGET,
    STORAGE,
    UNSUPPORTED,
    INVALID_MEDIA,
}

enum class TimingConfidence {
    DEVICE_SECONDS,
    FRAME_CADENCE,
    APPROXIMATE,
}

data class MediaPosition(
    val time: LocalDateTime,
    val presentationUs: Long,
    val confidence: TimingConfidence,
)

data class PlaybackContext(
    val identity: RecordingIdentity,
    val sessionId: UInt,
    val operation: Long,
    val requested: LocalDateTime,
    val end: LocalDateTime,
)

enum class PlaybackPhase {
    Idle,
    Connecting,
    Buffering,
    Playing,
    Paused,
    Seeking,
    Reconnecting,
    NoFootage,
    Ended,
    Error,
}

data class RecordingPlaybackState(
    val phase: PlaybackPhase = PlaybackPhase.Idle,
    val requested: LocalDateTime? = null,
    val actual: LocalDateTime? = null,
    val confidence: TimingConfidence = TimingConfidence.APPROXIMATE,
    val error: String? = null,
    val operation: Long = 0,
    val bytes: Long = 0,
    val firstFrameMs: Long? = null,
    val receivedPictures: Long = 0,
    val renderedFrames: Long = 0,
    val codec: String? = null,
    val width: Int = 0,
    val height: Int = 0,
    val bufferedDurationMs: Long = 0,
    val allocatorBytes: Int = 0,
    val seekCount: Long = 0,
    val cancellationCount: Long = 0,
    val decoderErrors: Long = 0,
    val reconnectCount: Long = 0,
    val completion: CompletionReason? = null,
    val nextAvailable: LocalDateTime? = null,
)

data class RecordingPlaybackSettings(val speed: Float = 1f, val volume: Float = 1f)
