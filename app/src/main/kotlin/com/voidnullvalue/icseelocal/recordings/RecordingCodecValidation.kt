package com.voidnullvalue.icseelocal.recordings

import androidx.media3.common.util.UnstableApi
import androidx.media3.container.NalUnitUtil

/** Use Media3's codec parser rather than trusting camera wrapper dimensions. */
@UnstableApi
internal fun validatedVideoDimensions(sample: RecordingVideoSample): Pair<Int, Int> {
    require(sample.configuration.all { it.size in 5..65536 }) { "Invalid codec parameter-set size" }
    val raw = sample.configuration.map { it.copyOfRange(4, it.size) }
    val dimensions =
        when (sample.codec) {
            RecordingCodec.AVC -> {
                val sps = raw.first { it[0].toInt() and 31 == 7 }
                val info = NalUnitUtil.parseSpsNalUnit(sps, 0, sps.size)
                require(info.maxNumRefFrames in 0..16) { "Unsupported reference-picture budget" }
                info.width to info.height
            }
            RecordingCodec.HEVC -> {
                val sps = raw.first { (it[0].toInt() ushr 1) and 63 == 33 }
                val info = NalUnitUtil.parseH265SpsNalUnit(sps, 0, sps.size, null)
                require(info.maxNumReorderPics in 0..16) { "Unsupported picture-reordering budget" }
                require(info.decodedWidth.toLong() * info.decodedHeight <= MAX_VIDEO_PIXELS) {
                    "Coded picture exceeds decoder safety budget"
                }
                info.width to info.height
            }
        }
    require(
        dimensions.first in 8..8192 &&
            dimensions.second in 8..8192 &&
            dimensions.first.toLong() * dimensions.second <= MAX_VIDEO_PIXELS
    ) {
        "Invalid or unsupported video dimensions"
    }
    return dimensions
}

private const val MAX_VIDEO_PIXELS = 16_777_216L
