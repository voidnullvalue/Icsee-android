package com.voidnullvalue.icseelocal.recordings

/** Rewrites generated fixtures only; these are not physical-device protocol observations. */
internal fun syntheticScenario(
    source: ByteArray,
    lateAudio: Boolean = false,
    gap: Boolean = false,
    maxPictures: Int = Int.MAX_VALUE,
): ByteArray {
    val output = java.io.ByteArrayOutputStream()
    var offset = 0
    var pictures = 0
    while (offset < source.size) {
        val marker = source[offset + 3].toInt() and 255
        val header = if (marker == 0xFC) 16 else 8
        val length =
            if (marker == 0xFA)
                (source[offset + 6].toInt() and 255) or ((source[offset + 7].toInt() and 255) shl 8)
            else
                java.nio.ByteBuffer.wrap(source, offset + if (marker == 0xFC) 12 else 4, 4)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .int
        val unit = source.copyOfRange(offset, offset + header + length)
        if (marker == 0xFC || marker == 0xFD) pictures++
        if (gap && marker == 0xFC && pictures > 5) {
            val packed =
                java.nio.ByteBuffer.wrap(unit, 8, 4)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .int
                    .toUInt()
                    .toLong()
            val time = XmMediaDemuxer.unpackTime(packed)!!.plusMinutes(2)
            val shifted =
                ((time.year - 2000).toLong() shl 26) or
                    (time.monthValue.toLong() shl 22) or
                    (time.dayOfMonth.toLong() shl 17) or
                    (time.hour.toLong() shl 12) or
                    (time.minute.toLong() shl 6) or
                    time.second.toLong()
            java.nio.ByteBuffer.wrap(unit, 8, 4)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .putInt(shifted.toInt())
        }
        if (
            (marker !in setOf(0xFC, 0xFD) || pictures <= maxPictures) &&
                (!lateAudio || marker != 0xFA || pictures > 15)
        )
            output.write(unit)
        offset += header + length
    }
    return output.toByteArray()
}
