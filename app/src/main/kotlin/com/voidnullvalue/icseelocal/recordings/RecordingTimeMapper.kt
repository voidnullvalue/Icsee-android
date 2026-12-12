package com.voidnullvalue.icseelocal.recordings

import java.time.Duration
import java.time.LocalDateTime
import kotlin.math.sqrt

/** Coarse camera wall time and a monotonic, calibrated presentation clock stay separate. */
class RecordingTimeMapper(private val requested: LocalDateTime) {
    private var anchor: LocalDateTime? = null
    private var anchorPicture = 0L
    private var pictures = 0L
    private var nominalFps = 0
    private var periodNs = 0.0
    private var presentationNs = 0.0
    private var audioNs = 0L
    private var basisPicture = 0L
    private var basisPresentationNs = 0.0
    private var deviceFit = CadenceFit()
    private var audioFit = CadenceFit()

    /** Only established 8 kHz G.711 samples enter this clock, never network byte counts. */
    fun audio(samples: Int) {
        require(samples in 1..XmMediaDemuxer.MAX_UNIT_BYTES)
        audioNs += samples * 125_000L
        require(audioNs <= 172_810L * 1_000_000_000L) {
            "Recording audio duration exceeds safety limit"
        }
    }

    private fun resetCalibration() {
        basisPicture = pictures
        basisPresentationNs = presentationNs
        deviceFit = CadenceFit()
        audioFit = CadenceFit()
        periodNs = 1_000_000_000.0 / nominalFps
    }

    private fun plausible(period: Double?): Double? = period?.takeIf {
        val fps = 1_000_000_000.0 / it
        fps in maxOf(1.0, nominalFps * .75)..minOf(120.0, nominalFps * 1.5)
    }

    fun video(unit: XmMediaUnit.Video): MediaPosition {
        require(unit.fps in 1..120) { "Invalid recording frame cadence" }
        val device = unit.cameraTime
        if (nominalFps != unit.fps) {
            nominalFps = unit.fps
            resetCalibration()
        }
        if (device != null) {
            val previous = anchor
            require(previous == null || device >= previous) {
                "Camera recording timestamps moved backwards"
            }
            if (previous != null) {
                val actualNs = Duration.between(previous, device).toNanos()
                val expectedNs = (pictures - anchorPicture) * periodNs
                // Preserve missing footage rather than learning an artificially slow cadence.
                if (actualNs - expectedNs > 2_000_000_000.0) resetCalibration()
            }
            deviceFit.observe(
                pictures.toDouble(),
                Duration.between(requested, device).toNanos().toDouble(),
            )
            anchor = device
            anchorPicture = pictures
        }
        if (audioNs > 0) audioFit.observe(pictures.toDouble(), audioNs.toDouble())
        // Seconds-quantized headers require multiple GOPs. Audio may refine a
        // compatible rate only when its interleaving has a small measured residual.
        val anchored = plausible(deviceFit.period(4, 8_000_000_000.0, 1_000_000_000.0))
        val sampled =
            plausible(audioFit.period(8, 1_000_000_000.0, 80_000_000.0))?.takeIf {
                anchored == null || it / anchored in .9..1.1
            }
        periodNs = sampled ?: anchored ?: (1_000_000_000.0 / nominalFps)
        val time = (anchor ?: requested).plusNanos(((pictures - anchorPicture) * periodNs).toLong())
        val pts = (presentationNs / 1000).toLong()
        val target = basisPresentationNs + (pictures - basisPicture) * periodNs
        // Smooth calibration changes; never backdate samples or abruptly change rate.
        val correction =
            ((target - presentationNs) / (unit.fps * 4.0)).coerceIn(-periodNs * .05, periodNs * .05)
        presentationNs += periodNs + correction
        require(presentationNs <= 172_810.0 * 1_000_000_000) {
            "Recording presentation duration exceeds safety limit"
        }
        pictures++
        return MediaPosition(
            time,
            pts,
            if (device != null) TimingConfidence.DEVICE_SECONDS
            else if (anchor != null) TimingConfidence.FRAME_CADENCE
            else TimingConfidence.APPROXIMATE,
        )
    }
}

/** Constant-memory least-squares fit; the residual rejects bursty/unrelated audio timing. */
private class CadenceFit {
    private var count = 0
    private var firstX = 0.0
    private var firstY = 0.0
    private var span = 0.0
    private var meanX = 0.0
    private var meanY = 0.0
    private var xx = 0.0
    private var xy = 0.0
    private var yy = 0.0

    fun observe(frame: Double, time: Double) {
        if (count == 0) {
            firstX = frame
            firstY = time
        }
        val x = frame - firstX
        val y = time - firstY
        span = y
        count++
        val dx = x - meanX
        val dy = y - meanY
        meanX += dx / count
        meanY += dy / count
        xx += dx * (x - meanX)
        xy += dx * (y - meanY)
        yy += dy * (y - meanY)
    }

    fun period(minCount: Int, minSpan: Double, maxResidual: Double): Double? {
        if (count < minCount || span < minSpan || xx <= 0) return null
        val residual = sqrt(maxOf(0.0, yy - xy * xy / xx) / count)
        return (xy / xx).takeIf { it.isFinite() && it > 0 && residual <= maxResidual }
    }
}
