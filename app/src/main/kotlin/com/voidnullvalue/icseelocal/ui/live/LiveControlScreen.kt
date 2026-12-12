package com.voidnullvalue.icseelocal.ui.live

import android.Manifest
import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.BrightnessAuto
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.East
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.Hd
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.North
import androidx.compose.material.icons.filled.NorthEast
import androidx.compose.material.icons.filled.NorthWest
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.ScreenShare
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.South
import androidx.compose.material.icons.filled.SouthEast
import androidx.compose.material.icons.filled.SouthWest
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.West
import androidx.compose.material.icons.filled.ZoomIn
import androidx.compose.material.icons.filled.ZoomOut
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.voidnullvalue.icseelocal.model.ConnectionState
import com.voidnullvalue.icseelocal.model.StreamType
import com.voidnullvalue.icseelocal.ptz.PtzCommand
import com.voidnullvalue.icseelocal.ui.MainActivity
import com.voidnullvalue.icseelocal.ui.components.CameraStreamPlayer
import com.voidnullvalue.icseelocal.ui.components.PlaybackStatusChip
import com.voidnullvalue.icseelocal.ui.devicemanagement.DeviceManagementViewModel
import com.voidnullvalue.icseelocal.video.isOnAir
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext

private val OverlayBg = Color(0x99000000)

private enum class LiveBottomTab { Controls, Recordings, Saved }

@UnstableApi
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun LiveControlScreen(
    cameraId: String,
    channelIndex: Int = 0,
    onOpenDiagnostics: () -> Unit,
    onOpenDeviceManagement: () -> Unit,
    onOpenImageSettings: () -> Unit,
    onOpenMotionDetect: () -> Unit,
    onOpenFullRecordings: () -> Unit,
    onOpenAvTalk: (() -> Unit)?,
    onBack: () -> Unit,
    viewModel: LiveControlViewModel = viewModel(),
    deviceManagementViewModel: DeviceManagementViewModel = viewModel(),
) {
    val camera by viewModel.camera.collectAsState()
    val state by viewModel.connectionState.collectAsState()
    val speed by viewModel.speedStep.collectAsState()
    val talking by viewModel.talking.collectAsState()
    val talkError by viewModel.talkError.collectAsState()
    val rtspState by viewModel.rtspState.collectAsState()
    val danceModeTriggered by viewModel.danceModeTriggered.collectAsState()
    val muted by viewModel.muted.collectAsState()
    val bitrateBps by viewModel.bitrateBps.collectAsState()
    val mainStream by viewModel.mainStream.collectAsState()
    val cruiseActive by viewModel.cruiseActive.collectAsState()
    val lightOn by viewModel.lightOn.collectAsState()
    val lightingCaps by viewModel.lightingCaps.collectAsState()
    val statusToast by viewModel.statusToast.collectAsState()
    val recording by viewModel.recording.collectAsState()
    val recordElapsedMs by viewModel.recordElapsedMs.collectAsState()
    val presetThumbs by viewModel.presetThumbPaths.collectAsState()
    val presetThumbEpoch by viewModel.presetThumbEpoch.collectAsState()
    val recordingViewModel: com.voidnullvalue.icseelocal.recordings.RecordingViewModel = viewModel()

    val context = LocalContext.current
    val activity = context as? Activity
    var hasMicPermission by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
    }
    val micPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasMicPermission = granted
    }
    LaunchedEffect(Unit) {
        if (!hasMicPermission) micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    var fullscreen by remember { mutableStateOf(false) }
    var fsChromeVisible by remember { mutableStateOf(true) }
    var menuOpen by remember { mutableStateOf(false) }
    var bottomTab by androidx.compose.runtime.saveable.rememberSaveable(cameraId, channelIndex) { mutableStateOf(LiveBottomTab.Controls) }
    // Digital zoom (view transform — not PTZ optical zoom).
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }

    // —— In-live swipe pager (vendor-style): pages = every saved camera, and
    // every channel of multi-channel devices. The settled page drives
    // viewModel.loadCamera(entry); pinch-zoom stays fullscreen-only, so the
    // horizontal swipe never fights a zoom/steer gesture.
    val cameras by viewModel.cameras.collectAsState()
    val currentEntry by viewModel.currentEntry.collectAsState()
    val entries = remember(cameras) { buildPagerEntries(cameras) }
    val pagerState = rememberPagerState(initialPage = 0) { entries.size }
    val settledPage = pagerState.settledPage
    var pagerInitialized by remember(cameraId, channelIndex) { mutableStateOf(false) }
    // Initialize the pager from navigation before observing page changes.
    // A retained ViewModel from a different screen is not a selection.
    LaunchedEffect(cameraId, channelIndex, entries) {
        if (entries.isEmpty()) return@LaunchedEffect
        val selected = currentEntry?.takeIf { it.camera.id == viewModel.currentCameraId }
        val start = entries.indexOfFirst { it.camera.id == cameraId && it.channelIndex == channelIndex }
        if (start < 0) return@LaunchedEffect
        val current = entries.indexOfFirst { selected != null && it.camera.id == selected.camera.id && it.channelIndex == selected.channelIndex }
        val initial = if (pagerInitialized && current >= 0) current else start
        pagerState.scrollToPage(initial)
        pagerInitialized = true
        snapshotFlow { pagerState.settledPage }.collect { page ->
            entries.getOrNull(page)?.let(viewModel::loadCamera)
        }
    }
    val shownLabel = currentEntry?.label ?: camera?.displayName

    fun clampPan(raw: Offset, s: Float): Offset {
        if (s <= 1.01f || viewportSize.width == 0) return Offset.Zero
        val maxX = viewportSize.width * (s - 1f) / 2f
        val maxY = viewportSize.height * (s - 1f) / 2f
        return Offset(
            raw.x.coerceIn(-maxX, maxX),
            raw.y.coerceIn(-maxY, maxY),
        )
    }
    fun resetZoom() { scale = 1f; offset = Offset.Zero }
    fun bumpZoom(factor: Float) {
        val next = (scale * factor).coerceIn(1f, 5f)
        scale = next
        offset = clampPan(offset, next)
    }

    var localMedia by remember { mutableStateOf<List<com.voidnullvalue.icseelocal.storage.LocalMediaItem>>(emptyList()) }
    var localMediaPlayUri by remember { mutableStateOf<String?>(null) }
    var localMediaImageUri by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(statusToast) {
        if (statusToast != null) {
            kotlinx.coroutines.delay(2500)
            viewModel.clearStatusToast()
        }
    }
    LaunchedEffect(bottomTab) {
        if (bottomTab == LiveBottomTab.Saved) {
            localMedia = withContext(Dispatchers.IO) {
                com.voidnullvalue.icseelocal.storage.LocalMediaLibrary.listAll(context)
            }
        }
    }
    LaunchedEffect(fullscreen, fsChromeVisible) {
        if (fullscreen && fsChromeVisible) {
            kotlinx.coroutines.delay(3500)
            fsChromeVisible = false
        }
    }

    val keepAwake = fullscreen ||
        rtspState.isOnAir ||
        localMediaPlayUri != null ||
        localMediaImageUri != null
    DisposableEffect(keepAwake) {
        val window = activity?.window
        if (keepAwake && window != null) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    val mainActivity = activity as? MainActivity
    DisposableEffect(rtspState.isOnAir, bottomTab) {
        mainActivity?.setPipEligible(rtspState.isOnAir && bottomTab != LiveBottomTab.Recordings)
        onDispose { mainActivity?.setPipEligible(false) }
    }

    // Immersive chrome + force landscape in fullscreen. configChanges on the
    // Activity keeps the nav stack alive across the orientation change. The
    // Rotate button (fullscreen overlay) toggles an explicit landscape lock —
    // working even when the system auto-rotate is off.
    var landscapeLocked by remember { mutableStateOf(false) }
    DisposableEffect(fullscreen, landscapeLocked) {
        val window = activity?.window
        when {
            fullscreen && landscapeLocked ->
                activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            fullscreen -> {
                activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_USER
                fsChromeVisible = true
            }
            else -> activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        if (window != null) {
            if (fullscreen) {
                WindowCompat.setDecorFitsSystemWindows(window, false)
                WindowInsetsControllerCompat(window, window.decorView).let { c ->
                    c.hide(WindowInsetsCompat.Type.systemBars())
                    c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            } else {
                WindowCompat.setDecorFitsSystemWindows(window, true)
                WindowInsetsControllerCompat(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
            }
        }
        onDispose {
            if (window != null) {
                WindowCompat.setDecorFitsSystemWindows(window, true)
                WindowInsetsControllerCompat(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
            }
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    BackHandler(enabled = fullscreen) {
        resetZoom()
        landscapeLocked = false
        fullscreen = false
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        if (!fullscreen) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF0B0F14))
                    .statusBarsPadding()
                    .padding(horizontal = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = Color.White)
                }
                Column(Modifier.weight(1f)) {
                    Text(shownLabel ?: "Live", color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1, fontSize = 15.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        PlaybackStatusChip(rtspState)
                        if (bitrateBps > 0) {
                            Text(formatBitrate(bitrateBps), color = Color.White.copy(0.7f), fontSize = 11.sp)
                        }
                        if (recording) {
                            Text("REC ${formatDuration(recordElapsedMs)}", color = Color(0xFFFF6B6B), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
                Box {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(Icons.Default.MoreVert, "More", tint = Color.White)
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(text = { Text("Device management") }, onClick = { menuOpen = false; onOpenDeviceManagement() }, leadingIcon = { Icon(Icons.Default.Settings, null) })
                        DropdownMenuItem(text = { Text("Image settings") }, onClick = { menuOpen = false; onOpenImageSettings() }, leadingIcon = { Icon(Icons.Default.LightMode, null) })
                        DropdownMenuItem(text = { Text("Motion detection") }, onClick = { menuOpen = false; onOpenMotionDetect() }, leadingIcon = { Icon(Icons.Default.Sensors, null) })
                        DropdownMenuItem(text = { Text("Diagnostics") }, onClick = { menuOpen = false; onOpenDiagnostics() }, leadingIcon = { Icon(Icons.Default.Refresh, null) })
                        DropdownMenuItem(text = { Text("Light features…") }, onClick = { menuOpen = false; viewModel.reportLightingCaps() }, leadingIcon = { Icon(Icons.Default.Info, null) })
                    }
                }
            }
            statusToast?.let { msg ->
                Text(
                    msg,
                    color = Color.White,
                    fontSize = 12.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF1A2330))
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }

        Box(
            Modifier
                .fillMaxWidth()
                .weight(if (fullscreen) 1f else 0.42f),
        ) {
            if (fullscreen) {
                // Fullscreen: the shown camera only — pinch-zoom owns gestures.
                Box(
                    Modifier
                        .fillMaxSize()
                        .clipToBounds()
                        .onSizeChanged { viewportSize = it }
                        .pointerInput(fullscreen) {
                            detectTransformGestures(panZoomLock = true) { centroid, pan, zoom, _ ->
                                val oldScale = scale
                                val newScale = (oldScale * zoom).coerceIn(1f, 5f)
                                if (newScale <= 1.01f) {
                                    scale = 1f
                                    offset = Offset.Zero
                                    return@detectTransformGestures
                                }
                                val cx = size.width / 2f
                                val cy = size.height / 2f
                                val focus = Offset(centroid.x - cx, centroid.y - cy)
                                val ratio = newScale / oldScale
                                val zoomed = Offset(
                                    offset.x * ratio + focus.x * (1f - ratio),
                                    offset.y * ratio + focus.y * (1f - ratio),
                                )
                                scale = newScale
                                offset = clampPan(zoomed + pan, newScale)
                                if (fullscreen) fsChromeVisible = true
                            }
                        }
                        .pointerInput(fullscreen) {
                            detectTapGestures { fsChromeVisible = !fsChromeVisible }
                        }
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = offset.x
                            translationY = offset.y
                        },
                ) {
                    CameraStreamPlayer(
                        exoPlayer = viewModel.rtspPlayer.exoPlayer,
                        playbackState = rtspState,
                        modifier = Modifier.fillMaxSize(),
                        title = shownLabel,
                        mainStream = mainStream,
                        muted = muted,
                        recording = recording,
                        recordElapsedLabel = if (recording) formatDuration(recordElapsedMs) else null,
                        bitrateLabel = if (bitrateBps > 0) formatBitrate(bitrateBps) else null,
                        showOverlay = true,
                        overlayInitiallyVisible = fullscreen,
                        fullscreen = fullscreen,
                        onBindPlayerView = viewModel::bindPlayerView,
                        onToggleMute = viewModel::toggleMute,
                        onToggleQuality = {
                            viewModel.setStreamType(
                                if (mainStream) StreamType.SUB else StreamType.MAIN,
                            )
                        },
                        onSnapshot = viewModel::takeSnapshot,
                        onToggleRecording = viewModel::toggleRecording,
                        onReconnect = viewModel::reconnectRtsp,
                        onFullscreen = { fullscreen = true },
                        onExitFullscreen = { resetZoom(); landscapeLocked = false; fullscreen = false },
                        onRotate = { landscapeLocked = !landscapeLocked },
                        onEnterPip = { mainActivity?.enterPipIfEligible() },
                        onOverlayVisibilityChanged = { visible -> if (fullscreen) fsChromeVisible = visible },
                    )
                }
                statusToast?.let { msg ->
                    Text(
                        msg,
                        color = Color.White,
                        fontSize = 12.sp,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 72.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(OverlayBg)
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            } else {
                // Normal mode: swipe pager over cameras/channels. The shared
                // ExoPlayer only renders on the settled page; other pages show
                // a placeholder. Pinch-zoom is fullscreen-only by design.
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize(),
                    pageSpacing = 8.dp,
                ) { page ->
                    val entry = entries.getOrNull(page) ?: return@HorizontalPager
                    Box(Modifier.fillMaxSize().clipToBounds()) {
                        if (page == settledPage) {
                            CameraStreamPlayer(
                                exoPlayer = viewModel.rtspPlayer.exoPlayer,
                                playbackState = rtspState,
                                modifier = Modifier.fillMaxSize(),
                                mainStream = mainStream,
                                muted = muted,
                                recording = recording,
                                recordElapsedLabel = if (recording) formatDuration(recordElapsedMs) else null,
                                bitrateLabel = if (bitrateBps > 0) formatBitrate(bitrateBps) else null,
                                showOverlay = true,
                                overlayInitiallyVisible = false,
                                fullscreen = false,
                                onBindPlayerView = viewModel::bindPlayerView,
                                onToggleMute = viewModel::toggleMute,
                                onToggleQuality = {
                                    viewModel.setStreamType(
                                        if (mainStream) StreamType.SUB else StreamType.MAIN,
                                    )
                                },
                                onSnapshot = viewModel::takeSnapshot,
                                onToggleRecording = viewModel::toggleRecording,
                                onReconnect = viewModel::reconnectRtsp,
                                onFullscreen = { fullscreen = true },
                                onExitFullscreen = { resetZoom(); fullscreen = false },
                                onEnterPip = { mainActivity?.enterPipIfEligible() },
                            )
                            if (!rtspState.isOnAir) {
                                // The shared ExoPlayer keeps the previously shown
                                // camera's last frame while this page connects.
                                Box(
                                    Modifier.fillMaxSize().background(Color.Black),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        "Connecting ${entry.label}…",
                                        color = Color.White.copy(0.8f),
                                        fontSize = 12.sp,
                                    )
                                }
                            }
                        } else {
                            Column(
                                Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.Center,
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(
                                    entry.label,
                                    color = Color.White.copy(0.85f),
                                    fontSize = 14.sp,
                                )
                                Text(
                                    "Swipe to live",
                                    color = Color.White.copy(0.6f),
                                    fontSize = 12.sp,
                                )
                            }
                        }
                    }
                }
            }
        }

        if (!fullscreen) {
            // —— Action row directly under stream ——
            StreamActionRow(
                mainStream = mainStream,
                muted = muted,
                recording = recording,
                canResetZoom = scale > 1.01f,
                onToggleQuality = {
                    viewModel.setStreamType(
                        if (mainStream) StreamType.SUB else StreamType.MAIN,
                    )
                },
                onToggleMute = viewModel::toggleMute,
                onSnapshot = viewModel::takeSnapshot,
                onToggleRecording = viewModel::toggleRecording,
                onZoomIn = { bumpZoom(1.25f) },
                onZoomOut = { bumpZoom(0.8f) },
                onResetZoom = { resetZoom() },
                onFullscreen = { fullscreen = true },
            )

            Row(
                Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TabChip("Controls", bottomTab == LiveBottomTab.Controls) { bottomTab = LiveBottomTab.Controls }
                TabChip("Recordings", bottomTab == LiveBottomTab.Recordings) { bottomTab = LiveBottomTab.Recordings }
                TabChip("Saved", bottomTab == LiveBottomTab.Saved) { bottomTab = LiveBottomTab.Saved }
                Spacer(Modifier.weight(1f))
                if (bottomTab == LiveBottomTab.Recordings) {
                    TextButton(onClick = onOpenFullRecordings) { Text("Full timeline", fontSize = 12.sp) }
                }
                if (bottomTab == LiveBottomTab.Saved) {
                    TextButton(onClick = {
                        localMedia = com.voidnullvalue.icseelocal.storage.LocalMediaLibrary.listAll(context)
                    }) { Text("Refresh", fontSize = 12.sp) }
                }
            }

            Box(
                Modifier
                    .fillMaxWidth()
                    .weight(0.58f)
                    .background(MaterialTheme.colorScheme.surface),
            ) {
                when (bottomTab) {
                    LiveBottomTab.Controls -> ControlsPanel(
                        state = state,
                        talkError = talkError,
                        talking = talking,
                        hasMicPermission = hasMicPermission,
                        speed = speed,
                        cruiseActive = cruiseActive,
                        lightOn = lightOn,
                        lightingSupported = lightingCaps.hasAnyLightControl,
                        lightingSummary = lightingCaps.summary,
                        presetThumbs = presetThumbs,
                        presetThumbEpoch = presetThumbEpoch,
                        onReconnect = viewModel::reconnect,
                        onPtzDown = viewModel::onPtzDown,
                        onPtzUp = viewModel::onPtzUp,
                        onPtzCancel = viewModel::onPtzCancel,
                        onGotoPreset = viewModel::gotoPreset,
                        onSavePreset = viewModel::setPreset,
                        onOpenAvTalk = onOpenAvTalk,
                        onTalkPress = {
                            if (!hasMicPermission) micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            else viewModel.startTalk()
                        },
                        onTalkRelease = viewModel::stopTalk,
                        onSpeed = viewModel::setSpeedStep,
                        onToggleCruise = viewModel::toggleCruise,
                        onToggleLight = viewModel::toggleLight,
                        onLongPressLight = viewModel::reportLightingCaps,
                    )
                    LiveBottomTab.Recordings -> currentEntry?.let { entry ->
                        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(10.dp)) {
                            com.voidnullvalue.icseelocal.recordings.RecordingBrowser(
                                entry.camera.id, entry.channelIndex, recordingViewModel, compact = true)
                        }
                    }
                    LiveBottomTab.Saved -> SavedMediaPanel(
                        items = localMedia,
                        onOpen = { item ->
                            if (item.isVideo) {
                                localMediaImageUri = null
                                localMediaPlayUri = item.uri
                            } else {
                                localMediaPlayUri = null
                                localMediaImageUri = item.uri
                            }
                        },
                    )
                }
            }
        }
    }

    localMediaPlayUri?.let { uri ->
        com.voidnullvalue.icseelocal.ui.devicemanagement.ClipPlayerDialog(
            uri = uri,
            buffering = false,
            progressBytes = 0,
            title = "Saved video",
            error = null,
            onDismiss = { localMediaPlayUri = null },
        )
    }
    localMediaImageUri?.let { uri ->
        SavedImageDialog(uri = uri, onDismiss = { localMediaImageUri = null })
    }

    if (danceModeTriggered) {
        FunkytownDanceDialog(
            onDismiss = { viewModel.stopDance(); viewModel.dismissDanceTrigger() },
            onStart = viewModel::startDance,
        )
    }
}

@Composable
private fun StreamActionRow(
    mainStream: Boolean,
    muted: Boolean,
    recording: Boolean,
    canResetZoom: Boolean,
    onToggleQuality: () -> Unit,
    onToggleMute: () -> Unit,
    onSnapshot: () -> Unit,
    onToggleRecording: () -> Unit,
    onZoomIn: () -> Unit,
    onZoomOut: () -> Unit,
    onResetZoom: () -> Unit,
    onFullscreen: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ActionChip(
            label = if (mainStream) "FHD" else "HD",
            icon = if (mainStream) Icons.Default.HighQuality else Icons.Default.Hd,
            onClick = onToggleQuality,
        )
        ActionIcon(if (muted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp, onToggleMute)
        ActionIcon(Icons.Default.CameraAlt, onSnapshot)
        ActionIcon(
            Icons.Default.Videocam,
            onToggleRecording,
            tint = if (recording) Color(0xFFFF6B6B) else MaterialTheme.colorScheme.onSurface,
        )
        ActionIcon(Icons.Default.ZoomIn, onZoomIn)
        ActionIcon(Icons.Default.ZoomOut, onZoomOut)
        if (canResetZoom) {
            ActionIcon(Icons.Default.RestartAlt, onResetZoom)
        }
        ActionIcon(Icons.Default.Fullscreen, onFullscreen)
    }
}

@Composable
private fun HoldToTalkButton(
    talking: Boolean,
    hasMicPermission: Boolean,
    onTalkPress: () -> Unit,
    onTalkRelease: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val talkBg by animateColorAsState(
        if (talking) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.primaryContainer,
        label = "talk",
    )
    Row(
        modifier
            .fillMaxWidth()
            .height(44.dp)
            .clip(RoundedCornerShape(22.dp))
            .background(talkBg)
            .pointerInput(hasMicPermission) {
                awaitEachGesture {
                    awaitFirstDown()
                    onTalkPress()
                    waitForUpOrCancellation()
                    onTalkRelease()
                }
            }
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Default.Mic, null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(if (talking) "Talking…" else "Hold to talk", fontSize = 14.sp, fontWeight = FontWeight.Medium)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ControlsPanel(
    state: ConnectionState,
    talkError: String?,
    talking: Boolean,
    hasMicPermission: Boolean,
    speed: Int,
    cruiseActive: Boolean,
    lightOn: Boolean,
    lightingSupported: Boolean,
    lightingSummary: String,
    presetThumbs: Map<Int, String>,
    presetThumbEpoch: Long,
    onReconnect: () -> Unit,
    onPtzDown: (PtzCommand) -> Unit,
    onPtzUp: () -> Unit,
    onPtzCancel: () -> Unit,
    onGotoPreset: (Int) -> Unit,
    onSavePreset: (Int) -> Unit,
    onOpenAvTalk: (() -> Unit)?,
    onTalkPress: () -> Unit,
    onTalkRelease: () -> Unit,
    onSpeed: (Int) -> Unit,
    onToggleCruise: () -> Unit,
    onToggleLight: () -> Unit,
    onLongPressLight: () -> Unit,
) {
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
        val hasStatusMessage = state is ConnectionState.Failed ||
            state is ConnectionState.Disconnected ||
            talkError != null
        val useScrollableLayout = maxHeight < 300.dp || hasStatusMessage
        val scrollState = rememberScrollState()
        val panelModifier = if (useScrollableLayout) {
            Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
        } else {
            Modifier.fillMaxSize()
        }

        Column(
            panelModifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = if (useScrollableLayout) {
                Arrangement.spacedBy(8.dp)
            } else {
                Arrangement.SpaceEvenly
            },
        ) {
            if (state is ConnectionState.Failed || state is ConnectionState.Disconnected) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.errorContainer)
                        .padding(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        (state as? ConnectionState.Failed)?.reason ?: state.label,
                        Modifier.weight(1f),
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        fontSize = 12.sp,
                    )
                    Button(onClick = onReconnect) { Text("Reconnect", fontSize = 12.sp) }
                }
            }
            talkError?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 11.sp) }

            Row(
                Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Column(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            "Pan · tilt · zoom",
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        CompactPtzPad(
                            onPtzDown,
                            onPtzUp,
                            onPtzCancel,
                            Modifier.fillMaxWidth(),
                        )
                    }
                    HoldToTalkButton(
                        talking = talking,
                        hasMicPermission = hasMicPermission,
                        onTalkPress = onTalkPress,
                        onTalkRelease = onTalkRelease,
                    )
                }
                CompactPresets(
                    thumbs = presetThumbs,
                    thumbEpoch = presetThumbEpoch,
                    onGoto = onGotoPreset,
                    onSave = onSavePreset,
                    onOpenAvTalk = onOpenAvTalk,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                )
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MiniToggle(
                    icon = Icons.Default.Repeat,
                    active = cruiseActive,
                    label = "Cruise",
                    onClick = onToggleCruise,
                )
                Box(
                    Modifier.combinedClickable(
                        onClick = onToggleLight,
                        onLongClick = onLongPressLight,
                    ),
                ) {
                    MiniToggle(
                        icon = if (lightOn) Icons.Default.LightMode else Icons.Default.DarkMode,
                        active = lightOn || lightingSupported,
                        label = when {
                            !lightingSupported -> "Light?"
                            lightOn -> "Light on"
                            else -> "Light"
                        },
                        onClick = onToggleLight,
                    )
                }
                Text(
                    lightingSummary,
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                )
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Speed", fontSize = 12.sp, modifier = Modifier.width(48.dp))
                Slider(
                    value = speed.toFloat(),
                    onValueChange = { onSpeed(it.toInt()) },
                    valueRange = 0f..10f,
                    steps = 9,
                    modifier = Modifier.weight(1f),
                )
                Text("$speed", fontSize = 12.sp, fontWeight = FontWeight.Bold, modifier = Modifier.width(20.dp))
            }
        }
    }
}

@Composable
private fun CompactPtzPad(
    onDown: (PtzCommand) -> Unit,
    onUp: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            PtzPadButton(Icons.Default.NorthWest, "Up-left", { onDown(PtzCommand.DIRECTION_LEFT_UP) }, onUp, onCancel, sizeDp = 56, iconDp = 28)
            PtzPadButton(Icons.Default.North, "Up", { onDown(PtzCommand.DIRECTION_UP) }, onUp, onCancel, sizeDp = 56, iconDp = 28)
            PtzPadButton(Icons.Default.NorthEast, "Up-right", { onDown(PtzCommand.DIRECTION_RIGHT_UP) }, onUp, onCancel, sizeDp = 56, iconDp = 28)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            PtzPadButton(Icons.Default.West, "Left", { onDown(PtzCommand.DIRECTION_LEFT) }, onUp, onCancel, sizeDp = 56, iconDp = 28)
            PtzPadButton(Icons.Default.Stop, "Stop", onUp, onUp, onUp, sizeDp = 56, iconDp = 28)
            PtzPadButton(Icons.Default.East, "Right", { onDown(PtzCommand.DIRECTION_RIGHT) }, onUp, onCancel, sizeDp = 56, iconDp = 28)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            PtzPadButton(Icons.Default.SouthWest, "Down-left", { onDown(PtzCommand.DIRECTION_LEFT_DOWN) }, onUp, onCancel, sizeDp = 56, iconDp = 28)
            PtzPadButton(Icons.Default.South, "Down", { onDown(PtzCommand.DIRECTION_DOWN) }, onUp, onCancel, sizeDp = 56, iconDp = 28)
            PtzPadButton(Icons.Default.SouthEast, "Down-right", { onDown(PtzCommand.DIRECTION_RIGHT_DOWN) }, onUp, onCancel, sizeDp = 56, iconDp = 28)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CompactPresets(
    thumbs: Map<Int, String>,
    thumbEpoch: Long,
    onGoto: (Int) -> Unit,
    onSave: (Int) -> Unit,
    onOpenAvTalk: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHapticFeedback.current
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "Tap go · hold save",
                fontSize = 10.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )
            listOf(1 to 2, 3 to 4).forEach { (a, b) ->
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf(a, b).forEach { n ->
                        val path = thumbs[n]
                        val bmp = remember(path, thumbEpoch) {
                            path?.let { p ->
                                val f = File(p)
                                if (f.exists()) BitmapFactory.decodeFile(p)?.asImageBitmap() else null
                            }
                        }
                        Box(
                            Modifier
                                .weight(1f)
                                .aspectRatio(1f)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0xFF1A1F26))
                                .combinedClickable(
                                    onClick = { onGoto(n) },
                                    onLongClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        onSave(n)
                                    },
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (bmp != null) {
                                Image(bmp, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                            } else {
                                Image(
                                    painter = androidx.compose.ui.res.painterResource(
                                        id = com.voidnullvalue.icseelocal.R.drawable.ic_preset_placeholder,
                                    ),
                                    contentDescription = null,
                                    modifier = Modifier.fillMaxSize(),
                                    contentScale = ContentScale.Crop,
                                )
                            }
                            Text(
                                "$n",
                                color = Color.White,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .align(Alignment.BottomStart)
                                    .padding(6.dp)
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(Color(0x99000000))
                                    .padding(horizontal = 4.dp, vertical = 1.dp),
                            )
                        }
                    }
                }
            }
        }
        onOpenAvTalk?.let { openAvTalk ->
            OutlinedButton(
                onClick = openAvTalk,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Default.ScreenShare, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Send to screen", fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun SavedMediaPanel(
    items: List<com.voidnullvalue.icseelocal.storage.LocalMediaItem>,
    onOpen: (com.voidnullvalue.icseelocal.storage.LocalMediaItem) -> Unit,
) {
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp)) {
        Text("Screenshots & downloads", fontWeight = FontWeight.SemiBold)
        Text(
            "From Pictures/Movies → iCSeeLocalControl",
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        if (items.isEmpty()) {
            Text("No saved media yet.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxSize()) {
                items(items, key = { it.uri }) { item ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainer)
                            .clickable { onOpen(item) }
                            .padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier
                                .size(48.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                if (item.isVideo) Icons.Default.Videocam else Icons.Default.CameraAlt,
                                null,
                                Modifier.size(22.dp),
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(item.displayName, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                            Text(
                                if (item.isVideo) "Video" else "Screenshot",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Icon(
                            if (item.isVideo) Icons.Default.PlayArrow else Icons.Default.Fullscreen,
                            null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SavedImageDialog(uri: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val bitmap = remember(uri) {
        runCatching {
            val parsed = android.net.Uri.parse(uri)
            if (uri.startsWith("content:")) {
                context.contentResolver.openInputStream(parsed)?.use { android.graphics.BitmapFactory.decodeStream(it) }
            } else {
                val path = parsed.path ?: uri.removePrefix("file://")
                android.graphics.BitmapFactory.decodeFile(path)
            }?.asImageBitmap()
        }.getOrNull()
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black)
                .clickable(onClick = onDismiss),
        ) {
            if (bitmap != null) {
                Image(
                    bitmap = bitmap,
                    contentDescription = "Screenshot",
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(12.dp),
                    contentScale = ContentScale.Fit,
                )
            } else {
                Text(
                    "Couldn’t open image",
                    color = Color.White,
                    modifier = Modifier.align(Alignment.Center),
                )
            }
            IconButton(
                onClick = onDismiss,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(12.dp)
                    .clip(CircleShape)
                    .background(OverlayBg),
            ) {
                Icon(Icons.Default.Close, "Close", tint = Color.White)
            }
        }
    }
}

@Composable
private fun TabChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val bg = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent
    Text(
        label,
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
        fontSize = 13.sp,
    )
}

@Composable
private fun ActionChip(label: String, icon: ImageVector, onClick: () -> Unit) {
    Row(
        Modifier
            .height(40.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(icon, null, Modifier.size(16.dp))
        Text(label, fontSize = 12.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun ActionIcon(icon: ImageVector, onClick: () -> Unit, tint: Color = MaterialTheme.colorScheme.onSurface) {
    IconButton(
        onClick = onClick,
        modifier = Modifier
            .size(40.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
    ) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(20.dp))
    }
}

@Composable
private fun MiniToggle(icon: ImageVector, active: Boolean, label: String, onClick: () -> Unit) {
    IconButton(
        onClick = onClick,
        modifier = Modifier
            .size(36.dp)
            .clip(CircleShape)
            .background(if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHighest),
    ) {
        Icon(icon, label, tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun SmallOverlayBtn(icon: ImageVector, desc: String, onClick: () -> Unit) {
    IconButton(
        onClick = onClick,
        modifier = Modifier.size(36.dp).clip(CircleShape).background(OverlayBg),
    ) {
        Icon(icon, desc, tint = Color.White, modifier = Modifier.size(18.dp))
    }
}

private fun formatBitrate(bps: Long): String {
    val kbps = bps / 1000.0
    return if (kbps >= 1000) "%.1f Mbps".format(kbps / 1000) else "%.0f kbps".format(kbps)
}

private fun formatDuration(ms: Long): String {
    val s = (ms / 1000) % 60
    val m = (ms / 1000) / 60
    return "%d:%02d".format(m, s)
}

@UnstableApi
@Composable
private fun FunkytownDanceDialog(onDismiss: () -> Unit, onStart: () -> Unit) {
    LaunchedEffect(Unit) { onStart() }
    val context = LocalContext.current
    val exoPlayer = remember {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(LiveControlViewModel.DANCE_MEDIA_URL))
            volume = 0f
            repeatMode = Player.REPEAT_MODE_ALL
            playWhenReady = true
            prepare()
        }
    }
    DisposableEffect(Unit) { onDispose { exoPlayer.release() } }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            AndroidView(
                factory = { ctx -> PlayerView(ctx).apply { player = exoPlayer; useController = false } },
                modifier = Modifier.fillMaxWidth().height(280.dp),
            )
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.align(Alignment.TopEnd).padding(12.dp).clip(CircleShape).background(OverlayBg),
            ) {
                Icon(Icons.Default.Close, "Stop", tint = Color.White)
            }
        }
    }
}
