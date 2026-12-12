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
    fun overlappingCatalogSourcesExportEachInstantOnlyOnce() {
        val begin = java.time.LocalDateTime.parse("2026-12-11T13:50:00")
        fun segment(name: String, start: Long, end: Long) =
            RecordingSegment(
                RecordingIdentity(
                    "camera",
                    0,
                    name,
                    begin.plusSeconds(start),
                    begin.plusSeconds(end),
                ),
                null,
            )
        val primary = segment("primary", 0, 600)
        val alias = segment("alias", 0, 600)
        val following = segment("following", 599, 1200)
        val timeline = RecordingTimeline(listOf(primary, alias, following))
        val short = timeline.exportWindows(begin.plusSeconds(5), begin.plusSeconds(21))
        assertEquals(1, short.size)
        assertEquals(primary, short.single().segment)
        assertEquals(
            16,
            java.time.Duration.between(short.single().begin, short.single().end).seconds.toInt(),
        )
        val across = timeline.exportWindows(begin.plusSeconds(590), begin.plusSeconds(610))
        assertEquals(2, across.size)
        assertEquals(across[0].end, across[1].begin)
        val gaps =
            RecordingTimeline(listOf(primary, segment("after-gap", 610, 1200)))
                .exportWindows(begin.plusSeconds(590), begin.plusSeconds(620))
        assertEquals(
            20,
            gaps.sumOf { java.time.Duration.between(it.begin, it.end).seconds }.toInt(),
        )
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
    fun seekMayBeginInsideAUnitButMustFindAValidatedConfiguration() {
        val packet = videoPacket(byteArrayOf(0, 0, 1, 0x67, 1, 0, 0, 1, 0x68, 2, 0, 0, 1, 0x65, 3))
        val prefix = ByteArray(1000) { 0x53 }
        for (split in 0..packet.size) {
            val units = mutableListOf<XmMediaUnit>()
            val demuxer = XmMediaDemuxer(allowLeadingPartial = true) { units += it }
            demuxer.feed(prefix + packet.copyOfRange(0, split))
            demuxer.feed(packet.copyOfRange(split, packet.size))
            demuxer.finish()
            assertEquals(1, units.size)
            assertEquals(prefix.size.toLong(), demuxer.discardedPrefixBytes)
        }
    }

    @Test
    fun initialResynchronizationHasABoundedByteAndMemoryBudget() {
        val demuxer = XmMediaDemuxer(allowLeadingPartial = true) {}
        try {
            repeat(70) {
                demuxer.feed(ByteArray(65536) { 0x53 })
                assertTrue(demuxer.bufferedBytes <= 15)
            }
            fail("Garbage cannot scan forever")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("startup byte budget"))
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

    @Test
    fun quantizedGopAnchorsDoNotAccumulatePresentationDriftOrFalseClockErrors() {
        val begin = cameraTime("2026-12-11 13:50:00")!!
        val mapper = RecordingTimeMapper(begin)
        var previousPts = -1L
        var last: MediaPosition? = null
        val count = 34 * 120
        repeat(count) { picture ->
            val device = if (picture % 34 == 0) begin.plusSeconds(picture / 12L) else null
            val position =
                mapper.video(
                    XmMediaUnit.Video(byteArrayOf(1), RecordingCodec.HEVC, 12, 2304, 2592, device)
                )
            assertTrue(position.presentationUs > previousPts)
            previousPts = position.presentationUs
            last = position
        }
        val expectedUs = (count - 1) * 1_000_000L / 12
        assertTrue(kotlin.math.abs(expectedUs - last!!.presentationUs) < 500_000)
        assertTrue(
            java.time.Duration.between(begin.plusSeconds(count / 12L), last!!.time).abs().seconds <=
                1
        )
        try {
            mapper.video(
                XmMediaUnit.Video(byteArrayOf(1), RecordingCodec.HEVC, 12, 2304, 2592, begin)
            )
            fail("A verified camera-clock regression must still fail")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("backwards"))
        }
    }

    @Test
    fun fractionalCadenceIsLearnedFromCoarseAnchorsWithoutStretchingLongAudio() {
        val begin = cameraTime("2026-12-11 13:50:00")!!
        val mapper = RecordingTimeMapper(begin)
        var previous = -1L
        var last: MediaPosition? = null
        repeat(3748) { picture ->
            val device = if (picture % 34 == 0) begin.plusSeconds(picture * 80L / 1000) else null
            val pos =
                mapper.video(
                    XmMediaUnit.Video(byteArrayOf(1), RecordingCodec.HEVC, 12, 2304, 2592, device)
                )
            assertTrue(pos.presentationUs > previous)
            if (previous >= 0) assertTrue(pos.presentationUs - previous in 60_000..100_000)
            previous = pos.presentationUs
            last = pos
        }
        val actualVideoUs = 3747L * 80_000
        assertTrue(
            "Nominal 12 fps must not stretch a 12.5 fps source by twelve seconds",
            kotlin.math.abs(last!!.presentationUs - actualVideoUs) < 500_000,
        )
    }

    @Test
    fun establishedAudioSampleClockRefinesFractionalVideoCadence() {
        val begin = cameraTime("2026-12-11 13:50:00")!!
        val mapper = RecordingTimeMapper(begin)
        var last: MediaPosition? = null
        repeat(3748) { picture ->
            val device = if (picture % 34 == 0) begin.plusSeconds(picture * 80L / 1000) else null
            last =
                mapper.video(
                    XmMediaUnit.Video(byteArrayOf(1), RecordingCodec.HEVC, 12, 2304, 2592, device)
                )
            mapper.audio(640) // 80 ms, independent of encoded picture byte size.
        }
        assertTrue(kotlin.math.abs(last!!.presentationUs - 3747L * 80_000) < 20_000)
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
