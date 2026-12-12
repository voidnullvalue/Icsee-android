package com.voidnullvalue.icseelocal.recordings

import java.time.Duration
import java.time.LocalDateTime

/** Device seconds anchor frame cadence; bytes are never used as a clock. */
class RecordingTimeMapper(private val requested: LocalDateTime) {
    private var anchor: LocalDateTime? = null
    private var frame = 0L
    private var lastTime: LocalDateTime? = null
    private var first: LocalDateTime? = null
    private var lastPts = -1L

    fun video(unit: XmMediaUnit.Video): MediaPosition {
        val device = unit.cameraTime
        if (device != null) {
            val old = lastTime
            require(old == null || Duration.between(old, device).seconds >= -2) {
                "Recording timestamps moved backwards"
            }
            anchor = device
            frame = 0
        }
        val base = anchor ?: requested
        var time = base.plusNanos(frame * 1_000_000_000L / unit.fps)
        // Headers resolve only whole seconds. Keep monotonic presentation time
        // through quantization while preserving explicit gaps forward in time.
        if (lastTime != null && time < lastTime)
            time = lastTime!!.plusNanos(1_000_000_000L / unit.fps)
        if (first == null) first = time
        val pts = maxOf(lastPts + 1, Duration.between(first, time).toNanos() / 1000)
        lastPts = pts
        lastTime = time
        frame++
        return MediaPosition(
            time,
            pts,
            if (device != null) TimingConfidence.DEVICE_SECONDS
            else if (anchor != null) TimingConfidence.FRAME_CADENCE
            else TimingConfidence.APPROXIMATE,
        )
    }
}
