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
 * Every NAL is reported with its byte offset in the whole fed stream.
 */
internal class AnnexBStreamSplitter {
    private val pending = ByteArrayOutputStream()
    private var zerosTail = 0
    private var bytesFed = 0L
    private var nalStartOffset = 0L

    /** Feeds arbitrary bytes; returns (streamOffset, nal) for every completed NAL. */
    fun feed(chunk: ByteArray): List<Pair<Long, ByteArray>> {
        val out = ArrayList<Pair<Long, ByteArray>>()
        for ((idx, b0) in chunk.withIndex()) {
            require(pending.size() < 16 * 1024 * 1024) { "Recording NAL exceeds memory limit" }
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
                if (end > 0) out += nalStartOffset to data.copyOfRange(0, end)
                pending.reset()
                zerosTail = 0
                nalStartOffset = bytesFed + idx + 1
            } else {
                pending.write(b)
                zerosTail = 0
            }
        }
        bytesFed += chunk.size
        return out
    }

    /** Call at end of stream: emits the final NAL if one is pending. */
    fun finish(): List<Pair<Long, ByteArray>> {
        val data = pending.toByteArray()
        val end = data.size - zerosTail
        pending.reset()
        zerosTail = 0
        return if (end > 0) listOf(nalStartOffset to data.copyOfRange(0, end)) else emptyList()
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
        for ((_, nal) in splitter.feed(chunk)) handleNal(nal)
    }

    fun finish() {
        for ((_, nal) in splitter.finish()) handleNal(nal)
    }

    private fun handleNal(nal: ByteArray) {
        if (nal.isEmpty()) return
        val hevcType = XmClipParser.hevcType(nal)
        val avcType = nal[0].toInt() and 0x1F
        // Must mirror StreamingClipMuxer.feed exactly: only VCL NALs count,
        // non-VCL (wrappers 60..63, SEI, XM-private) is never a frame.
        if (hevcType !in 0..31) {
            if (hevcType !in 0..40 && avcType in 7..8) sawParams = true
            when (hevcType) {
                32, 33, 34 -> sawParams = true
            }
            return
        }
        sawParams = true
        // HEVC VCL counting with the same drop rules as the muxer.
        when {
            hevcType in 19..21 -> {
                hevcStarted = true
                hevcDroppingRasl = hevcType != 19 && hevcType != 20
                hevcAfterKey += 1
            }
            hevcStarted && hevcDroppingRasl && hevcType in 8..9 -> Unit // RASL: skip
            hevcStarted -> {
                hevcDroppingRasl = false
                hevcAfterKey += 1
            }
        }
        // H.264 VCL.
        when {
            avcType == 5 -> {
                avcStarted = true
                avcAfterKey += 1
            }
            avcStarted && avcType in 1..4 -> avcAfterKey += 1
        }
    }
}

/**
 * Feeds NALs into [android.media.MediaMuxer] one sample at a time; holds only
 * the codec parameter sets and the current NAL. Mirrors XmHevcMuxer's HEVC and
 * H.264 sample semantics (Annex-B prefixed samples, IDR/IRAP as key frames).
 *
 * Media time is byte-proportional: a NAL's wall-clock position inside the
 * segment = domainStart + byteOffset × domainDuration / domainTotalBytes.
 * Variable bitrate and motion gaps live in the byte positions, so this maps
 * time more faithfully than a fixed frame index, and it needs no frame count.
 */
internal class StreamingClipMuxer(
    private val outFile: java.io.File,
    /** Media time at the first byte of the fed stream (µs in segment domain). */
    private val domainStartUs: Long,
    /** Media duration covered by the fed stream, µs. */
    private val domainDurationUs: Long,
    /** Total byte size of the fed stream. */
    private val domainTotalBytes: Long,
    /** Wall-clock trim window (µs in segment domain); samples outside are dropped. */
    private val trimStartUs: Long = 0L,
    private val trimEndUs: Long = Long.MAX_VALUE,
) {
    private var muxer: android.media.MediaMuxer? = null
    private var videoIdx = -1
    private var started = false
    private var droppingRasl = false
    private var hevc = true

    private var vps: ByteArray? = null
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var avcSps: ByteArray? = null
    private var avcPps: ByteArray? = null
    private val info = android.media.MediaCodec.BufferInfo()

    /** Feeds one NAL with its byte offset in the fed stream. Only VCL NALs
     *  become samples — exactly the old parser's semantics
     *  (XmClipParser.parseHevc drops every non-VCL NAL: XM wrapper markers
     *  F9/FA/FC/FD are hevcType 60..63, SEI is 39..43, XM-private is 41..63 —
     *  writing those as samples corrupts the stream and kills decode after
     *  the first frames). Media time of a frame is proportional to its byte
     *  offset: motion gaps and bitrate spikes live in the byte positions. */
    fun feed(nal: ByteArray, byteOffset: Long) {
        if (nal.isEmpty()) return
        val hevcType = XmClipParser.hevcType(nal)
        val avcType = nal[0].toInt() and 0x1F
        // H.264 parameter sets can only be recognized by bytes that are not
        // valid HEVC NAL headers (the parser's own HEVC-then-AVC fallback
        // heuristic).
        if ((!started || !hevc) && hevcType !in 0..40) {
            when (avcType) {
                7 -> { avcSps = nal; return }
                8 -> { avcPps = nal; return }
            }
        }
        val useAvc = if (started) !hevc else avcSps != null && avcPps != null && sps == null
        if (useAvc) {
            if (avcType !in 1..5) return
        } else {
            when (hevcType) {
                32 -> { vps = nal; return }
                33 -> { sps = nal; return }
                34 -> { pps = nal; return }
            }
            if (hevcType !in 0..31) return
        }
        val mediaOffsetUs = mediaTime(byteOffset)
        if (mediaOffsetUs < trimStartUs || mediaOffsetUs >= trimEndUs) return // outside trim window
        if (started) {
            writeSample(nal, hevcType, avcType, mediaOffsetUs)
        } else {
            maybeStart(nal, hevcType, avcType, mediaOffsetUs)
        }
    }

    private fun mediaTime(byteOffset: Long): Long =
        if (domainTotalBytes > 0) {
            domainStartUs + (byteOffset.toDouble() * domainDurationUs / domainTotalBytes).toLong()
        } else {
            domainStartUs
        }

    private fun maybeStart(nal: ByteArray, hevcType: Int, avcType: Int, mediaOffsetUs: Long) {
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
            writeSample(nal, hevcType, avcType, mediaOffsetUs)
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
            writeSample(nal, hevcType, avcType, mediaOffsetUs)
        }
    }

    private fun start(format: android.media.MediaFormat) {
        check(muxer == null) { "muxer already started" }
        val m = android.media.MediaMuxer(outFile.absolutePath, android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            videoIdx = m.addTrack(format)
            m.start()
            muxer = m
            started = true
        } catch (e: Exception) {
            runCatching { m.release() }
            throw e
        }
    }

    private fun writeSample(nal: ByteArray, hevcType: Int, avcType: Int, mediaOffsetUs: Long) {
        val m = muxer ?: return
        if (hevc && droppingRasl && hevcType in 8..9) return
        droppingRasl = false
        val sample = ByteArray(4 + nal.size).also {
            it[0] = 0; it[1] = 0; it[2] = 0; it[3] = 1
            System.arraycopy(nal, 0, it, 4, nal.size)
        }
        // PTS in the OUTPUT file domain: media position relative to the trim
        // window start (0 when untrimmed).
        val pts = mediaOffsetUs - trimStartUs
        val key = if (hevc) hevcType in 16..21 else avcType == 5
        info.set(0, sample.size, pts, if (key) android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
        m.writeSampleData(videoIdx, java.nio.ByteBuffer.wrap(sample), info)
        // A mid-stream CRA/BLA re-arms the RASL drop (mirrors the counter).
        if (hevc && hevcType in 16..21 && hevcType != 19 && hevcType != 20) droppingRasl = true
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
