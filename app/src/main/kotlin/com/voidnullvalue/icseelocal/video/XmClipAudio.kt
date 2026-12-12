package com.voidnullvalue.icseelocal.video

import java.io.ByteArrayOutputStream

/**
 * Pulls G.711 A-law audio out of XM private-framed clips (FA marker units,
 * same shape as talk-channel frames) for legacy parser fixtures. Active recording audio is parsed incrementally.
 *
 * Confirmed wire shape (PROTOCOL_NOTES / talk channel):
 * `00 00 01 FA 0E 02 40 01` + exactly 320 A-law bytes.
 */
internal object XmClipAudio {
    private const val SAMPLE_RATE = 8_000
    private const val CHANNELS = 1
    private const val AAC_BITRATE = 16_000
    const val ALAW_CHUNK = 320 // 40 ms at 8 kHz

    /** Sub-header after the Annex-B start code: FA 0E 02 40 01 */
    private val FA_SUBHEADER = byteArrayOf(0xFA.toByte(), 0x0E, 0x02, 0x40, 0x01)

    /** Concatenated A-law bytes from FA units in [raw], or empty if none. */
    fun extractAlaw(raw: ByteArray): ByteArray {
        val scanned = scanConfirmedFaUnits(raw)
        if (scanned.isNotEmpty()) return scanned

        // Fallback: NAL-split path for slightly variant firmwares.
        val out = ByteArrayOutputStream()
        for (nal in XmClipParser.splitAnnexB(raw)) {
            if (nal.isEmpty()) continue
            if ((nal[0].toInt() and 0xFF) != 0xFA) continue
            if (nal.size >= 5 + ALAW_CHUNK &&
                nal[1] == 0x0E.toByte() &&
                nal[2] == 0x02.toByte()
            ) {
                val len = if (nal.size >= 5 &&
                    nal[3] == 0x40.toByte() && nal[4] == 0x01.toByte()
                ) {
                    ALAW_CHUNK
                } else {
                    ALAW_CHUNK
                }
                val available = (nal.size - 5).coerceAtMost(len)
                if (available >= ALAW_CHUNK) {
                    out.write(nal, 5, ALAW_CHUNK)
                    var off = 5 + ALAW_CHUNK
                    while (off + ALAW_CHUNK <= nal.size) {
                        out.write(nal, off, ALAW_CHUNK)
                        off += ALAW_CHUNK
                    }
                }
                continue
            }
            // Length LE at bytes 3-4 when present
            if (nal.size >= 5) {
                val declared = (nal[3].toInt() and 0xFF) or ((nal[4].toInt() and 0xFF) shl 8)
                if (declared in ALAW_CHUNK..(ALAW_CHUNK * 8) && nal.size >= 5 + declared) {
                    val usable = declared - (declared % ALAW_CHUNK)
                    if (usable >= ALAW_CHUNK) {
                        out.write(nal, 5, usable)
                        continue
                    }
                }
            }
        }
        return out.toByteArray()
    }

    /**
     * Byte-scan for the live-confirmed FA audio framing. More reliable than
     * Annex-B NAL split alone when FA units sit between XM video wrappers.
     */
    private fun scanConfirmedFaUnits(raw: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var i = 0
        while (i + 3 + FA_SUBHEADER.size + ALAW_CHUNK <= raw.size) {
            if (raw[i] == 0.toByte() && raw[i + 1] == 0.toByte() && raw[i + 2] == 1.toByte() &&
                matchesAt(raw, i + 3, FA_SUBHEADER)
            ) {
                out.write(raw, i + 3 + FA_SUBHEADER.size, ALAW_CHUNK)
                i += 3 + FA_SUBHEADER.size + ALAW_CHUNK
                continue
            }
            // Also accept 4-byte start code 00 00 00 01 FA …
            if (i + 4 + FA_SUBHEADER.size + ALAW_CHUNK <= raw.size &&
                raw[i] == 0.toByte() && raw[i + 1] == 0.toByte() &&
                raw[i + 2] == 0.toByte() && raw[i + 3] == 1.toByte() &&
                matchesAt(raw, i + 4, FA_SUBHEADER)
            ) {
                out.write(raw, i + 4 + FA_SUBHEADER.size, ALAW_CHUNK)
                i += 4 + FA_SUBHEADER.size + ALAW_CHUNK
                continue
            }
            i++
        }
        return out.toByteArray()
    }

    private fun matchesAt(data: ByteArray, offset: Int, pattern: ByteArray): Boolean {
        if (offset + pattern.size > data.size) return false
        for (j in pattern.indices) {
            if (data[offset + j] != pattern[j]) return false
        }
        return true
    }

}
