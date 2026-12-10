package com.voidnullvalue.icseelocal.video

import com.voidnullvalue.icseelocal.session.DvripCommandChannel
import com.voidnullvalue.icseelocal.dvrip.DvripTransport
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.withTimeout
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

    /** Downloads the raw XM-framed clip bytes into memory. */
    suspend fun download(fileName: String, begin: String, end: String, onProgress: (Long) -> Unit = {}): ByteArray =
        downloadInternal(fileName, begin, end, maxBytes = Long.MAX_VALUE, onProgress)

    /**
     * Pulls only the start of a clip (enough for VPS/SPS/PPS + first IDR) so we
     * can build a thumbnail without waiting for a full multi-MB download.
     */
    suspend fun downloadPrefix(
        fileName: String,
        begin: String,
        end: String,
        maxBytes: Long = THUMB_PREFIX_BYTES,
    ): ByteArray = downloadInternal(fileName, begin, end, maxBytes = maxBytes)

    private suspend fun downloadInternal(
        fileName: String,
        begin: String,
        end: String,
        maxBytes: Long,
        onProgress: (Long) -> Unit = {},
    ): ByteArray =
        coroutineScope {
            val collected = ByteArrayOutputStream()
            // Subscribe BEFORE sending so no data frame is missed (same
            // race-avoidance pattern the rest of the app uses).
            val job = async(start = CoroutineStart.UNDISPATCHED) {
                var lastReport = 0L
                // Match tools/live/sdcard_download.py: after DownloadStart, keep every
                // non-JSON body until a zero-length frame. Filtering only mid=1426
                // misses firmwares that deliver the file on a neighbouring mid.
                transport.incomingFrames
                    .takeWhile { frame ->
                        frame.header.payloadLength > 0 && collected.size() < maxBytes
                    }
                    .filter { frame ->
                        val p = frame.payload
                        if (p.isEmpty()) return@filter false
                        if (p[0] == '{'.code.toByte()) return@filter false
                        frame.header.messageId == PB_DATA ||
                            (p.size >= 4 && p[0] == 0.toByte() && p[1] == 0.toByte() && p[2] == 1.toByte())
                    }
                    .collect {
                        collected.write(it.payload)
                        val now = System.currentTimeMillis()
                        if (now - lastReport >= 250) {
                            onProgress(collected.size().toLong())
                            lastReport = now
                        }
                    }
                onProgress(collected.size().toLong())
                collected.toByteArray()
            }
            // The device doesn't reliably send the zero-length terminator:
            // a data stall after bytes have arrived means the transfer is over.
            val stall = async {
                var last = -1
                var since = System.currentTimeMillis()
                while (true) {
                    delay(1_000)
                    val cur = collected.size()
                    if (cur != last) {
                        last = cur
                        since = System.currentTimeMillis()
                    } else if (cur > 0 && System.currentTimeMillis() - since >= STREAM_STALL_TIMEOUT_MS) {
                        return@async
                    }
                }
            }
            commandChannel.sendJson(PB_CLAIM, body("Claim", fileName, begin, end))
            commandChannel.sendJson(PB_CTRL, body("DownloadStart", fileName, begin, end))
            val timeout = if (maxBytes < Long.MAX_VALUE) THUMB_TIMEOUT_MS else DOWNLOAD_TIMEOUT_MS
            val raw = try {
                select {
                    job.onAwait { it }
                    stall.onAwait { collected.toByteArray() }
                    onTimeout(timeout) { collected.toByteArray() }
                }
            } finally {
                job.cancel()
                runCatching { commandChannel.sendJson(PB_CTRL, body("DownloadStop", fileName, begin, end)) }
                // Prefix mode cancels the collector mid-stream; let the camera settle.
                if (maxBytes < Long.MAX_VALUE) {
                    job.cancel()
                }
            }
            raw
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
        val fileDurationUs = clipDurationUs(fileBegin, fileEnd)
        // The fully-buffered path holds the whole clip in RAM three times
        // (raw download, parsed frames, muxer samples) — the gate must
        // account for RECORDING SIZE, not just duration: a 10-minute clip at
        // a high bitrate is still gigabytes. Streaming whenever the segment
        // is known-big (FileLength, hex-KB from OPFileQuery) or simply long.
        val fileBytes = fileSizeKb.toLong() * 1024L
        val sizeTooBig = fileBytes > MAX_BUFFERED_EXPORT_BYTES
        val useStreaming = fileDurationUs != null &&
            (sizeTooBig || fileDurationUs >= STREAMING_THRESHOLD_US)
        if (useStreaming) {
            return exportToMp4Streaming(
                fileName, fileBegin, fileEnd, outFile, fileDurationUs!!,
                trimBegin, trimEnd, fileSizeKb, onProgress,
            )
        }
        val raw = download(fileName, fileBegin, fileEnd, onProgress)
        // The received stream starts at trimBegin (StartTime is honored), so
        // its own duration is fileEnd − trimBegin, and the trim window in its
        // domain is [0..trimEnd − trimBegin].
        val windowStartUs = trimBegin?.let { clipDurationUs(fileBegin, it) } ?: 0L
        val recDurUs = ((fileDurationUs ?: 0L) - windowStartUs).coerceAtLeast(1_000_000L)
        val trimStartUs = 0L
        val trimEndUs = trimEnd?.let { clipDurationUs(fileBegin, it) }?.let { it - windowStartUs } ?: Long.MAX_VALUE
        XmHevcMuxer.writeMp4(raw, outFile, durationUs = recDurUs, trimStartUs = trimStartUs, trimEndUs = trimEndUs)
        return outFile
    }

    /**
     * RAM-bounded export for long clips (video-only, no G.711 audio track):
     * pass 1 streams the raw XM bytes into a temp file while counting frames
     * from the clean random-access start; pass 2 re-reads the temp file in
     * chunks, splitting NALs incrementally and feeding MediaMuxer samples.
     */
    private suspend fun exportToMp4Streaming(
        fileName: String,
        fileBegin: String,
        fileEnd: String,
        outFile: File,
        fileDurationUs: Long,
        trimBegin: String?,
        trimEnd: String?,
        fileSizeKb: Int,
        onProgress: (Long) -> Unit,
    ): File {
        val temp = File.createTempFile("clip_raw_", ".annexb", outFile.parentFile)
        try {
            // Time-window requests download via PlayMode=ByTime: the camera
            // honors StartTime (streams from the window start) but ignores
            // EndTime -- it streams toward the segment's end. The transfer is
            // bounded client-side (FileLength-scaled byte budget, 2x head room
            // for motion spikes) and cut by an 8 s data-stall watchdog; the
            // remux keeps only frames inside the window via byte-proportional
            // media time.
            val windowDurUs = (clipDurationUs(trimBegin!!, trimEnd!!) ?: fileDurationUs).coerceAtLeast(1_000_000L)
            val windowStartUs = clipDurationUs(fileBegin, trimBegin) ?: 0L
            // FileLength arrives as a HEX string ("0x0003FBCC", KB units --
            // live-confirmed: 0x48907 KB = 290 MB for a 1-hour segment).
            val avgBps = if (fileSizeKb > 0 && fileDurationUs > 0) {
                fileSizeKb.toLong() * 1024L * 8L * 1_000_000L / fileDurationUs
            } else {
                8L * 1_000_000L // 8 Mbps fallback ceiling when FileLength is unusable
            }
            val budget = ((avgBps * windowDurUs / 1_000_000L / 8L) * 2)
                .coerceIn(1_000_000L, Long.MAX_VALUE)
            // Bytes expected for the requested window (avg segment rate x window):
            // the completeness check for transfers the camera never terminated.
            val expectedWindowBytes = if (fileSizeKb > 0 && fileDurationUs > 0) {
                fileSizeKb.toLong() * 1024L * windowDurUs / fileDurationUs
            } else {
                Long.MAX_VALUE
            }
            android.util.Log.i(TAG, "streaming export: window budget=$budget bytes (expected window $expectedWindowBytes bytes)")
            var result = runCatching {
                downloadCounting(fileName, fileBegin, fileEnd, temp, onProgress, playMode = "ByTime", byteBudget = budget)
            }.getOrElse {
                android.util.Log.w(TAG, "ByTime failed: ${it.message}")
                DownloadPassResult(frames = -1, outcome = "error", bytes = 0)
            }
            if (result.frames <= 0) {
                android.util.Log.w(TAG, "ByTime produced no data; falling back to ByName download")
                result = downloadCounting(fileName, fileBegin, fileEnd, temp, onProgress, playMode = "ByName", byteBudget = budget)
            }
            // Transfer completeness (maintainer review): an interrupted
            // transfer must fail visibly, not export a truncated recording.
            // "terminated" (camera sent its end-of-stream marker) or a budget
            // cut at 2x the window estimate both establish completeness;
            // a stall/timeout short of the expected window size does not.
            val complete = result.outcome == "terminated" ||
                result.bytes >= expectedWindowBytes * 9 / 10
            if (!complete) {
                throw Exception(
                    "Transfer interrupted after ${result.bytes} bytes " +
                        "(expected ~$expectedWindowBytes) -- please retry",
                )
            }
            // The received stream IS the requested window: the camera honors
            // both ByTime bounds and sends its own end-of-stream marker after
            // the window (verified twice on hardware -- the received byte size
            // matches the window at the actual bitrate). Remux the whole
            // received stream; byte-proportional PTS spreads it over the
            // window duration.
            remuxFileStreaming(temp, outFile, 0L, windowDurUs, temp.length(), trimStartUs = 0L, trimEndUs = Long.MAX_VALUE, onProgress)
        } finally {
            temp.delete()
        }
        return outFile
    }

    private suspend fun downloadCounting(
        fileName: String,
        begin: String,
        end: String,
        tempFile: File,
        onProgress: (Long) -> Unit,
        playMode: String = "ByName",
        byteBudget: Long = Long.MAX_VALUE,
    ): DownloadPassResult = coroutineScope {
        var bytes = 0L
        var lastReport = 0L
        val counter = StreamingFrameCounter()
        android.util.Log.i(TAG, "streaming export: pass 1 download ($playMode) to ${tempFile.name}")
        var outcome = "unknown"
        java.io.BufferedOutputStream(java.io.FileOutputStream(tempFile)).use { out ->
            val job = async(start = CoroutineStart.UNDISPATCHED) {
                transport.incomingFrames
                    .takeWhile { frame ->
                        frame.header.payloadLength > 0 && bytes < byteBudget
                    }
                    .filter { frame ->
                        val p = frame.payload
                        if (p.isEmpty()) return@filter false
                        if (p[0] == '{'.code.toByte()) return@filter false
                        frame.header.messageId == PB_DATA ||
                            (p.size >= 4 && p[0] == 0.toByte() && p[1] == 0.toByte() && p[2] == 1.toByte())
                    }
                    .collect {
                        out.write(it.payload)
                        bytes += it.payload.size
                        counter.feed(it.payload)
                        val now = System.currentTimeMillis()
                        if (now - lastReport >= 250) {
                            onProgress(bytes)
                            lastReport = now
                        }
                    }
                out.flush()
                counter.finish()
                onProgress(bytes)
            }
            // The camera doesn't always send the zero-length terminator (it
            // never does when a time window is honored): a data stall after
            // bytes have arrived means the transfer is over.
            val stall = async {
                var last = -1L
                var since = System.currentTimeMillis()
                while (true) {
                    delay(1_000)
                    val cur = bytes
                    if (cur != last) {
                        last = cur
                        since = System.currentTimeMillis()
                    } else if (cur > 0 && System.currentTimeMillis() - since >= STREAM_STALL_TIMEOUT_MS) {
                        return@async
                    }
                }
            }
            commandChannel.sendJson(PB_CLAIM, body("Claim", fileName, begin, end, playMode))
            commandChannel.sendJson(PB_CTRL, body("DownloadStart", fileName, begin, end, playMode))
            try {
                outcome = select {
                    job.onAwait { "terminated" }
                    stall.onAwait { "stall" }
                    onTimeout(STREAMING_DOWNLOAD_TIMEOUT_MS) { "timeout" }
                }
                android.util.Log.i(TAG, "streaming export: pass 1 ended by $outcome bytes=$bytes ($playMode)")
                job.cancel()
            } finally {
                runCatching { commandChannel.sendJson(PB_CTRL, body("DownloadStop", fileName, begin, end, playMode)) }
            }
        }
        android.util.Log.i(
            TAG,
            "streaming export: pass 1 done bytes=$bytes/$byteBudget frames=${counter.frames} params=${counter.sawVideoParams}",
        )
        require(bytes > 0) { "empty stream for export" }
        require(counter.sawVideoParams) { "no H.264/H.265 parameter sets found in clip" }
        DownloadPassResult(frames = counter.frames, outcome = outcome, bytes = bytes)
    }

    /** Outcome + size of a streaming download pass (see [downloadCounting]). */
    private data class DownloadPassResult(val frames: Int, val outcome: String, val bytes: Long)

    /**
     * Pass 2: re-read the temp file in bounded chunks, split NALs
     * incrementally and feed [StreamingClipMuxer]. Nothing larger than one
     * chunk plus one pending NAL is ever held in RAM.
     */
    private fun remuxFileStreaming(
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
    ): File {
        // Long clips: same RAM-bounded streaming export as gallery downloads
        // (video-only), instead of buffering gigabytes before the muxer runs.
        val durationUs = clipDurationUs(begin, end)
        if (durationUs != null && durationUs >= STREAMING_THRESHOLD_US) {
            cacheDir.mkdirs()
            val finalFile = File(cacheDir, "play_full_${System.currentTimeMillis()}.mp4")
            return exportToMp4Streaming(
                fileName, begin, end, finalFile, durationUs,
                trimBegin = null, trimEnd = null, fileSizeKb = 0, onProgress = onProgress,
            )
        }
        return streamForPlaybackBuffered(fileName, begin, end, cacheDir, onProgress)
    }

    private suspend fun streamForPlaybackBuffered(
        fileName: String,
        begin: String,
        end: String,
        cacheDir: File,
        onProgress: (Long) -> Unit = {},
    ): File = coroutineScope {
        cacheDir.mkdirs()
        val collected = ByteArrayOutputStream()
        val job = async(start = CoroutineStart.UNDISPATCHED) {
            var lastReport = 0L
            transport.incomingFrames
                .takeWhile { it.header.payloadLength > 0 }
                .filter { frame ->
                    val p = frame.payload
                    if (p.isEmpty()) return@filter false
                    if (p[0] == '{'.code.toByte()) return@filter false
                    frame.header.messageId == PB_DATA ||
                        (p.size >= 4 && p[0] == 0.toByte() && p[1] == 0.toByte() && p[2] == 1.toByte())
                }
                .collect {
                    collected.write(it.payload)
                    val size = collected.size().toLong()
                    val now = System.currentTimeMillis()
                    if (now - lastReport >= 200) {
                        onProgress(size)
                        lastReport = now
                    }
                }
            onProgress(collected.size().toLong())
            collected.toByteArray()
        }
        commandChannel.sendJson(PB_CLAIM, body("Claim", fileName, begin, end))
        commandChannel.sendJson(PB_CTRL, body("DownloadStart", fileName, begin, end))
        val raw = try {
            withTimeout(DOWNLOAD_TIMEOUT_MS) { job.await() }
        } finally {
            runCatching { commandChannel.sendJson(PB_CTRL, body("DownloadStop", fileName, begin, end)) }
        }
        require(raw.isNotEmpty()) { "empty stream for playback" }
        val finalFile = File(cacheDir, "play_full_${System.currentTimeMillis()}.mp4")
        XmHevcMuxer.writeMp4(raw, finalFile, durationUs = clipDurationUs(begin, end))
        require(finalFile.exists() && finalFile.length() > 0) { "remux produced empty file" }
        finalFile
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
        internal val MAX_BUFFERED_EXPORT_BYTES = 64L * 1024 * 1024
        /** A full download of a multi-GB clip over Wi-Fi/LAN legitimately takes minutes. */
        private const val STREAMING_DOWNLOAD_TIMEOUT_MS = 900_000L
        /** No new data for this long after bytes arrived = transfer is over (no terminator). */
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
            return (durUs != null && durUs >= STREAMING_THRESHOLD_US) || bytes > MAX_BUFFERED_EXPORT_BYTES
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
