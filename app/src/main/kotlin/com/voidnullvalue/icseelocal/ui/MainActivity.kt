package com.voidnullvalue.icseelocal.ui

import android.app.PictureInPictureParams
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.util.UnstableApi
import com.voidnullvalue.icseelocal.storage.AppSettingsStore
import com.voidnullvalue.icseelocal.ui.appsettings.AppSettingsScreen
import com.voidnullvalue.icseelocal.ui.blepairing.BlePairingScreen
import com.voidnullvalue.icseelocal.ui.cameralist.CameraListScreen
import com.voidnullvalue.icseelocal.ui.devicemanagement.ConfigEditorScreen
import com.voidnullvalue.icseelocal.ui.devicemanagement.DeviceManagementScreen
import com.voidnullvalue.icseelocal.ui.devicemanagement.DeviceManagementViewModel
import com.voidnullvalue.icseelocal.ui.devicemanagement.ImageSettingsScreen
import com.voidnullvalue.icseelocal.ui.devicemanagement.PlaybackBrowserScreen
import com.voidnullvalue.icseelocal.ui.diagnostics.DiagnosticsScreen
import com.voidnullvalue.icseelocal.ui.grid.CameraGridScreen
import com.voidnullvalue.icseelocal.ui.live.LiveControlViewModel
import com.voidnullvalue.icseelocal.ui.live.LiveControlWithAvTalk
import com.voidnullvalue.icseelocal.ui.settings.CameraSettingsScreen
import com.voidnullvalue.icseelocal.ui.theme.IcseeTheme

/**
 * Single-Activity host with an explicit [NavStack] so system back and toolbar
 * back share one pop path. Session families (Live / DeviceManagement) still
 * connect only while a matching screen is on the stack.
 *
 * Edge-to-edge + optional PiP when the user backgrounds a live stream.
 */
class MainActivity : ComponentActivity() {

    @Volatile
    private var pipEligible: Boolean = false

    @Volatile
    private var pipEnabledBySetting: Boolean = true

    fun setPipEligible(eligible: Boolean) {
        pipEligible = eligible
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                setPictureInPictureParams(buildPipParams())
            } catch (_: IllegalStateException) {
                // Activity not ready for PiP params yet (pre-resume / finishing).
            } catch (_: IllegalArgumentException) {
                // Device rejected aspect ratio / PiP params.
            }
        }
    }

    private fun buildPipParams(): PictureInPictureParams {
        return PictureInPictureParams.Builder()
            .setAspectRatio(Rational(16, 9))
            .build()
    }

    fun enterPipIfEligible(): Boolean {
        if (!pipEnabledBySetting || !pipEligible || Build.VERSION.SDK_INT < 26) return false
        return try {
            enterPictureInPictureMode(buildPipParams())
        } catch (_: IllegalStateException) {
            false
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        enterPipIfEligible()
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
    }

    @UnstableApi
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // The user-facing PiP toggle lives in app settings; mirror it into a
        // volatile flag so onUserLeaveHint (called off the compose tree) can
        // consult it without touching DataStore on the system callback path.
        lifecycleScope.launch {
            AppSettingsStore(applicationContext).pipEnabled.collect { enabled ->
                pipEnabledBySetting = enabled
            }
        }
        setContent {
            IcseeTheme {
                val nav = rememberNavStack()
                NavBackHandler(nav) { finish() }

                val liveControlViewModel: LiveControlViewModel = viewModel()
                val deviceManagementViewModel: DeviceManagementViewModel = viewModel()
                val recordingViewModel: com.voidnullvalue.icseelocal.recordings.RecordingViewModel = viewModel()

                val screen = nav.current
                // Family keys include the channel index so opening a different
                // channel of the same multi-channel device re-acquires with the
                // right channel (the session registry still reuses the login).
                data class Family(val cameraId: String, val channelIndex: Int)
                val liveFamily: Family? = when (val s = screen) {
                    is Screen.LiveControl -> Family(s.cameraId, s.channelIndex)
                    is Screen.Diagnostics -> Family(s.cameraId, s.channelIndex)
                    else -> null
                }
                val deviceManagementFamily: Family? = when (val s = screen) {
                    is Screen.DeviceManagement -> Family(s.cameraId, 0)
                    is Screen.ConfigEditor -> Family(s.cameraId, 0)
                    is Screen.ImageSettings -> Family(s.cameraId, 0)
                    else -> null
                }

                LaunchedEffect(liveFamily) {
                    if (liveFamily != null) {
                        liveControlViewModel.enterFocus(liveFamily.cameraId, liveFamily.channelIndex)
                    } else {
                        liveControlViewModel.leaveFocus()
                    }
                }
                LaunchedEffect(deviceManagementFamily) {
                    if (deviceManagementFamily != null) {
                        deviceManagementViewModel.enterFocus(deviceManagementFamily.cameraId, deviceManagementFamily.channelIndex)
                    } else {
                        deviceManagementViewModel.leaveFocus()
                    }
                }

                val liveUiState = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
                when (val current = screen) {
                    is Screen.CameraList -> CameraListScreen(
                        onOpenCamera = { id -> nav.push(Screen.LiveControl(id)) },
                        onOpenGrid = { nav.push(Screen.CameraGrid) },
                        onAddManual = { nav.push(Screen.CameraSettings(null)) },
                        onAddDiscovered = { beacon -> nav.push(Screen.CameraSettings(null, prefillBeacon = beacon)) },
                        onPairBluetooth = { nav.push(Screen.BlePairing) },
                        onOpenSettings = { id -> nav.push(Screen.CameraSettings(id)) },
                        onOpenAppSettings = { nav.push(Screen.AppSettings) },
                    )
                    is Screen.CameraSettings -> CameraSettingsScreen(
                        cameraId = current.cameraId,
                        prefillBeacon = current.prefillBeacon,
                        prefillBle = current.prefillBle,
                        onDone = { nav.pop() },
                    )
                    is Screen.LiveControl -> liveUiState.SaveableStateProvider("live") {
                        LiveControlWithAvTalk(
                        cameraId = current.cameraId,
                        channelIndex = current.channelIndex,
                        // Menu/navigation targets follow the camera the user has
                        // SWIPED to (viewModel state), not the nav stack's
                        // original camera — the pager changed it.
                        onOpenDiagnostics = {
                            val id = liveControlViewModel.currentCameraId ?: current.cameraId
                            val channel = liveControlViewModel.currentChannelIndex
                            nav.replaceTop(Screen.LiveControl(id, channel))
                            nav.push(Screen.Diagnostics(id, channel))
                        },
                        onOpenDeviceManagement = {
                            val id = liveControlViewModel.currentCameraId ?: current.cameraId
                            nav.replaceTop(Screen.LiveControl(id, liveControlViewModel.currentChannelIndex))
                            nav.push(Screen.DeviceManagement(id))
                        },
                        onOpenImageSettings = {
                            val id = liveControlViewModel.currentCameraId ?: current.cameraId
                            nav.replaceTop(Screen.LiveControl(id, liveControlViewModel.currentChannelIndex))
                            nav.push(Screen.ImageSettings(id))
                        },
                        onOpenMotionDetect = {
                            nav.replaceTop(Screen.LiveControl(liveControlViewModel.currentCameraId ?: current.cameraId, liveControlViewModel.currentChannelIndex))
                            nav.push(
                                Screen.ConfigEditor(
                                    liveControlViewModel.currentCameraId ?: current.cameraId,
                                    "Detect.MotionDetect",
                                    "Motion detection",
                                ),
                            )
                        },
                        onOpenFullRecordings = {
                            val id = liveControlViewModel.currentCameraId ?: current.cameraId
                            val liveChannel = liveControlViewModel.currentChannelIndex
                            val recordingChannel = if (recordingViewModel.state.value.cameraId == id)
                                recordingViewModel.selectedChannelIndex else liveChannel
                            recordingViewModel.handoff()
                            nav.replaceTop(Screen.LiveControl(id, liveChannel))
                            nav.push(Screen.PlaybackBrowser(id, recordingChannel))
                        },
                        onBack = { nav.pop() },
                        liveControlViewModel = liveControlViewModel,
                        deviceManagementViewModel = deviceManagementViewModel,
                    )
                    }
                    is Screen.Diagnostics -> DiagnosticsScreen(
                        onBack = { nav.pop() },
                    )
                    is Screen.DeviceManagement -> DeviceManagementScreen(
                        cameraId = current.cameraId,
                        onOpenConfig = { name, label -> nav.push(Screen.ConfigEditor(current.cameraId, name, label)) },
                        onOpenImageSettings = { nav.push(Screen.ImageSettings(current.cameraId)) },
                        onOpenRecordings = { nav.push(Screen.PlaybackBrowser(current.cameraId)) },
                        onBack = { nav.pop() },
                    )
                    is Screen.ConfigEditor -> ConfigEditorScreen(
                        configName = current.configName,
                        label = current.label,
                        onBack = { nav.pop() },
                    )
                    is Screen.ImageSettings -> ImageSettingsScreen(
                        onBack = { nav.pop() },
                    )
                    is Screen.PlaybackBrowser -> {
                        val returnsToLive = nav.stack.dropLast(1).lastOrNull() is Screen.LiveControl
                        val back: () -> Unit = {
                            if (returnsToLive) recordingViewModel.handoff()
                            nav.pop()
                            Unit
                        }
                        androidx.activity.compose.BackHandler(onBack = back)
                        PlaybackBrowserScreen(
                            cameraId = current.cameraId, channelIndex = current.channelIndex,
                            onBack = back, viewModel = recordingViewModel,
                        )
                    }
                    is Screen.BlePairing -> BlePairingScreen(
                        onPaired = { paired -> nav.replaceTop(Screen.CameraSettings(null, prefillBle = paired)) },
                        onCancel = { nav.pop() },
                    )
                    is Screen.CameraGrid -> CameraGridScreen(
                        onOpenLive = { id -> nav.push(Screen.LiveControl(id)) },
                        onBack = { nav.pop() },
                    )
                    is Screen.AppSettings -> AppSettingsScreen(
                        onBack = { nav.pop() },
                    )
                }
            }
        }
    }
}
