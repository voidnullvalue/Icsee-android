package com.voidnullvalue.icseelocal.recordings

import android.app.Application
import androidx.lifecycle.*
import androidx.media3.common.util.UnstableApi
import com.voidnullvalue.icseelocal.app.IcseeApplication
import com.voidnullvalue.icseelocal.model.CameraDescriptor
import com.voidnullvalue.icseelocal.model.ConnectionState
import com.voidnullvalue.icseelocal.session.*
import com.voidnullvalue.icseelocal.storage.*
import com.voidnullvalue.icseelocal.video.RecordedVideoStore
import com.voidnullvalue.icseelocal.video.SavedVideo
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

data class RecordingUiState(
    val cameraId: String = "",
    val channel: Int = 0,
    val channelCount: Int = 1,
    val cameraName: String = "",
    val day: LocalDate? = null,
    val bounds: Pair<LocalDate, LocalDate>? = null,
    val timeline: RecordingTimeline = RecordingTimeline(emptyList()),
    val loading: Boolean = false,
    val catalogComplete: Boolean = false,
    val message: String? = null,
    val exportRunning: Boolean = false,
    val exportBytes: Long = 0,
    val exportMessage: String? = null,
)

@UnstableApi
class RecordingViewModel(application: Application) :
    AndroidViewModel(application), DefaultLifecycleObserver {
    private val registry = (application as IcseeApplication).sessionRegistry
    private val store = CameraStore(application)
    private val preferences = application.getSharedPreferences("recording_selection", 0)
    private var camera: CameraDescriptor? = null
    private var manager: CameraSessionManager? = null
    private var held: CameraDescriptor? = null
    private var requestedCamera = ""
    private var requestedChannel = 0
    private var resumeTime: LocalDateTime? = null
    private var resumePlaying = false
    private var generation = 0L
    private var focused = false
    private var job: Job? = null
    private var exportJob: Job? = null
    private var releaseJob: Job? = null
    private val exportDirectory =
        File(application.cacheDir, "recordings-v2/exports").also { directory ->
            directory.mkdirs()
            val cutoff = System.currentTimeMillis() - 24L * 60 * 60 * 1000
            directory
                .listFiles()
                ?.filter {
                    it.isFile &&
                        it.name.startsWith("recording_export_") &&
                        it.lastModified() < cutoff
                }
                ?.forEach { it.delete() }
        }
    private val rpcMutex = Mutex()
    private val _state = MutableStateFlow(RecordingUiState())
    val state = _state.asStateFlow()
    val playback =
        RecordingPlaybackController(application, viewModelScope) { ready().recordingConnection() }
    private val repository = RecordingRepository { channel, begin, end, type ->
        rpc(
            "OPFileQuery",
            1440,
            buildJsonObject {
                put("BeginTime", begin)
                put("EndTime", end)
                put("Channel", channel)
                put("DriverTypeMask", "0x0000FFFF")
                put("Event", "*")
                put("Type", type)
                put("StreamType", "0x00000000")
            },
        )
    }

    init {
        ProcessLifecycleOwner.get().lifecycle.addObserver(this)
    }

    fun enter(cameraId: String, channelIndex: Int) {
        releaseJob?.cancel()
        releaseJob = null
        if (
            focused &&
                requestedCamera == cameraId &&
                requestedChannel == channelIndex &&
                (held != null || job?.isActive == true)
        )
            return
        val restore = resumeTime.takeIf {
            requestedCamera == cameraId && requestedChannel == channelIndex
        }
        releaseFocus(true)
        resumeTime = restore
        focused = true
        requestedCamera = cameraId
        requestedChannel = channelIndex
        val token = ++generation
        _state.value = RecordingUiState(cameraId = cameraId, channel = channelIndex, loading = true)
        job = viewModelScope.launch {
            try {
                val found =
                    store.cameras.first().firstOrNull { it.id == cameraId }
                        ?: error("Camera no longer exists")
                val credentials = store.credentialsFor(cameraId) ?: CameraCredentials("", "")
                if (token != generation) return@launch
                require(
                    channelIndex in 0 until found.channelCount &&
                        found.channel + channelIndex in 0..255
                ) {
                    "Invalid camera channel"
                }
                camera = found
                held = found
                manager = registry.acquire(found.host, found.dvripPort, credentials)
                val storage = rpc("StorageInfo", 1020, buildJsonObject {})
                val timeText = rpc("OPTimeQuery", 1452, null)
                val cameraNow = timeText?.let {
                    runCatching {
                        cameraTime(
                            Json.parseToJsonElement(it)
                                .jsonObject["OPTimeQuery"]!!
                                .jsonPrimitive
                                .content
                        )
                    }
                        .getOrNull()
                }
                val bounds = RecordingRepository.storageBounds(storage)
                val saved =
                    preferences.getString("$cameraId/$channelIndex", null)?.let {
                        runCatching { LocalDate.parse(it) }.getOrNull()
                    }
                val selected = saved ?: bounds?.second ?: cameraNow?.toLocalDate()
                val system = rpc("SystemInfo", 1020, buildJsonObject {})
                playback.profile =
                    system?.let {
                        runCatching {
                            Json.parseToJsonElement(it)
                                .jsonObject["SystemInfo"]!!
                                .jsonObject["SoftWareVersion"]!!
                                .jsonPrimitive
                                .content
                        }
                            .getOrNull()
                    } ?: "unknown"
                if (token != generation) return@launch
                _state.update {
                    it.copy(
                        bounds = bounds,
                        channel = found.channel + channelIndex,
                        channelCount = found.channelCount,
                        cameraName = found.displayName,
                    )
                }
                if (selected == null)
                    error("Camera recording date unavailable. Enter a date to query.")
                selectDay(selected, restore = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (token == generation)
                    _state.update {
                        it.copy(loading = false, message = e.message ?: "Camera unreachable")
                    }
            }
        }
    }

    private suspend fun ready(): CameraSessionManager {
        val current = manager ?: error("Camera session not ready")
        val state =
            withTimeout(15000) {
                current.state.first {
                    it is ConnectionState.Authenticated ||
                        it is ConnectionState.Streaming ||
                        it is ConnectionState.Failed
                }
            }
        check(state !is ConnectionState.Failed) { "Camera session failed. Reconnect to retry." }
        return current
    }

    private suspend fun rpc(name: String, id: Int, value: JsonElement?): String? =
        rpcMutex.withLock {
            val manager = ready()
            val connection = manager.controlTransport ?: return@withLock null
            val channel = manager.commandChannel ?: return@withLock null
            val sid =
                when (val s = manager.state.value) {
                    is ConnectionState.Authenticated -> s.sessionId
                    is ConnectionState.Streaming -> s.sessionId
                    else -> return@withLock null
                }
            withTimeoutOrNull(8000) {
                coroutineScope {
                    val response =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            connection.incomingFrames
                                .mapNotNull { frame ->
                                    if (
                                        frame.header.messageId != id + 1 ||
                                            frame.header.session != sid
                                    )
                                        return@mapNotNull null
                                    require(frame.payload.size <= 1024 * 1024) { "Recording response exceeds metadata budget" }
                                    val text =
                                        channel.decodeResponse(frame) ?: return@mapNotNull null
                                    val obj =
                                        runCatching { Json.parseToJsonElement(text).jsonObject }
                                            .getOrNull() ?: return@mapNotNull null
                                    val responseName = obj["Name"]?.jsonPrimitive?.content
                                    if (
                                        responseName != name &&
                                            !(name == "OPFileQuery" && responseName == "FileList")
                                    )
                                        return@mapNotNull null
                                    text
                                }
                                .first()
                        }
                    channel.sendJson(
                        id,
                        buildJsonObject {
                            put("Name", name)
                            put("SessionID", "0x%08x".format(sid.toLong()))
                            if (value != null) put(name, value)
                        }
                            .toString(),
                    )
                    response.await()
                }
            }
        }

    fun selectDay(
        day: LocalDate,
        refresh: Boolean = false,
        latest: Boolean = false,
        restore: Boolean = false,
    ) {
        if (!restore) resumeTime = null
        job?.cancel()
        playback.stop()
        val token = generation
        _state.update {
            it.copy(
                day = day,
                loading = true,
                message = null,
                timeline = RecordingTimeline(emptyList()),
            )
        }
        job = viewModelScope.launch {
            try {
                val state = _state.value
                val result =
                    repository.day(state.cameraId, state.channel, day, refresh) { partial ->
                        if (token == generation && _state.value.day == day) {
                            playback.catalog(partial.timeline)
                            _state.update { it.copy(timeline = partial.timeline) }
                        }
                    }
                if (token != generation || _state.value.day != day) return@launch
                playback.catalog(result.timeline)
                if (latest) playback.latest()
                if (restore) {
                    resumeTime
                        ?.takeIf { it.toLocalDate() == day }
                        ?.let { playback.restore(it, resumePlaying) }
                    resumeTime = null
                }
                preferences
                    .edit()
                    .putString("$requestedCamera/$requestedChannel", day.toString())
                    .apply()
                _state.update {
                    it.copy(
                        timeline = result.timeline,
                        loading = false,
                        catalogComplete = result.complete,
                        message = result.problems.takeIf { it.isNotEmpty() }?.joinToString("; "),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (token == generation)
                    _state.update { it.copy(loading = false, message = e.message) }
            }
        }
    }

    fun latest() {
        val newest = _state.value.bounds?.second
        if (newest != null && newest != _state.value.day) selectDay(newest, latest = true)
        else playback.latest()
    }

    fun seek(time: LocalDateTime) {
        if (_state.value.exportRunning) cancelExport()
        playback.seek(time)
    }

    fun export(begin: LocalDateTime, end: LocalDateTime) {
        if (_state.value.exportRunning) return
        val token = generation
        val segments =
            _state.value.timeline.segments.filter {
                it.identity.end > begin && it.identity.begin < end
            }
        if (segments.isEmpty() || begin >= end) {
            _state.update { it.copy(exportMessage = "No footage in selected interval") }
            return
        }
        playback.pause()
        _state.update {
            it.copy(
                exportRunning = true,
                exportBytes = 0,
                exportMessage = "Exporting $begin to $end",
            )
        }
        exportJob = viewModelScope.launch {
            val temporary = mutableListOf<File>()
            try {
                // Never concatenate unknown codec configurations. Each segment is
                // validated and published as its own standard MP4.
                val results = mutableListOf<RecordingExportResult>()
                for (segment in segments) {
                    val file =
                        File.createTempFile(
                            "recording_export_",
                            ".mp4",
                            exportDirectory,
                        )
                    temporary += file
                    val manager = RecordingExportManager { ready().recordingConnection() }
                    val base = _state.value.exportBytes
                    results +=
                        manager.export(
                            segment,
                            maxOf(begin, segment.identity.begin),
                            minOf(end, segment.identity.end),
                            file,
                            token,
                        ) { bytes ->
                            _state.update {
                                if (token == generation) it.copy(exportBytes = base + bytes) else it
                            }
                        }
                }
                ensureActive()
                if (token != generation) return@launch
                val app = getApplication<Application>()
                for ((i, result) in results.withIndex()) {
                    val name =
                        "icsee_ch${_state.value.channel}_${result.actualBegin.wireTime().replace(Regex("[^0-9]"),"")}_${i}.mp4"
                    val saved =
                        withContext(Dispatchers.IO) {
                            val publicationContext = currentCoroutineContext()
                            RecordedVideoStore.save(app, result.file, name) {
                                publicationContext.ensureActive()
                            }
                        }
                    check(saved is SavedVideo.Success) { (saved as SavedVideo.Failure).reason }
                }
                _state.update {
                    it.copy(
                        exportRunning = false,
                        exportMessage =
                            results.joinToString("\n") {
                                "Saved ${it.actualBegin.wireTime()} – ${it.actualEnd.wireTime()} (${it.audio}; ${it.bytesReceived} bytes received). Keyframe-aligned; timing uses device seconds and frame cadence."
                            },
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (token == generation)
                    _state.update {
                        it.copy(
                            exportRunning = false,
                            exportMessage = "Export failed: ${e.message}",
                        )
                    }
            } finally {
                temporary.forEach { it.delete() }
            }
        }
    }

    fun cancelExport() {
        exportJob?.cancel()
        exportJob = null
        _state.update { it.copy(exportRunning = false, exportMessage = "Export cancelled") }
    }

    fun reconnect() {
        val found = camera ?: return
        playback.reconnecting()
        viewModelScope.launch {
            val credentials = store.credentialsFor(found.id) ?: CameraCredentials("", "")
            registry.reconnect(found.host, found.dvripPort, credentials)
            playback.retry()
        }
    }

    fun leave() {
        releaseJob?.cancel()
        // Moving between the live tab and full browser reuses the same owner.
        releaseJob = viewModelScope.launch { delay(250); releaseFocus(false) }
    }

    private fun releaseFocus(preserveResume: Boolean) {
        releaseJob?.cancel()
        releaseJob = null
        if (!preserveResume) resumeTime = null
        focused = false
        generation++
        job?.cancel()
        cancelExport()
        playback.stop()
        held?.let { registry.release(it.host, it.dvripPort) }
        held = null
        manager = null
        camera = null
    }

    override fun onStop(owner: LifecycleOwner) {
        if (releaseJob?.isActive == true) { releaseFocus(false); return }
        if (focused) {
            resumeTime = playback.state.value.actual ?: playback.state.value.requested
            resumePlaying =
                playback.state.value.phase in
                    setOf(PlaybackPhase.Playing, PlaybackPhase.Buffering, PlaybackPhase.Seeking)
            releaseFocus(true)
            focused = true
        }
    }

    override fun onStart(owner: LifecycleOwner) {
        if (focused && held == null) enter(requestedCamera, requestedChannel)
    }

    override fun onCleared() {
        releaseFocus(false)
        ProcessLifecycleOwner.get().lifecycle.removeObserver(this)
    }
}
