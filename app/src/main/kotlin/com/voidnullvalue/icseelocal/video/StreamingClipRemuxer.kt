package com.voidnullvalue.icseelocal.video

import java.io.ByteArrayOutputStream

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
