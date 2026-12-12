package com.voidnullvalue.icseelocal.recordings

import android.content.Context
import android.os.SystemClock
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import java.time.LocalDateTime
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Main-dispatcher ownership. Each seek invalidates the old socket, decoder and callbacks. */
@UnstableApi
class RecordingPlaybackController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val connection: suspend () -> RecordingConnection,
) {
    private val _state = MutableStateFlow(RecordingPlaybackState())
    val state = _state.asStateFlow()
    private val _player = MutableStateFlow<ExoPlayer?>(null)
    val player = _player.asStateFlow()
    private val _audio = MutableStateFlow("Audio: detecting")
    val audio = _audio.asStateFlow()
    private var generation = 0L
    private var seekCount = 0L
    private var cancellationCount = 0L
    private var decoderErrors = 0L
    private var reconnectCount = 0L
    private var operation: Job? = null
    private var seekJob: Job? = null
    private var session: DvripPlaybackSession? = null
    private var selected: LocalDateTime? = null
    private var timeline = RecordingTimeline(emptyList())
    private var catalogComplete = true
    private var sourceStart: LocalDateTime? = null
    private val capabilities =
        context.getSharedPreferences("recording_capabilities_v1", Context.MODE_PRIVATE)
    var profile: String = "unknown"
    var transport: RecordingTransport = RecordingTransport.NATIVE
        private set

    private val _settings = MutableStateFlow(RecordingPlaybackSettings())
    val settings = _settings.asStateFlow()
    val speed
        get() = _settings.value.speed

    val volume
        get() = _settings.value.volume

    fun catalog(value: RecordingTimeline, complete: Boolean = true) {
        val pending = _state.value.requested
        val awaiting = _state.value.phase == PlaybackPhase.NoFootage && !catalogComplete
        timeline = value
        catalogComplete = complete
        if (awaiting && pending != null && value.at(pending) != null) seek(pending, false)
    }

    fun seek(time: LocalDateTime, debounce: Boolean = true) {
        val initiatedAt = SystemClock.elapsedRealtime()
        selected = time
        seekCount++
        seekJob?.cancel()
        // Immediate feedback and invalidation, with only the newest seek opening a socket.
        invalidate()
        val token = generation
        _state.value =
            RecordingPlaybackState(
                PlaybackPhase.Seeking,
                requested = time,
                operation = token,
                seekCount = seekCount,
                cancellationCount = cancellationCount,
                reconnectCount = reconnectCount,
                decoderErrors = decoderErrors,
            )
        seekJob = scope.launch {
            if (debounce) delay(300)
            if (token == generation) start(time, token, initiatedAt = initiatedAt)
        }
    }

    private fun invalidate() {
        generation++
        if (session != null) cancellationCount++
        session?.close()
        session = null
        operation?.cancel()
        operation = null
        _player.value?.release()
        _player.value = null
        sourceStart = null
    }

    private fun start(
        time: LocalDateTime,
        token: Long,
        fallback: Boolean = false,
        initiatedAt: Long = SystemClock.elapsedRealtime(),
    ) {
        val segment = timeline.at(time)
        if (segment == null) {
            _state.value =
                _state.value.copy(
                    phase = PlaybackPhase.NoFootage,
                    actual = null,
                    error =
                        if (catalogComplete) "No footage at selected time"
                        else
                            "No known footage in this partial catalog; refresh or choose another date",
                )
            return
        }
        operation = scope.launch {
            try {
                _state.value = _state.value.copy(phase = PlaybackPhase.Connecting, error = null)
                val ready = connection()
                if (token != generation) {
                    ready.transport.close()
                    return@launch
                }
                val capabilityKey = segment.identity.cameraId + "/" + profile
                val mode =
                    if (fallback || capabilities.getBoolean(capabilityKey, false))
                        RecordingTransport.DOWNLOAD
                    else RecordingTransport.NATIVE
                transport = mode
                val immutable =
                    PlaybackContext(
                        segment.identity,
                        ready.sessionId,
                        token,
                        time,
                        segment.identity.end,
                    )
                val owned = DvripPlaybackSession(ready, immutable, mode)
                session = owned
                val began = initiatedAt
                var rendered = false
                var terminal = false
                var lastRenderedAt = began
                var lastRenderedCount = -1L
                val receivedBytes = java.util.concurrent.atomic.AtomicLong()
                val receivedPictures = java.util.concurrent.atomic.AtomicLong()
                val firstPosition = java.util.concurrent.atomic.AtomicReference<MediaPosition?>()
                val latestPosition = java.util.concurrent.atomic.AtomicReference<MediaPosition?>()
                val gapTarget = java.util.concurrent.atomic.AtomicReference<LocalDateTime?>()
                val audioLabel = java.util.concurrent.atomic.AtomicReference("Audio: detecting")
                val allocator =
                    androidx.media3.exoplayer.upstream.DefaultAllocator(
                        true,
                        androidx.media3.common.C.DEFAULT_BUFFER_SEGMENT_SIZE,
                    )
                val loadControl =
                    DefaultLoadControl.Builder()
                        .setAllocator(allocator)
                        .setBufferDurationsMs(500, 2500, 200, 300)
                        .setTargetBufferBytes(12 * 1024 * 1024)
                        .setPrioritizeTimeOverSizeThresholds(false)
                        .build()
                val engine =
                    ExoPlayer.Builder(
                            context.applicationContext,
                            DefaultRenderersFactory(context).setEnableDecoderFallback(true),
                        )
                        .setLoadControl(loadControl)
                        .build()
                _player.value = engine
                _audio.value = "Audio: detecting"
                engine.volume = volume
                engine.setPlaybackSpeed(speed)
                fun current() = token == generation && _player.value === engine && !terminal
                engine.addListener(
                    object : Player.Listener {
                        override fun onRenderedFirstFrame() {
                            if (!current() || rendered) return
                            rendered = true
                            lastRenderedAt = SystemClock.elapsedRealtime()
                            _state.value =
                                _state.value.copy(
                                    phase = PlaybackPhase.Playing,
                                    firstFrameMs = SystemClock.elapsedRealtime() - began,
                                    bytes = receivedBytes.get(),
                                )
                        }

                        override fun onPlaybackStateChanged(playbackState: Int) {
                            if (!current()) return
                            when (playbackState) {
                                Player.STATE_BUFFERING ->
                                    _state.value =
                                        _state.value.copy(phase = PlaybackPhase.Buffering)
                                Player.STATE_ENDED -> {
                                    val gap = gapTarget.get()
                                    if (gap != null) {
                                        _state.value =
                                            _state.value.copy(
                                                phase = PlaybackPhase.NoFootage,
                                                nextAvailable = gap,
                                                error = "No footage until ${gap.wireTime()}",
                                            )
                                        return
                                    }
                                    val next = timeline.next(segment.identity.end.minusNanos(1))
                                    // Continue only genuinely adjacent footage; gaps remain
                                    // visible.
                                    if (next != null && next.identity.begin == segment.identity.end)
                                        seek(next.identity.begin, false)
                                    else
                                        _state.value =
                                            _state.value.copy(phase = PlaybackPhase.Ended)
                                }
                            }
                        }

                        override fun onPlayerError(error: PlaybackException) {
                            if (!current()) return
                            val rejected =
                                generateSequence<Throwable>(error) { it.cause }
                                    .filterIsInstance<PlaybackRejected>()
                                    .firstOrNull()
                            if (
                                mode == RecordingTransport.NATIVE &&
                                    rejected?.ret in setOf(102, 103, 605, 607)
                            ) {
                                capabilities.edit().putBoolean(capabilityKey, true).apply()
                                scope.launch {
                                    if (current()) {
                                        invalidate()
                                        start(time, generation, true)
                                    }
                                }
                            } else {
                                terminal = true
                                owned.close()
                                decoderErrors++
                                _state.value =
                                    _state.value.copy(
                                        phase = PlaybackPhase.Error,
                                        decoderErrors = decoderErrors,
                                        error =
                                            error.cause?.message
                                                ?: error.message
                                                ?: "Recording playback failed",
                                    )
                            }
                        }
                    }
                )
                // IO producers update bounded snapshots, never enqueue one Main job per packet.
                val source =
                    recordingMediaSource(
                        scope,
                        owned,
                        onBytes = receivedBytes::set,
                        onPosition = { position ->
                            firstPosition.compareAndSet(null, position)
                            latestPosition.set(position)
                            receivedPictures.incrementAndGet()
                        },
                        onAudio = audioLabel::set,
                        onGap = gapTarget::set,
                    )
                engine.setMediaSource(source)
                engine.prepare()
                engine.playWhenReady = true
                while (current()) {
                    delay(100)
                    if (
                        _state.value.phase in
                            setOf(PlaybackPhase.Error, PlaybackPhase.Ended, PlaybackPhase.NoFootage)
                    )
                        break
                    if (!rendered && SystemClock.elapsedRealtime() - began > 10000) {
                        terminal = true
                        owned.close()
                        engine.stop()
                        _state.value =
                            _state.value.copy(
                                phase = PlaybackPhase.Error,
                                error =
                                    "No video frame received. Retry or select progressive download transport.",
                            )
                        break
                    }
                    if (sourceStart == null) sourceStart = firstPosition.get()?.time
                    _audio.value = audioLabel.get()
                    val counters = engine.videoDecoderCounters
                    counters?.ensureUpdated()
                    val format = engine.videoFormat
                    _state.value =
                        _state.value.copy(
                            renderedFrames = counters?.renderedOutputBufferCount?.toLong() ?: 0,
                            receivedPictures = receivedPictures.get(),
                            bytes = receivedBytes.get(),
                            confidence =
                                latestPosition.get()?.confidence ?: TimingConfidence.APPROXIMATE,
                            codec = format?.sampleMimeType,
                            width = format?.width ?: 0,
                            height = format?.height ?: 0,
                            bufferedDurationMs = engine.totalBufferedDuration,
                            allocatorBytes = allocator.totalBytesAllocated,
                        )
                    val now = SystemClock.elapsedRealtime()
                    val renderedCount = counters?.renderedOutputBufferCount?.toLong() ?: 0L
                    if (renderedCount != lastRenderedCount) {
                        lastRenderedCount = renderedCount
                        lastRenderedAt = now
                    }
                    if (rendered && now - lastRenderedAt > 10000) {
                        terminal = true
                        owned.close()
                        engine.stop()
                        _state.value =
                            _state.value.copy(
                                phase = PlaybackPhase.Error,
                                error = "Recording video stopped advancing. Retry or reconnect.",
                            )
                        break
                    }
                    if (rendered && engine.isPlaying) {
                        _state.value =
                            _state.value.copy(
                                phase = PlaybackPhase.Playing,
                                actual = sourceStart?.plusNanos(engine.currentPosition * 1_000_000),
                            )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (token == generation)
                    _state.value =
                        _state.value.copy(
                            phase = PlaybackPhase.Error,
                            error = e.message ?: "Camera unreachable",
                        )
            }
        }
    }

    fun useDownloadTransport() {
        val time = selected ?: return
        val identity = timeline.at(time)?.identity ?: return
        capabilities.edit().putBoolean(identity.cameraId + "/" + profile, true).apply()
        seek(time, false)
    }

    fun pause() {
        val position = _state.value.actual ?: selected ?: return
        selected = position
        seekJob?.cancel()
        invalidate()
        _state.value = _state.value.copy(phase = PlaybackPhase.Paused, actual = position)
    }

    fun resume() {
        selected?.let { seek(it, false) }
    }

    fun retry() {
        selected?.let { seek(it, false) }
    }

    fun restore(time: LocalDateTime, play: Boolean) {
        selected = time
        if (play) seek(time, false)
        else
            _state.value =
                _state.value.copy(phase = PlaybackPhase.Paused, requested = time, actual = time)
    }

    fun reconnecting() {
        selected = _state.value.actual ?: selected
        seekJob?.cancel()
        invalidate()
        reconnectCount++
        _state.value =
            _state.value.copy(phase = PlaybackPhase.Reconnecting, reconnectCount = reconnectCount)
    }

    fun connectionFailure(message: String) {
        _state.value = _state.value.copy(phase = PlaybackPhase.Error, error = message)
    }

    fun nextFootage() {
        val gap = _state.value.nextAvailable
        if (gap != null) {
            seek(gap, false)
            return
        }
        selected?.let { time -> timeline.next(time)?.let { seek(it.identity.begin, false) } }
    }

    fun jump(seconds: Long) {
        (_state.value.actual ?: selected)?.let { seek(it.plusSeconds(seconds)) }
    }

    fun latest() {
        timeline.segments
            .maxByOrNull { it.identity.end }
            ?.let { seek(maxOf(it.identity.begin, it.identity.end.minusSeconds(10)), false) }
    }

    fun setSpeed(value: Float) {
        require(value.isFinite())
        _settings.update { it.copy(speed = value.coerceIn(.25f, 4f)) }
        _player.value?.setPlaybackSpeed(speed)
    }

    fun setVolume(value: Float) {
        require(value.isFinite())
        _settings.update { it.copy(volume = value.coerceIn(0f, 1f)) }
        _player.value?.volume = volume
    }

    fun stop() {
        seekJob?.cancel()
        invalidate()
        selected = null
        _state.value = RecordingPlaybackState()
    }
}
