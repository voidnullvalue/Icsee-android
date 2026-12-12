package com.voidnullvalue.icseelocal.video

import com.voidnullvalue.icseelocal.session.DvripCommandChannel
import com.voidnullvalue.icseelocal.dvrip.DvripTransport
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.selects.onTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Downloads a recorded clip off the camera's SD card and remuxes it to a
 * standard MP4 that ExoPlayer (or any player) can open.
 *
 * Recorded clips are stored as Xiongmai's private-framed H.265 (sometimes H.264):
 * a stream of `00 00 01 <marker>` units where markers 0xF9/0xFA/0xFC/0xFD are XM
 * wrappers (reserved HEVC NAL types 124-126) and the real video is ordinary
 * VPS/SPS/PPS/IDR/TRAIL NALs — either interleaved or nested inside the wrappers.
 * See [XmClipParser] / [XmHevcMuxer].
 *
 * Wire sequence (per OpenIPC/python-dvr, live-confirmed): Claim on msg 1424,
 * then DownloadStart on msg 1420; file bytes arrive on msg 1426 until a frame
 * with a zero-length payload terminates it; DownloadStop on 1420 to release.
 */
class RecordedClipExporter(
    private val transport: DvripTransport,
    private val commandChannel: DvripCommandChannel,
    private val sessionId: UInt,
) {
    private fun sidHex() = "0x%08x".format(sessionId.toLong())

    private fun body(action: String, fileName: String, begin: String, end: String, playMode: String = "ByName"): String =
        Json.encodeToString(
            kotlinx.serialization.json.JsonObject.serializer(),
            buildJsonObject {
                put("Name", "OPPlayBack")
                put("OPPlayBack", buildJsonObject {
                    put("Action", action)
                    put("StartTime", begin)
                    put("EndTime", end)
                    put("Parameter", buildJsonObject {
                        put("PlayMode", playMode)
                        if (playMode == "ByName") put("FileName", fileName)
                        put("StreamType", 0)
                        put("Value", 0)
                        put("TransMode", "TCP")
                    })
                })
                put("SessionID", sidHex())
            },
        )

    /** Downloads the raw XM-framed clip bytes into memory, with a hard size cap. */
    suspend fun download(fileName: String, begin: String, end: String, onProgress: (Long) -> Unit = {}): ByteArray =
        downloadInternal(fileName, begin, end, MAX_BUFFERED_EXPORT_BYTES, false, onProgress)

    /** A thumbnail is deliberately incomplete; it must never be used as an export. */
    suspend fun downloadPrefix(
        fileName: String,
        begin: String,
        end: String,
        maxBytes: Long = THUMB_PREFIX_BYTES,
    ): ByteArray = downloadInternal(fileName, begin, end, maxBytes, true)

    private suspend fun downloadInternal(
        fileName: String,
        begin: String,
        end: String,
        maxBytes: Long,
        prefix: Boolean,
        onProgress: (Long) -> Unit = {},
    ): ByteArray {
        val collected = ByteArrayOutputStream()
        transfer(fileName, begin, end, maxBytes, prefix,
            if (prefix) THUMB_TIMEOUT_MS else DOWNLOAD_TIMEOUT_MS, onProgress) {
            collected.write(it)
        }
        return collected.toByteArray()
    }

    /**
     * A full export is successful only after a playback data terminator.
     * Neither a byte estimate nor a stall proves completion. Prefix requests
     * may intentionally stop early; the two policies must never be conflated.
     */
    private suspend fun transfer(
        fileName: String,
        begin: String,
        end: String,
        maxBytes: Long,
        prefix: Boolean,
        timeout: Long,
        onProgress: (Long) -> Unit,
        write: (ByteArray) -> Unit,
    ) = coroutineScope {
        require(maxBytes > 0) { "No space available for recording" }
        val bytes = java.util.concurrent.atomic.AtomicLong()
        var ended = false
        var budgetReached = false
        val mediaIds = mutableSetOf(PB_DATA)
        val job = async(start = CoroutineStart.UNDISPATCHED) {
            var lastReport = 0L
            transport.incomingFrames.takeWhile { frame ->
                if (frame.header.session != sessionId) return@takeWhile true
                val payload = frame.payload
                val mid = frame.header.messageId
                if (payload.isEmpty()) {
                    if (mid in mediaIds && bytes.get() > 0) {
                        ended = true
                        return@takeWhile false
                    }
                    return@takeWhile true
                }
                if (payload[0] == '{'.code.toByte()) return@takeWhile true
                val annexB = payload.size >= 4 && payload[0] == 0.toByte() &&
                    payload[1] == 0.toByte() && payload[2] == 1.toByte()
                if (mid != PB_DATA && !annexB) return@takeWhile true
                mediaIds += mid
                val remaining = maxBytes - bytes.get()
                if (payload.size.toLong() > remaining) {
                    budgetReached = true
                    if (prefix && remaining > 0) {
                        write(payload.copyOf(remaining.toInt()))
                        bytes.addAndGet(remaining)
                    }
                    return@takeWhile false
                }
                write(payload)
                val count = bytes.addAndGet(payload.size.toLong())
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastReport >= 250) {
                    onProgress(count)
                    lastReport = now
                }
                if (prefix && count >= maxBytes) {
                    budgetReached = true
                    return@takeWhile false
                }
                true
            }.collect {}
            when {
                ended -> TransferOutcome.TERMINATED
                budgetReached -> TransferOutcome.BUDGET
                else -> TransferOutcome.INTERRUPTED
            }
        }
        val stall = async {
            var last = bytes.get()
            var since = android.os.SystemClock.elapsedRealtime()
            while (true) {
                delay(1_000)
                val current = bytes.get()
                val now = android.os.SystemClock.elapsedRealtime()
                if (current != last) {
                    last = current
                    since = now
                } else if (current > 0 && now - since >= STREAM_STALL_TIMEOUT_MS) {
                    break
                }
            }
            TransferOutcome.INTERRUPTED
        }
        val outcome = try {
            // Subscribe first and always stop even if Claim/Start fails.
            commandChannel.sendJson(PB_CLAIM, body("Claim", fileName, begin, end))
            commandChannel.sendJson(PB_CTRL, body("DownloadStart", fileName, begin, end))
            select {
                job.onAwait { it }
                stall.onAwait { it }
                onTimeout(timeout) { TransferOutcome.INTERRUPTED }
            }
        } finally {
            withContext(NonCancellable) {
                job.cancelAndJoin()
                stall.cancelAndJoin()
                runCatching { commandChannel.sendJson(PB_CTRL, body("DownloadStop", fileName, begin, end)) }
            }
        }
        val count = bytes.get()
        onProgress(count)
        require(transferAccepted(outcome, count, prefix)) {
            "Transfer incomplete after $count bytes (${outcome.name.lowercase()}) — please retry"
        }
    }

    /**
     * Downloads [fileName] and writes a playable MP4 to [outFile]; returns it.
     * The device ignores StartTime/EndTime for PlayMode=ByName downloads (it
     * always streams the whole storage segment), so the requested time window
     * is applied on the remux side via [trimBegin]/[trimEnd] ("yyyy-MM-dd
     * HH:mm:ss" inside the file's span; null = untrimmed).
     */
    suspend fun exportToMp4(
        fileName: String,
        fileBegin: String,
        fileEnd: String,
        outFile: File,
        onProgress: (Long) -> Unit = {},
        trimBegin: String? = null,
        trimEnd: String? = null,
        fileSizeKb: Int = 0,
    ): File {
        val window = recordingWindow(fileBegin, fileEnd, trimBegin, trimEnd)
        try {
            if (dropsAudio(fileBegin, fileEnd, fileSizeKb)) {
                return exportToMp4Streaming(fileName, fileBegin, fileEnd, outFile, window, onProgress)
            }
            // ByName selects the exact recording (and therefore its channel).
            // Its bounds are the full segment; local trimming uses that domain,
            // not an assumed stream starting at the requested offset.
            val raw = download(fileName, fileBegin, fileEnd, onProgress)
            XmHevcMuxer.writeMp4(raw, outFile, durationUs = window.durationUs,
                trimStartUs = window.startUs, trimEndUs = window.endUs)
            require(outFile.exists() && outFile.length() > 0) { "remux produced empty file" }
            return outFile
        } catch (e: Exception) {
            outFile.delete()
            throw e
        }
    }

    /**
     * Download the selected segment to disk, then trim in its original time
     * domain. ByTime without a channel is ambiguous on multi-channel NVRs.
     * Until actual frame timestamps are available, trim positions are estimates.
     */
    private suspend fun exportToMp4Streaming(
        fileName: String,
        fileBegin: String,
        fileEnd: String,
        outFile: File,
        window: RecordingWindow,
        onProgress: (Long) -> Unit,
    ): File {
        outFile.parentFile?.mkdirs()
        val temp = File.createTempFile("clip_raw_", ".annexb", outFile.parentFile)
        try {
            // Reserve space for both raw bytes and the resulting MP4.
            val budget = temp.usableSpace / 2
            java.io.BufferedOutputStream(java.io.FileOutputStream(temp)).use { out ->
                transfer(fileName, fileBegin, fileEnd, budget, false,
                    STREAMING_DOWNLOAD_TIMEOUT_MS, onProgress) { out.write(it) }
            }
            remuxFileStreaming(temp, outFile, 0L, window.durationUs, temp.length(),
                trimStartUs = window.startUs, trimEndUs = window.endUs, onProgress = onProgress)
            return outFile
        } finally {
            temp.delete()
        }
    }

    /**
     * Pass 2: re-read the temp file in bounded chunks, split NALs
     * incrementally and feed [StreamingClipMuxer]. Nothing larger than one
     * chunk plus one pending NAL is ever held in RAM.
     */
    private suspend fun remuxFileStreaming(
        tempFile: File,
        outFile: File,
        domainStartUs: Long,
        domainDurationUs: Long,
        domainTotalBytes: Long,
        trimStartUs: Long,
        trimEndUs: Long,
        onProgress: (Long) -> Unit,
    ) {
        val muxer = StreamingClipMuxer(
            outFile,
            domainStartUs = domainStartUs,
            domainDurationUs = domainDurationUs,
            domainTotalBytes = domainTotalBytes,
            trimStartUs = trimStartUs,
            trimEndUs = trimEndUs,
        )
        val splitter = AnnexBStreamSplitter()
        val buf = ByteArray(STREAMING_READ_CHUNK)
        android.util.Log.i(
            TAG,
            "streaming export: pass 2 remux domain=[$domainStartUs..+${domainDurationUs}us] " +
                "trim=[$trimStartUs..$trimEndUs] bytes=$domainTotalBytes",
        )
        val startedAt = System.currentTimeMillis()
        var remuxed = 0L
        try {
            java.io.BufferedInputStream(java.io.FileInputStream(tempFile)).use { input ->
                var read: Int
                while (input.read(buf).also { read = it } > 0) {
                    kotlin.coroutines.coroutineContext.ensureActive()
                    val chunk = if (read == buf.size) buf else buf.copyOf(read)
                    for ((off, nal) in splitter.feed(chunk)) muxer.feed(nal, off)
                    remuxed += read
                    onProgress(remuxed)
                }
                for ((off, nal) in splitter.finish()) muxer.feed(nal, off)
            }
            muxer.finish()
            android.util.Log.i(
                TAG,
                "streaming export: pass 2 done in ${System.currentTimeMillis() - startedAt}ms, " +
                    "remuxed=$remuxed out=${outFile.length()}",
            )
            require(outFile.exists() && outFile.length() > 0) { "remux produced empty file" }
        } catch (e: Exception) {
            android.util.Log.e(TAG, "streaming export: pass 2 failed after $remuxed bytes", e)
            muxer.abort()
            outFile.delete()
            throw e
        }
    }

    /** Downloads a short prefix and remuxes a tiny MP4 suitable for a first-frame thumb. */
    suspend fun exportThumbMp4(fileName: String, begin: String, end: String, outFile: File): File {
        val raw = downloadPrefix(fileName, begin, end)
        require(raw.isNotEmpty()) { "empty prefix for thumbnail" }
        XmHevcMuxer.writeMp4(raw, outFile)
        return outFile
    }

    /**
     * Downloads the full clip into cache, remuxes once, then returns the MP4.
     * Timestamps are stretched to the clip's real [begin]–[end] duration so 1×
     * playback matches wall-clock speed (fixed FPS was often too fast).
     */
    suspend fun streamForPlayback(
        fileName: String,
        begin: String,
        end: String,
        cacheDir: File,
        onProgress: (Long) -> Unit = {},
        fileSizeKb: Int = 0,
    ): File {
        cacheDir.mkdirs()
        val finalFile = File(cacheDir, "play_full_${System.currentTimeMillis()}.mp4")
        return exportToMp4(fileName, begin, end, finalFile, onProgress, fileSizeKb = fileSizeKb)
    }

    companion object {
        const val PB_CLAIM = 1424
        const val PB_CTRL = 1420
        const val PB_DATA = 1426
        private const val TAG = "ClipExport"
        private const val DOWNLOAD_TIMEOUT_MS = 180_000L
        private const val THUMB_TIMEOUT_MS = 25_000L
        /** ~first GOP; enough for SPS + IDR on typical XM clips. */
        const val THUMB_PREFIX_BYTES = 768_000L

        /** Clips at least this long export through the RAM-bounded streaming path. */
        internal val STREAMING_THRESHOLD_US = 15L * 60 * 1_000_000
        /** Segments bigger than this (FileLength×2 safety factor) must stream, not buffer. */
        internal val MAX_BUFFERED_EXPORT_BYTES = 32L * 1024 * 1024
        /** A full download of a multi-GB clip over Wi-Fi/LAN legitimately takes minutes. */
        private const val STREAMING_DOWNLOAD_TIMEOUT_MS = 900_000L
        /** A stall is an interrupted transfer, never proof of completion. */
        private const val STREAM_STALL_TIMEOUT_MS = 8_000L
        private const val STREAMING_READ_CHUNK = 1 shl 20

        private val XM_TIME: java.time.format.DateTimeFormatter =
            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

        /** Wall-clock duration of a clip from OPFileQuery Begin/EndTime strings. */
        fun clipDurationUs(begin: String, end: String): Long? {
            return try {
                val b = java.time.LocalDateTime.parse(begin.trim(), XM_TIME)
                val e = java.time.LocalDateTime.parse(end.trim(), XM_TIME)
                val ms = java.time.Duration.between(b, e).toMillis()
                if (ms in 1_000..86_400_000) ms * 1_000L else null
            } catch (_: Exception) {
                null
            }
        }

        /**
         * Parses OPFileQuery's FileLength into KB. Live-confirmed format on
         * this firmware: a HEX string with 0x prefix ("0x0003FBCC" = 261068 KB
         * ≈ 255 MB for a 1-hour segment). Decimal values are also accepted.
         */
        fun parseFileLengthKb(raw: String): Int {
            val s = raw.trim()
            val v = if (s.startsWith("0x", ignoreCase = true)) {
                s.substring(2).toLongOrNull(16)
            } else {
                s.toLongOrNull()
            }
            return v?.coerceIn(0L, Int.MAX_VALUE.toLong())?.toInt() ?: 0
        }

        /**
         * True when this clip goes through the RAM-bounded streaming path,
         * which drops audio (G.711→AAC needs the whole audio stream buffered).
         * Callers surface this to the user ("video only") for long exports.
         */
        fun dropsAudio(fileBegin: String, fileEnd: String, fileSizeKb: Int): Boolean {
            val durUs = clipDurationUs(fileBegin, fileEnd)
            val bytes = fileSizeKb.toLong() * 1024L
            return fileSizeKb <= 0 || (durUs != null && durUs >= STREAMING_THRESHOLD_US) || bytes > MAX_BUFFERED_EXPORT_BYTES
        }
    }
}

/** Minimal HEVC SPS parser: recovers coded width/height for the muxer. */
internal object HevcSps {
    fun dimensions(spsNal: ByteArray): Pair<Int, Int> {
        val rbsp = unescape(spsNal, from = 2) // skip 2-byte NAL header, strip emulation bytes
        val br = BitReader(rbsp)
        br.u(4) // sps_video_parameter_set_id
        val maxSubLayersMinus1 = br.u(3)
        br.u(1) // temporal_id_nesting_flag
        skipProfileTierLevel(br, maxSubLayersMinus1)
        br.ue() // sps_seq_parameter_set_id
        val chroma = br.ue()
        if (chroma == 3) br.u(1) // separate_colour_plane_flag
        val width = br.ue()
        val height = br.ue()
        return width to height
    }

    private fun skipProfileTierLevel(br: BitReader, maxSubLayersMinus1: Int) {
        // general_profile_tier_level: 88 bits + general_level_idc(8) = 96 bits.
        br.skip(96)
        if (maxSubLayersMinus1 > 0) {
            val present = ArrayList<Pair<Boolean, Boolean>>()
            for (i in 0 until maxSubLayersMinus1) {
                val profilePresent = br.u(1) == 1
                val levelPresent = br.u(1) == 1
                present.add(profilePresent to levelPresent)
            }
            for (i in maxSubLayersMinus1 until 8) br.u(2) // reserved_zero_2bits
            for ((profile, level) in present) {
                if (profile) br.skip(88)
                if (level) br.skip(8)
            }
        }
    }

    private fun unescape(nal: ByteArray, from: Int): ByteArray {
        val out = ByteArrayOutputStream()
        var zeros = 0
        var i = from
        while (i < nal.size) {
            val b = nal[i].toInt() and 0xFF
            if (zeros >= 2 && b == 0x03 && i + 1 < nal.size && (nal[i + 1].toInt() and 0xFF) <= 0x03) {
                zeros = 0 // skip emulation-prevention byte
            } else {
                out.write(b)
                zeros = if (b == 0) zeros + 1 else 0
            }
            i++
        }
        return out.toByteArray()
    }

    private class BitReader(val data: ByteArray) {
        private var bit = 0
        fun u(n: Int): Int {
            var v = 0
            repeat(n) {
                val byteIdx = bit ushr 3
                val b = if (byteIdx < data.size) data[byteIdx].toInt() and 0xFF else 0
                val bitVal = (b ushr (7 - (bit and 7))) and 1
                v = (v shl 1) or bitVal
                bit++
            }
            return v
        }
        fun skip(n: Int) { bit += n }
        fun ue(): Int {
            var zeros = 0
            while (u(1) == 0 && zeros < 32) zeros++
            if (zeros == 0) return 0
            return (1 shl zeros) - 1 + u(zeros)
        }
    }
}
