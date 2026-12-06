package com.voidnullvalue.icseelocal.ui

import com.voidnullvalue.icseelocal.ble.BlePairedCamera
import com.voidnullvalue.icseelocal.discovery.DiscoveryBeacon

sealed class Screen {
    data object CameraList : Screen()
    data class CameraSettings(val cameraId: String?, val prefillBeacon: DiscoveryBeacon? = null, val prefillBle: BlePairedCamera? = null) : Screen()
    /** Full live control; [channelIndex] overrides the descriptor channel for
     *  multi-channel devices (0 = the descriptor's own channel). */
    data class LiveControl(val cameraId: String, val channelIndex: Int = 0) : Screen()
    data class Diagnostics(val cameraId: String) : Screen()
    data class DeviceManagement(val cameraId: String) : Screen()
    data class ConfigEditor(val cameraId: String, val configName: String, val label: String) : Screen()
    data class ImageSettings(val cameraId: String) : Screen()
    /** Recordings browser; [channelIndex] selects the device channel to list. */
    data class PlaybackBrowser(val cameraId: String, val channelIndex: Int = 0) : Screen()
    data object BlePairing : Screen()
    data object CameraGrid : Screen()
    data class LivePager(val startCameraId: String? = null) : Screen()
    data object AppSettings : Screen()
}
