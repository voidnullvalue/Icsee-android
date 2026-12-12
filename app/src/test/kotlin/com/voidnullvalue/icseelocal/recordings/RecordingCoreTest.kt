package com.voidnullvalue.icseelocal.recordings

import java.time.LocalDate
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class RecordingCoreTest {
    @Test
    fun documentedMidnightEndIsNormalizedWithoutTimezoneConversion() {
        assertEquals(cameraTime("2026-12-02 00:00:00"), cameraTime("2026-12-01 24:00:00"))
        assertNull(cameraTime("2026-12-01 24:01:00"))
    }

    @Test
    fun lengthsAreCheckedAndUnknownIsDistinctFromEmpty() {
        assertEquals(0x3FBCcL * 1024, recordingBytes("0x0003FBCC"))
        assertEquals(1024L * 12, recordingBytes("12"))
        assertEquals(0L, recordingBytes("0"))
        for (bad in
            listOf("-1", "", "oops", Long.MAX_VALUE.toString(), "0xFFFFFFFFFFFFFFFF")) assertNull(
            recordingBytes(bad)
        )
    }

    @Test
    fun identitiesIsolateChannelsAndPaths() {
        val begin = cameraTime("2026-12-01 12:00:00")!!
        val a = RecordingIdentity("../../camera", 0, "/file", begin, begin.plusHours(1))
        val b = a.copy(channel = 1)
        assertNotEquals(a.cacheKey, b.cacheKey)
        assertTrue(a.cacheKey.matches(Regex("[0-9a-f]{64}")))
    }

    @Test
    fun selectedDateOnlyAndBothCatalogTypes() = runTest {
        val calls = mutableListOf<String>()
        val repo = RecordingRepository { _, begin, _, type ->
            calls += "$begin/$type"
            """{"Ret":100,"OPFileQuery":[]}"""
        }
        assertTrue(repo.day("camera", 0, LocalDate.parse("2026-12-01")).complete)
        assertEquals(4, calls.size)
        assertTrue(calls.all { it.startsWith("2026-12-01") || it.startsWith("2026-11-30") })
        repo.day("camera", 0, LocalDate.parse("2026-12-01"))
        assertEquals(4, calls.size)
    }

    @Test
    fun failureCannotLookLikeCompleteEmptyCatalog() = runTest {
        val repo = RecordingRepository { _, _, _, _ -> null }
        val catalog = repo.day("camera", 2, LocalDate.parse("2026-12-01"))
        assertFalse(catalog.complete)
        assertTrue(catalog.problems.isNotEmpty())
    }

    @Test
    fun framedVideoPreservesAllSlicesAcrossEveryFragmentBoundary() {
        val picture =
            byteArrayOf(0, 0, 0, 1, 0x67, 1, 0, 0, 1, 0x68, 2, 0, 0, 1, 0x65, 3, 0, 0, 1, 0x65, 4)
        val packet = videoPacket(picture)
        for (split in 0..packet.size) {
            val units = mutableListOf<XmMediaUnit>()
            val demuxer = XmMediaDemuxer { units += it }
            demuxer.feed(packet.copyOfRange(0, split))
            demuxer.feed(packet.copyOfRange(split, packet.size))
            demuxer.finish()
            assertEquals(1, units.size)
            val sample = RecordingVideoAssembler().assemble(units.single() as XmMediaUnit.Video)!!
            assertTrue(sample.key)
            assertEquals(4, RecordingVideoAssembler.splitNals(sample.bytes).size)
            assertEquals(RecordingCodec.AVC, sample.codec)
        }
    }

    @Test
    fun multipleUnitsAndAudioPayloadStartCodesAreNotSplit() {
        val audio = byteArrayOf(0, 0, 1, 0xFA.toByte(), 0x0E, 2, 4, 0, 0, 0, 1, 9)
        val units = mutableListOf<XmMediaUnit>()
        val demuxer = XmMediaDemuxer { units += it }
        demuxer.feed(audio + audio)
        demuxer.finish()
        assertEquals(2, units.size)
        assertArrayEquals(byteArrayOf(0, 0, 1, 9), (units.first() as XmMediaUnit.Alaw).bytes)
    }

    @Test
    fun invalidPackedDatesAreRejected() {
        assertNull(XmMediaDemuxer.unpackTime(0))
        assertNull(cameraTime("2026-02-30 01:00:00"))
    }

    @Test
    fun timeMappingUsesCadenceRatherThanSegmentSize() {
        val t = cameraTime("2026-12-01 12:10:00")!!
        val mapper = RecordingTimeMapper(t)
        val video = XmMediaUnit.Video(byteArrayOf(1), RecordingCodec.AVC, 25, 1920, 1080, t)
        assertEquals(t, mapper.video(video).time)
        repeat(399) { mapper.video(video.copy(cameraTime = null)) }
        val pos = mapper.video(video.copy(cameraTime = null))
        assertEquals(t.plusSeconds(16), pos.time)
        assertEquals(TimingConfidence.FRAME_CADENCE, pos.confidence)
    }

    private fun videoPacket(picture: ByteArray): ByteArray {
        val packed = (26L shl 26) or (12L shl 22) or (1L shl 17) or (12L shl 12)
        val buffer =
            java.nio.ByteBuffer.allocate(16 + picture.size).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buffer.put(byteArrayOf(0, 0, 1, 0xFC.toByte(), 2, 25, 240.toByte(), 135.toByte()))
        buffer.putInt(packed.toInt())
        buffer.putInt(picture.size)
        buffer.put(picture)
        return buffer.array()
    }
}
