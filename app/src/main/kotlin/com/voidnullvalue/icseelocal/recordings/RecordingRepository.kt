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
        if (!refresh)
            cache[key]?.let {
                return@withLock it
            }
        val all = linkedMapOf<RecordingIdentity, RecordingSegment>()
        val problems = mutableListOf<String>()
        var metadataBytes = 0L
        var catalogFull = false
        // Include yesterday to retain a segment spanning midnight. Catalog types are
        // firmware labels, not necessarily the actual codec; query both and dedupe.
        for (date in listOf(day, day.minusDays(1))) for (type in listOf("h264", "h265")) {
            if (catalogFull) continue
            var cursor = date.atStartOfDay()
            val end = date.plusDays(1).atStartOfDay().minusSeconds(1)
            var exhausted = false
            for (pageNumber in 0 until 40) {
                val text = query(channel, cursor.wireTime(), end.wireTime(), type)
                if (text != null && text.length > 1024 * 1024) {
                    problems += "$date $type response exceeds metadata budget"
                    exhausted = true
                    break
                }
                val root = text?.let {
                    runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull()
                }
                val ret = root?.get("Ret")?.jsonPrimitive?.intOrNull
                val entries = (root?.get("OPFileQuery") ?: root?.get("FileList")) as? JsonArray
                if (ret != 100 || entries == null) {
                    problems += "$date $type query failed${ret?.let { " (Ret=$it)" }.orEmpty()}"
                    exhausted = true
                    break
                }
                val parsed = entries.mapNotNull { parseSegment(camera, channel, it) }
                if (parsed.size != entries.size) problems += "$date $type contains invalid metadata"
                val previousSize = all.size
                for (segment in parsed) {
                    if (
                        segment.identity.end > day.atStartOfDay() &&
                            segment.identity.begin < day.plusDays(1).atStartOfDay() &&
                            segment.identity !in all
                    ) {
                        val estimate =
                            segment.identity.fileName.length * 2L +
                                segment.identity.cameraId.length * 2L +
                                640L
                        if (metadataBytes + estimate > METADATA_BUDGET_BYTES) {
                            problems += "Catalog metadata budget reached; results are partial"
                            catalogFull = true
                            break
                        }
                        metadataBytes += estimate
                        all[segment.identity] = segment
                    }
                }
                if (date == day)
                    onPartial(
                        RecordingCatalog(
                            RecordingTimeline(all.values.sortedBy { it.identity.begin }),
                            false,
                            problems.distinct(),
                        )
                    )
                if (catalogFull) {
                    exhausted = true
                    break
                }
                if (entries.size < 64) {
                    exhausted = true
                    break
                }
                val next = parsed.maxOfOrNull { it.identity.begin }
                // Keep the maximum timestamp inclusive to avoid skipping equal starts.
                // Firmware exposes no verified secondary cursor; report saturation.
                if (next == null || next <= cursor || (date == day && all.size == previousSize)) {
                    problems += "$date $type pagination stopped without proof of completeness"
                    exhausted = true
                    break
                }
                cursor = next
            }
            if (!exhausted) problems += "$date $type page limit reached"
            if (date == day)
                onPartial(
                    RecordingCatalog(
                        RecordingTimeline(all.values.sortedBy { it.identity.begin }),
                        false,
                        problems.distinct(),
                    )
                )
        }
        RecordingCatalog(
                RecordingTimeline(all.values.sortedBy { it.identity.begin }),
                problems.isEmpty(),
                problems.distinct(),
            )
            .also {
                cache[key] = it
                while (
                    cache.values.sumOf { catalog ->
                        catalog.timeline.segments.sumOf { segment ->
                            segment.identity.fileName.length * 2L +
                                segment.identity.cameraId.length * 2L +
                                640L
                        }
                    } > METADATA_BUDGET_BYTES
                ) {
                    cache.remove(cache.keys.first())
                }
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
