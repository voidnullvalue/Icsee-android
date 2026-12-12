package com.voidnullvalue.icseelocal.recordings

import java.time.LocalDate
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

data class RecordingCatalog(
    val timeline: RecordingTimeline,
    val complete: Boolean,
    val problems: List<String>,
)

/** One selected day at a time, with bounded metadata caching and explicit partial results. */
class RecordingRepository(
    private val query: suspend (channel: Int, begin: String, end: String, type: String) -> String?
) {
    private val mutex = Mutex()
    private val cacheAt = mutableMapOf<String, Long>()
    private val cache =
        object : LinkedHashMap<String, RecordingCatalog>(16, .75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, RecordingCatalog>?
            ) = size > 14
        }

    suspend fun day(
        camera: String,
        channel: Int,
        day: LocalDate,
        refresh: Boolean = false,
        onPartial: (RecordingCatalog) -> Unit = {},
    ): RecordingCatalog = mutex.withLock {
        require(channel in 0..255)
        val key = "$camera/$channel/$day"
        if (!refresh && System.nanoTime() - (cacheAt[key] ?: 0L) < 60_000_000_000L) {
            cache[key]?.let { return@withLock it }
        }
        val all = linkedMapOf<RecordingIdentity, RecordingSegment>()
        val problems = mutableListOf<String>()
        val deadline = System.nanoTime() + 30_000_000_000L
        var bytes = 0L
        var stop = false
        fun snapshot(complete: Boolean) = RecordingCatalog(RecordingTimeline(all.values.sortedBy { it.identity.begin }), complete, problems.distinct())
        // Partition saturated intervals instead of assuming that a returned page
        // is ordered, or that a timestamp cursor can enumerate equal starts.
        for (date in listOf(day, day.minusDays(1))) for (type in listOf("h264", "h265")) {
            if (stop) continue
            val pending = ArrayDeque<Pair<java.time.LocalDateTime, java.time.LocalDateTime>>()
            pending.add(date.atStartOfDay() to date.plusDays(1).atStartOfDay().minusSeconds(1))
            var queries = 0
            while (pending.isNotEmpty() && queries < 80 && !stop) {
                if (System.nanoTime() > deadline) {
                    problems += "Catalog time budget reached; results are partial"
                    stop = true
                    break
                }
                val (begin, end) = pending.removeFirst()
                queries++
                val text = try { query(channel, begin.wireTime(), end.wireTime(), type) }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) { problems += e.message ?: "Recording query failed"; stop = true; null }
                if (text == null) {
                    if (!stop) problems += "$date $type query did not return a response"
                    stop = true
                    break
                }
                if (text.length > 1024 * 1024) { problems += "$date $type response exceeds metadata budget"; stop = true; break }
                val root = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
                val ret = (root?.get("Ret") as? JsonPrimitive)?.intOrNull
                if (ret in setOf(109, 119)) continue // documented no-files responses
                val entries = (root?.get("OPFileQuery") ?: root?.get("FileList")) as? JsonArray
                if (ret !in setOf(100, 110, 111) || entries == null) {
                    problems += "$date $type query failed${ret?.let { " (Ret=$it)" }.orEmpty()}"
                    continue
                }
                val parsed = entries.mapNotNull { parseSegment(camera, channel, it) }
                if (parsed.size != entries.size) problems += "$date $type contains invalid metadata"
                val inRange = parsed.filter { it.identity.begin <= end && it.identity.end >= begin }
                if (inRange.size != parsed.size) problems += "$date $type returned records outside its requested interval"
                for (segment in inRange) {
                    if (segment.identity.end <= day.atStartOfDay() || segment.identity.begin >= day.plusDays(1).atStartOfDay() || segment.identity in all) continue
                    val estimate = segment.identity.fileName.length * 2L + segment.identity.cameraId.length * 2L + 640L
                    if (bytes + estimate > METADATA_BUDGET_BYTES) { problems += "Catalog metadata budget reached; results are partial"; stop = true; break }
                    bytes += estimate
                    all[segment.identity] = segment
                }
                if (date == day) onPartial(snapshot(false))
                if (entries.size >= 64 || ret == 111) {
                    if (inRange.isEmpty()) { problems += "$date $type range did not advance"; continue }
                    val seconds = java.time.Duration.between(begin, end).seconds
                    if (seconds == 0L) {
                        problems += "$date $type timestamp is saturated; pagination cannot prove completeness"
                    } else {
                        val middle = begin.plusSeconds(seconds / 2)
                        pending.addFirst(middle.plusSeconds(1) to end)
                        pending.addFirst(begin to middle)
                    }
                }
            }
            if (pending.isNotEmpty()) problems += "$date $type query limit reached; results are partial"
        }
        snapshot(problems.isEmpty()).also {
            cache[key] = it
            cacheAt[key] = System.nanoTime()
            while (cache.values.sumOf { catalog -> catalog.timeline.segments.sumOf { segment -> segment.identity.fileName.length * 2L + segment.identity.cameraId.length * 2L + 640L } } > METADATA_BUDGET_BYTES) {
                val oldest = cache.keys.first()
                cache.remove(oldest); cacheAt.remove(oldest)
            }
            cacheAt.keys.retainAll(cache.keys)
        }
    }

    companion object {
        private const val METADATA_BUDGET_BYTES = 8L * 1024 * 1024

        fun parseSegment(camera: String, channel: Int, value: JsonElement): RecordingSegment? =
            runCatching {
                val obj = value.jsonObject
                fun field(name: String) = (obj[name] as? JsonPrimitive)?.content.orEmpty()
                val begin = cameraTime(field("BeginTime")) ?: return null
                val end = cameraTime(field("EndTime")) ?: return null
                val identity = RecordingIdentity(camera, channel, field("FileName"), begin, end)
                // Filename trigger tags describe physical files, not confirmed event intervals.
                RecordingSegment(identity, recordingBytes(field("FileLength")))
            }
            .getOrNull()

        fun storageBounds(text: String?): Pair<LocalDate, LocalDate>? {
            val dates =
                Regex("\"(?:Old|New)(?:Start|End)Time\"\\s*:\\s*\"([^\"]+)\"")
                    .findAll(text.orEmpty())
                    .mapNotNull { cameraTime(it.groupValues[1])?.toLocalDate() }
                    .toList()
            return if (dates.isEmpty()) null else dates.min() to dates.max()
        }
    }
}
