package com.voidnullvalue.icseelocal.recordings

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import com.voidnullvalue.icseelocal.audio.GAlaw
import java.io.File
import java.nio.ByteBuffer
import java.time.Duration
import java.time.LocalDateTime
import kotlinx.coroutines.*

data class RecordingExportResult(
    val file: File,
    val requestedBegin: LocalDateTime,
    val requestedEnd: LocalDateTime,
    val actualBegin: LocalDateTime,
    val actualEnd: LocalDateTime,
    val bytesReceived: Long,
    val completion: CompletionReason,
    val audio: String,
)

/** Coverage, never estimated byte counts or idle time, decides bounded-window success. */
class RecordingCoverage(val begin: LocalDateTime, val end: LocalDateTime) {
    var first: LocalDateTime? = null
        private set

    var last: LocalDateTime? = null
        private set

    var satisfied = false
        private set

    fun accept(position: MediaPosition, key: Boolean, fps: Int): Boolean {
        require(position.confidence != TimingConfidence.APPROXIMATE) {
            "Cannot certify export time without media timing"
        }
        if (first == null) {
            if (!key) return false
            require(position.time <= begin.plusSeconds(5)) {
                "No keyframe near selected export start"
            }
            require(position.time >= begin.minusSeconds(5)) {
                "Camera ignored StartTime; efficient window export unavailable"
            }
            first = position.time
        }
        val previous = last
        require(
            previous == null ||
                Duration.between(previous, position.time).toMillis() <=
                    maxOf(2000, 2000 / fps).toLong()
        ) {
            "Recording discontinuity inside export; select separate intervals"
        }
        last = position.time
        if (position.time >= end) {
            satisfied = true
            return false
        }
        if (position.time.plusNanos(1_000_000_000L / fps) >= end) {
            satisfied = true
            last = end
        }
        return true
    }
}

@androidx.media3.common.util.UnstableApi
class RecordingExportManager(private val connection: suspend () -> RecordingConnection) {
    suspend fun export(
        segment: RecordingSegment,
        begin: LocalDateTime,
        end: LocalDateTime,
        file: File,
        operation: Long,
        progress: (Long) -> Unit = {},
    ): RecordingExportResult =
        withContext(Dispatchers.IO) {
            require(begin >= segment.identity.begin && end <= segment.identity.end && end > begin)
            require(file.parentFile?.usableSpace?.let { it >= 16 * 1024 * 1024 } == true) {
                "Insufficient storage"
            }
            val start = maxOf(segment.identity.begin, begin.minusSeconds(5))
            val ready = connection()
            val context = PlaybackContext(segment.identity, ready.sessionId, operation, start, end)
            val source = DvripPlaybackSession(ready, context, RecordingTransport.DOWNLOAD)
            val assembler = RecordingVideoAssembler()
            val mapper = RecordingTimeMapper(start)
            val coverage = RecordingCoverage(begin, end)
            val exportContext = currentCoroutineContext()
            val muxer = IncrementalRecordingMuxer(file) { exportContext.ensureActive() }
            var bytes = 0L
            var lastPosition: MediaPosition? = null
            var firstPresentationUs: Long? = null
            var audioEnd: LocalDateTime? = null
            var coveredAtMetadata = false
            lateinit var demuxer: XmMediaDemuxer
            demuxer =
                XmMediaDemuxer(allowLeadingPartial = true) { unit ->
                    when (unit) {
                        is XmMediaUnit.Video -> {
                            val position = mapper.video(unit)
                            lastPosition = position
                            val sample = assembler.assemble(unit)
                            if (
                                sample != null &&
                                    !coverage.satisfied &&
                                    coverage.accept(position, sample.key, unit.fps)
                            ) {
                                if (firstPresentationUs == null)
                                    firstPresentationUs = position.presentationUs
                                val pts = position.presentationUs - firstPresentationUs!!
                                muxer.video(sample, pts)
                            }
                        }
                        is XmMediaUnit.Alaw -> {
                            mapper.audio(unit.bytes.size)
                            val first = coverage.first
                            if (first != null) {
                                val startOfAudio =
                                    audioEnd ?: maxOf(first, lastPosition?.time ?: first)
                                val allowed =
                                    if (startOfAudio < end)
                                        minOf(
                                                unit.bytes.size.toLong(),
                                                Duration.between(startOfAudio, end).toNanos() /
                                                    125_000,
                                            )
                                            .toInt()
                                    else 0
                                if (allowed > 0) {
                                    val pts = Duration.between(first, startOfAudio).toNanos() / 1000
                                    muxer.audio(
                                        if (allowed == unit.bytes.size) unit.bytes
                                        else unit.bytes.copyOf(allowed),
                                        pts,
                                    )
                                    audioEnd = startOfAudio.plusNanos(allowed * 125_000L)
                                }
                            }
                        }
                        is XmMediaUnit.Metadata -> {
                            coveredAtMetadata =
                                coverage.last?.let { it >= end.minusSeconds(1) } == true &&
                                    (audioEnd == null || audioEnd!! >= end.minusSeconds(1))
                            if (coveredAtMetadata) demuxer.stop()
                        }
                        XmMediaUnit.UnsupportedAudio ->
                            muxer.audioDescription = "Video only: unsupported camera audio"
                    }
                }
            try {
                val budget =
                    minOf(4L * 1024 * 1024 * 1024, file.parentFile!!.usableSpace - 8 * 1024 * 1024)
                val outcome =
                    source.stream(
                        maxBytes = budget,
                        onBytes = {
                            bytes = it
                            progress(it)
                        },
                    ) { chunk ->
                        currentCoroutineContext().ensureActive()
                        require(file.parentFile!!.usableSpace >= 8 * 1024 * 1024) {
                            "Insufficient storage during export"
                        }
                        demuxer.feed(chunk)
                        !coveredAtMetadata &&
                            (!coverage.satisfied || (audioEnd?.let { it < end } == true))
                    }
                // Natural EOS is sufficient for a whole-file export only when its
                // last frame actually reaches the requested end within one second.
                val naturalCoverage =
                    outcome == CompletionReason.NATURAL_END &&
                        coverage.last?.let { !it.isBefore(end.minusSeconds(1)) } == true
                require(coverage.satisfied || naturalCoverage || coveredAtMetadata) {
                    "Incomplete export: $outcome before requested media coverage"
                }
                muxer.finish()
                validateRecordingMp4(
                    file,
                    Duration.between(coverage.first, coverage.last).toNanos() / 1000,
                )
                verifyFirstExportFrame(file) { exportContext.ensureActive() }
                RecordingExportResult(
                    file,
                    begin,
                    end,
                    coverage.first!!,
                    coverage.last!!,
                    bytes,
                    if (coverage.satisfied || coveredAtMetadata) CompletionReason.INTERVAL_SATISFIED
                    else outcome,
                    muxer.audioDescription,
                )
            } catch (e: Throwable) {
                muxer.abort()
                file.delete()
                throw e
            } finally {
                source.close()
            }
        }
}

/**
 * Each track is written immediately; a bounded final interleave supports audio starting at any
 * time.
 */
@androidx.media3.common.util.UnstableApi
private class IncrementalRecordingMuxer(
    private val file: File,
    private val checkActive: () -> Unit,
) {
    private val muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private var videoTrack = -1
    private var released = false
    private var videoConfiguration: RecordingVideoSample? = null
    private var encoder: IncrementalAacEncoder? = null
    private var audioFile: File? = null
    private var audioMuxer: MediaMuxer? = null
    private var audioTrack = -1
    private var audioSamples = 0
    private var audioOriginUs: Long? = null
    private var audioFailed = false
    private var frames = 0
    var audioDescription = "No supported audio detected"

    fun video(sample: RecordingVideoSample, pts: Long) {
        checkActive()
        if (videoTrack < 0) {
            val dimensions = validatedVideoDimensions(sample)
            val format =
                MediaFormat.createVideoFormat(
                    sample.codec.mime,
                    dimensions.first,
                    dimensions.second,
                )
            if (sample.codec == RecordingCodec.HEVC)
                format.setByteBuffer(
                    "csd-0",
                    ByteBuffer.wrap(sample.configuration.fold(ByteArray(0)) { a, b -> a + b }),
                )
            else
                sample.configuration.forEachIndexed { index, bytes ->
                    format.setByteBuffer("csd-$index", ByteBuffer.wrap(bytes))
                }
            videoTrack = muxer.addTrack(format)
            muxer.start()
            videoConfiguration = sample
        } else if (sample.configurationChanged) {
            val old = videoConfiguration!!
            require(
                sample.codec == old.codec &&
                    sample.width == old.width &&
                    sample.height == old.height &&
                    sample.configuration.size == old.configuration.size &&
                    sample.configuration.zip(old.configuration).all {
                        it.first.contentEquals(it.second)
                    }
            ) {
                "Codec configuration changed; export separate recording intervals"
            }
        }
        val info =
            MediaCodec.BufferInfo().apply {
                set(
                    0,
                    sample.bytes.size,
                    pts,
                    if (sample.key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0,
                )
            }
        muxer.writeSampleData(videoTrack, ByteBuffer.wrap(sample.bytes), info)
        frames++
    }

    fun audio(alaw: ByteArray, positionUs: Long) {
        if (audioFailed) return
        try {
            if (encoder == null) {
                audioDescription = "G.711 A-law → AAC"
                encoder =
                    IncrementalAacEncoder(
                        onFormat = { format ->
                            check(audioMuxer == null) { "AAC format changed" }
                            val temporary =
                                File.createTempFile("recording_audio_", ".m4a", file.parentFile)
                            audioFile = temporary
                            val writer =
                                MediaMuxer(
                                    temporary.absolutePath,
                                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
                                )
                            audioMuxer = writer
                            audioTrack = writer.addTrack(format)
                            writer.start()
                        },
                        onSample = { data, pts, flags ->
                            checkActive()
                            require(pts >= 0) { "Invalid AAC timestamp" }
                            if (audioOriginUs == null) audioOriginUs = pts
                            val info =
                                MediaCodec.BufferInfo().apply { set(0, data.size, pts, flags) }
                            checkNotNull(audioMuxer)
                                .writeSampleData(audioTrack, ByteBuffer.wrap(data), info)
                            audioSamples++
                        },
                    )
            }
            encoder!!.feed(alaw, positionUs)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failAudio()
        }
    }

    private fun failAudio() {
        audioFailed = true
        encoder?.release()
        encoder = null
        audioDescription = "Video only: audio encoding failed; video preserved"
    }

    fun finish() {
        checkActive()
        check(videoTrack >= 0 && frames >= 2) { "Export has no meaningful playable video" }
        muxer.stop()
        muxer.release()
        released = true
        try {
            encoder?.finish()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failAudio()
        } finally {
            encoder?.release()
            encoder = null
        }
        val writer = audioMuxer
        audioMuxer = null
        if (writer != null) {
            try {
                writer.stop()
            } catch (_: Exception) {
                audioFailed = true
                audioDescription = "Video only: audio finalization failed; video preserved"
            } finally {
                runCatching { writer.release() }
            }
        }
        val source = audioFile
        if (!audioFailed && source != null && audioSamples >= 2) {
            try {
                interleaveTracks(file, source, audioOriginUs ?: 0L, checkActive)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                audioDescription = "Video only: audio merge failed; video preserved"
            }
        } else if (source != null && !audioFailed)
            audioDescription = "Video only: insufficient valid audio samples"
        source?.delete()
        audioFile = null
    }

    fun abort() {
        encoder?.release()
        encoder = null
        runCatching { audioMuxer?.release() }
        audioMuxer = null
        audioFile?.delete()
        audioFile = null
        if (!released) runCatching { muxer.release() }
        released = true
    }
}

/** Merge exactly one validated video source and one AAC source; track indices are never assumed. */
private fun interleaveTracks(
    videoFile: File,
    audioFile: File,
    audioOriginUs: Long,
    checkActive: () -> Unit,
) {
    require(
        videoFile.parentFile!!.usableSpace >
            videoFile.length() + audioFile.length() + 8 * 1024 * 1024
    ) {
        "Insufficient storage to combine audio"
    }
    val output = File.createTempFile("recording_interleave_", ".mp4", videoFile.parentFile)
    val video = MediaExtractor()
    val audio = MediaExtractor()
    var writer: MediaMuxer? = null
    try {
        video.setDataSource(videoFile.absolutePath)
        audio.setDataSource(audioFile.absolutePath)
        fun select(extractor: MediaExtractor, mime: String): MediaFormat {
            val indices =
                (0 until extractor.trackCount).filter {
                    extractor
                        .getTrackFormat(it)
                        .getString(MediaFormat.KEY_MIME)
                        .orEmpty()
                        .startsWith(mime)
                }
            require(indices.size == 1) { "Unexpected export track layout" }
            val index = indices.single()
            extractor.selectTrack(index)
            return extractor.getTrackFormat(index)
        }
        val videoFormat = select(video, "video/")
        val audioFormat = select(audio, "audio/")
        require(audioFormat.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_AAC)
        val mux = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        writer = mux
        val videoTrack = mux.addTrack(videoFormat)
        val audioTrack = mux.addTrack(audioFormat)
        mux.start()
        // A single-track intermediate may normalize its origin. Preserve the
        // original recording-relative start for late audio, without guessing.
        val audioShift = audioOriginUs - audio.sampleTime
        val sample = ByteBuffer.allocate(XmMediaDemuxer.MAX_UNIT_BYTES)
        val info = MediaCodec.BufferInfo()
        while (video.sampleTrackIndex >= 0 || audio.sampleTrackIndex >= 0) {
            checkActive()
            val useAudio =
                audio.sampleTrackIndex >= 0 &&
                    (video.sampleTrackIndex < 0 ||
                        audio.sampleTime + audioShift <= video.sampleTime)
            val input = if (useAudio) audio else video
            sample.clear()
            val size = input.readSampleData(sample, 0)
            require(size in 1..XmMediaDemuxer.MAX_UNIT_BYTES) {
                "Invalid export sample during audio merge"
            }
            val time = input.sampleTime + if (useAudio) audioShift else 0L
            require(time >= 0)
            info.set(
                0,
                size,
                time,
                if (input.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0)
                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                else 0,
            )
            mux.writeSampleData(if (useAudio) audioTrack else videoTrack, sample, info)
            input.advance()
        }
        mux.stop()
        mux.release()
        writer = null
        validateRecordingMp4(output)
        checkActive()
        check(output.renameTo(videoFile)) { "Could not atomically finalize audio/video export" }
    } finally {
        video.release()
        audio.release()
        runCatching { writer?.release() }
        output.delete()
    }
}

private class IncrementalAacEncoder(
    private val onFormat: (MediaFormat) -> Unit,
    private val onSample: (ByteArray, Long, Int) -> Unit,
) {
    private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    private val info = MediaCodec.BufferInfo()
    private var samples = 0L
    private var origin: Long? = null
    private var eos = false

    init {
        val format =
            MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 8000, 1).apply {
                setInteger(
                    MediaFormat.KEY_AAC_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AACObjectLC,
                )
                setInteger(MediaFormat.KEY_BIT_RATE, 16000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8192)
            }
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        } catch (e: Throwable) {
            codec.release()
            throw e
        }
    }

    fun feed(alaw: ByteArray, videoPts: Long) {
        if (origin == null) origin = videoPts
        // Large capture gaps are rejected by coverage; small interleaving jitter
        // does not reset the sample clock and accumulate lag.
        val decoded = GAlaw.decodeBuffer(alaw)
        var offset = 0
        val deadline = System.nanoTime() + 2_000_000_000L
        while (offset < decoded.size) {
            check(System.nanoTime() < deadline) { "AAC encoder stalled" }
            drain()
            val i = codec.dequeueInputBuffer(10000)
            if (i < 0) continue
            val input = codec.getInputBuffer(i)!!
            input.clear()
            val count = minOf(input.remaining() / 2, decoded.size - offset)
            check(count > 0)
            repeat(count) {
                val s = decoded[offset + it].toInt()
                input.put(s.toByte())
                input.put((s shr 8).toByte())
            }
            codec.queueInputBuffer(i, 0, count * 2, origin!! + samples * 125, 0)
            offset += count
            samples += count
        }
        drain()
    }

    private fun drain() {
        while (true) {
            when (val index = codec.dequeueOutputBuffer(info, 0)) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> return
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> onFormat(codec.outputFormat)
                else ->
                    if (index >= 0) {
                        try {
                            if (
                                info.size > 0 &&
                                    info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                            ) {
                                val buffer = codec.getOutputBuffer(index)!!
                                buffer.position(info.offset)
                                buffer.limit(info.offset + info.size)
                                val bytes = ByteArray(info.size)
                                buffer.get(bytes)
                                onSample(
                                    bytes,
                                    info.presentationTimeUs,
                                    info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME,
                                )
                            }
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) eos = true
                        } finally {
                            codec.releaseOutputBuffer(index, false)
                        }
                    }
            }
        }
    }

    fun finish() {
        val deadline = System.nanoTime() + 2_000_000_000L
        var queued = false
        while (!eos && System.nanoTime() < deadline) {
            drain()
            if (!queued) {
                val index = codec.dequeueInputBuffer(10000)
                if (index >= 0) {
                    codec.queueInputBuffer(
                        index,
                        0,
                        0,
                        (origin ?: 0) + samples * 125,
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                    )
                    queued = true
                }
            }
        }
        check(eos) { "AAC encoder did not finalize" }
    }

    fun release() {
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }
}

fun validateRecordingMp4(file: File, expectedVideoSpanUs: Long? = null) {
    val extractor = MediaExtractor()
    try {
        extractor.setDataSource(file.absolutePath)
        var video = false
        val sampleBuffer = ByteBuffer.allocate(XmMediaDemuxer.MAX_UNIT_BYTES)
        for (track in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
            if (!mime.startsWith("video/") && !mime.startsWith("audio/")) continue
            require(format.containsKey("csd-0")) { "Export missing codec configuration" }
            extractor.selectTrack(track)
            var count = 0
            var last = -1L
            var key = false
            while (extractor.sampleTrackIndex >= 0) {
                val pts = extractor.sampleTime
                require(pts >= 0 && pts >= last) { "Invalid export timestamps" }
                if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) key = true
                last = pts
                count++
                sampleBuffer.clear()
                require(
                    extractor.readSampleData(sampleBuffer, 0) in 1..XmMediaDemuxer.MAX_UNIT_BYTES
                ) {
                    "Invalid export sample"
                }
                extractor.advance()
            }
            require(count >= 2 && last > 0) { "Export has no meaningful media samples" }
            if (mime.startsWith("video/")) {
                require(key) { "Export has no random access point" }
                expectedVideoSpanUs?.let { expected ->
                    require(expected >= 0 && kotlin.math.abs(last - expected) <= 1_250_000) {
                        "Export presentation duration disagrees with camera media coverage"
                    }
                }
                video = true
            }
            extractor.unselectTrack(track)
            extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        }
        require(video) { "Export has no playable video track" }
    } finally {
        extractor.release()
    }
}

/** Container flags alone do not establish that a random-access picture decodes. */
private fun verifyFirstExportFrame(file: File, checkActive: () -> Unit) {
    val probe = MediaExtractor()
    val format: MediaFormat
    try {
        probe.setDataSource(file.absolutePath)
        val index =
            (0 until probe.trackCount).first {
                probe
                    .getTrackFormat(it)
                    .getString(MediaFormat.KEY_MIME)
                    .orEmpty()
                    .startsWith("video/")
            }
        format = probe.getTrackFormat(index)
    } finally {
        probe.release()
    }
    val mime = checkNotNull(format.getString(MediaFormat.KEY_MIME))
    val decoders =
        android.media
            .MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS)
            .codecInfos
            .filter { !it.isEncoder && mime in it.supportedTypes }
            .sortedBy {
                if (it.name.startsWith("c2.android.") || it.name.startsWith("OMX.google.")) 0 else 1
            }
            .take(3)
    var lastFailure: Exception? = null
    for (decoder in decoders) {
        checkActive()
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.absolutePath)
            val index =
                (0 until extractor.trackCount).first {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == mime
                }
            extractor.selectTrack(index)
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, XmMediaDemuxer.MAX_UNIT_BYTES)
            val engine = MediaCodec.createByCodecName(decoder.name)
            codec = engine
            engine.configure(format, null, null, 0)
            engine.start()
            val info = MediaCodec.BufferInfo()
            val deadline = System.nanoTime() + 3_000_000_000L
            var inputEnded = false
            while (System.nanoTime() < deadline) {
                checkActive()
                if (!inputEnded) {
                    val slot = engine.dequeueInputBuffer(10000)
                    if (slot >= 0) {
                        val input = checkNotNull(engine.getInputBuffer(slot))
                        input.clear()
                        val size = extractor.readSampleData(input, 0)
                        if (size < 0) {
                            engine.queueInputBuffer(
                                slot,
                                0,
                                0,
                                0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            inputEnded = true
                        } else {
                            require(size <= XmMediaDemuxer.MAX_UNIT_BYTES)
                            engine.queueInputBuffer(slot, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val output = engine.dequeueOutputBuffer(info, 10000)
                if (output >= 0) {
                    val decoded = info.size > 0
                    val ended = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    engine.releaseOutputBuffer(output, false)
                    if (decoded) return
                    if (ended) break
                }
            }
            lastFailure = IllegalArgumentException("No decodable random-access frame in export")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            lastFailure = e
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            extractor.release()
        }
    }
    throw IllegalArgumentException(
        "Export video did not pass decoder validation on this device",
        lastFailure,
    )
}
