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
            val muxer = IncrementalRecordingMuxer(file)
            var bytes = 0L
            var lastPosition: MediaPosition? = null
            var audioEnd: LocalDateTime? = null
            val demuxer = XmMediaDemuxer { unit ->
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
                            val origin = coverage.first!!
                            val pts = Duration.between(origin, position.time).toNanos() / 1000
                            muxer.video(sample, pts)
                        }
                    }
                    is XmMediaUnit.Alaw -> {
                        val first = coverage.first
                        if (first != null) {
                            val startOfAudio = audioEnd ?: maxOf(first, lastPosition?.time ?: first)
                            val allowed =
                                if (startOfAudio < end)
                                    minOf(
                                            unit.bytes.size.toLong(),
                                            Duration.between(startOfAudio, end).toNanos() / 125_000,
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
                        !coverage.satisfied || (audioEnd?.let { it < end } == true)
                    }
                // Natural EOS is sufficient for a whole-file export only when its
                // last frame actually reaches the requested end within one second.
                val naturalCoverage =
                    outcome == CompletionReason.NATURAL_END &&
                        coverage.last?.let { !it.isBefore(end.minusSeconds(1)) } == true
                require(coverage.satisfied || naturalCoverage) {
                    "Incomplete export: $outcome before requested media coverage"
                }
                muxer.finish()
                validateRecordingMp4(file)
                RecordingExportResult(
                    file,
                    begin,
                    end,
                    coverage.first!!,
                    coverage.last!!,
                    bytes,
                    if (coverage.satisfied) CompletionReason.INTERVAL_SATISFIED else outcome,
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

/** At most 8 MiB of startup samples; thereafter writes each video/AAC sample immediately. */
private class IncrementalRecordingMuxer(private val file: File) {
    private val muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private var videoTrack = -1
    private var audioTrack = -1
    private var started = false
    private var released = false
    private var videoConfiguration: RecordingVideoSample? = null
    private var encoder: IncrementalAacEncoder? = null
    private var audioDecision = false

    private data class Sample(
        val audio: Boolean,
        val data: ByteArray,
        val pts: Long,
        val flags: Int,
    )

    private val pending = mutableListOf<Sample>()
    private var pendingBytes = 0L
    private var frames = 0
    var audioDescription = "No supported audio detected"

    fun video(sample: RecordingVideoSample, pts: Long) {
        if (videoTrack < 0) {
            val format =
                MediaFormat.createVideoFormat(sample.codec.mime, sample.width, sample.height)
            if (sample.codec == RecordingCodec.HEVC)
                format.setByteBuffer(
                    "csd-0",
                    ByteBuffer.wrap(sample.configuration.fold(ByteArray(0)) { a, b -> a + b }),
                )
            else
                sample.configuration.forEachIndexed { i, bytes ->
                    format.setByteBuffer("csd-$i", ByteBuffer.wrap(bytes))
                }
            videoTrack = muxer.addTrack(format)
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
        frames++
        write(
            Sample(
                false,
                sample.bytes,
                pts,
                if (sample.key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0,
            )
        )
        if (!audioDecision && pts >= 1_000_000 && encoder == null) {
            audioDecision = true
            maybeStart()
        }
    }

    fun audio(alaw: ByteArray, videoPts: Long) {
        if (audioDecision && encoder == null) {
            audioDescription = "Video only: audio began after track discovery"
            return
        }
        if (encoder == null) {
            audioDescription = "G.711 A-law → AAC"
            encoder =
                IncrementalAacEncoder(
                    onFormat = { fmt ->
                        audioTrack = muxer.addTrack(fmt)
                        audioDecision = true
                        maybeStart()
                    },
                    onSample = { data, pts, flags -> write(Sample(true, data, pts, flags)) },
                )
        }
        encoder!!.feed(alaw, videoPts)
    }

    private fun maybeStart() {
        if (started || videoTrack < 0 || !audioDecision) return
        muxer.start()
        started = true
        pending.forEach(::writeNow)
        pending.clear()
        pendingBytes = 0
    }

    private fun write(sample: Sample) {
        if (started) writeNow(sample)
        else {
            pendingBytes += sample.data.size
            require(pendingBytes <= 8 * 1024 * 1024) { "Muxer startup buffer exhausted" }
            pending += sample
        }
    }

    private fun writeNow(sample: Sample) {
        val track = if (sample.audio) audioTrack else videoTrack
        require(track >= 0)
        val info =
            MediaCodec.BufferInfo().apply { set(0, sample.data.size, sample.pts, sample.flags) }
        muxer.writeSampleData(track, ByteBuffer.wrap(sample.data), info)
    }

    fun finish() {
        encoder?.finish()
        audioDecision = true
        maybeStart()
        check(started && frames >= 2) { "Export has no meaningful playable video" }
        muxer.stop()
        muxer.release()
        released = true
        encoder?.release()
    }

    fun abort() {
        encoder?.release()
        if (!released) runCatching { muxer.release() }
        released = true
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

fun validateRecordingMp4(file: File) {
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
