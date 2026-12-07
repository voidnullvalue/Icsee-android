package com.voidnullvalue.icseelocal.ui.pager

import android.content.pm.ActivityInfo
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.util.UnstableApi
import com.voidnullvalue.icseelocal.ui.MainActivity
import com.voidnullvalue.icseelocal.ui.components.AppScaffold
import com.voidnullvalue.icseelocal.ui.components.CameraStreamPlayer
import com.voidnullvalue.icseelocal.ui.components.PlaybackStatusChip
import com.voidnullvalue.icseelocal.video.RtspPlayerState
import com.voidnullvalue.icseelocal.video.isOnAir

/**
 * Full-screen swipe live view over every saved camera and, for multi-channel
 * NVR/PVR entries, over every channel of the device. HorizontalPager with one
 * stream decoded at a time (the settled page). Double-tap or the Controls
 * button opens the full live control screen for that channel; Recordings opens
 * the recordings browser for that channel; the fullscreen button rotates to a
 * chrome-free landscape view (same pattern as LiveControlScreen).
 */
@UnstableApi
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun LivePagerScreen(
    startCameraId: String?,
    onOpenLive: (String, Int) -> Unit,
    onOpenRecordings: (String, Int) -> Unit,
    onBack: () -> Unit,
    viewModel: LivePagerViewModel = viewModel(),
) {
    val entries by viewModel.entries.collectAsState()
    val playbackState by viewModel.playbackState.collectAsState()
    val muted by viewModel.muted.collectAsState()
    val mainStream by viewModel.mainStream.collectAsState()
    val mainActivity = LocalContext.current as? MainActivity

    var fullscreen by remember { mutableStateOf(false) }
    var landscapeLocked by remember { mutableStateOf(false) }

    // PiP eligibility while a pager stream is on-air -- mirrors the
    // LiveControlScreen pattern so leaving the app from the pager can PiP too.
    DisposableEffect(playbackState.isOnAir) {
        mainActivity?.setPipEligible(playbackState.isOnAir)
        onDispose { mainActivity?.setPipEligible(false) }
    }

    // Orientation: never forced on fullscreen entry (system auto-rotate stays
    // in charge); the fullscreen Rotate button explicitly locks landscape,
    // and leaving fullscreen always releases the lock.
    DisposableEffect(fullscreen, landscapeLocked) {
        if (fullscreen && landscapeLocked) {
            mainActivity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        } else {
            mainActivity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        onDispose { mainActivity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
    }
    BackHandler(enabled = fullscreen) {
        fullscreen = false
        landscapeLocked = false
    }

    val pagerState = rememberPagerState(initialPage = 0) { entries.size }
    val settledPage = pagerState.settledPage

    // Start on the requested camera once the (async) entries arrive.
    LaunchedEffect(startCameraId, entries.size) {
        if (entries.isEmpty()) return@LaunchedEffect
        val startIndex = entries.indexOfFirst { it.camera.id == startCameraId }
        if (startIndex >= 0 && pagerState.currentPage != startIndex) {
            pagerState.scrollToPage(startIndex)
        }
    }

    LaunchedEffect(settledPage, entries.size) {
        viewModel.showCamera(entries.getOrNull(settledPage))
    }

    DisposableEffect(Unit) {
        onDispose { viewModel.showCamera(null) }
    }

    @Composable
    fun PagerContent(contentPadding: PaddingValues) {
        if (entries.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(contentPadding), contentAlignment = Alignment.Center) {
                Text("No cameras saved yet", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize().padding(contentPadding),
                pageSpacing = 8.dp,
            ) { page ->
                val entry = entries.getOrNull(page) ?: return@HorizontalPager
                LivePagerPage(
                    entry = entry,
                    active = page == settledPage,
                    playbackState = if (page == settledPage) playbackState else RtspPlayerState.Idle,
                    pageIndex = page + 1,
                    pageCount = entries.size,
                    fullscreen = fullscreen,
                    onOpen = { onOpenLive(entry.camera.id, entry.channelIndex) },
                    onOpenRecordings = { onOpenRecordings(entry.camera.id, entry.channelIndex) },
                    playerContent = if (page == settledPage) {
                        {
                            CameraStreamPlayer(
                                exoPlayer = viewModel.streamManager.exoPlayer,
                                playbackState = playbackState,
                                modifier = Modifier.fillMaxSize(),
                                mainStream = mainStream,
                                muted = muted,
                                showOverlay = true,
                                overlayInitiallyVisible = fullscreen,
                                fullscreen = fullscreen,
                                onToggleMute = viewModel::toggleMute,
                                onToggleQuality = viewModel::toggleQuality,
                                onReconnect = viewModel::reconnect,
                                onFullscreen = { fullscreen = true },
                                onExitFullscreen = { fullscreen = false; landscapeLocked = false },
                                onRotate = { landscapeLocked = !landscapeLocked },
                            )
                        }
                    } else {
                        null
                    },
                )
            }
        }
    }

    if (fullscreen) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            PagerContent(PaddingValues(0.dp))
        }
    } else {
        AppScaffold(title = "Swipe view", onBack = onBack) { padding ->
            PagerContent(padding)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LivePagerPage(
    entry: PagerEntry,
    active: Boolean,
    playbackState: RtspPlayerState,
    pageIndex: Int,
    pageCount: Int,
    fullscreen: Boolean,
    onOpen: () -> Unit,
    onOpenRecordings: () -> Unit,
    playerContent: (@Composable () -> Unit)?,
) {
    Box(
        Modifier
            .fillMaxSize()
            .padding(if (fullscreen) 0.dp else 8.dp)
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surfaceContainerLowest)
            .combinedClickable(onClick = {}, onDoubleClick = onOpen),
    ) {
        if (playerContent != null) {
            playerContent()
            // The shared ExoPlayer keeps the PREVIOUS page's last decoded frame
            // while the newly-settled page is still connecting -- without this
            // cover, swiping between channels flashes the wrong channel. Opaque
            // placeholder until the stream is actually on-air.
            if (active && !playbackState.isOnAir) {
                Box(
                    Modifier.fillMaxSize().background(Color.Black),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        if (playbackState is RtspPlayerState.Connecting ||
                            playbackState is RtspPlayerState.Reconnecting
                        ) {
                            CircularProgressIndicator(
                                Modifier.size(36.dp),
                                color = Color.White,
                                strokeWidth = 3.dp,
                            )
                            Text(
                                "Connecting ${entry.label}…",
                                color = Color.White.copy(alpha = 0.8f),
                                fontSize = 12.sp,
                                modifier = Modifier.padding(top = 10.dp),
                            )
                        } else {
                            PlaybackStatusChip(playbackState)
                        }
                    }
                }
            }
        } else {
            Column(
                Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(
                    Icons.Default.VideocamOff,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                )
                Text(
                    "Swipe to live",
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    fontSize = 12.sp,
                )
            }
        }

        Row(
            Modifier
                .fillMaxWidth()
                .align(Alignment.TopStart)
                .background(Color.Black.copy(alpha = 0.55f))
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                entry.label,
                color = Color.White,
                fontWeight = FontWeight.SemiBold,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (active) {
                PlaybackStatusChip(playbackState)
            }
        }

        if (active && !fullscreen) {
            // Explicit escape hatches from the minimal page: full PTZ/talk
            // control and the recordings browser, both for THIS channel.
            // Double-tap on the video opens the full live screen too.
            Row(
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 30.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                PagerActionButton(Icons.Default.Tune, "Controls", onOpen)
                PagerActionButton(Icons.Default.VideoLibrary, "Recordings", onOpenRecordings)
            }
            Text(
                "$pageIndex / $pageCount",
                color = Color.White.copy(alpha = 0.8f),
                fontSize = 11.sp,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 6.dp),
            )
        }
    }
}

@Composable
private fun PagerActionButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .clip(RoundedCornerShape(20.dp))
            .background(Color.Black.copy(alpha = 0.55f))
            .combinedClickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
        Text(label, color = Color.White, fontSize = 12.sp)
    }
}
