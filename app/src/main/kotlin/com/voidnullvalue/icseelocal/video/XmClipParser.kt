package com.voidnullvalue.icseelocal.video

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pulls H.264/H.265 access units out of a Xiongmai private-framed SD-card clip.
 *
 * Clips are typically Annex-B with XM wrapper NAL markers (`0xF9`/`0xFA`/`0xFC`/`0xFD`
 * = reserved HEVC types 60–63) interleaved with real VPS/SPS/PPS/VCL NALs.
 * Some firmware revisions nest the elementary stream *inside* those wrappers
 * (with an 8–16 byte XM sub-header) and/or use length-prefixed NALs — this
 * parser tries each layout before giving up.
 */
internal object XmClipParser {
    data class HevcTrack(
        val vps: ByteArray?,
        val sps: ByteArray,
        val pps: ByteArray?,
        val frames: List<ByteArray>,
    )

    data class AvcTrack(
        val sps: ByteArray,
        val pps: ByteArray?,
        val frames: List<ByteArray>,
    )

    sealed interface Parsed {
        data class Hevc(val track: HevcTrack) : Parsed
        data class Avc(val track: AvcTrack) : Parsed
    }

    fun parse(raw: ByteArray): Parsed {
        require(raw.isNotEmpty()) { "downloaded clip is empty (0 bytes) — Claim/DownloadStart likely failed" }

        // 1) Top-level Annex-B split (the live-confirmed layout).
        parseHevc(splitAnnexB(raw))?.let { return Parsed.Hevc(it) }
        parseAvc(splitAnnexB(raw))?.let { return Parsed.Avc(it) }

        // 2) Peel XM wrappers and look inside their payloads.
        val nested = ArrayList<ByteArray>()
        for (nal in splitAnnexB(raw)) {
            if (nal.isEmpty()) continue
            val hevcType = hevcType(nal)
            if (hevcType in 60..63) {
                nested += extractFromXmWrapper(nal)
            } else {
                nested += nal
            }
        }
        if (nested.isNotEmpty()) {
            parseHevc(nested)?.let { return Parsed.Hevc(it) }
            parseAvc(nested)?.let { return Parsed.Avc(it) }
        }

        // 3) Whole-buffer length-prefixed scan (HVCC/AVCC without start codes).
        val lengthPrefixed = splitLengthPrefixed(raw, offset = 0)
        parseHevc(lengthPrefixed)?.let { return Parsed.Hevc(it) }
        parseAvc(lengthPrefixed)?.let { return Parsed.Avc(it) }

        val types = splitAnnexB(raw)
            .take(32)
            .map { nal -> if (nal.isEmpty()) -1 else hevcType(nal) }
        throw IllegalArgumentException(
            "no H.264/H.265 parameter sets found in clip " +
                "(${raw.size} bytes, first NAL types=$types)",
        )
    }

    private fun parseHevc(nals: List<ByteArray>): HevcTrack? {
        var vps: ByteArray? = null
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        val frames = ArrayList<ByteArray>()
        for (nal in nals) {
            if (nal.isEmpty()) continue
            when (val type = hevcType(nal)) {
                32 -> vps = nal
                33 -> sps = nal
                34 -> pps = nal
                in 0..31 -> frames.add(nal)
                else -> Unit
            }
        }
        val spsNal = sps ?: return null
        if (frames.isEmpty()) return null
        return HevcTrack(vps, spsNal, pps, frames)
    }

    private fun parseAvc(nals: List<ByteArray>): AvcTrack? {
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        val frames = ArrayList<ByteArray>()
        for (nal in nals) {
            if (nal.isEmpty()) continue
            when (val type = nal[0].toInt() and 0x1F) {
                7 -> sps = nal
                8 -> pps = nal
                in 1..5 -> frames.add(nal)
                else -> Unit
            }
        }
        val spsNal = sps ?: return null
        if (frames.isEmpty()) return null
        return AvcTrack(spsNal, pps, frames)
    }

    /**
     * XM wrapper body after the 1-byte marker: try a few known sub-header lengths,
     * then Annex-B and length-prefixed splits of the remainder.
     */
    internal fun extractFromXmWrapper(wrapperNal: ByteArray): List<ByteArray> {
        // wrapperNal[0] is the marker (F9/FA/FC/FD); payload follows.
        if (wrapperNal.size < 8) return emptyList()
        val out = ArrayList<ByteArray>()
        for (hdrLen in intArrayOf(0, 4, 8, 12, 15, 16)) {
            if (wrapperNal.size <= 1 + hdrLen) continue
            val body = wrapperNal.copyOfRange(1 + hdrLen, wrapperNal.size)
            val annex = splitAnnexB(body)
            if (annex.any { it.isNotEmpty() && (hevcType(it) in 32..34 || (it[0].toInt() and 0x1F) in 7..8) }) {
                out += annex
                return out
            }
            val prefixed = splitLengthPrefixed(body, 0)
            if (prefixed.any { it.isNotEmpty() && (hevcType(it) in 32..34 || (it[0].toInt() and 0x1F) in 7..8) }) {
                out += prefixed
                return out
            }
        }
        // Fallback: treat remainder after a 15-byte sub-header as more Annex-B.
        if (wrapperNal.size > 16) out += splitAnnexB(wrapperNal.copyOfRange(16, wrapperNal.size))
        return out
    }

    fun splitAnnexB(data: ByteArray): List<ByteArray> {
        val starts = ArrayList<Int>()
        var i = 0
        while (i < data.size - 3) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1) {
                starts.add(i + 3)
                i += 3
            } else {
                i++
            }
        }
        val out = ArrayList<ByteArray>(starts.size)
        for (k in starts.indices) {
            val s = starts[k]
            var e = if (k + 1 < starts.size) starts[k + 1] - 3 else data.size
            // Drop the leading 0x00 of a 4-byte start code (`00 00 00 01`) that
            // was left on the previous NAL by matching the 3-byte form.
            if (e > s && data[e - 1].toInt() == 0) e--
            if (e > s) out.add(data.copyOfRange(s, e))
        }
        return out
    }

    private fun splitLengthPrefixed(data: ByteArray, offset: Int): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var i = offset
        var consecutive = 0
        while (i + 4 <= data.size) {
            val len = ByteBuffer.wrap(data, i, 4).order(ByteOrder.BIG_ENDIAN).int
            if (len <= 0 || len > data.size || i + 4 + len > data.size) break
            out.add(data.copyOfRange(i + 4, i + 4 + len))
            i += 4 + len
            consecutive++
            if (consecutive > 100_000) break
        }
        return out
    }

    internal fun hevcType(nal: ByteArray): Int = (nal[0].toInt() shr 1) and 0x3F
}
