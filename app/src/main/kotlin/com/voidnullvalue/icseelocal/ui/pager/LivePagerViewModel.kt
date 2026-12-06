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
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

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

    val streamManager = RtspStreamManager(application)
    val playbackState: StateFlow<RtspPlayerState> = streamManager.state
    val muted: StateFlow<Boolean> = streamManager.muted
    val mainStream: StateFlow<Boolean> = streamManager.mainStream

    private val _activeCameraId = MutableStateFlow<String?>(null)
    val activeCameraId: StateFlow<String?> = _activeCameraId.asStateFlow()

    private var showJob: Job? = null

    /** The settled page changed to [cameraId] (null = leaving, stop the stream). */
    fun showCamera(cameraId: String?) {
        if (_activeCameraId.value == cameraId) return
        _activeCameraId.value = cameraId
        showJob?.cancel()
        if (cameraId == null) {
            streamManager.stop()
            return
        }
        showJob = viewModelScope.launch {
            val cam = cameras.value.firstOrNull { it.id == cameraId } ?: return@launch
            val creds = store.credentialsFor(cam.id) ?: CameraCredentials("", "")
            streamManager.start(
                host = cam.host,
                port = cam.rtspPort,
                username = creds.username,
                password = creds.password,
                channel = cam.channel + 1,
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
