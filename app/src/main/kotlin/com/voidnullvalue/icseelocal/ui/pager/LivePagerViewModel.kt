package com.voidnullvalue.icseelocal.ui.pager

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.util.UnstableApi
import com.voidnullvalue.icseelocal.model.CameraDescriptor
import com.voidnullvalue.icseelocal.model.StreamType
import com.voidnullvalue.icseelocal.session.CameraCredentials
import com.voidnullvalue.icseelocal.storage.CameraStore
import com.voidnullvalue.icseelocal.video.RtspPlayerState
import com.voidnullvalue.icseelocal.video.RtspStreamManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * One swipe page: a camera (or, for a multi-channel NVR/PVR, one of its
 * channels). The descriptor itself is ONE device; [channelIndex] is the
 * 0-based page within it, so the effective RTSP channel is
 * [rtspChannel] = descriptor.channel + channelIndex + 1.
 */
data class PagerEntry(val camera: CameraDescriptor, val channelIndex: Int) {
    val isMultiChannel: Boolean get() = camera.channelCount > 1

    /** Page title: the device name, suffixed CHn when it has several channels. */
    val label: String
        get() = if (isMultiChannel) {
            "${camera.displayName} CH${camera.channel + channelIndex + 1}"
        } else {
            camera.displayName
        }

    /** 1-based RTSP channel this page streams (DVRIP convention). */
    val rtspChannel: Int get() = camera.channel + channelIndex + 1
}

/** Pure page builder: cameras x their channels, in saved order. */
fun buildPagerEntries(cameras: List<CameraDescriptor>): List<PagerEntry> =
    cameras.flatMap { cam -> (0 until cam.channelCount.coerceAtLeast(1)).map { PagerEntry(cam, it) } }

/**
 * Swipe live view: one [RtspStreamManager] bound to the settled page only,
 * mirroring the multi-view grid's "only the focused tile decodes" model
 * (see CameraGridViewModel). Swiping to a page restarts the same player with
 * that camera's RTSP params, so decode/codec cost is always exactly one
 * stream.
 */
@UnstableApi
class LivePagerViewModel(application: Application) : AndroidViewModel(application) {
    private val store = CameraStore(application)

    val cameras: StateFlow<List<CameraDescriptor>> = store.cameras
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Swipe pages: every camera, expanded into its channels. */
    val entries: StateFlow<List<PagerEntry>> = store.cameras
        .map { buildPagerEntries(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val streamManager = RtspStreamManager(application)
    val playbackState: StateFlow<RtspPlayerState> = streamManager.state
    val muted: StateFlow<Boolean> = streamManager.muted
    val mainStream: StateFlow<Boolean> = streamManager.mainStream

    private val _activeCameraId = MutableStateFlow<String?>(null)
    val activeCameraId: StateFlow<String?> = _activeCameraId.asStateFlow()

    /** Guard against redundant restarts: (cameraId, channelIndex) of the shown page. */
    private var activeKey: Pair<String, Int>? = null

    private var showJob: Job? = null

    /** The settled page changed to [entry] (null = leaving, stop the stream). */
    fun showCamera(entry: PagerEntry?) {
        val key = entry?.let { it.camera.id to it.channelIndex }
        if (activeKey == key) return
        activeKey = key
        _activeCameraId.value = entry?.camera?.id
        showJob?.cancel()
        if (entry == null) {
            streamManager.stop()
            return
        }
        startStreamFor(entry)
    }

    private fun startStreamFor(entry: PagerEntry) {
        showJob?.cancel()
        showJob = viewModelScope.launch {
            val cam = entry.camera
            val creds = store.credentialsFor(cam.id) ?: CameraCredentials("", "")
            streamManager.start(
                host = cam.host,
                port = cam.rtspPort,
                username = creds.username,
                password = creds.password,
                channel = entry.rtspChannel,
                mainStream = cam.streamType == StreamType.MAIN,
                preferFactoryRtspAccount = cam.rtspFallbackEnabled,
            )
        }
    }

    fun toggleMute() = streamManager.toggleMute()

    fun toggleQuality() {
        val id = _activeCameraId.value ?: return
        val cam = cameras.value.firstOrNull { it.id == id } ?: return
        val next = if (streamManager.mainStream.value) StreamType.SUB else StreamType.MAIN
        viewModelScope.launch {
            val creds = store.credentialsFor(id)
            store.save(cam.copy(streamType = next), creds)
            streamManager.setMainStream(next == StreamType.MAIN)
        }
    }

    fun reconnect() = streamManager.reconnect()

    override fun onCleared() {
        streamManager.release()
        super.onCleared()
    }
}
