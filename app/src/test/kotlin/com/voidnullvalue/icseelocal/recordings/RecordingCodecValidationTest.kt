package com.voidnullvalue.icseelocal.recordings

import androidx.media3.common.util.UnstableApi
import java.io.File
import org.junit.Assert.*
import org.junit.Test

@UnstableApi
class RecordingCodecValidationTest {
    private fun firstPicture(codec: String): RecordingVideoSample {
        val folder =
            listOf(File("src/androidTest/assets"), File("app/src/androidTest/assets")).first {
                it.isDirectory
            }
        val assembler = RecordingVideoAssembler()
        var result: RecordingVideoSample? = null
        val demuxer = XmMediaDemuxer { unit ->
            if (unit is XmMediaUnit.Video && result == null) result = assembler.assemble(unit)
        }
        demuxer.feed(File(folder, "synthetic-18s.$codec.xm").readBytes())
        return checkNotNull(result)
    }

    @Test
    fun establishedCodecParserAcceptsGeneratedAvcAndHevcParameters() {
        for (codec in listOf("h264", "hevc")) assertEquals(
            128 to 72,
            validatedVideoDimensions(firstPicture(codec)),
        )
    }

    @Test
    fun decoderDimensionsComeFromSpsInsteadOfUntrustedWrapper() {
        val sample = firstPicture("h264").copy(width = 8192, height = 8192)
        assertEquals(128 to 72, validatedVideoDimensions(sample))
    }

    @Test
    fun malformedAndOversizedParameterSetsCannotReachDecoder() {
        val sample = firstPicture("h264")
        for (parameters in
            listOf(listOf(byteArrayOf(0, 0, 0, 1, 0x67, 0)), listOf(ByteArray(65537)))) {
            try {
                validatedVideoDimensions(sample.copy(configuration = parameters))
                fail("Invalid parameters accepted")
            } catch (_: RuntimeException) {}
        }
    }
}
