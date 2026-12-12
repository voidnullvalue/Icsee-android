package com.voidnullvalue.icseelocal.recordings

import android.net.Uri
import androidx.media3.common.*
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.*
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.extractor.*
import com.voidnullvalue.icseelocal.audio.GAlaw
import java.io.IOException
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

/** Bounded bridge from suspend protocol reads to Media3's loader. No files or muxer. */
@UnstableApi
internal class RecordingDataSource(
    private val scope: CoroutineScope,
    private val session: DvripPlaybackSession,
    private val onBytes: (Long) -> Unit,
) : BaseDataSource(false) {
    private val chunks = Channel<ByteArray>(2)
    private var current = ByteArray(0)
    private var offset = 0
    private var job: Job? = null
    private var uri: Uri? = null
    private val failure = AtomicReference<Throwable?>()

    override fun open(dataSpec: DataSpec): Long {
        check(job == null) { "Recording stream cannot be reopened; seek starts a new operation" }
        require(dataSpec.position == 0L)
        transferInitializing(dataSpec)
        uri = dataSpec.uri
        job =
            scope.launch(Dispatchers.IO) {
                try {
                    val outcome =
                        session.stream(onBytes = onBytes) {
                            chunks.send(it)
                            true
                        }
                    if (outcome != CompletionReason.NATURAL_END)
                        throw IOException("Recording transfer stopped: $outcome")
                } catch (e: Throwable) {
                    if (e !is CancellationException) failure.set(e)
                } finally {
                    chunks.close()
                }
            }
        transferStarted(dataSpec)
        return C.LENGTH_UNSET.toLong()
    }

    override fun read(buffer: ByteArray, targetOffset: Int, length: Int): Int {
        if (length == 0) return 0
        if (offset == current.size) {
            current =
                runBlocking { chunks.receiveCatching().getOrNull() }
                    ?: run {
                        failure.get()?.let {
                            throw IOException(it.message ?: "Recording connection failed", it)
                        }
                        return C.RESULT_END_OF_INPUT
                    }
            offset = 0
        }
        val count = minOf(length, current.size - offset)
        current.copyInto(buffer, targetOffset, offset, offset + count)
        offset += count
        bytesTransferred(count)
        return count
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        session.close()
        job?.cancel()
        chunks.cancel()
        current = ByteArray(0)
        uri = null
        transferEnded()
    }
}

@UnstableApi
internal class XmRecordingExtractor(
    private val requested: java.time.LocalDateTime,
    private val end: java.time.LocalDateTime,
    private val onPosition: (MediaPosition) -> Unit,
    private val onAudio: (String) -> Unit,
    private val onGap: (java.time.LocalDateTime) -> Unit,
) : Extractor {
    private lateinit var output: ExtractorOutput
    private lateinit var video: TrackOutput
    private lateinit var audio: TrackOutput
    private val assembler = RecordingVideoAssembler()
    private val mapper = RecordingTimeMapper(requested)
    private var first: MediaPosition? = null
    private var last: MediaPosition? = null
    private var audioSamples = 0L
    private var lastVideoEndUs = 0L
    private var lastVideoEndTime: java.time.LocalDateTime? = null
    private var audioSeen = false
    private var tracksEnded = false
    private var videoReady = false
    private var intervalEnded = false
    private val demuxer = XmMediaDemuxer(allowLeadingPartial = true, emit = ::unit)
    private val chunk = ByteArray(65536)

    override fun sniff(input: ExtractorInput) = true

    override fun init(output: ExtractorOutput) {
        this.output = output
        video = output.track(0, C.TRACK_TYPE_VIDEO)
        // PCM topology is fixed. Missing source audio becomes bounded silence;
        // supported audio can begin at any point without adding a late track.
        audio = output.track(1, C.TRACK_TYPE_AUDIO)
        audio.format(
            Format.Builder()
                .setSampleMimeType(MimeTypes.AUDIO_RAW)
                .setPcmEncoding(C.ENCODING_PCM_16BIT)
                .setSampleRate(8000)
                .setChannelCount(1)
                .build()
        )
        output.seekMap(SeekMap.Unseekable(C.TIME_UNSET))
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        if (intervalEnded) return finishTracks()
        val count = input.read(chunk, 0, chunk.size)
        if (count == C.RESULT_END_OF_INPUT) {
            demuxer.finish()
            return finishTracks()
        }
        demuxer.feed(chunk.copyOf(count))
        return Extractor.RESULT_CONTINUE
    }

    private fun finishTracks(): Int {
        check(videoReady) { "No decodable keyframe or codec parameter sets in recording" }
        silenceUntil(lastVideoEndUs)
        endTracks()
        return Extractor.RESULT_END_OF_INPUT
    }

    private fun endTracks() {
        if (!tracksEnded) {
            output.endTracks()
            tracksEnded = true
        }
    }

    private fun pcm(bytes: ByteArray) {
        audio.sampleData(ParsableByteArray(bytes), bytes.size)
        audio.sampleMetadata(audioSamples * 125, C.BUFFER_FLAG_KEY_FRAME, bytes.size, 0, null)
        audioSamples += bytes.size / 2
    }

    private fun silenceUntil(timeUs: Long) {
        var missing = timeUs / 125 - audioSamples
        require(missing <= 16000) { "Audio/video discontinuity exceeds synchronization budget" }
        while (missing > 0) {
            val samples = minOf(missing, 320).toInt()
            pcm(ByteArray(samples * 2))
            missing -= samples
        }
    }

    private fun unit(unit: XmMediaUnit) {
        if (intervalEnded) return
        when (unit) {
            is XmMediaUnit.Video -> {
                val position = mapper.video(unit)
                require(position.time >= requested.minusSeconds(10)) {
                    "Camera ignored StartTime; efficient seeking unavailable"
                }
                if (position.time >= end) {
                    intervalEnded = true
                    return
                }
                val previous = last
                if (
                    previous != null &&
                        Duration.between(previous.time, position.time).toMillis() > 2000
                ) {
                    // Finish already buffered footage, then expose the missing span.
                    // Never hold a frozen picture for the camera's wall-clock gap.
                    onGap(position.time)
                    intervalEnded = true
                    return
                }
                val sample = assembler.assemble(unit) ?: return
                if (first == null) {
                    require(position.time <= requested.plusSeconds(10)) {
                        "Camera returned footage after selected time; requested footage unavailable"
                    }
                    first = position
                }
                val relative = position.presentationUs - first!!.presentationUs
                last = position.copy(presentationUs = relative)
                if (sample.configurationChanged || !videoReady) {
                    val dimensions = validatedVideoDimensions(sample)
                    val initialization =
                        if (sample.codec == RecordingCodec.HEVC)
                            listOf(sample.configuration.fold(ByteArray(0)) { a, b -> a + b })
                        else sample.configuration
                    video.format(
                        Format.Builder()
                            .setSampleMimeType(sample.codec.mime)
                            .setWidth(dimensions.first)
                            .setHeight(dimensions.second)
                            .setInitializationData(initialization)
                            .build()
                    )
                    videoReady = true
                }
                silenceUntil(relative)
                video.sampleData(ParsableByteArray(sample.bytes), sample.bytes.size)
                video.sampleMetadata(
                    relative,
                    if (sample.key) C.BUFFER_FLAG_KEY_FRAME else 0,
                    sample.bytes.size,
                    0,
                    null,
                )
                lastVideoEndUs = relative + 1_000_000L / unit.fps
                lastVideoEndTime = position.time.plusNanos(1_000_000_000L / unit.fps)
                onPosition(position.copy(presentationUs = relative))
                if (!audioSeen && relative >= 1_000_000)
                    onAudio("No supported source audio detected")
                endTracks()
            }
            is XmMediaUnit.Alaw -> {
                mapper.audio(unit.bytes.size)
                if (!videoReady) return
                audioSeen = true
                onAudio("G.711 A-law")
                val decoded = GAlaw.decodeBuffer(unit.bytes)
                val bytes = ByteArray(decoded.size * 2)
                decoded.forEachIndexed { i, sample ->
                    bytes[i * 2] = sample.toByte()
                    bytes[i * 2 + 1] = (sample.toInt() shr 8).toByte()
                }
                pcm(bytes)
            }
            is XmMediaUnit.Metadata -> {
                // Some files have a non-media index after their final metadata unit.
                // Media coverage, never the metadata type itself, proves completion.
                if (lastVideoEndTime?.let { it >= end.minusSeconds(1) } == true) {
                    intervalEnded = true
                    demuxer.stop()
                }
            }
            XmMediaUnit.UnsupportedAudio -> onAudio("Video only: unsupported source audio")
        }
    }

    override fun seek(position: Long, timeUs: Long) {
        check(position == 0L && timeUs == 0L) { "Use remote time seeking" }
    }

    override fun release() {}
}

@UnstableApi
internal fun recordingMediaSource(
    scope: CoroutineScope,
    session: DvripPlaybackSession,
    onBytes: (Long) -> Unit,
    onPosition: (MediaPosition) -> Unit,
    onAudio: (String) -> Unit,
    onGap: (java.time.LocalDateTime) -> Unit = {},
): ProgressiveMediaSource =
    ProgressiveMediaSource.Factory(
            DataSource.Factory { RecordingDataSource(scope, session, onBytes) },
            ExtractorsFactory {
                arrayOf(
                    XmRecordingExtractor(
                        session.context.requested,
                        session.context.end,
                        onPosition,
                        onAudio,
                        onGap,
                    )
                )
            },
        )
        .setContinueLoadingCheckIntervalBytes(16 * 1024)
        .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(0))
        .createMediaSource(MediaItem.fromUri("recording://local/${session.context.operation}"))
