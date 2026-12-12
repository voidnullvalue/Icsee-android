package com.voidnullvalue.icseelocal.recordings

import java.nio.file.Files
import java.time.LocalDate
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class RecordingCatalogAndSafetyTest {
    private fun entry(begin: String, end: String, name: String = "/file.h264") = buildJsonObject {
        put("BeginTime", begin)
        put("EndTime", end)
        put("FileName", name)
        put("FileLength", "0x10")
    }

    @Test
    fun unsortedAndTruncatedPagesAreRecoveredByTimePartitions() = runTest {
        val date = LocalDate.parse("2026-12-01")
        val source = (0 until 100).map { index ->
            val begin = date.atStartOfDay().plusMinutes(index * 14L)
            entry(begin.wireTime(), begin.plusMinutes(5).wireTime(), "/file$index")
        }.shuffled(kotlin.random.Random(42))
        val repo = RecordingRepository { _, start, end, type ->
            val matches = if (type == "h264") source.filter { it["BeginTime"]!!.jsonPrimitive.content >= start && it["BeginTime"]!!.jsonPrimitive.content <= end } else emptyList()
            // Explicitly partial responses truncate even below the usual 64 cap.
            buildJsonObject { put("Ret", if (matches.size > 16) 111 else 110);put("OPFileQuery", JsonArray(matches.take(16))) }.toString()
        }
        val result = repo.day("camera",0,date)
        assertTrue(result.problems.toString(),result.complete)
        assertEquals(100,result.timeline.segments.size)
    }
    @Test
    fun saturatedIdenticalTimestampsCannotMasqueradeAsACompleteCatalog() = runTest {
        val date = LocalDate.parse("2026-12-01")
        val begin = "2026-12-01 12:00:00"
        val items = (0 until 65).map { entry(begin,"2026-12-01 12:00:01","/same-start-$it") }
        val repo = RecordingRepository { _, start, end, type ->
            val matches = if(type == "h264" && start <= begin && end >= begin) items else emptyList()
            buildJsonObject { put("Ret",100);put("OPFileQuery",JsonArray(matches.take(64))) }.toString()
        }
        val result = repo.day("camera",0,date)
        assertFalse(result.complete)
        assertEquals(64,result.timeline.segments.size)
        assertTrue(result.problems.any { "saturated" in it })
    }
    @Test
    fun documentedNoFileResponseIsAnEmptyCompleteCatalog() = runTest {
        val repo = RecordingRepository { _,_,_,_ -> """{"Ret":119}""" }
        val result = repo.day("camera",0,LocalDate.parse("2026-12-01"))
        assertTrue(result.complete)
        assertTrue(result.timeline.segments.isEmpty())
    }

    @Test
    fun selectedPageIsAvailableBeforeOtherQueriesFinish() = runTest {
        var available = false
        val day = LocalDate.parse("2026-12-01")
        val repo = RecordingRepository { _, begin, _, type ->
            if (begin.startsWith(day.toString()) && type == "h265") assertTrue(available)
            val items =
                if (begin.startsWith(day.toString()) && type == "h264")
                    listOf(entry("2026-12-01 12:00:00", "2026-12-01 13:00:00"))
                else emptyList()
            buildJsonObject {
                    put("Ret", 100)
                    put("OPFileQuery", JsonArray(items))
                }
                .toString()
        }
        repo.day(
            "camera",
            0,
            day,
            onPartial = { if (it.timeline.segments.isNotEmpty()) available = true },
        )
        assertTrue(available)
    }

    @Test
    fun maliciousMetadataCannotGrowCatalogWithoutBound() = runTest {
        var calls = 0
        val day = LocalDate.parse("2026-12-01")
        val repo = RecordingRepository { _, begin, _, _ ->
            calls++
            val start = cameraTime(begin)!!
            val items =
                (1..64).map { offset ->
                    val time = start.plusSeconds(offset.toLong())
                    entry(
                        time.wireTime(),
                        time.plusSeconds(1).wireTime(),
                        "/" + "x".repeat(4000) + time.toLocalTime(),
                    )
                }
            buildJsonObject {
                    put("Ret", 100)
                    put("OPFileQuery", JsonArray(items))
                }
                .toString()
        }
        val result = repo.day("camera", 0, day)
        assertFalse(result.complete)
        assertTrue(result.problems.isNotEmpty())
        assertTrue(result.timeline.segments.sumOf { it.identity.fileName.length * 2L + it.identity.cameraId.length * 2L + 640L } <= 8L * 1024 * 1024)
        assertTrue(calls <= 320)
    }

    @Test
    fun mixedCodecsUnsortedPagesAndRepeatedCursorsRemainExplicitlyPartial() = runTest {
        val day = LocalDate.parse("2026-12-01")
        val entries =
            (0..63).reversed().map {
                entry(
                    "2026-12-01 %02d:%02d:00".format(it / 60, it % 60),
                    "2026-12-01 02:00:00",
                    "/file$it",
                )
            }
        var calls = 0
        val repository = RecordingRepository { _, begin, _, type ->
            calls++
            val page =
                if (begin.startsWith(day.toString()))
                    if (type == "h264") entries
                    else listOf(entry("2026-12-01 03:00:00", "2026-12-01 04:00:00", "/hevc"))
                else emptyList()
            buildJsonObject {
                put("Ret", 100)
                put("OPFileQuery", JsonArray(page))
            }
                .toString()
        }
        val result = repository.day("camera", 0, day)
        assertFalse(result.complete)
        assertEquals(65, result.timeline.segments.size)
        assertTrue(result.problems.any { "pagination" in it })
        assertTrue(calls <= 320)
    }

    @Test
    fun crossMidnightAndIdenticalNamesStayChannelSpecific() = runTest {
        val data = entry("2026-11-30 23:50:00", "2026-12-01 00:10:00")
        val repo = RecordingRepository { _, _, _, _ ->
            buildJsonObject {
                put("Ret", 100)
                put("OPFileQuery", JsonArray(listOf(data)))
            }
                .toString()
        }
        val one = repo.day("camera", 0, LocalDate.parse("2026-12-01")).timeline.segments.single()
        val two = repo.day("camera", 1, LocalDate.parse("2026-12-01")).timeline.segments.single()
        assertNotEquals(one.identity.cacheKey, two.identity.cacheKey)
        assertTrue(one.contains(cameraTime("2026-12-01 00:05:00")!!))
    }

    @Test
    fun eventIntervalsAreIndependentOfContainingStorageSegment() {
        val begin = cameraTime("2026-12-01 12:00:00")!!
        val event =
            RecordingEvent(
                "alarm-123",
                begin.plusMinutes(30),
                begin.plusMinutes(30).plusSeconds(16),
                RecordingType.MOTION,
            )
        val segment =
            RecordingSegment(
                RecordingIdentity("camera", 0, "/hour", begin, begin.plusHours(1)),
                300_000_000,
            )
        val timeline = RecordingTimeline(listOf(segment), listOf(event))
        assertEquals(segment, timeline.at(event.begin))
        assertEquals(16, java.time.Duration.between(event.begin, event.end).seconds)
        assertEquals(RecordingType.UNKNOWN, segment.type)
    }

    @Test
    fun cacheEvictsOnlyUnprotectedPrivateData() {
        val root = Files.createTempDirectory("recording-cache-test").toFile()
        try {
            val cache = RecordingCache(root, 8, 8)
            val begin = cameraTime("2026-12-01 12:00:00")!!
            val id = RecordingIdentity("camera", 0, "/file", begin, begin.plusHours(1))
            val a = cache.file(id)
            a.writeBytes(ByteArray(8))
            a.setLastModified(1)
            val b = cache.file(id.copy(channel = 1))
            b.writeBytes(ByteArray(8))
            b.setLastModified(2)
            cache.protect(a).use {
                cache.evict()
                assertTrue(a.exists())
                assertFalse(b.exists())
            }
            val thumbnail = cache.file(id, thumbnail = true)
            thumbnail.writeBytes(ByteArray(9))
            cache.evict()
            assertFalse(thumbnail.exists())
            assertTrue(a.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun missingKeyframeAndDiscontinuousCoverageCannotSucceed() {
        val begin = cameraTime("2026-12-01 12:00:00")!!
        val coverage = RecordingCoverage(begin, begin.plusSeconds(16))
        assertFalse(
            coverage.accept(MediaPosition(begin, 0, TimingConfidence.DEVICE_SECONDS), false, 25)
        )
        assertNull(coverage.first)
        assertTrue(
            coverage.accept(MediaPosition(begin, 0, TimingConfidence.DEVICE_SECONDS), true, 25)
        )
        try {
            coverage.accept(
                MediaPosition(begin.plusSeconds(10), 10_000_000, TimingConfidence.DEVICE_SECONDS),
                false,
                25,
            )
            fail()
        } catch (_: IllegalArgumentException) {
            assertFalse(coverage.satisfied)
        }
    }

    @Test
    fun approximateTimeCannotCertifyExportCompletion() {
        val begin = cameraTime("2026-12-01 12:00:00")!!
        val coverage = RecordingCoverage(begin, begin.plusSeconds(16))
        try {
            coverage.accept(MediaPosition(begin, 0, TimingConfidence.APPROXIMATE), true, 25)
            fail()
        } catch (_: IllegalArgumentException) {
            assertFalse(coverage.satisfied)
        }
    }

    @Test
    fun hevcPicturesRetainSlicesAndDropRaslAfterCra() {
        fun nal(type: Int) = byteArrayOf(0, 0, 0, 1, (type shl 1).toByte(), 1, 0x80.toByte())
        val assembler = RecordingVideoAssembler()
        val time = cameraTime("2026-12-01 12:00:00")!!
        fun video(vararg types: Int) =
            XmMediaUnit.Video(
                types.fold(ByteArray(0)) { a, t -> a + nal(t) },
                RecordingCodec.HEVC,
                25,
                1920,
                1080,
                time,
            )
        assertNull(assembler.assemble(video(1)))
        val cra = assembler.assemble(video(32, 33, 34, 21, 21))!!
        assertTrue(cra.key)
        assertEquals(5, RecordingVideoAssembler.splitNals(cra.bytes).size)
        assertNull(assembler.assemble(video(8)))
        assertNotNull(assembler.assemble(video(1)))
    }

    @Test
    fun oversizedUnitIsRejectedBeforeItsPayloadArrives() {
        val header =
            java.nio.ByteBuffer.allocate(16)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .put(byteArrayOf(0, 0, 1, 0xFC.toByte(), 2, 25, 2, 2))
                .putInt(0)
                .putInt(Int.MAX_VALUE)
                .array()
        try {
            XmMediaDemuxer {}.feed(header)
            fail()
        } catch (_: IllegalArgumentException) {}
    }

    @Test
    fun incompleteUnitCannotBeTreatedAsNaturalEos() {
        val demuxer = XmMediaDemuxer {}
        demuxer.feed(byteArrayOf(0, 0, 1, 0xFA.toByte(), 14, 2, 4, 0, 1))
        try {
            demuxer.finish()
            fail()
        } catch (_: IllegalArgumentException) {}
    }
}
