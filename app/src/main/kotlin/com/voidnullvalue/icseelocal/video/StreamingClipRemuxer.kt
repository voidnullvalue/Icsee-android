package com.voidnullvalue.icseelocal.video

import java.io.ByteArrayOutputStream

/**
 * RAM-bounded remux path for LONG clips (option A in TODO.md): the whole clip
 * never lives in memory. Two passes over a temp file on disk:
 *
 *  1. [StreamingFrameCounter] — counts frames from the clean random-access
 *     start while the download streams into the temp file (also proves the
 *     layout is the streamable Annex-B/nested one before phase 2 commits).
 *  2. [StreamingClipMuxer] — re-reads the temp file in chunks, splits NALs
 *     incrementally and feeds MediaMuxer samples one at a time.
 *
 * PTS spacing mirrors XmHevcMuxer (index * durationUs/frames, from the known
 * clip Begin/EndTime), which requires the frame count up front — hence the
 * counting pass. Audio is NOT carried on this path (G.711→AAC needs the whole
 * alaw stream in RAM); long clips are exported video-only.
 */

/**
 * Incremental Annex-B NAL splitter over arbitrary chunk boundaries. Net
 * behavior matches [XmClipParser.splitAnnexB] (3-byte start codes matched;
 * the leading 0x00 of a 4-byte start code is never left on the previous NAL).
 * NAL payloads essentially never end in `00 00` (RBSP trailing bits), so the
 * split point on a run of >= 3 zeros always falls outside real payload data.
 */
internal class AnnexBStreamSplitter {
    private val pending = ByteArrayOutputStream()
    private var zerosTail = 0

    /** Feeds arbitrary bytes; returns every NAL that became complete. */
    fun feed(chunk: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        for (b0 in chunk) {
            val b = b0.toInt() and 0xFF
            if (b == 0) {
                pending.write(b)
                zerosTail++
            } else if (b == 1 && zerosTail >= 2) {
                // Start code complete: pending ends with the zeros of "00 00 01"
                // (plus any leading zeros of a 4-byte code). Everything before
                // them is a finished NAL.
                val data = pending.toByteArray()
                val end = data.size - zerosTail
                if (end > 0) out += data.copyOfRange(0, end)
                pending.reset()
                zerosTail = 0
            } else {
                pending.write(b)
                zerosTail = 0
            }
        }
        return out
    }

    /** Call at end of stream: emits the final NAL if one is pending. */
    fun finish(): List<ByteArray> {
        val data = pending.toByteArray()
        val end = data.size - zerosTail
        pending.reset()
        zerosTail = 0
        return if (end > 0) listOf(data.copyOfRange(0, end)) else emptyList()
    }
}

/**
 * Counts video frames from the clean random-access start (same drop rules as
 * XmHevcMuxer: HEVC starts at IDR/BLA/CRA and skips the RASL pictures after
 * CRA/BLA; H.264 starts at the first IDR). XM wrapper NALs are peeled, so
 * both the interleaved and the nested live-confirmed layouts count.
 */
internal class StreamingFrameCounter {
    private val splitter = AnnexBStreamSplitter()
    private var hevcAfterKey = 0
    private var avcAfterKey = 0
    private var hevcDroppingRasl = false
    private var hevcStarted = false
    private var avcStarted = false
    private var sawParams = false

    val frames: Int
        get() = if (hevcAfterKey > 0) hevcAfterKey else avcAfterKey

    val sawVideoParams: Boolean get() = sawParams

    fun feed(chunk: ByteArray) {
        for (nal in splitter.feed(chunk)) handleNal(nal)
    }

    fun finish() {
        for (nal in splitter.finish()) handleNal(nal)
    }

    private fun handleNal(nal: ByteArray) {
        if (nal.isEmpty()) return
        val peeled = if (XmClipParser.hevcType(nal) in 124..126) {
            XmClipParser.extractFromXmWrapper(nal)
        } else {
            listOf(nal)
        }
        for (n in peeled) {
            if (n.isEmpty()) continue
            val hevcType = XmClipParser.hevcType(n)
            if (hevcType in 32..34) {
                sawParams = true
                continue
            }
            if ((n[0].toInt() and 0x1F) in 7..8) {
                sawParams = true
                continue
            }
            // HEVC VCL counting with the same drop rules as the muxer.
            when {
                hevcType in 19..21 -> {
                    hevcStarted = true
                    hevcDroppingRasl = hevcType != 19 && hevcType != 20
                    hevcAfterKey += 1
                }
                hevcStarted && hevcDroppingRasl && hevcType in 8..9 -> Unit // RASL: skip
                hevcStarted && hevcType in 0..31 -> {
                    hevcDroppingRasl = false
                    hevcAfterKey += 1
                }
            }
            // H.264 VCL.
            val avcType = n[0].toInt() and 0x1F
            when {
                avcType == 5 -> {
                    avcStarted = true
                    avcAfterKey += 1
                }
                avcStarted && avcType in 1..4 -> avcAfterKey += 1
            }
        }
    }
}

/**
 * Feeds NALs into [android.media.MediaMuxer] one sample at a time; holds only
 * the codec parameter sets and the current NAL. Mirrors XmHevcMuxer's HEVC and
 * H.264 sample semantics (Annex-B prefixed samples, index-based PTS, IDR/IRAP
 * as key frames), with the frame duration precomputed from the counting pass.
 */
internal class StreamingClipMuxer(
    private val outFile: java.io.File,
    private val frameCount: Int,
    private val durationUs: Long?,
    fps: Int = 12,
) {
    private val frameDurUs: Long = when {
        durationUs != null && durationUs > 0 && frameCount > 0 ->
            (durationUs / frameCount).coerceAtLeast(1_000L)
        else -> 1_000_000L / fps.coerceAtLeast(1)
    }

    private var muxer: android.media.MediaMuxer? = null
    private var videoIdx = -1
    private var framesWritten = 0
    private var started = false
    private var droppingRasl = false
    private var hevc = true

    private var vps: ByteArray? = null
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var avcSps: ByteArray? = null
    private var avcPps: ByteArray? = null
    private val info = android.media.MediaCodec.BufferInfo()

    /** Feeds one NAL (start codes stripped, XM wrappers already peeled). */
    fun feed(nal: ByteArray) {
        if (nal.isEmpty()) return
        val hevcType = XmClipParser.hevcType(nal)
        val avcType = nal[0].toInt() and 0x1F
        // H.264 parameter sets can only be recognized by bytes that are not
        // valid HEVC NAL headers (the parser's own HEVC-then-AVC fallback
        // heuristic).
        if (hevcType !in 0..40) {
            when (avcType) {
                7 -> { avcSps = nal; return }
                8 -> { avcPps = nal; return }
            }
        }
        if (hevcType in 32..34) {
            when (hevcType) {
                32 -> vps = nal
                33 -> sps = nal
                34 -> pps = nal
            }
            return
        }
        if (hevcType in 124..126) return // unpeeled wrapper: ignore
        if (started) {
            writeSample(nal, hevcType, avcType)
        } else {
            maybeStart(nal, hevcType, avcType)
        }
    }

    private fun maybeStart(nal: ByteArray, hevcType: Int, avcType: Int) {
        if (hevcType in 16..21) {
            // HEVC path (an IDR/IRAP NAL header can't be a valid H.264 NAL).
            val spsNal = sps ?: return // params not seen yet: keep dropping
            val (w, h) = HevcSps.dimensions(spsNal)
            require(w > 0 && h > 0) { "invalid HEVC dimensions ${w}x$h" }
            hevc = true
            start(
                android.media.MediaFormat.createVideoFormat("video/hevc", w, h).apply {
                    val csd = ByteArrayOutputStream()
                    listOfNotNull(vps, spsNal, pps).forEach {
                        csd.write(XmHevcMuxer.START_CODE)
                        csd.write(it)
                    }
                    setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(csd.toByteArray()))
                },
            )
            // CRA/BLA need the RASL pictures after them dropped.
            droppingRasl = hevcType != 19 && hevcType != 20
            writeSample(nal, hevcType, avcType)
        } else if (avcType == 5 && hevcType !in 0..40) {
            val spsNal = avcSps ?: return
            val (w, h) = AvcSps.dimensions(spsNal)
            require(w > 0 && h > 0) { "invalid H.264 dimensions ${w}x$h" }
            hevc = false
            start(
                android.media.MediaFormat.createVideoFormat("video/avc", w, h).apply {
                    setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(XmHevcMuxer.START_CODE + spsNal))
                    avcPps?.let { setByteBuffer("csd-1", java.nio.ByteBuffer.wrap(XmHevcMuxer.START_CODE + it)) }
                },
            )
            writeSample(nal, hevcType, avcType)
        }
    }

    private fun start(format: android.media.MediaFormat) {
        check(muxer == null) { "muxer already started" }
        val m = android.media.MediaMuxer(outFile.absolutePath, android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        videoIdx = m.addTrack(format)
        m.start()
        muxer = m
        started = true
    }

    private fun writeSample(nal: ByteArray, hevcType: Int, avcType: Int) {
        val m = muxer ?: return
        if (droppingRasl) {
            if (hevcType in 8..9) return
            droppingRasl = false
        }
        val sample = ByteArray(4 + nal.size).also {
            it[0] = 0; it[1] = 0; it[2] = 0; it[3] = 1
            System.arraycopy(nal, 0, it, 4, nal.size)
        }
        val pts = framesWritten.toLong() * frameDurUs
        val key = if (hevc) hevcType in 16..21 else avcType == 5
        info.set(0, sample.size, pts, if (key) android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
        m.writeSampleData(videoIdx, java.nio.ByteBuffer.wrap(sample), info)
        framesWritten++
    }

    /** Stops the muxer. Throws when no clean random-access start was found. */
    fun finish() {
        val m = muxer ?: throw IllegalStateException("no keyframe found in clip")
        m.stop()
        m.release()
        muxer = null
    }

    fun abort() {
        runCatching { muxer?.release() }
        muxer = null
    }
}
